package com.guestosupdates.ui

import com.guestosupdates.engine.ServerDirectory
import com.morpheusdata.core.AbstractServerTabProvider
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.Account
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.User
import com.morpheusdata.views.HTMLResponse

/** "OS Updates" tab on a host / VM detail page. */
class GuestOsUpdatesServerTabProvider extends AbstractServerTabProvider {

	final Plugin plugin
	final MorpheusContext morpheus
	private final UiSupport ui

	GuestOsUpdatesServerTabProvider(Plugin plugin, MorpheusContext morpheus, UiSupport ui) {
		this.plugin = plugin
		this.morpheus = morpheus
		this.ui = ui
	}

	@Override
	MorpheusContext getMorpheus() { morpheus }

	@Override
	Plugin getPlugin() { plugin }

	@Override
	String getCode() { 'guest-os-updates-server-tab' }

	@Override
	String getName() { 'OS Updates' }

	@Override
	HTMLResponse renderTemplate(ComputeServer server) {
		// Write access is resolved per request by the API (the response carries canWrite).
		ui.renderApp(getRenderer(), 'server', [serverId: server.id, title: server.displayName ?: server.name], true)
	}

	@Override
	Boolean show(ComputeServer server, User user, Account account) {
		ServerDirectory.eligible(server) && UiSupport.canRead(user)
	}
}
