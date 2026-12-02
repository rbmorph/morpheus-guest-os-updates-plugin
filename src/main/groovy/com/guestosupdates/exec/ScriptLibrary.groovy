package com.guestosupdates.exec

/**
 * Builds the guest-side job scripts and the small launch/poll commands that are sent over
 * the Morpheus agent, SSH or WinRM.
 *
 * Every job runs detached on the guest (nohup on Linux, a one-off SYSTEM scheduled task on Windows)
 * and writes a JSON result file. The appliance then polls that file. This keeps long-running
 * installs and reboots independent of the remote session and works the same over every transport.
 */
class ScriptLibrary {

	static final String LINUX_STATE_DIR = '/var/lib/guest-os-updates/jobs'
	static final String WINDOWS_ROOT_DIR = 'C:\\ProgramData\\GuestOsUpdates'
	static final String WINDOWS_STATE_DIR = WINDOWS_ROOT_DIR + '\\jobs'

	static final String MARK_LAUNCHED = '@@GOU_LAUNCHED@@'
	static final String MARK_LAUNCH_FAILED = '@@GOU_LAUNCH_FAILED@@'
	static final String MARK_BEGIN = '@@GOU_RESULT_BEGIN@@'
	static final String MARK_END = '@@GOU_RESULT_END@@'
	static final String MARK_RUNNING = '@@GOU_RUNNING@@'
	static final String MARK_DEAD = '@@GOU_DEAD@@'
	static final String MARK_OK = '@@GOU_OK@@'
	static final String MARK_PING = '@@GOU_PING@@'

	/** Windows commands are kept well under the 8191 character command-line limit WinRM imposes. */
	static final int WINDOWS_CHUNK = 3000

	private static final Map<String, String> CACHE = [:].asSynchronized()

	static String resource(String path) {
		CACHE.computeIfAbsent(path) { String p ->
			InputStream is = ScriptLibrary.class.classLoader.getResourceAsStream("scripts/${p}")
			if(is == null) {
				throw new IllegalStateException("Missing script resource scripts/${p}")
			}
			is.withCloseable { it.getText('UTF-8') }
		}
	}

	// ---------------------------------------------------------------- job bodies

	/**
	 * @param type scan | apply
	 * @param opts securityOnly (Boolean), excludes (List<String>), packages (List<String>), reboot (String), refresh (Boolean)
	 */
	static String linuxJob(String type, String jobId, Map opts = [:]) {
		StringBuilder sb = new StringBuilder()
		sb << '#!/bin/bash\n'
		sb << "GOU_JOB_ID=${shQuote(jobId)}\n"
		sb << "GOU_STATE_DIR=${shQuote(LINUX_STATE_DIR)}\n"
		sb << "GOU_REFRESH=${opts.refresh == false ? '0' : '1'}\n"
		sb << "GOU_SECURITY_ONLY=${opts.securityOnly ? '1' : '0'}\n"
		sb << "GOU_EXCLUDES=${shQuote(sanitizePackages(opts.excludes).join(' '))}\n"
		sb << "GOU_PACKAGES=${shQuote(sanitizePackages(opts.packages).join(' '))}\n"
		sb << "GOU_REBOOT=${shQuote(rebootPolicy(opts.reboot))}\n"
		// Normalise line endings: a CRLF checkout on Windows must not break bash on the guest.
		sb << resource('linux/common.sh').replace('\r\n', '\n') << '\n'
		sb << resource("linux/${type}.sh").replace('\r\n', '\n') << '\n'
		sb.toString()
	}

	static String windowsJob(String type, String jobId, Map opts = [:]) {
		StringBuilder sb = new StringBuilder()
		sb << "\$GouJobId = ${psQuote(jobId)}\r\n"
		sb << "\$GouStateDir = ${psQuote(WINDOWS_STATE_DIR)}\r\n"
		sb << "\$GouSecurityOnly = ${opts.securityOnly ? '$true' : '$false'}\r\n"
		sb << "\$GouExcludes = @(${sanitizeWindows(opts.excludes).collect { psQuote(it) }.join(',')})\r\n"
		sb << "\$GouIncludes = @(${sanitizeWindows(opts.packages).collect { psQuote(it) }.join(',')})\r\n"
		sb << "\$GouReboot = ${psQuote(rebootPolicy(opts.reboot))}\r\n"
		sb << resource('windows/common.ps1').replace('\r\n', '\n').replace('\n', '\r\n') << '\r\n'
		sb << resource("windows/${type}.ps1").replace('\r\n', '\n').replace('\n', '\r\n') << '\r\n'
		sb.toString()
	}

	// ---------------------------------------------------------------- Linux commands

	/** Prefix that elevates with passwordless sudo when the connection user is not root. */
	static final String LINUX_SUDO = 'S=""; [ "$(id -u)" -ne 0 ] && S="sudo -n"; '

	static String linuxLaunchCommand(String jobId, String jobScript) {
		String id = safeId(jobId)
		String launcher = """\
set -e
D=${shQuote(LINUX_STATE_DIR)}
mkdir -p "\$D"
chmod 700 "\$(dirname "\$D")" "\$D"
find "\$D" -type f -mtime +14 -exec rm -f {} + 2>/dev/null || true
cat > "\$D/${id}.sh" <<'GOU_EOF_${id}'
${jobScript}
GOU_EOF_${id}
chmod 700 "\$D/${id}.sh"
if command -v setsid >/dev/null 2>&1; then
  setsid nohup bash "\$D/${id}.sh" > "\$D/${id}.log" 2>&1 < /dev/null &
else
  nohup bash "\$D/${id}.sh" > "\$D/${id}.log" 2>&1 < /dev/null &
fi
echo \$! > "\$D/${id}.pid"
echo "${MARK_LAUNCHED}${id}"
"""
		return linuxElevated(launcher)
	}

	static String linuxPollCommand(String jobId) {
		String id = safeId(jobId)
		String poll = """\
D=${shQuote(LINUX_STATE_DIR)}
if [ -f "\$D/${id}.json" ]; then
  echo "${MARK_BEGIN}"; cat "\$D/${id}.json"; echo; echo "${MARK_END}"
elif [ -f "\$D/${id}.pid" ] && [ -d "/proc/\$(cat "\$D/${id}.pid")" ]; then
  echo "${MARK_RUNNING}"; tail -n 3 "\$D/${id}.log" 2>/dev/null
else
  echo "${MARK_DEAD}"; tail -n 40 "\$D/${id}.log" 2>/dev/null
fi
"""
		return linuxElevated(poll)
	}

	/** Pipes a base64 encoded script into (sudo) bash so quoting never breaks across transports. */
	static String linuxElevated(String script) {
		String b64 = script.getBytes('UTF-8').encodeBase64().toString()
		return LINUX_SUDO + "printf '%s' '${b64}' | base64 -d | \$S bash 2>&1"
	}

	// ---------------------------------------------------------------- Windows commands

	/** Ordered list of PowerShell commands that upload the job and start it as a SYSTEM scheduled task. */
	static List<String> windowsLaunchCommands(String jobId, String jobScript) {
		String id = safeId(jobId)
		// UTF-8 BOM so Windows PowerShell 5.1 does not read the script as ANSI.
		String b64 = ('\uFEFF' + jobScript).getBytes('UTF-8').encodeBase64().toString()
		String stage = "${WINDOWS_STATE_DIR}\\${id}.b64"
		List<String> cmds = []
		cmds << """\
\$r=${psQuote(WINDOWS_ROOT_DIR)}; \$d=${psQuote(WINDOWS_STATE_DIR)}
if(-not (Test-Path \$d)){ New-Item -ItemType Directory -Force -Path \$d | Out-Null; & icacls.exe \$r /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' 2>&1 | Out-Null }
Get-ChildItem -Path \$d -File -ErrorAction SilentlyContinue | Where-Object { \$_.LastWriteTime -lt (Get-Date).AddDays(-14) } | Remove-Item -Force -ErrorAction SilentlyContinue
[IO.File]::WriteAllText(${psQuote(stage)}, '')
Write-Output '${MARK_OK}'"""
		for(int i = 0; i < b64.length(); i += WINDOWS_CHUNK) {
			String chunk = b64.substring(i, Math.min(b64.length(), i + WINDOWS_CHUNK))
			cmds << "[IO.File]::AppendAllText(${psQuote(stage)}, '${chunk}'); Write-Output '${MARK_OK}'"
		}
		cmds << """\
\$d=${psQuote(WINDOWS_STATE_DIR)}; \$id=${psQuote(id)}
\$b=[IO.File]::ReadAllText("\$d\\\$id.b64"); [IO.File]::WriteAllBytes("\$d\\\$id.ps1", [Convert]::FromBase64String(\$b)); Remove-Item "\$d\\\$id.b64" -Force
\$tn="GuestOsUpdates-\$id"; \$tr="powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \$d\\\$id.ps1"
\$o = & schtasks.exe /Create /TN \$tn /RU SYSTEM /RL HIGHEST /SC ONCE /ST 00:00 /TR \$tr /F 2>&1
if(\$LASTEXITCODE -ne 0){ Write-Output ('${MARK_LAUNCH_FAILED} schtasks /Create: ' + (\$o -join ' ')); exit 1 }
\$o = & schtasks.exe /Run /TN \$tn 2>&1
if(\$LASTEXITCODE -ne 0){ Write-Output ('${MARK_LAUNCH_FAILED} schtasks /Run: ' + (\$o -join ' ')); exit 1 }
Write-Output '${MARK_LAUNCHED}${id}'"""
		return cmds
	}

	static String windowsPollCommand(String jobId) {
		String id = safeId(jobId)
		return """\
\$d=${psQuote(WINDOWS_STATE_DIR)}; \$id=${psQuote(id)}
if(Test-Path "\$d\\\$id.json"){ Write-Output '${MARK_BEGIN}'; Write-Output ([IO.File]::ReadAllText("\$d\\\$id.json")); Write-Output '${MARK_END}' }
elseif(Test-Path "\$d\\\$id.pid"){
  \$procId = [int]((Get-Content "\$d\\\$id.pid" -TotalCount 1).Trim())
  if(Get-Process -Id \$procId -ErrorAction SilentlyContinue){ Write-Output '${MARK_RUNNING}'; Get-Content "\$d\\\$id.log" -Tail 3 -ErrorAction SilentlyContinue }
  else { Write-Output '${MARK_DEAD}'; Get-Content "\$d\\\$id.log" -Tail 40 -ErrorAction SilentlyContinue }
}
elseif((Test-Path "\$d\\\$id.ps1") -and (((Get-Date) - (Get-Item "\$d\\\$id.ps1").LastWriteTime).TotalMinutes -lt 5)){ Write-Output '${MARK_RUNNING}' }
else { Write-Output '${MARK_DEAD}' }"""
	}

	/** Connectivity check that also returns a boot identifier, used to confirm a restart really happened. */
	static String pingCommand(boolean windows) {
		windows ?
			"\$b=''; try { \$b=[string](Get-CimInstance -ClassName Win32_OperatingSystem).LastBootUpTime.ToUniversalTime().Ticks } catch { }; Write-Output ('${MARK_PING}' + \$b)" :
			"echo \"${MARK_PING}\$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)\""
	}

	static String parseBootId(String output) {
		String line = output?.readLines()?.find { it.contains(MARK_PING) }
		line ? line.substring(line.indexOf(MARK_PING) + MARK_PING.length()).trim() : null
	}

	// ---------------------------------------------------------------- helpers

	static String shQuote(String s) {
		"'" + (s ?: '').replace("'", "'\"'\"'") + "'"
	}

	static String psQuote(String s) {
		"'" + (s ?: '').replace("'", "''") + "'"
	}

	static String safeId(String id) {
		if(!(id ==~ /[A-Za-z0-9-]{4,64}/)) {
			throw new IllegalArgumentException("Invalid job id: ${id}")
		}
		id
	}

	static String rebootPolicy(Object value) {
		String v = value?.toString()
		['never', 'ifRequired', 'always'].contains(v) ? v : 'ifRequired'
	}

	/** Linux package names / globs. Anything else (including leading '-' options) is dropped so nothing can be injected. */
	static List<String> sanitizePackages(Object value) {
		toList(value).collectMany { (it.split(/\s+/) as List) }.findAll { it ==~ /[A-Za-z0-9*?\[][A-Za-z0-9._+:*?@~\[\]-]{0,199}/ }.unique()
	}

	/** Windows KB numbers, update GUIDs or title fragments. Quoted with psQuote when emitted. */
	static List<String> sanitizeWindows(Object value) {
		toList(value).collect { it.replaceAll(/[\r\n`$]/, '') }.findAll { it.length() > 0 && it.length() <= 200 }
	}

	static List<String> toList(Object value) {
		if(value == null) {
			return []
		}
		Collection items = value instanceof Collection ? (Collection)value : value.toString().split(/[,;\n]+/) as List
		items.collect { it?.toString()?.trim() }.findAll { it }.unique()
	}
}
