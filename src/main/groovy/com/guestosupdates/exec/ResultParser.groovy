package com.guestosupdates.exec

import groovy.json.JsonSlurper

import static com.guestosupdates.exec.ScriptLibrary.*

/**
 * Pure functions that turn raw command output into structured data. Kept free of Morpheus
 * types so it can be unit tested in isolation.
 */
class ResultParser {

	static final int MAX_PACKAGES = 1000

	/** True when output carries any of our markers, i.e. the command really ran on the guest. */
	static boolean reachedGuest(String output) {
		output && output.contains('@@GOU_')
	}

	static Map parseLaunch(String output, String jobId) {
		if(output?.contains(MARK_LAUNCHED + jobId)) {
			return [launched: true]
		}
		if(output?.contains(MARK_LAUNCH_FAILED)) {
			String line = output.readLines().find { it.contains(MARK_LAUNCH_FAILED) } ?: ''
			return [launched: false, error: line.replace(MARK_LAUNCH_FAILED, '').trim() ?: 'Launch failed']
		}
		return [launched: false, error: summarize(output) ?: 'No response from guest']
	}

	/**
	 * @return [state: complete|running|dead|invalid, result: Map?, tail: String?]
	 */
	static Map parsePoll(String output) {
		if(!output) {
			return [state: 'invalid']
		}
		int b = output.indexOf(MARK_BEGIN)
		int e = output.indexOf(MARK_END)
		if(b >= 0 && e > b) {
			String json = output.substring(b + MARK_BEGIN.length(), e).trim()
			if(json.startsWith('﻿')) {
				json = json.substring(1)
			}
			try {
				Object parsed = new JsonSlurper().parseText(json)
				if(parsed instanceof Map) {
					return [state: 'complete', result: (Map)parsed]
				}
			} catch(Exception ex) {
				return [state: 'dead', tail: "Unreadable job result: ${ex.message}"]
			}
		}
		if(output.contains(MARK_RUNNING)) {
			return [state: 'running', tail: after(output, MARK_RUNNING)]
		}
		if(output.contains(MARK_DEAD)) {
			return [state: 'dead', tail: after(output, MARK_DEAD)]
		}
		return [state: 'invalid', tail: summarize(output)]
	}

	/** Normalises a scan job result into the stored per-server status shape. */
	static Map normalizeScan(Map raw) {
		List<Map> pkgs = ((raw?.packages ?: []) as List).findAll { it instanceof Map }.collect { Map p ->
			[
				name     : p.name?.toString(),
				current  : p.current?.toString() ?: '',
				available: p.available?.toString() ?: '',
				arch     : p.arch?.toString() ?: '',
				repo     : p.repo?.toString() ?: '',
				security : p.security == true,
				kb       : p.kb?.toString(),
				updateId : p.updateId?.toString(),
				severity : p.severity?.toString(),
				sizeBytes: p.sizeBytes
			].findAll { k, v -> v != null }
		}
		int total = pkgs.size()
		int security = pkgs.count { it.security } as int
		pkgs.sort { a, b -> (b.security <=> a.security) ?: (a.name <=> b.name) }
		Map os = raw?.os instanceof Map ? (Map)raw.os : [:]
		return [
			scanSuccess       : raw?.success == true,
			scanError         : raw?.error?.toString(),
			packageManager    : raw?.packageManager,
			osName            : os.name ?: os.id,
			osVersion         : os.version,
			kernel            : os.kernel,
			lastBoot          : os.lastBoot,
			pendingCount      : total,
			securityCount     : Math.max(security, (raw?.securityPatchCount ?: 0) as int),
			rebootRequired    : raw?.rebootRequired == true,
			packages          : pkgs.take(MAX_PACKAGES),
			packagesTruncated : total > MAX_PACKAGES,
			warnings          : (raw?.warnings ?: []) as List
		]
	}

	/**
	 * Compliance verdict for one server.
	 * @param securityOnly only pending security updates count against compliance
	 */
	static String compliance(Map status, boolean securityOnly, long staleAfterMs, long now = System.currentTimeMillis()) {
		if(!status?.lastScanAt) {
			return 'unknown'
		}
		if(status.scanSuccess != true) {
			return 'error'
		}
		Long scanned = status.lastScanAt as Long
		if(staleAfterMs > 0 && now - scanned > staleAfterMs) {
			return 'stale'
		}
		int pending = ((securityOnly ? status.securityCount : status.pendingCount) ?: 0) as int
		return pending > 0 ? 'noncompliant' : 'compliant'
	}

	/** Package names that were pending before and are gone afterwards. */
	static List<String> installedBetween(Map before, Map after) {
		Set<String> prior = (before?.packages ?: []).collect { pkgKey(it as Map) } as Set
		Set<String> remaining = (after?.packages ?: []).collect { pkgKey(it as Map) } as Set
		(prior - remaining).toList().sort()
	}

	static String pkgKey(Map p) {
		p.kb ? "${p.name}" : (p.arch ? "${p.name}.${p.arch}" : p.name?.toString())
	}

	static String summarize(String output, int max = 600) {
		if(!output) {
			return null
		}
		String s = output.replaceAll(/@@GOU_[A-Z_]+@@/, '').trim()
		s.length() > max ? s.substring(s.length() - max) : s
	}

	private static String after(String output, String marker) {
		output.substring(output.indexOf(marker) + marker.length()).trim()
	}
}
