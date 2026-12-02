package com.guestosupdates.exec

import com.guestosupdates.PluginSettings
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.TaskResult
import groovy.util.logging.Slf4j

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Runs commands on a guest. Tries the Morpheus agent first when it is installed, then falls
 * back to SSH (Linux) or WinRM (Windows) through Morpheus' own RPC layer.
 *
 * A transport is considered to have worked only when the command's output carries one of our
 * markers, so a dead agent that "succeeds" with empty output still triggers the fallback.
 */
@Slf4j
class RemoteExecutor {

	static final String AGENT = 'agent'
	static final String SSH = 'ssh'
	static final String WINRM = 'winrm'

	/** How long a server sticks to the fallback transport after the agent failed. */
	static final long STICKY_MS = 30L * 60L * 1000L

	private final MorpheusContext morpheus
	private final Map<Long, Map> sticky = new ConcurrentHashMap<>()

	RemoteExecutor(MorpheusContext morpheus) {
		this.morpheus = morpheus
	}

	static boolean isWindows(ComputeServer server) {
		String os = server?.osType ?: server?.serverOs?.platform?.toString() ?: server?.platform
		return os?.toLowerCase()?.contains('windows')
	}

	static String rpcMethod(ComputeServer server) {
		isWindows(server) ? WINRM : SSH
	}

	/** Transports that will be attempted, in order. */
	List<String> methodsFor(ComputeServer server, PluginSettings settings) {
		List<String> methods = []
		boolean agentUsable = settings.preferAgent && server.agentInstalled == true
		Map stick = sticky.get(server.id)
		boolean stickToRpc = stick && (System.currentTimeMillis() - (stick.at as long) < STICKY_MS)
		if(agentUsable && !stickToRpc) {
			methods << AGENT
		}
		if(settings.allowFallback || !agentUsable) {
			methods << rpcMethod(server)
		}
		if(agentUsable && stickToRpc) {
			methods << AGENT
		}
		return methods.unique()
	}

	/**
	 * @return [success: Boolean, output: String, method: String, error: String, attempts: List<Map>]
	 *         success means the command reached the guest and printed a marker.
	 */
	Map run(ComputeServer server, String command, PluginSettings settings, Integer timeoutSeconds = null) {
		int timeout = timeoutSeconds ?: settings.commandTimeoutSeconds
		List<Map> attempts = []
		for(String method in methodsFor(server, settings)) {
			Map attempt = [method: method]
			try {
				TaskResult r = execute(server, command, method, settings, timeout)
				String output = r?.output ?: (r?.data instanceof String ? (String)r.data : null)
				attempt.exitCode = r?.exitCode
				if(ResultParser.reachedGuest(output)) {
					if(method != AGENT && server.agentInstalled) {
						sticky.put(server.id, [at: System.currentTimeMillis(), method: method])
					} else if(method == AGENT) {
						sticky.remove(server.id)
					}
					return [success: true, output: output, method: method, attempts: attempts]
				}
				attempt.error = firstNonBlank(r?.error, r?.msg, ResultParser.summarize(output), 'Command returned no output')
			} catch(Throwable t) {
				attempt.error = describe(t, timeout)
			}
			log.debug("Guest OS Updates: ${method} attempt failed on ${server.name}: ${attempt.error}")
			attempts << attempt
		}
		String error = attempts.collect { "${it.method}: ${it.error}" }.join(' | ') ?: 'No usable connection method (agent not installed and fallback disabled)'
		return [success: false, output: null, method: attempts ? attempts.last().method : null, error: error, attempts: attempts]
	}

	private TaskResult execute(ComputeServer server, String command, String method, PluginSettings settings, int timeout) {
		boolean rpc = method != AGENT
		String user = null
		String pass = null
		String key = null
		if(rpc) {
			if(isWindows(server)) {
				user = settings.windowsUsername
				pass = settings.windowsPassword
			} else {
				user = settings.linuxUsername
				pass = settings.linuxPassword
				key = settings.linuxPrivateKey
			}
		}
		// null credentials let Morpheus use the server's stored connection details (user, password, key pair).
		return morpheus.executeCommandOnServer(server, command, rpc, user, pass, null, key, null, true, false)
			.timeout(timeout, TimeUnit.SECONDS)
			.blockingGet()
	}

	private static String describe(Throwable t, int timeout) {
		Throwable root = t
		while(root.cause != null && root.cause != root) {
			root = root.cause
		}
		if(root instanceof java.util.concurrent.TimeoutException) {
			return "timed out after ${timeout}s"
		}
		return root.message ?: root.class.simpleName
	}

	private static String firstNonBlank(String... values) {
		values.find { it != null && it.trim() } ?: null
	}
}
