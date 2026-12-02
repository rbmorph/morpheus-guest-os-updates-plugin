package com.guestosupdates.engine

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.OperationNotification
import groovy.util.logging.Slf4j

/**
 * Raises / clears a Morpheus alarm (Operations > Alarms) on a server when updates cannot be
 * checked or installed, so failures surface outside the plugin's own pages too.
 */
@Slf4j
class AlarmService {

	static final String CATEGORY = 'guest-os-updates'

	private final MorpheusContext morpheus

	AlarmService(MorpheusContext morpheus) {
		this.morpheus = morpheus
	}

	void raise(ComputeServer server, String message) {
		try {
			OperationNotification existing = find(server)
			if(existing != null && existing.active) {
				if(existing.statusMessage == message) {
					return
				}
				morpheus.async.operationNotification.clearAlarm(existing).blockingGet()
			}
			OperationNotification n = new OperationNotification()
			n.name = "Guest OS updates failed on ${server.name}".toString()
			n.category = CATEGORY
			n.eventKey = "${CATEGORY}.server.${server.id}".toString()
			n.uniqueId = "${CATEGORY}.server.${server.id}".toString()
			n.resourceName = server.name
			n.refType = 'computeServer'
			n.refId = server.id
			n.account = server.account
			n.status = 'error'
			n.statusMessage = message?.take(1000)
			n.startDate = new Date()
			n.active = true
			n.acknowledged = false
			morpheus.async.operationNotification.createAlarm(n).blockingGet()
		} catch(Throwable t) {
			log.warn("Guest OS Updates: unable to raise alarm for ${server?.name}: ${t.message}")
		}
	}

	void clear(ComputeServer server) {
		try {
			OperationNotification existing = find(server)
			if(existing != null && existing.active) {
				morpheus.async.operationNotification.clearAlarm(existing).blockingGet()
			}
		} catch(Throwable t) {
			log.debug("Guest OS Updates: unable to clear alarm for ${server?.name}: ${t.message}")
		}
	}

	private OperationNotification find(ComputeServer server) {
		morpheus.services.operationNotification.find(
			new DataQuery()
				.withFilter('category', CATEGORY)
				.withFilter('refType', 'computeServer')
				.withFilter('refId', server.id)
				.withFilter('active', true)
		)
	}
}
