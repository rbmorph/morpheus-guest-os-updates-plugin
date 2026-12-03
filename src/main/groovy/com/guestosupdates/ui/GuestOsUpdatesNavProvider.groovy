package com.guestosupdates.ui

import com.guestosupdates.PluginSettings
import com.morpheusdata.core.AbstractGlobalUIComponentProvider
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.Account
import com.morpheusdata.model.User
import com.morpheusdata.views.HTMLResponse
import com.morpheusdata.views.Renderer
import com.morpheusdata.views.ViewModel
import groovy.util.logging.Slf4j

/**
 * Adds "OS Updates" to the Operations menu.
 *
 * Morpheus renders global UI components into the layout of every page. This one only renders for
 * users whose role grants the Guest OS Updates permission (read or full) and only while the
 * "Show In Operations Menu" plugin setting is on. It emits a small script (ui/gou-nav.js) that adds
 * the menu link and shows the dashboard in the page's content area. Data stays scoped to the
 * signed-in user's tenant because the dashboard and its API resolve the tenant from the session.
 *
 * To turn the menu link off without uninstalling, untick "Show In Operations Menu" in the plugin
 * settings.
 */
@Slf4j
class GuestOsUpdatesNavProvider extends AbstractGlobalUIComponentProvider {

	final Plugin plugin
	final MorpheusContext morpheus
	private final UiSupport ui

	GuestOsUpdatesNavProvider(Plugin plugin, MorpheusContext morpheus, UiSupport ui) {
		this.plugin = plugin
		this.morpheus = morpheus
		this.ui = ui
	}

	@Override
	MorpheusContext getMorpheus() { morpheus }

	@Override
	Plugin getPlugin() { plugin }

	@Override
	String getCode() { 'guest-os-updates-nav' }

	@Override
	String getName() { 'Guest OS Updates Menu' }

	@Override
	Renderer<?> getRenderer() { ui.getRenderer() }

	@Override
	Boolean show(User user, Account account) {
		try {
			return user != null && UiSupport.canRead(user) && PluginSettings.load(morpheus, plugin).operationsMenu
		} catch(Throwable t) {
			log.debug("Guest OS Updates menu hidden: ${t.message}")
			return false
		}
	}

	@Override
	HTMLResponse renderTemplate(User user, Account account) {
		ViewModel<Map> model = new ViewModel<>()
		model.object = [
			basePath: UiSupport.BASE_PATH,
			label   : 'OS Updates',
			navJs   : UiSupport.resource('ui/gou-nav.js')
		]
		return getRenderer().renderTemplate('hbs/nav', model)
	}
}
