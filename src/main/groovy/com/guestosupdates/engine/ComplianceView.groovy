package com.guestosupdates.engine

import com.guestosupdates.PluginSettings
import com.guestosupdates.exec.RemoteExecutor
import com.guestosupdates.exec.ResultParser
import com.morpheusdata.model.ComputeServer

/**
 * Builds the per-server compliance rows, totals and breakdowns for one tenant. Shared by the
 * dashboard API, the daily trend snapshots and the compliance report so all three agree.
 */
class ComplianceView {

	static final List<String> STATES = ['compliant', 'noncompliant', 'stale', 'error', 'unknown']
	static final List<Map> SECURITY_BUCKETS = [
		[key: '0', label: 'None', min: 0, max: 0],
		[key: '1-5', label: '1-5', min: 1, max: 5],
		[key: '6-20', label: '6-20', min: 6, max: 20],
		[key: '21-50', label: '21-50', min: 21, max: 50],
		[key: '51+', label: '51+', min: 51, max: Integer.MAX_VALUE]
	]

	final UpdateEngine engine

	ComplianceView(UpdateEngine engine) {
		this.engine = engine
	}

	/**
	 * @param only restrict to these server ids (null = every eligible server of the tenant)
	 * @return [rows: List<Map>, groups: List<Map> (raw group docs), settings: PluginSettings,
	 *          membership: see GroupMembership.resolve]
	 */
	Map build(Long accountId, Collection<Long> only = null) {
		PluginSettings s = engine.settings()
		List<ComputeServer> everyone = engine.servers.list(accountId)
		List<ComputeServer> all = only ? everyone.findAll { only.contains(it.id) } : everyone
		Map<Long, Map> statuses = engine.store.listStatuses(accountId)
		List<Map> groups = engine.store.listGroups(accountId)
		// Membership is resolved over every server so label matches and "one group per server" agree everywhere.
		Map membership = engine.membership.resolve(accountId, groups, everyone)
		Map<Long, Map> groupByServer = membership.byServer as Map<Long, Map>
		Map<Long, List<String>> labels = membership.labelsByServer as Map<Long, List<String>>
		long now = System.currentTimeMillis()
		List<Map> rows = all.collect { ComputeServer server ->
			Map g = groupByServer[server.id]
			serverRow(server, statuses[server.id], g, s, now) + [
				labels  : labels[server.id] ?: [],
				groupVia: g ? (membership.via as Map)[g.id as String]?.get(server.id) : null
			]
		}
		rows.sort { (it.name ?: '').toString().toLowerCase() }
		return [rows: rows, groups: groups, settings: s, membership: membership]
	}

	Map serverRow(ComputeServer server, Map status, Map group, PluginSettings s, long now) {
		Map st = status ?: [:]
		Map base = ServerDirectory.summary(server)
		Map activity = engine.active.get(server.id) ?: st.activity
		long busyLimit = (s.applyTimeoutMinutes + s.rebootTimeoutMinutes + 2L * s.scanTimeoutMinutes) * 60_000L
		if(activity?.startedAt && now - (activity.startedAt as long) > busyLimit) {
			activity = null
		}
		Map lastApply = st.lastApply ? (st.lastApply as Map).subMap(['outcome', 'error', 'finishedAt', 'startedAt', 'installedCount', 'runId', 'rebooted', 'method']) : null
		base + [
			groupId          : group?.id,
			groupName        : group?.name,
			compliance       : ResultParser.compliance(st, s.complianceSecurityOnly, s.staleAfterHours * 3600_000L, now),
			pendingCount     : st.pendingCount ?: 0,
			securityCount    : st.securityCount ?: 0,
			rebootRequired   : st.rebootRequired == true,
			osName           : st.osName ?: base.platform,
			osFamily         : osFamily(server, st),
			packageManager   : st.packageManager,
			lastScanAt       : st.lastScanAt,
			lastScanAttemptAt: st.lastScanAttemptAt,
			scanError        : st.scanSuccess == false ? st.scanError : null,
			connectionError  : st.connectionError,
			method           : st.method,
			lastApply        : lastApply,
			activity         : activity ? [type: activity.type, phase: activity.phase, startedAt: activity.startedAt] : null
		]
	}

	/** Short OS family label used for breakdowns, e.g. "Ubuntu 22.04", "Windows Server 2022". */
	static String osFamily(ComputeServer server, Map st) {
		String name = (st?.osName ?: server.serverOs?.name ?: server.platform ?: '').toString().trim()
		if(!name) {
			return RemoteExecutor.isWindows(server) ? 'Windows' : 'Linux'
		}
		String cleaned = name.replaceAll(/(?i)^microsoft\s+/, '').replaceAll(/(?i)\s+(LTS|\(.*\))$/, '')
		// Drop point releases and editions: "Ubuntu 22.04.4 LTS" -> "Ubuntu 22.04", "Windows Server 2022 Datacenter" -> "Windows Server 2022".
		def m = cleaned =~ /^(.*?\d+(?:\.\d+)?)(?:[.\s].*)?$/
		return (m.matches() ? m.group(1) : cleaned).take(40)
	}

	// ------------------------------------------------------------------ aggregation (pure)

	static Map stats(List<Map> rows) {
		Map stats = [
			total          : rows.size(),
			compliant      : rows.count { it.compliance == 'compliant' },
			noncompliant   : rows.count { it.compliance == 'noncompliant' },
			unknown        : rows.count { it.compliance == 'unknown' },
			stale          : rows.count { it.compliance == 'stale' },
			error          : rows.count { it.compliance == 'error' },
			pendingUpdates : (rows.sum { (it.pendingCount ?: 0) as int } ?: 0) as int,
			securityUpdates: (rows.sum { (it.securityCount ?: 0) as int } ?: 0) as int,
			securityServers: rows.count { ((it.securityCount ?: 0) as int) > 0 },
			rebootRequired : rows.count { it.rebootRequired },
			lastApplyFailed: rows.count { it.lastApply?.outcome in ['failed', 'partial'] },
			busy           : rows.count { it.activity != null }
		]
		int scanned = (stats.compliant + stats.noncompliant + stats.stale) as int
		stats.compliancePercent = rows ? percent(stats.compliant as int, rows.size()) : null
		stats.scannedPercent = rows ? percent(scanned, rows.size()) : null
		return stats
	}

	/**
	 * Compliance split by a key, largest first.
	 * @return [[key, total, compliant, noncompliant, stale, error, unknown, securityServers, compliancePercent]]
	 */
	static List<Map> breakdown(List<Map> rows, Closure<String> keyFn) {
		Map<String, List<Map>> byKey = rows.groupBy { (keyFn.call(it) ?: 'Unknown').toString() }
		byKey.collect { String key, List<Map> items ->
			Map b = [key: key, total: items.size()]
			STATES.each { String state -> b[state] = items.count { it.compliance == state } }
			b.securityServers = items.count { ((it.securityCount ?: 0) as int) > 0 }
			b.compliancePercent = percent(b.compliant as int, items.size())
			b
		}.sort { a, b -> (b.total <=> a.total) ?: (a.key <=> b.key) }
	}

	/** Number of servers by how many security updates they have pending (checked servers only). */
	static List<Map> securityBuckets(List<Map> rows) {
		List<Map> checked = rows.findAll { it.lastScanAt }
		SECURITY_BUCKETS.collect { Map bucket ->
			[key: bucket.key, label: bucket.label,
			 servers: checked.count { int n = ((it.securityCount ?: 0) as int); n >= (bucket.min as int) && n <= (bucket.max as int) }]
		}
	}

	static int percent(int part, int whole) {
		whole > 0 ? (int)Math.round(100.0d * part / whole) : 0
	}
}
