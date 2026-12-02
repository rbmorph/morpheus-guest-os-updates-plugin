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

	@Override
	HTMLResponse renderTemplate(Instance instance) {
		List<Long> ids = directory.serversForInstance(instance).collect { it.id }
		ui.renderApp(getRenderer(), 'instance', [serverIds: ids, title: instance.displayName ?: instance.name], true)
	}

	@Override
	Boolean show(Instance instance, User user, Account account) {
		UiSupport.canRead(user) && !directory.serversForInstance(instance).isEmpty()
	}
}
