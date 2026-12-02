package com.guestosupdates.exec

import spock.lang.Specification

class ScriptLibrarySpec extends Specification {

	def "package lists drop anything that could inject shell or options"() {
		expect:
		ScriptLibrary.sanitizePackages('kernel*, docker-ce; $(rm -rf /) `x` nginx') == ['kernel*', 'docker-ce', 'nginx']
		ScriptLibrary.sanitizePackages(['--setopt=x', 'openssl']) == ['openssl']
	}

	def "windows filters are kept as text and quoted"() {
		when:
		String job = ScriptLibrary.windowsJob('apply', 'abcd1234', [securityOnly: true, excludes: "KB5034441, Defender's", reboot: 'never'])

		then:
		job.contains("\$GouExcludes = @('KB5034441','Defender''s')")
		job.contains('$GouSecurityOnly = $true')
		job.contains("\$GouReboot = 'never'")
	}

	def "linux job header carries the options"() {
		when:
		String job = ScriptLibrary.linuxJob('apply', 'abcd1234', [securityOnly: true, excludes: 'kernel*', reboot: 'always'])

		then:
		job.startsWith('#!/bin/bash')
		job.contains("GOU_EXCLUDES='kernel*'")
		job.contains('GOU_SECURITY_ONLY=1')
		job.contains("GOU_REBOOT='always'")
		job.contains('gou_apply')
	}

	def "windows launch commands stay well under the WinRM command-line limit"() {
		given:
		String job = ScriptLibrary.windowsJob('apply', 'abcd1234', [:])

		when:
		List<String> cmds = ScriptLibrary.windowsLaunchCommands('abcd1234', job)

		then:
		cmds.size() > 3
		cmds.every { it.length() < 7000 }
		cmds.last().contains('schtasks.exe /Create')
	}

	def "linux launch is a single base64 piped command"() {
		when:
		String cmd = ScriptLibrary.linuxLaunchCommand('abcd1234', ScriptLibrary.linuxJob('scan', 'abcd1234'))

		then:
		cmd.startsWith(ScriptLibrary.LINUX_SUDO)
		cmd.contains('| base64 -d | $S bash')
	}

	def "job ids and reboot policy are validated"() {
		when:
		ScriptLibrary.safeId('bad id;')

		then:
		thrown(IllegalArgumentException)
		ScriptLibrary.rebootPolicy('nope') == 'ifRequired'
		ScriptLibrary.rebootPolicy('always') == 'always'
	}

	def "boot id is read from the ping output"() {
		expect:
		ScriptLibrary.parseBootId("@@GOU_PING@@a55ac899-c1a1\n") == 'a55ac899-c1a1'
		ScriptLibrary.parseBootId('nothing') == null
	}
}
