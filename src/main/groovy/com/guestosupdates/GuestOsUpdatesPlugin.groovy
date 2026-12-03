package com.guestosupdates

import com.guestosupdates.engine.ComplianceView
import com.guestosupdates.engine.SnapshotService
import com.guestosupdates.engine.UpdateEngine
import com.guestosupdates.schedule.UpdateScheduler
import com.guestosupdates.store.UpdateStore
import com.guestosupdates.ui.GuestOsUpdatesController
import com.guestosupdates.ui.GuestOsUpdatesInstanceTabProvider
import com.guestosupdates.ui.GuestOsUpdatesIntegrationProvider
import com.guestosupdates.ui.GuestOsUpdatesNavProvider
import com.guestosupdates.ui.GuestOsUpdatesReportProvider
import com.guestosupdates.ui.GuestOsUpdatesServerTabProvider
import com.guestosupdates.ui.UiSupport
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.Permission
import groovy.util.logging.Slf4j

/**
 * Guest OS Updates for Morpheus.
 *
 * Checks Linux (apt, dnf, yum, zypper) and Windows (Windows Update / WSUS) machines for pending
 * updates, reports compliance, and installs updates on demand or in scheduled maintenance windows
 * per update group. Commands go through the Morpheus agent when present and fall back to
 * SSH / WinRM otherwise.
 */
@Slf4j
class GuestOsUpdatesPlugin extends Plugin {

	static final String CODE = 'guest-os-updates'

	private UpdateEngine engine
	private UpdateScheduler scheduler

	@Override
	String getCode() {
		return CODE
	}

	@Override
	void initialize() {
		this.setName('Guest OS Updates')
		this.setDescription('Patch compliance, update groups and scheduled OS updates for Linux and Windows guests.')
		this.setSettings(PluginSettings.optionTypes())
		this.setPermissions([
			Permission.build('Guest OS Updates', UiSupport.PERMISSION,
				[Permission.AccessType.none, Permission.AccessType.read, Permission.AccessType.full])
		])

		UpdateStore store = new UpdateStore(morpheus)
		engine = new UpdateEngine(morpheus, this, store)
		ComplianceView view = new ComplianceView(engine)
		SnapshotService snapshots = new SnapshotService(store, view)
		scheduler = new UpdateScheduler(engine, snapshots)
		UiSupport ui = new UiSupport(this, morpheus)
		// Give the plugin its own Handlebars renderer. Without one, Morpheus tries to add this plugin's
		// templates to its shared renderer when the plugin has a controller, and on Morpheus 9.1.x that
		// fails with UnsupportedOperationException in DynamicTemplateLoader.addTemplateLoader, so the
		// upload is rejected ("Failed to parse plugin").
		this.setRenderer(ui.getRenderer())

		this.registerProviders(
			new GuestOsUpdatesIntegrationProvider(this, morpheus, ui),
			new GuestOsUpdatesServerTabProvider(this, morpheus, ui),
			new GuestOsUpdatesInstanceTabProvider(this, morpheus, ui),
			new GuestOsUpdatesReportProvider(this, morpheus, ui, view),
			// "OS Updates" link in the Operations menu (setting: Show In Operations Menu).
			new GuestOsUpdatesNavProvider(this, morpheus, ui)
		)
		this.controllers.add(new GuestOsUpdatesController(this, morpheus, ui, engine, scheduler, view, snapshots))

		scheduler.start()
		log.info('Guest OS Updates plugin initialized')
	}

	@Override
	void onDestroy() {
		try {
			scheduler?.stop()
		} finally {
			engine?.shutdown()
		}
		log.info('Guest OS Updates plugin stopped')
	}
}
