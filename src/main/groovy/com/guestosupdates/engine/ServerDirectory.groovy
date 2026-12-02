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

	private final MorpheusContext morpheus

	ServerDirectory(MorpheusContext morpheus) {
		this.morpheus = morpheus
	}

	/** @param accountId tenant, or null for every tenant (scheduler) */
	List<ComputeServer> list(Long accountId) {
		DataQuery q = new DataQuery().withFilter('managed', true)
		if(accountId != null) {
			q = q.withFilter('account.id', accountId)
		}
		morpheus.services.computeServer.list(q).findAll { eligible(it) }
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
		ids ? morpheus.services.computeServer.listById(ids).findAll { eligible(it) } : []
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
