package com.guestosupdates.engine

import com.guestosupdates.exec.RemoteExecutor
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.Instance

/**
 * Looks up the servers this plugin can manage: Morpheus-managed Linux and Windows machines.
 */
class ServerDirectory {

	static final List<String> EXCLUDED_STATUS = ['deprovisioning', 'removing', 'pendingRemoval', 'deleted']

	/** Fresh for 2 minutes; after that callers still get the copy while it reloads in the background. */
	static final long LIST_FRESH_MS = 120_000L
	static final long LIST_MAX_STALE_MS = 30L * 60_000L

	private final MorpheusContext morpheus
	private final RefreshingCache<List<ComputeServer>> cache = new RefreshingCache<>('server list', LIST_FRESH_MS, LIST_MAX_STALE_MS)

	ServerDirectory(MorpheusContext morpheus) {
		this.morpheus = morpheus
	}

	/**
	 * Eligible servers, from a shared copy of the appliance-wide list (see {@link RefreshingCache}).
	 * The objects are for display and selection only: the engine re-loads a server in full before
	 * running anything on it.
	 * @param accountId tenant, or null for every tenant (scheduler)
	 */
	List<ComputeServer> list(Long accountId) {
		List<ComputeServer> all = cache.get('all') { loadAll() }
		accountId == null ? all : all.findAll { it.account?.id == accountId }
	}

	/** Reloads the list in the background on the next request (the Refresh button). */
	void expire() {
		cache.expire()
	}

	void close() {
		cache.close()
	}

	private List<ComputeServer> loadAll() {
		morpheus.services.computeServer.list(new DataQuery().withFilter('managed', true)).findAll { eligible(it) }.asImmutable()
	}

	/** A tenant's server from the shared list, or loaded directly when it is newer than the list. */
	ComputeServer findForAccount(Long id, Long accountId) {
		if(id == null) {
			return null
		}
		list(accountId).find { it.id == id } ?: getForAccount(id, accountId)
	}

	ComputeServer get(Long id) {
		id == null ? null : morpheus.services.computeServer.get(id)
	}

	/** Loads a server and checks it belongs to the tenant. */
	ComputeServer getForAccount(Long id, Long accountId) {
		ComputeServer s = get(id)
		(s != null && s.account?.id == accountId) ? s : null
	}

	List<ComputeServer> serversForInstance(Instance instance) {
		if(instance == null) {
			return []
		}
		List<Long> ids = (instance.containers ?: []).collect { it?.server?.id }.findAll { it != null }.unique()
		if(!ids && instance.id != null) {
			// The instance passed to a tab is not always hydrated with its workloads.
			try {
				ids = morpheus.services.workload.list(new DataQuery().withFilter('instance.id', instance.id))
					.collect { it?.server?.id }.findAll { it != null }.unique()
			} catch(Throwable ignored) {
				ids = []
			}
		}
		if(!ids) {
			return []
		}
		List<ComputeServer> known = list(null).findAll { ids.contains(it.id) }
		List<Long> missing = ids - known*.id
		if(missing) {
			// Newer than the shared list: load just those.
			known += morpheus.services.computeServer.listById(missing).findAll { eligible(it) }
		}
		return known
	}

	static boolean eligible(ComputeServer s) {
		if(s == null || s.managed != true) {
			return false
		}
		if(EXCLUDED_STATUS.contains(s.status)) {
			return false
		}
		String os = (s.osType ?: s.platform ?: '').toLowerCase()
		return os.contains('linux') || os.contains('windows') || RemoteExecutor.isWindows(s) ||
			['ubuntu', 'debian', 'rhel', 'centos', 'rocky', 'alma', 'oracle', 'suse', 'opensuse', 'amazon', 'fedora'].any { os.contains(it) }
	}

	/**
	 * Like {@link #eligible} for a server object that may be only partly loaded (for example the server of a
	 * workload attached to an instance): unknown fields count as "maybe" so a tab is never hidden by mistake.
	 */
	static boolean mayBeEligible(ComputeServer s) {
		if(s == null) {
			return false
		}
		if(s.managed == null || (s.osType == null && s.platform == null && s.serverOs == null)) {
			return true
		}
		return eligible(s)
	}

	static boolean poweredOn(ComputeServer s) {
		s?.powerState == null || s.powerState.toString() == 'on'
	}

	static Map summary(ComputeServer s) {
		[
			id           : s.id,
			name         : s.displayName ?: s.name,
			osType       : RemoteExecutor.isWindows(s) ? 'windows' : 'linux',
			platform     : s.serverOs?.name ?: s.platform,
			ip           : s.externalIp ?: s.internalIp,
			agent        : s.agentInstalled == true,
			powerState   : s.powerState?.toString(),
			status       : s.status,
			cloud        : s.cloud?.name
		]
	}
}
