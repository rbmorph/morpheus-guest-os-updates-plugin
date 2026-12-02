package com.guestosupdates.ui

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.core.providers.AbstractGenericIntegrationProvider
import com.morpheusdata.model.AccountIntegration
import com.morpheusdata.model.Icon
import com.morpheusdata.model.OptionType
import com.morpheusdata.views.HTMLResponse

/**
 * Adds "Guest OS Updates" under Administration > Integrations. Opening the integration shows the
 * compliance dashboard, update groups and run history for the tenant.
 */
class GuestOsUpdatesIntegrationProvider extends AbstractGenericIntegrationProvider {

	final Plugin plugin
	final MorpheusContext morpheus
	private final UiSupport ui

	GuestOsUpdatesIntegrationProvider(Plugin plugin, MorpheusContext morpheus, UiSupport ui) {
		this.plugin = plugin
		this.morpheus = morpheus
		this.ui = ui
	}

	@Override
	MorpheusContext getMorpheus() { morpheus }

	@Override
	Plugin getPlugin() { plugin }

	@Override
	String getCode() { 'guest-os-updates-integration' }

	@Override
	String getName() { 'Guest OS Updates' }

	@Override
	String getCategory() { AccountIntegration.Category.automation.toString() }

	@Override
	Icon getIcon() {
		new Icon(path: 'guest-os-updates.svg', darkPath: 'guest-os-updates-dark.svg')
	}

	@Override
	List<OptionType> getOptionTypes() {
		// Nothing to configure per integration; global options live in the plugin settings.
		[]
	}

	@Override
	void refresh(AccountIntegration accountIntegration) {
		// Checks are driven by the plugin scheduler, not the integration refresh cycle.
	}

	@Override
	HTMLResponse renderTemplate(AccountIntegration integration) {
		ui.renderApp(getRenderer(), 'dashboard', [title: integration?.name ?: 'Guest OS Updates'], true)
	}
}
