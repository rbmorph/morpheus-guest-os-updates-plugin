package com.guestosupdates

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.OptionType
import groovy.json.JsonSlurper
import groovy.util.logging.Slf4j

/**
 * Global plugin settings (Administration > Integrations > Plugins > Guest OS Updates > Settings).
 * Values are cached briefly because the scheduler reads them every minute.
 */
@Slf4j
class PluginSettings {

	static List<OptionType> optionTypes() {
		int order = 0
		List<OptionType> opts = []
		opts << checkbox('operationsMenu', 'Show In Operations Menu', 'on', order++,
			'Adds "OS Updates" to the Operations menu for users whose role has the Guest OS Updates permission. Untick to remove the menu link.')
		opts << number('scanIntervalHours', 'Default Check Interval (hours)', '24', order++,
			'How often each server is checked for updates. Update groups can override this. 0 disables automatic checks.')
		opts << checkbox('scanGroupedOnly', 'Only Check Servers In Update Groups', 'off', order++,
			'When enabled, servers that are not a member of any update group are not checked automatically.')
		opts << checkbox('complianceSecurityOnly', 'Compliance Counts Security Updates Only', 'off', order++,
			'When enabled, a server is compliant if it has no pending security updates. Otherwise any pending update makes it non-compliant.')
		opts << number('staleAfterHours', 'Stale After (hours)', '72', order++,
			'A server whose last successful check is older than this is reported as stale.')
		opts << number('maxParallel', 'Max Parallel Operations', '10', order++,
			'Maximum number of servers checked or updated at the same time across the appliance.')
		opts << checkbox('preferAgent', 'Use Morpheus Agent When Available', 'on', order++,
			'Run commands through the Morpheus agent first when it is installed on the server.')
		opts << checkbox('allowFallback', 'Fall Back To SSH / WinRM', 'on', order++,
			'If the agent is missing or does not respond, retry the command over SSH (Linux) or WinRM (Windows).')
		opts << number('commandTimeoutSeconds', 'Command Timeout (seconds)', '120', order++,
			'Timeout for each individual remote command (launch / status check).')
		opts << number('scanTimeoutMinutes', 'Check Timeout (minutes)', '30', order++, 'Maximum time a check may run on a server.')
		opts << number('applyTimeoutMinutes', 'Install Timeout (minutes)', '180', order++, 'Maximum time an update install may run on a server.')
		opts << number('rebootTimeoutMinutes', 'Reboot Timeout (minutes)', '20', order++, 'How long to wait for a server to come back after a restart.')
		opts << checkbox('raiseAlarms', 'Raise Alarms On Failure', 'on', order++,
			'Create a Morpheus alarm on the server when an update install fails or a server cannot be checked.')
		opts << number('historyRetention', 'History Entries To Keep', '500', order++, 'Number of update runs kept per tenant.')
		opts << text('linuxUsername', 'Fallback SSH Username', order++,
			'Optional. Overrides the server\'s stored SSH user for fallback connections. Leave blank to use the server credentials.')
		opts << password('linuxPassword', 'Fallback SSH Password', order++, 'Optional.')
		opts << textarea('linuxPrivateKey', 'Fallback SSH Private Key', order++, 'Optional PEM private key for fallback SSH connections.')
		opts << text('windowsUsername', 'Fallback WinRM Username', order++,
			'Optional. Overrides the server\'s stored Windows user for WinRM fallback connections.')
		opts << password('windowsPassword', 'Fallback WinRM Password', order++, 'Optional.')
		return opts
	}

	// ------------------------------------------------------------------ typed accessors

	boolean operationsMenu = true
	int scanIntervalHours = 24
	boolean scanGroupedOnly = false
	boolean complianceSecurityOnly = false
	int staleAfterHours = 72
	int maxParallel = 10
	boolean preferAgent = true
	boolean allowFallback = true
	int commandTimeoutSeconds = 120
	int scanTimeoutMinutes = 30
	int applyTimeoutMinutes = 180
	int rebootTimeoutMinutes = 20
	boolean raiseAlarms = true
	int historyRetention = 500
	String linuxUsername
	String linuxPassword
	String linuxPrivateKey
	String windowsUsername
	String windowsPassword

	static PluginSettings fromMap(Map m) {
		PluginSettings s = new PluginSettings()
		if(!m) {
			return s
		}
		s.operationsMenu = boolVal(m.operationsMenu, true)
		s.scanIntervalHours = intVal(m.scanIntervalHours, 24, 0, 24 * 90)
		s.scanGroupedOnly = boolVal(m.scanGroupedOnly, false)
		s.complianceSecurityOnly = boolVal(m.complianceSecurityOnly, false)
		s.staleAfterHours = intVal(m.staleAfterHours, 72, 0, 24 * 365)
		s.maxParallel = intVal(m.maxParallel, 10, 1, 200)
		s.preferAgent = boolVal(m.preferAgent, true)
		s.allowFallback = boolVal(m.allowFallback, true)
		s.commandTimeoutSeconds = intVal(m.commandTimeoutSeconds, 120, 15, 3600)
		s.scanTimeoutMinutes = intVal(m.scanTimeoutMinutes, 30, 2, 24 * 60)
		s.applyTimeoutMinutes = intVal(m.applyTimeoutMinutes, 180, 5, 24 * 60)
		s.rebootTimeoutMinutes = intVal(m.rebootTimeoutMinutes, 20, 2, 240)
		s.raiseAlarms = boolVal(m.raiseAlarms, true)
		s.historyRetention = intVal(m.historyRetention, 500, 20, 10000)
		s.linuxUsername = strVal(m.linuxUsername)
		s.linuxPassword = strVal(m.linuxPassword)
		s.linuxPrivateKey = strVal(m.linuxPrivateKey)
		s.windowsUsername = strVal(m.windowsUsername)
		s.windowsPassword = strVal(m.windowsPassword)
		return s
	}

	Map toPublicMap() {
		[
			scanIntervalHours     : scanIntervalHours,
			scanGroupedOnly       : scanGroupedOnly,
			complianceSecurityOnly: complianceSecurityOnly,
			staleAfterHours       : staleAfterHours,
			maxParallel           : maxParallel,
			preferAgent           : preferAgent,
			allowFallback         : allowFallback,
			scanTimeoutMinutes    : scanTimeoutMinutes,
			applyTimeoutMinutes   : applyTimeoutMinutes,
			rebootTimeoutMinutes  : rebootTimeoutMinutes
		]
	}

	// ------------------------------------------------------------------ loading

	private static volatile PluginSettings cached
	private static volatile long cachedAt = 0L

	static PluginSettings load(MorpheusContext morpheus, Plugin plugin) {
		long now = System.currentTimeMillis()
		if(cached != null && now - cachedAt < 60_000L) {
			return cached
		}
		PluginSettings s
		try {
			String json = morpheus.getSettings(plugin).blockingGet()
			Map m = json ? (new JsonSlurper().parseText(json) as Map) : [:]
			s = fromMap(m)
		} catch(Throwable t) {
			log.warn("Unable to read Guest OS Updates settings, using defaults: ${t.message}")
			s = new PluginSettings()
		}
		cached = s
		cachedAt = now
		return s
	}

	static void invalidate() {
		cachedAt = 0L
	}

	// ------------------------------------------------------------------ helpers

	static int intVal(Object v, int dflt, int min, int max) {
		try {
			if(v == null || v.toString().trim() == '') {
				return dflt
			}
			int i = new BigDecimal(v.toString().trim()).intValue()
			return Math.min(max, Math.max(min, i))
		} catch(Exception ignored) {
			return dflt
		}
	}

	static boolean boolVal(Object v, boolean dflt) {
		if(v == null || v.toString().trim() == '') {
			return dflt
		}
		String s = v.toString().trim().toLowerCase()
		return s in ['on', 'true', '1', 'yes']
	}

	static String strVal(Object v) {
		String s = v?.toString()?.trim()
		s ? s : null
	}

	private static OptionType base(String field, String label, int order, String help) {
		new OptionType(
			name: label,
			code: "guest-os-updates.setting.${field}",
			fieldName: field,
			fieldLabel: label,
			displayOrder: order,
			helpText: help,
			required: false
		)
	}

	private static OptionType number(String field, String label, String dflt, int order, String help) {
		OptionType o = base(field, label, order, help)
		o.inputType = OptionType.InputType.NUMBER
		o.defaultValue = dflt
		o
	}

	private static OptionType checkbox(String field, String label, String dflt, int order, String help) {
		OptionType o = base(field, label, order, help)
		o.inputType = OptionType.InputType.CHECKBOX
		o.defaultValue = dflt
		o
	}

	private static OptionType text(String field, String label, int order, String help) {
		OptionType o = base(field, label, order, help)
		o.inputType = OptionType.InputType.TEXT
		o
	}

	private static OptionType password(String field, String label, int order, String help) {
		OptionType o = base(field, label, order, help)
		o.inputType = OptionType.InputType.PASSWORD
		o
	}

	private static OptionType textarea(String field, String label, int order, String help) {
		OptionType o = base(field, label, order, help)
		o.inputType = OptionType.InputType.TEXTAREA
		o
	}
}
