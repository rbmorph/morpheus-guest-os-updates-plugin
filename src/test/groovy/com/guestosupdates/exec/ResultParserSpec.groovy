package com.guestosupdates.exec

import spock.lang.Specification

import static com.guestosupdates.exec.ScriptLibrary.*

class ResultParserSpec extends Specification {

	static final String SCAN_JSON = '''{"type":"scan","success":true,"packageManager":"apt","os":{"name":"Ubuntu 22.04","kernel":"5.15"},
		"packages":[{"name":"vim","current":"1","available":"2","arch":"amd64","repo":"jammy-updates","security":false},
		            {"name":"openssl","current":"1","available":"2","arch":"amd64","repo":"jammy-security","security":true}],
		"rebootRequired":true,"securityPatchCount":0,"warnings":[]}'''

	def "parses a completed job result between markers"() {
		when:
		Map p = ResultParser.parsePoll("noise\n${MARK_BEGIN}\n${SCAN_JSON}\n${MARK_END}\n")

		then:
		p.state == 'complete'
		p.result.packageManager == 'apt'
	}

	def "tolerates a UTF-8 BOM written by Windows PowerShell"() {
		expect:
		ResultParser.parsePoll("${MARK_BEGIN}\n﻿{\"success\":true}\n${MARK_END}").state == 'complete'
	}

	def "recognises running, dead and unrelated output"() {
		expect:
		ResultParser.parsePoll("${MARK_RUNNING}\nUnpacking").state == 'running'
		ResultParser.parsePoll("${MARK_DEAD}\nKilled").state == 'dead'
		ResultParser.parsePoll('bash: base64: command not found').state == 'invalid'
		!ResultParser.reachedGuest('')
		ResultParser.reachedGuest(MARK_OK)
	}

	def "launch output"() {
		expect:
		ResultParser.parseLaunch("${MARK_LAUNCHED}abcd1234", 'abcd1234').launched
		ResultParser.parseLaunch("${MARK_LAUNCH_FAILED} schtasks /Run: Access is denied", 'abcd1234').error.contains('Access is denied')
	}

	def "normalises scan results with security updates first"() {
		when:
		Map n = ResultParser.normalizeScan(ResultParser.parsePoll("${MARK_BEGIN}${SCAN_JSON}${MARK_END}").result as Map)

		then:
		n.pendingCount == 2
		n.securityCount == 1
		n.rebootRequired
		n.packages*.name == ['openssl', 'vim']
	}

	def "compliance verdicts"() {
		given:
		long now = System.currentTimeMillis()
		Map pending = [scanSuccess: true, lastScanAt: now, pendingCount: 3, securityCount: 0]

		expect:
		ResultParser.compliance([:], false, 0, now) == 'unknown'
		ResultParser.compliance([lastScanAt: now, scanSuccess: false], false, 0, now) == 'error'
		ResultParser.compliance(pending, false, 0, now) == 'noncompliant'
		ResultParser.compliance(pending, true, 0, now) == 'compliant'
		ResultParser.compliance(pending + [lastScanAt: now - 100 * 3600_000L], false, 72 * 3600_000L, now) == 'stale'
	}

	def "computes what an install removed from the pending list"() {
		given:
		Map before = [packages: [[name: 'openssl', arch: 'amd64'], [name: 'vim', arch: 'amd64']]]
		Map after = [packages: [[name: 'vim', arch: 'amd64']]]

		expect:
		ResultParser.installedBetween(before, after) == ['openssl.amd64']
	}
}
