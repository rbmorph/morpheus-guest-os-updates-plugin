package com.guestosupdates.engine

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.Instance
import groovy.util.logging.Slf4j

/**
 * Works out which servers belong to which update group.
 *
 * A group can list servers explicitly (serverIds) and/or Morpheus labels (labels + labelMatch).
 * A server matches a group's labels when its instance, or the server itself, carries the labels
 * (labelMatch 'any' = at least one of them, 'all' = every one). Label membership is evaluated each
 * time (instance labels are cached for a few minutes), so instances labelled later join the group automatically.
 *
 * A server belongs to at most one group:
 *   1. explicit (manual) membership wins;
 *   2. otherwise the oldest group whose labels match takes it. Other matching groups report the
 *      server as a conflict so the UI can say where it went.
 */
@Slf4j
class GroupMembership {

	static final int MAX_LABELS = 20
	/** Instance labels change rarely: fresh for 5 minutes, then reloaded in the background. */
	static final long LABELS_FRESH_MS = 5L * 60_000L
	static final long LABELS_MAX_STALE_MS = 60L * 60_000L

	private final MorpheusContext morpheus
	private final RefreshingCache<Map<Long, List<String>>> instanceCache = new RefreshingCache<>('instance labels', LABELS_FRESH_MS, LABELS_MAX_STALE_MS)

	GroupMembership(MorpheusContext morpheus) {
		this.morpheus = morpheus
	}

	// ------------------------------------------------------------------ resolving

	/**
	 * @param accountId tenant, or null when resolving every tenant at once (scheduler)
	 * @param groups raw group docs
	 * @param servers eligible servers (of the tenant, or of every tenant when accountId is null)
	 * @param wantLabels load instance labels even if no group uses labels (group editor)
	 * @return see {@link #resolveWith}, plus labelsByServer (display names) and knownLabels
	 */
	Map resolve(Long accountId, List<Map> groups, List<ComputeServer> servers, boolean wantLabels = false) {
		boolean needed = wantLabels || groups.any { labelsOf(it) }
		// Instance labels cost a Morpheus lookup, so only load them when something uses labels;
		// otherwise reuse whatever is already cached (for showing labels in the server list).
		Map<Long, List<String>> instanceLabels = needed ? instanceLabelsFor(accountId) :
			(instanceCache.peek(cacheKey(accountId)) ?: [:]) as Map<Long, List<String>>

		Map<Long, Set<String>> byServer = [:]
		Map<String, String> names = [:]
		servers.each { ComputeServer s ->
			List<String> raw = (splitLabels(s.labels) + splitLabels(s.tags) + (instanceLabels[s.id] ?: [])) as List<String>
			Set<String> set = new LinkedHashSet<String>()
			raw.each { String l ->
				String n = norm(l)
				if(n) {
					set << n
					names.putIfAbsent(n, l.trim())
				}
			}
			byServer[s.id] = set
		}
		Map<Long, Long> accountOf = servers.collectEntries { [(it.id): it.account?.id] }
		Map out = resolveWith(groups, servers.collect { it.id }, byServer, accountOf)
		out.labelsByServer = servers.collectEntries { ComputeServer s ->
			[(s.id): (byServer[s.id] ?: [] as Set).collect { names[it] ?: it }.sort { it.toLowerCase() }]
		}
		Set<String> present = [] as Set
		byServer.values().each { present.addAll(it) }
		out.knownLabels = present.collect { names[it] ?: it }.sort { it.toLowerCase() }
		return out
	}

	/**
	 * Pure resolution (no Morpheus calls), used by {@link #resolve} and the tests.
	 * @return [byServer: Map<Long, Map group>, members: Map<groupId, List<Long>>,
	 *          via: Map<groupId, Map<Long, 'manual'|'label'>>, conflicts: Map<groupId, Map<Long, String other group name>>]
	 */
	static Map resolveWith(List<Map> groups, Collection<Long> serverIds, Map<Long, Set<String>> labelsByServer, Map<Long, Long> accountOf = [:]) {
		Set<Long> present = new LinkedHashSet<Long>(serverIds)
		List<Map> ordered = groups.sort(false) { Map a, Map b ->
			((a.createdAt ?: 0L) as Long) <=> ((b.createdAt ?: 0L) as Long) ?: (a.name ?: '').toString() <=> (b.name ?: '').toString()
		}
		Map<Long, Map> byServer = [:]
		Map<String, List<Long>> members = [:]
		Map<String, Map<Long, String>> via = [:]
		Map<String, Map<Long, String>> conflicts = [:]
		ordered.each { Map g ->
			members[g.id as String] = []
			via[g.id as String] = [:]
			conflicts[g.id as String] = [:]
		}

		// 1. explicit membership
		ordered.each { Map g ->
			((g.serverIds ?: []) as List).each {
				Long id = it as Long
				if(present.contains(id) && !byServer.containsKey(id) && sameAccount(g, id, accountOf)) {
					assign(byServer, members, via, g, id, 'manual')
				}
			}
		}

		// 2. labels, oldest group first
		ordered.each { Map g ->
			List<String> wanted = labelsOf(g).collect { norm(it) }
			if(!wanted) {
				return
			}
			boolean all = g.labelMatch == 'all'
			present.each { Long id ->
				Set<String> have = labelsByServer[id] ?: ([] as Set)
				if(!have || !sameAccount(g, id, accountOf)) {
					return
				}
				boolean match = all ? have.containsAll(wanted) : wanted.any { have.contains(it) }
				if(!match) {
					return
				}
				Map owner = byServer[id]
				if(owner == null) {
					assign(byServer, members, via, g, id, 'label')
				} else if(owner.id != g.id) {
					conflicts[g.id as String][id] = owner.name?.toString()
				}
			}
		}
		[byServer: byServer, members: members, via: via, conflicts: conflicts]
	}

	private static void assign(Map<Long, Map> byServer, Map<String, List<Long>> members, Map<String, Map<Long, String>> via, Map g, Long id, String how) {
		byServer[id] = g
		members[g.id as String] << id
		via[g.id as String][id] = how
	}

	private static boolean sameAccount(Map g, Long serverId, Map<Long, Long> accountOf) {
		Long ga = g.accountId == null ? null : (g.accountId as Long)
		Long sa = accountOf[serverId]
		return ga == null || sa == null || ga == sa
	}

	// ------------------------------------------------------------------ labels

	static List<String> labelsOf(Map g) {
		((g?.labels ?: []) as List).collect { it?.toString()?.trim() }.findAll { it } as List<String>
	}

	/** Cleans labels typed by a user: trims, drops blanks and case-insensitive duplicates. */
	static List<String> cleanLabels(Object input) {
		List raw = input instanceof Collection ? (input as List) : (input?.toString()?.split(',') as List ?: [])
		Map<String, String> seen = new LinkedHashMap<>()
		raw.each {
			String s = it?.toString()?.trim()
			if(s && s.length() <= 100 && !seen.containsKey(norm(s))) {
				seen[norm(s)] = s
			}
		}
		new ArrayList<String>(seen.values()).take(MAX_LABELS)
	}

	static String norm(String s) {
		s == null ? '' : s.trim().toLowerCase()
	}

	/** Labels Morpheus stores as a comma-separated string (instance / server "tags" field). */
	static List<String> splitLabels(Object v) {
		if(v == null) {
			return []
		}
		if(v instanceof Collection) {
			return (v as Collection).collect { labelName(it) }.findAll { it }
		}
		v.toString().split(',').collect { it.trim() }.findAll { it }
	}

	private static String labelName(Object o) {
		if(o == null) {
			return null
		}
		if(o instanceof CharSequence) {
			return o.toString().trim()
		}
		try {
			return o.hasProperty('name') ? o['name']?.toString()?.trim() : o.toString().trim()
		} catch(Throwable ignored) {
			return null
		}
	}

	private static String cacheKey(Long accountId) {
		accountId == null ? 'all' : accountId.toString()
	}

	/** serverId -> labels of the instances running on it (cached; see {@link RefreshingCache}). */
	Map<Long, List<String>> instanceLabelsFor(Long accountId) {
		instanceCache.get(cacheKey(accountId)) { loadInstanceLabels(accountId) }
	}

	/** Re-read labels from Morpheus in the background on the next request (Refresh button). */
	void expire() {
		instanceCache.expire()
	}

	void close() {
		instanceCache.close()
	}

	private Map<Long, List<String>> loadInstanceLabels(Long accountId) {
		Map<Long, List<String>> byServer = [:]
		try {
			DataQuery q = new DataQuery()
			if(accountId != null) {
				q = q.withFilter('account.id', accountId)
			}
			Map<Long, List<String>> labelsByInstance = [:]
			Map<Long, List<Long>> serversByInstance = [:]
			morpheus.services.instance.list(q).each { Instance inst ->
				List<String> labels = instanceLabels(inst)
				if(labels) {
					labelsByInstance[inst.id] = labels
					List<Long> sids = (inst.containers ?: []).collect { it?.server?.id }.findAll { it != null } as List<Long>
					if(sids) {
						serversByInstance[inst.id] = sids
					}
				}
			}
			List<Long> missing = labelsByInstance.keySet().findAll { !serversByInstance.containsKey(it) } as List<Long>
			missing.collate(500).each { List<Long> chunk ->
				morpheus.services.workload.list(new DataQuery().withFilter('instance.id', 'in', chunk)).each { w ->
					Long iid = w?.instance?.id
					Long sid = w?.server?.id
					if(iid != null && sid != null) {
						serversByInstance.computeIfAbsent(iid) { [] } << sid
					}
				}
			}
			labelsByInstance.each { Long iid, List<String> labels ->
				(serversByInstance[iid] ?: []).unique().each { Long sid ->
					byServer.computeIfAbsent(sid) { [] }.addAll(labels)
				}
			}
		} catch(Throwable t) {
			log.warn("Guest OS Updates: unable to read instance labels: ${t.message}")
		}
		return byServer
	}

	/** Instance labels: the "labels" property on newer plugin APIs, else the comma-separated tags field. */
	static List<String> instanceLabels(Instance inst) {
		List<String> out = []
		try {
			if(inst.hasProperty('labels')) {
				out.addAll(splitLabels(inst['labels']))
			}
		} catch(Throwable ignored) { }
		out.addAll(splitLabels(inst.tags))
		return out.unique { norm(it) }
	}
}
