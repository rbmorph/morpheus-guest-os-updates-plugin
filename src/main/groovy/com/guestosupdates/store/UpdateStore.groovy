package com.guestosupdates.store

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.model.Account
import com.morpheusdata.model.ReferenceData
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.util.logging.Slf4j

/**
 * Persists plugin state as Morpheus ReferenceData rows (one JSON document per row), scoped to
 * the tenant (account). This needs no schema of its own and survives plugin upgrades.
 *
 *   category guest-os-updates.group    one row per update group
 *   category guest-os-updates.status   one row per server (latest check / install state)
 *   category guest-os-updates.history  one row per run (manual or scheduled install, group run)
 *   category guest-os-updates.snapshot one row per day: compliance totals for the trend chart
 */
@Slf4j
class UpdateStore {

	static final String CAT_GROUP = 'guest-os-updates.group'
	static final String CAT_STATUS = 'guest-os-updates.status'
	static final String CAT_HISTORY = 'guest-os-updates.history'
	static final String CAT_SNAPSHOT = 'guest-os-updates.snapshot'

	private final MorpheusContext morpheus
	private final Map<String, Object> locks = [:].asSynchronized()

	UpdateStore(MorpheusContext morpheus) {
		this.morpheus = morpheus
	}

	// ------------------------------------------------------------------ groups

	List<Map> listGroups(Long accountId) {
		listDocs(CAT_GROUP, accountId).sort { (it.name ?: '').toString().toLowerCase() }
	}

	/** Every group of every tenant - used by the scheduler. */
	List<Map> listAllGroups() {
		listDocs(CAT_GROUP, null)
	}

	Map getGroup(Long accountId, String groupId) {
		getDoc(CAT_GROUP, accountId, "${CAT_GROUP}.${groupId}")
	}

	Map saveGroup(Long accountId, Map group) {
		if(!group.id) {
			group.id = UUID.randomUUID().toString()
			group.createdAt = System.currentTimeMillis()
		}
		group.updatedAt = System.currentTimeMillis()
		group.accountId = accountId
		saveDoc(CAT_GROUP, accountId, "${CAT_GROUP}.${group.id}", group.name?.toString(), group, null, null)
		return group
	}

	/** Read-modify-write a group under a lock so the scheduler and the UI cannot clobber each other. */
	Map updateGroup(Long accountId, String groupId, Closure mutator) {
		synchronized(lockFor("${CAT_GROUP}.${groupId}")) {
			Map group = getGroup(accountId, groupId)
			if(group == null) {
				return null
			}
			mutator.call(group)
			return saveGroup(accountId, group)
		}
	}

	boolean deleteGroup(Long accountId, String groupId) {
		removeDoc(CAT_GROUP, accountId, "${CAT_GROUP}.${groupId}")
	}

	// ------------------------------------------------------------------ server status

	Map getStatus(Long accountId, Long serverId) {
		getDoc(CAT_STATUS, accountId, "${CAT_STATUS}.${serverId}")
	}

	/** @return serverId -> status */
	Map<Long, Map> listStatuses(Long accountId) {
		Map<Long, Map> rtn = [:]
		listDocs(CAT_STATUS, accountId).each { Map s ->
			if(s.serverId != null) {
				rtn[(s.serverId as Long)] = s
			}
		}
		return rtn
	}

	Map updateStatus(Long accountId, Long serverId, String serverName, Closure mutator) {
		String code = "${CAT_STATUS}.${serverId}"
		synchronized(lockFor(code)) {
			Map status = getDoc(CAT_STATUS, accountId, code) ?: [serverId: serverId]
			mutator.call(status)
			status.serverId = serverId
			status.serverName = serverName ?: status.serverName
			status.updatedAt = System.currentTimeMillis()
			saveDoc(CAT_STATUS, accountId, code, serverName, status, 'ComputeServer', serverId?.toString())
			return status
		}
	}

	boolean deleteStatus(Long accountId, Long serverId) {
		removeDoc(CAT_STATUS, accountId, "${CAT_STATUS}.${serverId}")
	}

	// ------------------------------------------------------------------ history

	Map saveHistory(Long accountId, Map entry, int retention = 500) {
		if(!entry.id) {
			entry.id = UUID.randomUUID().toString()
		}
		boolean isNew = entry.createdAt == null
		entry.createdAt = entry.createdAt ?: System.currentTimeMillis()
		saveDoc(CAT_HISTORY, accountId, "${CAT_HISTORY}.${entry.id}", entry.title?.toString(), entry, null, null)
		if(isNew) {
			prune(accountId, retention)
		}
		return entry
	}

	List<Map> listHistory(Long accountId, Integer max = 100, Long serverId = null, String groupId = null) {
		List<Map> rows = listDocs(CAT_HISTORY, accountId)
		if(serverId != null) {
			rows = rows.findAll { Map h -> (h.results ?: []).any { (it.serverId as Long) == serverId } }
		}
		if(groupId) {
			rows = rows.findAll { it.groupId == groupId }
		}
		rows.sort { a, b -> (b.createdAt ?: 0L) <=> (a.createdAt ?: 0L) }.take(max ?: 100)
	}

	Map getHistory(Long accountId, String id) {
		getDoc(CAT_HISTORY, accountId, "${CAT_HISTORY}.${id}")
	}

	private void prune(Long accountId, int retention) {
		try {
			List<ReferenceData> rows = morpheus.services.referenceData.list(query(CAT_HISTORY, accountId))
			if(rows.size() <= retention) {
				return
			}
			List<ReferenceData> sorted = rows.sort { a, b -> (a.id ?: 0L) <=> (b.id ?: 0L) }
			List<ReferenceData> remove = sorted.take(rows.size() - retention)
			morpheus.services.referenceData.remove(remove)
		} catch(Throwable t) {
			log.warn("Unable to prune Guest OS Updates history: ${t.message}")
		}
	}

	// ------------------------------------------------------------------ daily compliance snapshots

	/** Upserts the snapshot for snapshot.date (yyyy-MM-dd). */
	Map saveSnapshot(Long accountId, Map snapshot) {
		String code = "${CAT_SNAPSHOT}.${snapshot.date}"
		synchronized(lockFor("${code}.${accountId}")) {
			saveDoc(CAT_SNAPSHOT, accountId, code, "Compliance ${snapshot.date}".toString(), snapshot, null, null)
		}
		return snapshot
	}

	Map getSnapshot(Long accountId, String date) {
		getDoc(CAT_SNAPSHOT, accountId, "${CAT_SNAPSHOT}.${date}")
	}

	/** Snapshots on or after sinceDate (yyyy-MM-dd), oldest first. */
	List<Map> listSnapshots(Long accountId, String sinceDate = null) {
		listDocs(CAT_SNAPSHOT, accountId)
			.findAll { it.date && (sinceDate == null || it.date.toString() >= sinceDate) }
			.sort { it.date.toString() }
	}

	/** Removes snapshots older than beforeDate (yyyy-MM-dd). */
	int pruneSnapshots(Long accountId, String beforeDate) {
		List<ReferenceData> rows = morpheus.services.referenceData.list(query(CAT_SNAPSHOT, accountId))
		List<ReferenceData> old = rows.findAll { ReferenceData rd ->
			String date = rd.code?.toString()?.replace("${CAT_SNAPSHOT}.".toString(), '')
			date && date < beforeDate
		}
		if(old) {
			morpheus.services.referenceData.remove(old)
		}
		return old.size()
	}

	// ------------------------------------------------------------------ generic document helpers

	private static DataQuery query(String category, Long accountId) {
		DataQuery q = new DataQuery().withFilter('category', category)
		if(accountId != null) {
			q = q.withFilter('account.id', accountId)
		}
		return q
	}

	private List<Map> listDocs(String category, Long accountId) {
		List<ReferenceData> rows = morpheus.services.referenceData.list(query(category, accountId))
		rows.collect { ReferenceData rd -> toDoc(rd) }.findAll { it != null }
	}

	private Map getDoc(String category, Long accountId, String code) {
		ReferenceData rd = findRow(category, accountId, code)
		rd ? toDoc(rd) : null
	}

	private ReferenceData findRow(String category, Long accountId, String code) {
		morpheus.services.referenceData.find(query(category, accountId).withFilter('code', code))
	}

	private void saveDoc(String category, Long accountId, String code, String name, Map doc, String refType, String refId) {
		String json = JsonOutput.toJson(doc)
		ReferenceData rd = findRow(category, accountId, code)
		if(rd == null) {
			rd = new ReferenceData()
			rd.account = new Account(id: accountId)
			rd.category = category
			rd.code = code
			rd.keyValue = code
			rd.type = 'string'
			rd.enabled = true
			rd.visibility = 'private'
			rd.refType = refType
			rd.refId = refId
			rd.name = (name ?: code).take(250)
			rd.value = (name ?: code).take(250)
			rd.content = json
			morpheus.services.referenceData.create(rd)
		} else {
			rd.name = (name ?: code).take(250)
			rd.value = (name ?: code).take(250)
			rd.content = json
			morpheus.services.referenceData.save(rd)
		}
	}

	private boolean removeDoc(String category, Long accountId, String code) {
		ReferenceData rd = findRow(category, accountId, code)
		if(rd == null) {
			return false
		}
		morpheus.services.referenceData.remove(rd)
	}

	private static Map toDoc(ReferenceData rd) {
		if(!rd?.content) {
			return null
		}
		try {
			Object parsed = new JsonSlurper().parseText(rd.content)
			if(parsed instanceof Map) {
				Map doc = new LinkedHashMap((Map)parsed)
				if(doc.accountId == null && rd.account?.id != null) {
					doc.accountId = rd.account.id
				}
				return doc
			}
		} catch(Exception e) {
			log.warn("Ignoring unreadable Guest OS Updates record ${rd.code}: ${e.message}")
		}
		return null
	}

	private Object lockFor(String key) {
		synchronized(locks) {
			Object l = locks.get(key)
			if(l == null) {
				l = new Object()
				locks.put(key, l)
			}
			return l
		}
	}
}
