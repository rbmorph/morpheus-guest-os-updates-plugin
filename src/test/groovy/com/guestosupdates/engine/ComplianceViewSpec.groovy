package com.guestosupdates.engine

import com.guestosupdates.ui.GuestOsUpdatesReportProvider
import com.morpheusdata.model.ComputeServer
import spock.lang.Specification

class ComplianceViewSpec extends Specification {

	long now = System.currentTimeMillis()
	List<Map> rows = [
		[id: 1, name: 'a', osType: 'linux', osFamily: 'Ubuntu 22.04', cloud: 'vSphere', groupId: 'g1', groupName: 'Web', compliance: 'compliant', pendingCount: 0, securityCount: 0, lastScanAt: now],
		[id: 2, name: 'b', osType: 'linux', osFamily: 'Ubuntu 22.04', cloud: 'vSphere', groupId: 'g1', groupName: 'Web', compliance: 'noncompliant', pendingCount: 12, securityCount: 7, rebootRequired: true, lastScanAt: now, lastApply: [outcome: 'failed']],
		[id: 3, name: 'c', osType: 'windows', osFamily: 'Windows Server 2022', cloud: 'Azure', compliance: 'noncompliant', pendingCount: 3, securityCount: 2, lastScanAt: now],
		[id: 4, name: 'd', osType: 'windows', osFamily: 'Windows Server 2022', cloud: 'Azure', compliance: 'unknown', pendingCount: 0, securityCount: 0],
		[id: 5, name: 'e', osType: 'linux', osFamily: 'Rocky 9', compliance: 'error', pendingCount: 0, securityCount: 0, lastScanAt: now]
	]

	def "OS family drops point releases and editions"() {
		expect:
		ComplianceView.osFamily(new ComputeServer(), [osName: name]) == family

		where:
		name                                       | family
		'Ubuntu 22.04.4 LTS'                       | 'Ubuntu 22.04'
		'Microsoft Windows Server 2022 Datacenter' | 'Windows Server 2022'
		'Red Hat Enterprise Linux 9.3 (Plow)'      | 'Red Hat Enterprise Linux 9.3'
		'Windows 10 Pro'                           | 'Windows 10'
	}

	def "totals"() {
		when:
		Map s = ComplianceView.stats(rows)

		then:
		s.total == 5
		s.compliant == 1
		s.noncompliant == 2
		s.compliancePercent == 20
		s.securityUpdates == 9
		s.securityServers == 2
		s.lastApplyFailed == 1
	}

	def "breakdown is largest first with per-state counts"() {
		when:
		List<Map> b = ComplianceView.breakdown(rows) { it.osFamily as String }

		then:
		b*.key == ['Ubuntu 22.04', 'Windows Server 2022', 'Rocky 9']
		b[0].compliancePercent == 50
		b[1].unknown == 1
	}

	def "security buckets count checked servers only"() {
		when:
		List<Map> buckets = ComplianceView.securityBuckets(rows)

		then:
		buckets.find { it.key == '0' }.servers == 2
		buckets.find { it.key == '1-5' }.servers == 1
		buckets.find { it.key == '6-20' }.servers == 1
		buckets.sum { it.servers } == 4
	}

	def "daily snapshot carries totals and per-group compliance"() {
		when:
		Map snap = SnapshotService.snapshotFrom('2026-12-02', rows, [[id: 'g1', name: 'Web']])

		then:
		snap.compliancePercent == 20
		snap.groups*.name == ['Web']
		snap.groups[0].compliancePercent == 50
		snap.os*.key.sort() == ['Linux', 'Windows']
	}

	def "report filters"() {
		expect:
		GuestOsUpdatesReportProvider.filter(rows, [os: 'windows'])*.id == [3, 4]
		GuestOsUpdatesReportProvider.filter(rows, [group: 'we'])*.id == [1, 2]
		GuestOsUpdatesReportProvider.filter(rows, [onlyNoncompliant: 'on'])*.id == [2, 3, 4, 5]
	}

	def "report bar segments fit the bar and keep state order"() {
		when:
		Map model = GuestOsUpdatesReportProvider.reportModel(GuestOsUpdatesReportProvider.header(rows, [:]), [])

		then:
		model.overallBar*.label == ['Compliant', 'Updates pending', 'Check failed', 'Not checked']
		model.overallBar.sum { it.width } <= 100
	}
}
