package com.guestosupdates.ui

import com.guestosupdates.engine.ServerDirectory
import com.morpheusdata.core.AbstractInstanceTabProvider
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.Account
import com.morpheusdata.model.Instance
import com.morpheusdata.model.User
import com.morpheusdata.views.HTMLResponse

/** "OS Updates" tab on an instance page: lists every VM / host behind the instance. */
class GuestOsUpdatesInstanceTabProvider extends AbstractInstanceTabProvider {

	final Plugin plugin
	final MorpheusContext morpheus
	private final UiSupport ui
	private final ServerDirectory directory

	GuestOsUpdatesInstanceTabProvider(Plugin plugin, MorpheusContext morpheus, UiSupport ui) {
		this.plugin = plugin
		this.morpheus = morpheus
		this.ui = ui
		this.directory = new ServerDirectory(morpheus)
	}

	@Override
	MorpheusContext getMorpheus() { morpheus }

	@Override
	Plugin getPlugin() { plugin }

	@Override
	String getCode() { 'guest-os-updates-instance-tab' }

	@Override
	String getName() { 'OS Updates' }

	/*
	 * Morpheus calls show() and renderTemplate() while it builds the instance page, so anything slow here
	 * delays the whole page. Neither method touches the database: the tab only carries the instance id,
	 * and the dashboard inside it looks up the instance's servers after the page has loaded.
	 */

	@Override
	HTMLResponse renderTemplate(Instance instance) {
		ui.renderApp(getRenderer(), 'instance', [instanceId: instance.id, title: instance.displayName ?: instance.name], true)
	}

	@Override
	Boolean show(Instance instance, User user, Account account) {
		if(!UiSupport.canRead(user)) {
			return false
		}
		// Use the workloads Morpheus already attached to the instance, if any; never query for them.
		List servers = (instance?.containers ?: []).collect { it?.server }.findAll { it != null }
		return servers ? servers.any { ServerDirectory.mayBeEligible(it) } : true
	}
}
