package com.guestosupdates.ui

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.User
import com.morpheusdata.views.HTMLResponse
import com.morpheusdata.views.HandlebarsRenderer
import com.morpheusdata.views.Renderer
import com.morpheusdata.views.ViewModel

/**
 * Shared rendering for every place the UI appears (integration page, server tab, instance tab,
 * standalone page). The browser app is plain JavaScript/CSS loaded from the plugin jar and
 * inlined with the page's CSP nonce, so no external assets or build step are required.
 */
class UiSupport {

	static final String BASE_PATH = '/plugin/guest-os-updates'
	static final String PERMISSION = 'guest-os-updates'

	private final Plugin plugin
	private final MorpheusContext morpheus
	private HandlebarsRenderer renderer
	private static final Map<String, String> RESOURCES = [:].asSynchronized()

	UiSupport(Plugin plugin, MorpheusContext morpheus) {
		this.plugin = plugin
		this.morpheus = morpheus
	}

	Renderer<?> getRenderer() {
		if(renderer == null) {
			renderer = new HandlebarsRenderer('renderer', plugin.classLoader)
			renderer.registerAssetHelper(plugin.name)
			renderer.registerNonceHelper(morpheus.webRequest)
			renderer.registerI18nHelper(plugin, morpheus)
		}
		return renderer
	}

	/**
	 * @param mode dashboard | server | instance
	 * @param context serverId / serverIds / title
	 */
	HTMLResponse renderApp(Renderer<?> r, String mode, Map context, boolean canWrite, boolean standalone = false) {
		ViewModel<Map> model = new ViewModel<>()
		model.object = appModel(mode, context, canWrite)
		return (r ?: getRenderer()).renderTemplate(standalone ? 'hbs/standalone' : 'hbs/app', model)
	}

	static Map appModel(String mode, Map context, boolean canWrite) {
		[
			mode     : mode,
			uid      : UUID.randomUUID().toString().take(8),
			basePath : BASE_PATH,
			canWrite : canWrite ? 'true' : 'false',
			serverId : context?.serverId?.toString() ?: '',
			serverIds: (context?.serverIds ?: []).join(','),
			instanceId: context?.instanceId?.toString() ?: '',
			title    : context?.title ?: 'Guest OS Updates',
			embed    : context?.embed == true,
			appCss   : resource('ui/gou-app.css'),
			appJs    : resource('ui/gou-app.js')
		]
	}

	static String resource(String path) {
		RESOURCES.computeIfAbsent(path) { String p ->
			InputStream is = UiSupport.class.classLoader.getResourceAsStream(p)
			if(is == null) {
				throw new IllegalStateException("Missing UI resource ${p}")
			}
			is.withCloseable { it.getText('UTF-8') }
		}
	}

	// ------------------------------------------------------------------ permissions

	static String access(User user) {
		if(user == null) {
			return 'none'
		}
		Map perms = user.permissions ?: [:]
		String level = perms[PERMISSION]?.toString()
		return level ?: 'none'
	}

	static boolean canRead(User user) {
		access(user) in ['read', 'full']
	}

	static boolean canWrite(User user) {
		access(user) == 'full'
	}
}
