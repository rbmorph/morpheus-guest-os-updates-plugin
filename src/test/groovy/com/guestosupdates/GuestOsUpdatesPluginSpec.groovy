package com.guestosupdates

import com.morpheusdata.core.MorpheusContext
import spock.lang.Specification

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

class GuestOsUpdatesPluginSpec extends Specification {

	/**
	 * Morpheus' PluginManager adds a plugin's templates to its shared renderer when the plugin has controllers and
	 * no renderer of its own. That shared renderer's loader list is fixed-size, so registration fails with
	 * UnsupportedOperationException and the upload is rejected ("Failed to parse plugin"). The plugin must
	 * therefore always provide its own renderer.
	 */
	def "plugin with controllers registers its own renderer"() {
		given:
		MorpheusContext ctx = (MorpheusContext)Proxy.newProxyInstance(getClass().classLoader, [MorpheusContext] as Class[],
			{ proxy, method, args -> method.returnType == boolean ? false : null } as InvocationHandler)
		GuestOsUpdatesPlugin plugin = new GuestOsUpdatesPlugin()
		plugin.setMorpheus(ctx)
		plugin.setClassLoader(getClass().classLoader)

		when:
		plugin.initialize()

		then:
		!plugin.controllers.isEmpty()
		plugin.hasCustomRender()
		plugin.pluginProviders.size() == 5

		cleanup:
		plugin.onDestroy()
	}
}
