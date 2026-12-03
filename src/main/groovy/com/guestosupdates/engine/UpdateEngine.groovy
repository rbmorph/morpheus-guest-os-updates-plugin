package com.guestosupdates.engine

import com.guestosupdates.PluginSettings
import com.guestosupdates.exec.RemoteExecutor
import com.guestosupdates.exec.ResultParser
import com.guestosupdates.exec.ScriptLibrary
import com.guestosupdates.store.UpdateStore
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.ComputeServer
import groovy.util.logging.Slf4j

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orchestrates checks (scans) and installs (applies) on servers, and runs of several servers
 * in rolling batches (manual multi-select or an update group's maintenance window).
 */
@Slf4j
class UpdateEngine {

	final MorpheusContext morpheus
	final Plugin plugin
	final UpdateStore store
	final RemoteExecutor executor
	final ServerDirectory servers
	final AlarmService alarms
	final GroupMembership membership

	/** serverId -> [type, phase, startedAt, runId] for work running on this appliance node. */
	final Map<Long, Map> active = new ConcurrentHashMap<>()
	/** runId -> run document for runs in progress on this node. */
	final Map<String, Map> runs = new ConcurrentHashMap<>()

	private final ThreadPoolExecutor serverPool
	private final ExecutorService runPool
	private volatile boolean stopping = false

	UpdateEngine(MorpheusContext morpheus, Plugin plugin, UpdateStore store) {
		this.morpheus = morpheus
		this.plugin = plugin
		this.store = store
		this.executor = new RemoteExecutor(morpheus)
		this.servers = new ServerDirectory(morpheus)
		this.alarms = new AlarmService(morpheus)
		this.membership = new GroupMembership(morpheus)
		int size = settings().maxParallel
		this.serverPool = new ThreadPoolExecutor(size, size, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), threads('gou-server'))
		this.serverPool.allowCoreThreadTimeOut(true)
		this.runPool = Executors.newCachedThreadPool(threads('gou-run'))
	}

	PluginSettings settings() {
		PluginSettings.load(morpheus, plugin)
	}

	void shutdown() {
		stopping = true
		servers.close()
		membership.close()
		serverPool.shutdownNow()
		runPool.shutdownNow()
	}

	/** Keeps the worker pool in line with the "Max Parallel Operations" setting. */
	void resizePool() {
		int size = settings().maxParallel
		if(size == serverPool.maximumPoolSize) {
			return
		}
		if(size > serverPool.maximumPoolSize) {
			serverPool.maximumPoolSize = size
			serverPool.corePoolSize = size
		} else {
			serverPool.corePoolSize = size
			serverPool.maximumPoolSize = size
		}
	}

	int queuedCount() {
		serverPool.queue.size()
	}

	boolean isBusy(Long serverId) {
		active.containsKey(serverId)
	}

	// ====================================================================== checks

	/**
	 * Queue a check of one server.
	 * @return false when the server is already busy on this node
	 */
	boolean queueScan(ComputeServer server, String trigger, String userName = null) {
		Map marker = [type: 'scan', phase: 'queued', startedAt: System.currentTimeMillis(), trigger: trigger, user: userName]
		if(active.putIfAbsent(server.id, marker) != null) {
			return false
		}
		serverPool.submit({
			try {
				ComputeServer fresh = servers.get(server.id) ?: server
				scanNow(fresh, trigger)
			} catch(Throwable t) {
				log.error("Guest OS Updates: check of ${server.name} failed unexpectedly", t)
			} finally {
				active.remove(server.id)
				clearActivity(server)
			}
		} as Runnable)
		return true
	}

	/** Runs a check synchronously and stores the result. Caller owns the server's active slot. */
	Map scanNow(ComputeServer server, String trigger) {
		PluginSettings s = settings()
		setActivity(server, 'scan', 'checking')
		Map job = runJob(server, 'scan', [refresh: true], s, s.scanTimeoutMinutes)
		long now = System.currentTimeMillis()
		Map status = store.updateStatus(server.account?.id, server.id, ServerDirectory.summary(server).name as String) { Map st ->
			st.osType = RemoteExecutor.isWindows(server) ? 'windows' : 'linux'
			st.lastScanAttemptAt = now
			st.method = job.method ?: st.method
			st.lastScanTrigger = trigger
			if(job.ok) {
				Map normalized = ResultParser.normalizeScan(job.result as Map)
				st.putAll(normalized)
				st.lastScanAt = now
				st.consecutiveScanFailures = normalized.scanSuccess ? 0 : ((st.consecutiveScanFailures ?: 0) as int) + 1
				st.connectionError = null
			} else {
				st.consecutiveScanFailures = ((st.consecutiveScanFailures ?: 0) as int) + 1
				st.connectionError = job.error
				st.lastScanErrorAt = now
				if(st.lastScanAt == null) {
					st.scanSuccess = false
					st.scanError = job.error
				}
			}
			st.activity = null
		}
		if(s.raiseAlarms) {
			boolean failed = !job.ok || status.scanSuccess != true
			if(failed && ((status.consecutiveScanFailures ?: 0) as int) >= 2) {
				alarms.raise(server, "Unable to check for updates: ${job.error ?: status.scanError}")
			} else if(!failed && status.lastApply?.outcome in [null, 'success']) {
				alarms.clear(server)
			}
		}
		return status
	}

	// ====================================================================== runs (installs)

	/**
	 * Starts an install run over several servers in rolling batches.
	 *
	 * @param opts securityOnly, reboot, excludes, packages
	 * @param runOpts kind (manual|group), groupId, groupName, trigger, user, batchSize, haltOnFailure, windowEnd (epoch ms)
	 * @return the run document
	 */
	Map startRun(Long accountId, List<ComputeServer> targets, Map opts, Map runOpts) {
		PluginSettings s = settings()
		Map run = [
			id           : UUID.randomUUID().toString(),
			accountId    : accountId,
			kind         : runOpts.kind ?: 'manual',
			title        : runOpts.groupName ? "Update group: ${runOpts.groupName}".toString() : "Install on ${targets.size()} server(s)".toString(),
			groupId      : runOpts.groupId,
			groupName    : runOpts.groupName,
			trigger      : runOpts.trigger ?: 'manual',
			user         : runOpts.user,
			options      : [securityOnly: opts.securityOnly == true, reboot: ScriptLibrary.rebootPolicy(opts.reboot),
			                excludes: ScriptLibrary.toList(opts.excludes), packages: ScriptLibrary.toList(opts.packages),
			                batchSize: runOpts.batchSize, haltOnFailure: runOpts.haltOnFailure == true],
			status       : 'running',
			startedAt    : System.currentTimeMillis(),
			serverCount  : targets.size(),
			results      : []
		]
		store.saveHistory(accountId, run, s.historyRetention)
		runs.put(run.id as String, run)

		runPool.submit({
			try {
				executeRun(accountId, run, targets, opts, runOpts)
			} catch(Throwable t) {
				log.error("Guest OS Updates: run ${run.id} failed unexpectedly", t)
				synchronized(run) {
					run.status = 'failed'
					run.error = t.message
				}
			} finally {
				synchronized(run) {
					run.finishedAt = System.currentTimeMillis()
					store.saveHistory(accountId, run)
				}
				runs.remove(run.id as String)
			}
		} as Runnable)
		return run
	}

	private void executeRun(Long accountId, Map run, List<ComputeServer> targets, Map opts, Map runOpts) {
		int batchSize = Math.max(1, (runOpts.batchSize ?: targets.size() ?: 1) as int)
		Long windowEnd = runOpts.windowEnd as Long
		List<List<ComputeServer>> batches = targets.collate(batchSize)
		boolean halted = false
		String haltReason = null
		batches.eachWithIndex { List<ComputeServer> batch, int idx ->
			if(halted || stopping) {
				batch.each { addResult(accountId, run, skipped(it, haltReason ?: 'Run stopped')) }
				return
			}
			if(windowEnd != null && System.currentTimeMillis() >= windowEnd) {
				halted = true
				haltReason = 'Maintenance window closed before this server was started'
				batch.each { addResult(accountId, run, skipped(it, haltReason)) }
				return
			}
			List<Future<Map>> futures = batch.collect { ComputeServer server ->
				serverPool.submit({ applyGuarded(server, opts, run) } as java.util.concurrent.Callable<Map>)
			}
			List<Map> batchResults = futures.collect { Future<Map> f ->
				try {
					f.get()
				} catch(Throwable t) {
					[outcome: 'failed', error: t.message]
				}
			}
			batchResults.each { addResult(accountId, run, it) }
			if(runOpts.haltOnFailure && batchResults.any { it.outcome == 'failed' }) {
				halted = true
				haltReason = "Halted: a server in batch ${idx + 1} failed"
			}
		}
		synchronized(run) {
			List<Map> results = run.results as List<Map>
			int ok = results.count { it.outcome == 'success' } as int
			int bad = results.count { it.outcome in ['failed', 'partial'] } as int
			run.successCount = ok
			run.failedCount = bad
			run.skippedCount = results.count { it.outcome == 'skipped' }
			run.status = bad == 0 && run.skippedCount == 0 ? 'success' : (ok > 0 ? 'partial' : 'failed')
			if(halted) {
				run.haltReason = haltReason
			}
		}
	}

	private void addResult(Long accountId, Map run, Map result) {
		synchronized(run) {
			Map compact = new LinkedHashMap(result)
			compact.remove('logTail')
			(run.results as List) << compact
			store.saveHistory(accountId, run)
		}
	}

	private Map skipped(ComputeServer server, String reason) {
		[serverId: server.id, serverName: ServerDirectory.summary(server).name, outcome: 'skipped', error: reason,
		 finishedAt: System.currentTimeMillis()]
	}

	private Map applyGuarded(ComputeServer server, Map opts, Map run) {
		Map marker = [type: 'apply', phase: 'starting', startedAt: System.currentTimeMillis(), runId: run.id]
		if(active.putIfAbsent(server.id, marker) != null) {
			return skipped(server, 'Another check or install was already running on this server')
		}
		try {
			ComputeServer fresh = servers.get(server.id) ?: server
			return applyNow(fresh, opts, run)
		} catch(Throwable t) {
			log.error("Guest OS Updates: install on ${server.name} failed unexpectedly", t)
			return [serverId: server.id, serverName: server.name, outcome: 'failed', error: t.message ?: t.class.simpleName,
			        finishedAt: System.currentTimeMillis()]
		} finally {
			active.remove(server.id)
			clearActivity(server)
		}
	}

	/** Installs updates on one server: baseline check, install, optional restart, verification check. */
	Map applyNow(ComputeServer server, Map opts, Map run) {
		PluginSettings s = settings()
		boolean windows = RemoteExecutor.isWindows(server)
		long started = System.currentTimeMillis()
		String name = ServerDirectory.summary(server).name
		Map record = [serverId: server.id, serverName: name, osType: windows ? 'windows' : 'linux', runId: run?.id,
		              startedAt: started, securityOnly: opts.securityOnly == true, reboot: ScriptLibrary.rebootPolicy(opts.reboot)]

		// 1. Baseline so we can report exactly what was installed.
		Map before = store.getStatus(server.account?.id, server.id)
		if(!before?.lastScanAt || before.scanSuccess != true || started - (before.lastScanAt as long) > 6L * 3600_000L) {
			before = scanNow(server, 'pre-install')
		}

		// 2. Remember the boot id, so a restart can be confirmed afterwards.
		setActivity(server, 'apply', 'installing', run?.id as String)
		Map ping = executor.run(server, ScriptLibrary.pingCommand(windows), s)
		if(!ping.success) {
			return finish(server, record, 'failed', "Unable to connect: ${ping.error}", null, before, null, s)
		}
		record.method = ping.method
		String bootBefore = ScriptLibrary.parseBootId(ping.output as String)

		// 3. Install.
		Map job = runJob(server, 'apply', opts, s, s.applyTimeoutMinutes)
		record.method = job.method ?: record.method
		if(!job.ok) {
			return finish(server, record, 'failed', job.error as String, job, before, null, s)
		}
		Map res = job.result as Map

		// 4. Restart and wait, then (Windows) retry once if a pending restart blocked the install.
		String rebootError = null
		if(res.rebootScheduled == true) {
			setActivity(server, 'apply', 'restarting', run?.id as String)
			Map reboot = waitForRestart(server, s, bootBefore)
			record.rebooted = reboot.ok
			rebootError = reboot.ok ? null : reboot.error
			if(reboot.ok && res.retryAfterReboot == true && !opts._retried) {
				setActivity(server, 'apply', 'installing', run?.id as String)
				Map retryOpts = new LinkedHashMap(opts)
				retryOpts._retried = true
				Map retry = runJob(server, 'apply', retryOpts, s, s.applyTimeoutMinutes)
				if(retry.ok) {
					job = retry
					res = retry.result as Map
					if(res.rebootScheduled == true) {
						Map reboot2 = waitForRestart(server, s, reboot.bootId as String)
						rebootError = reboot2.ok ? null : reboot2.error
					}
				}
			}
		}

		// 5. Verify.
		setActivity(server, 'apply', 'verifying', run?.id as String)
		Map after = rebootError ? null : scanNow(server, 'post-install')

		String outcome
		String error = null
		List<String> installed = after ? ResultParser.installedBetween(before, after) : []
		List winInstalled = (res.installed ?: []) as List
		if(res.success == true && !rebootError) {
			outcome = 'success'
		} else if(res.success == true && rebootError) {
			outcome = 'partial'
			error = rebootError
		} else {
			outcome = (installed || winInstalled) ? 'partial' : 'failed'
			error = res.error ?: 'Install reported a failure'
		}
		record.installed = winInstalled ? winInstalled.collect { it.name ?: it.kb } : installed
		record.installedCount = record.installed.size()
		record.failedUpdates = (res.failed ?: []) as List
		record.errors = ((res.errors ?: []) as List).take(25)
		record.logTail = (res.logTail ?: '').toString().takeRight(6000)
		record.rebootRequired = after ? after.rebootRequired == true : res.rebootRequired == true
		record.pendingAfter = after?.pendingCount
		record.securityAfter = after?.securityCount
		return finish(server, record, outcome, error, job, before, after, s)
	}

	private Map finish(ComputeServer server, Map record, String outcome, String error, Map job, Map before, Map after, PluginSettings s) {
		record.outcome = outcome
		record.error = error
		record.finishedAt = System.currentTimeMillis()
		if(job?.tail && !record.logTail) {
			record.logTail = job.tail.toString().takeRight(6000)
		}
		store.updateStatus(server.account?.id, server.id, record.serverName as String) { Map st ->
			st.lastApply = record
			st.activity = null
			if(outcome == 'failed' && job == null) {
				st.connectionError = error
			}
		}
		if(s.raiseAlarms) {
			if(outcome in ['failed', 'partial']) {
				alarms.raise(server, "Update install ${outcome}: ${error ?: 'see Guest OS Updates for details'}")
			} else {
				alarms.clear(server)
			}
		}
		return record
	}

	// ====================================================================== guest job protocol

	/**
	 * Launches a detached job on the guest and polls it until it writes its result.
	 * @return [ok, result, method, error, tail]
	 */
	Map runJob(ComputeServer server, String type, Map opts, PluginSettings s, int timeoutMinutes) {
		boolean windows = RemoteExecutor.isWindows(server)
		String jobId = UUID.randomUUID().toString().replace('-', '').take(20)
		String script = windows ? ScriptLibrary.windowsJob(type, jobId, opts) : ScriptLibrary.linuxJob(type, jobId, opts)
		List<String> launch = windows ? ScriptLibrary.windowsLaunchCommands(jobId, script) : [ScriptLibrary.linuxLaunchCommand(jobId, script)]

		String method = null
		String lastOutput = null
		for(String cmd in launch) {
			Map r = executor.run(server, cmd, s)
			if(!r.success) {
				return [ok: false, method: r.method, error: "Unable to connect: ${r.error}".toString()]
			}
			method = r.method
			lastOutput = r.output
		}
		Map launched = ResultParser.parseLaunch(lastOutput, jobId)
		if(!launched.launched) {
			return [ok: false, method: method, error: "Unable to start ${type} job: ${launched.error}".toString()]
		}

		String poll = windows ? ScriptLibrary.windowsPollCommand(jobId) : ScriptLibrary.linuxPollCommand(jobId)
		long begin = System.currentTimeMillis()
		long deadline = begin + timeoutMinutes * 60_000L
		String lastError = null
		String tail = null
		while(System.currentTimeMillis() < deadline) {
			long elapsed = System.currentTimeMillis() - begin
			sleep(elapsed < 120_000L ? 10_000L : (elapsed < 900_000L ? 20_000L : 30_000L))
			if(stopping) {
				return [ok: false, method: method, error: 'Plugin is stopping']
			}
			Map r = executor.run(server, poll, s)
			if(!r.success) {
				lastError = r.error
				continue
			}
			method = r.method
			Map p = ResultParser.parsePoll(r.output as String)
			switch(p.state) {
				case 'complete':
					return [ok: true, method: method, result: p.result]
				case 'running':
					tail = p.tail
					break
				case 'dead':
					return [ok: false, method: method, tail: p.tail,
					        error: "The ${type} job stopped without reporting a result. ${ResultParser.summarize(p.tail as String, 300) ?: ''}".toString().trim()]
				default:
					lastError = p.tail
			}
		}
		return [ok: false, method: method, tail: tail,
		        error: "Timed out after ${timeoutMinutes} minutes waiting for the ${type} job${lastError ? " (last error: ${lastError})" : ''}".toString()]
	}

	/** Waits for the guest to go down and come back with a new boot id. */
	Map waitForRestart(ComputeServer server, PluginSettings s, String bootBefore) {
		boolean windows = RemoteExecutor.isWindows(server)
		sleep(90_000L)
		long deadline = System.currentTimeMillis() + s.rebootTimeoutMinutes * 60_000L
		while(System.currentTimeMillis() < deadline && !stopping) {
			Map r = executor.run(server, ScriptLibrary.pingCommand(windows), s, 45)
			if(r.success) {
				String bootNow = ScriptLibrary.parseBootId(r.output as String)
				if(!bootBefore || !bootNow || bootNow != bootBefore) {
					return [ok: true, bootId: bootNow]
				}
			}
			sleep(20_000L)
		}
		return [ok: false, error: "Server did not come back within ${s.rebootTimeoutMinutes} minutes after restarting".toString()]
	}

	// ====================================================================== activity tracking

	private void setActivity(ComputeServer server, String type, String phase, String runId = null) {
		Map a = active.get(server.id)
		if(a != null) {
			a.phase = phase
			a.type = type
		}
		try {
			store.updateStatus(server.account?.id, server.id, ServerDirectory.summary(server).name as String) { Map st ->
				st.activity = [type: type, phase: phase, startedAt: a?.startedAt ?: System.currentTimeMillis(), runId: runId, node: nodeName()]
			}
		} catch(Throwable t) {
			log.debug("Guest OS Updates: unable to persist activity: ${t.message}")
		}
	}

	private void clearActivity(ComputeServer server) {
		try {
			store.updateStatus(server.account?.id, server.id, null) { Map st -> st.activity = null }
		} catch(Throwable t) {
			log.debug("Guest OS Updates: unable to clear activity: ${t.message}")
		}
	}

	static String nodeName() {
		try {
			return InetAddress.localHost.hostName
		} catch(Throwable ignored) {
			return 'appliance'
		}
	}

	private static ThreadFactory threads(String prefix) {
		AtomicInteger n = new AtomicInteger()
		return { Runnable r ->
			Thread t = new Thread(r, "${prefix}-${n.incrementAndGet()}")
			t.daemon = true
			t
		} as ThreadFactory
	}
}
