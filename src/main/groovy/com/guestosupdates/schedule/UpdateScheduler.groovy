package com.guestosupdates.schedule

import com.guestosupdates.PluginSettings
import com.guestosupdates.engine.ServerDirectory
import com.guestosupdates.engine.SnapshotService
import com.guestosupdates.engine.UpdateEngine
import com.guestosupdates.store.UpdateStore
import com.morpheusdata.model.ComputeServer
import groovy.util.logging.Slf4j

import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Ticks once a minute. Each tick (guarded by a Morpheus distributed lock so only one appliance
 * node acts in an HA cluster):
 *   1. starts update-group installs whose maintenance window has opened
 *   2. queues checks for servers whose check interval has elapsed
 *   3. hourly, refreshes today's compliance snapshot per tenant (trend chart)
 */
@Slf4j
class UpdateScheduler {

	static final String LOCK = 'guest-os-updates.scheduler'

	private final UpdateEngine engine
	private final UpdateStore store
	private final SnapshotService snapshots
	private ScheduledExecutorService ses
	private boolean firstTick = true
	private long lastCleanup = 0L
	private long lastSnapshot = 0L

	UpdateScheduler(UpdateEngine engine, SnapshotService snapshots) {
		this.engine = engine
		this.store = engine.store
		this.snapshots = snapshots
	}

	void start() {
		ses = Executors.newSingleThreadScheduledExecutor({ Runnable r ->
			Thread t = new Thread(r, 'gou-scheduler')
			t.daemon = true
			t
		} as java.util.concurrent.ThreadFactory)
		ses.scheduleWithFixedDelay({ safeTick() } as Runnable, 90L, 60L, TimeUnit.SECONDS)
		log.info('Guest OS Updates scheduler started')
	}

	void stop() {
		ses?.shutdownNow()
	}

	/**
	 * False when Morpheus did not keep this plugin instance: its registration failed after initialize() ran, or a
	 * newer upload replaced it. Morpheus never calls onDestroy() in the first case, so without this check the
	 * scheduler thread would keep running orphaned until Morpheus restarts.
	 */
	boolean stillRegistered() {
		def manager = engine.plugin?.pluginManager
		if(manager == null) {
			return true // not loaded by a PluginManager (e.g. unit tests)
		}
		Collection loaded = manager.plugins
		return loaded == null || loaded.any { it.is(engine.plugin) }
	}

	private void safeTick() {
		if(!stillRegistered()) {
			log.warn('Guest OS Updates: this plugin instance is not registered with Morpheus (failed upload or replaced by a newer version); stopping its scheduler')
			stop()
			engine.shutdown()
			return
		}
		String lockId = null
		try {
			try {
				lockId = engine.morpheus.acquireLock(LOCK, [ttl: 55_000L, timeout: 1_000L] as Map<String, Object>).blockingGet()
			} catch(Throwable ignored) {
				return // another node is ticking
			}
			if(!lockId) {
				return
			}
			tick(Instant.now())
		} catch(Throwable t) {
			log.error("Guest OS Updates scheduler tick failed: ${t.message}", t)
		} finally {
			if(lockId) {
				try {
					engine.morpheus.releaseLock(LOCK, [lock: lockId] as Map<String, Object>).blockingGet()
				} catch(Throwable ignored) { }
			}
		}
	}

	void tick(Instant now) {
		PluginSettings s = engine.settings()
		engine.resizePool()
		List<Map> groups = store.listAllGroups()
		if(firstTick) {
			firstTick = false
			clearOrphanedActivity()
		}
		startDueGroupRuns(groups, now)
		queueDueScans(groups, s, now)
		if(now.toEpochMilli() - lastSnapshot >= 3600_000L) {
			lastSnapshot = now.toEpochMilli()
			snapshots?.recordAll(engine.servers.list(null).collect { it.account?.id }.unique())
		}
		if(now.toEpochMilli() - lastCleanup > 6L * 3600_000L) {
			lastCleanup = now.toEpochMilli()
			cleanupRemovedServers()
		}
	}

	// ------------------------------------------------------------------ maintenance windows

	private void startDueGroupRuns(List<Map> groups, Instant now) {
		for(Map group in groups) {
			try {
				Map window = ScheduleCalculator.activeWindow(group.schedule as Map, now)
				if(window == null || group.lastRunKey == window.key) {
					continue
				}
				Long accountId = group.accountId as Long
				boolean claimed = false
				store.updateGroup(accountId, group.id as String) { Map g ->
					if(g.lastRunKey != window.key) {
						g.lastRunKey = window.key
						g.lastRunAt = now.toEpochMilli()
						claimed = true
					}
				}
				if(!claimed) {
					continue
				}
				startGroupRun(group, 'schedule', null, window.end as Long)
			} catch(Throwable t) {
				log.error("Guest OS Updates: unable to start scheduled run for group ${group?.name}: ${t.message}", t)
			}
		}
	}

	/** Starts an install run for a group (scheduled or "Run now"). */
	Map startGroupRun(Map group, String trigger, String userName, Long windowEnd) {
		Long accountId = group.accountId as Long
		Map policy = (group.policy ?: [:]) as Map
		List<ComputeServer> tenantServers = engine.servers.list(accountId)
		Map membership = engine.membership.resolve(accountId, store.listGroups(accountId), tenantServers)
		List<Long> ids = ((membership.members as Map)[group.id as String] ?: []) as List<Long>
		List<ComputeServer> members = ids ? tenantServers.findAll { ids.contains(it.id) } : []
		List<ComputeServer> targets = members.findAll { ServerDirectory.poweredOn(it) }
		Map run = engine.startRun(accountId, targets,
			[securityOnly: policy.securityOnly == true, reboot: policy.reboot ?: 'ifRequired', excludes: policy.excludes],
			[kind: 'group', groupId: group.id, groupName: group.name, trigger: trigger, user: userName,
			 batchSize: policy.batchSize ? (policy.batchSize.toString() as BigDecimal).intValue() : null,
			 haltOnFailure: policy.haltOnFailure == true, windowEnd: windowEnd])
		List<String> skippedNames = members.findAll { !ServerDirectory.poweredOn(it) }.collect { it.displayName ?: it.name }
		if(skippedNames) {
			synchronized(run) {
				run.poweredOff = skippedNames
			}
		}
		store.updateGroup(accountId, group.id as String) { Map g ->
			g.lastRunId = run.id
			g.lastRunAt = run.startedAt
		}
		return run
	}

	// ------------------------------------------------------------------ periodic checks

	private void queueDueScans(List<Map> groups, PluginSettings s, Instant now) {
		long nowMs = now.toEpochMilli()
		List<ComputeServer> all = engine.servers.list(null)
		Map<Long, Map> groupByServer = engine.membership.resolve(null, groups, all).byServer as Map<Long, Map>
		Map<Long, Map<Long, Map>> statusCache = [:]
		long busyLimit = (s.applyTimeoutMinutes + s.rebootTimeoutMinutes + 2L * s.scanTimeoutMinutes) * 60_000L
		List<Map> due = []

		for(ComputeServer server in all) {
			if(!ServerDirectory.poweredOn(server) || engine.isBusy(server.id)) {
				continue
			}
			Map group = groupByServer[server.id]
			if(s.scanGroupedOnly && group == null) {
				continue
			}
			int hours = ScheduleCalculator.scanIntervalHours(group, s.scanIntervalHours)
			if(hours <= 0) {
				continue
			}
			Long accountId = server.account?.id
			Map<Long, Map> statuses = statusCache.computeIfAbsent(accountId) { store.listStatuses(accountId) }
			Map st = statuses[server.id]
			if(st?.activity?.startedAt && nowMs - (st.activity.startedAt as long) < busyLimit) {
				continue
			}
			long interval = hours * 3600_000L
			Long lastOk = st?.lastScanAt as Long
			Long lastTry = st?.lastScanAttemptAt as Long
			boolean lastFailed = st?.lastScanErrorAt && (lastOk == null || (st.lastScanErrorAt as long) >= lastOk)
			long retry = lastFailed ? Math.min(interval, 3600_000L) : interval
			boolean isDue = (lastTry == null || nowMs - lastTry >= retry) && (lastOk == null || nowMs - lastOk >= interval || lastFailed)
			if(isDue) {
				due << [server: server, last: lastOk ?: 0L]
			}
		}

		int budget = Math.max(0, s.maxParallel * 2 - engine.queuedCount())
		due.sort { it.last }.take(budget).each { Map d ->
			engine.queueScan(d.server as ComputeServer, 'schedule')
		}
	}

	// ------------------------------------------------------------------ housekeeping

	private void clearOrphanedActivity() {
		String node = UpdateEngine.nodeName()
		try {
			engine.servers.list(null).collect { it.account?.id }.unique().each { Long accountId ->
				store.listStatuses(accountId).each { Long serverId, Map st ->
					if(st.activity && st.activity.node == node && !engine.isBusy(serverId)) {
						store.updateStatus(accountId, serverId, null) { Map x -> x.activity = null }
					}
				}
			}
		} catch(Throwable t) {
			log.warn("Guest OS Updates: unable to clear orphaned activity: ${t.message}")
		}
	}

	private void cleanupRemovedServers() {
		try {
			List<ComputeServer> all = engine.servers.list(null)
			Set<Long> known = all.collect { it.id } as Set
			all.collect { it.account?.id }.unique().each { Long accountId ->
				store.listStatuses(accountId).each { Long serverId, Map st ->
					long age = System.currentTimeMillis() - ((st.updatedAt ?: 0L) as long)
					if(!known.contains(serverId) && age > 24L * 3600_000L) {
						store.deleteStatus(accountId, serverId)
					}
				}
			}
		} catch(Throwable t) {
			log.warn("Guest OS Updates: cleanup failed: ${t.message}")
		}
	}
}
