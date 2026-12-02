package com.guestosupdates.engine

import com.guestosupdates.store.UpdateStore
import groovy.util.logging.Slf4j

import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Records one compliance snapshot per tenant per (UTC) day for the trend chart. The day's
 * snapshot is refreshed hourly, so the last value of each day is what the chart shows.
 */
@Slf4j
class SnapshotService {

	static final int RETENTION_DAYS = 400

	private final UpdateStore store
	private final ComplianceView view

	SnapshotService(UpdateStore store, ComplianceView view) {
		this.store = store
		this.view = view
	}

	static String today() {
		LocalDate.now(ZoneOffset.UTC).toString()
	}

	/** Builds the snapshot document from compliance rows (pure, unit tested). */
	static Map snapshotFrom(String date, List<Map> rows, List<Map> groups) {
		Map stats = ComplianceView.stats(rows)
		Map<String, String> groupNames = groups.collectEntries { [(it.id?.toString()): it.name?.toString()] }
		List<Map> byGroup = ComplianceView.breakdown(rows.findAll { it.groupId }) { it.groupId?.toString() }.collect { Map b ->
			[id: b.key, name: groupNames[b.key] ?: b.key, total: b.total, compliant: b.compliant, compliancePercent: b.compliancePercent,
			 securityServers: b.securityServers]
		}
		List<Map> byOs = ComplianceView.breakdown(rows) { it.osType == 'windows' ? 'Windows' : 'Linux' }.collect { Map b ->
			[key: b.key, total: b.total, compliant: b.compliant, compliancePercent: b.compliancePercent]
		}
		return [
			date             : date,
			takenAt          : System.currentTimeMillis(),
			total            : stats.total,
			compliant        : stats.compliant,
			noncompliant     : stats.noncompliant,
			stale            : stats.stale,
			error            : stats.error,
			unknown          : stats.unknown,
			compliancePercent: stats.compliancePercent,
			pendingUpdates   : stats.pendingUpdates,
			securityUpdates  : stats.securityUpdates,
			securityServers  : stats.securityServers,
			rebootRequired   : stats.rebootRequired,
			lastApplyFailed  : stats.lastApplyFailed,
			groups           : byGroup,
			os               : byOs
		]
	}

	Map record(Long accountId) {
		Map built = view.build(accountId)
		List<Map> rows = built.rows as List<Map>
		if(rows.isEmpty()) {
			return null
		}
		store.saveSnapshot(accountId, snapshotFrom(today(), rows, built.groups as List<Map>))
	}

	/** Makes sure today has a snapshot (used when the trend is opened before the first hourly run). */
	void ensureToday(Long accountId) {
		if(store.getSnapshot(accountId, today()) == null) {
			record(accountId)
		}
	}

	void recordAll(Collection<Long> accountIds) {
		String cutoff = LocalDate.now(ZoneOffset.UTC).minusDays(RETENTION_DAYS).toString()
		accountIds.findAll { it != null }.each { Long accountId ->
			try {
				record(accountId)
				store.pruneSnapshots(accountId, cutoff)
			} catch(Throwable t) {
				log.warn("Guest OS Updates: unable to record compliance snapshot for account ${accountId}: ${t.message}")
			}
		}
	}

	/** Trend series for the last {@code days} days (oldest first). */
	Map trend(Long accountId, int days) {
		ensureToday(accountId)
		String since = LocalDate.now(ZoneOffset.UTC).minusDays(Math.max(1, days) - 1).toString()
		List<Map> snaps = store.listSnapshots(accountId, since)
		Map<String, Map> groupSeries = [:]
		snaps.each { Map snap ->
			(snap.groups ?: []).each { Map g ->
				Map series = groupSeries.computeIfAbsent(g.id?.toString()) { [id: g.id, name: g.name, points: []] }
				series.name = g.name
				(series.points as List) << [date: snap.date, compliancePercent: g.compliancePercent, total: g.total, compliant: g.compliant]
			}
		}
		[
			days  : days,
			points: snaps.collect { it.findAll { k, v -> !(k in ['groups', 'os']) } },
			groups: groupSeries.values().toList().sort { (it.name ?: '').toString().toLowerCase() }
		]
	}
}
