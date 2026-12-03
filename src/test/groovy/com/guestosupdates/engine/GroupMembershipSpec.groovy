package com.guestosupdates.engine

import spock.lang.Specification

class GroupMembershipSpec extends Specification {

	static Map<Long, Set<String>> labels = [
		1L: ['web', 'prod'] as Set,
		2L: ['web', 'dev'] as Set,
		3L: ['db', 'prod'] as Set,
		4L: [] as Set,
		5L: ['web'] as Set
	]

	def "label groups match any or all labels, case-insensitively"() {
		given:
		List<Map> groups = [
			[id: 'a', name: 'Web', labels: ['WEB'], labelMatch: 'any', createdAt: 1L],
			[id: 'b', name: 'Prod DB', labels: ['db', 'Prod'], labelMatch: 'all', createdAt: 2L]
		]

		when:
		Map r = GroupMembership.resolveWith(groups, [1L, 2L, 3L, 4L, 5L], labels)

		then:
		r.members.a == [1L, 2L, 5L]
		r.members.b == [3L]
		r.via.a[1L] == 'label'
		r.byServer[4L] == null
	}

	def "manual membership wins over labels and the oldest label group wins ties"() {
		given:
		List<Map> groups = [
			[id: 'new', name: 'Newer', labels: ['web'], createdAt: 20L],
			[id: 'old', name: 'Older', labels: ['prod'], createdAt: 10L],
			[id: 'man', name: 'Manual', serverIds: [1L], createdAt: 30L]
		]

		when:
		Map r = GroupMembership.resolveWith(groups, [1L, 2L, 3L, 5L], labels)

		then:
		r.members.man == [1L]
		r.via.man[1L] == 'manual'
		r.members.old == [3L]
		r.members.new == [2L, 5L]
		r.conflicts.new[1L] == 'Manual'
		r.conflicts.old[1L] == 'Manual'
	}

	def "servers in another tenant never match"() {
		given:
		List<Map> groups = [[id: 'a', name: 'Web', labels: ['web'], accountId: 7L]]

		when:
		Map r = GroupMembership.resolveWith(groups, [1L, 2L], labels, [1L: 7L, 2L: 8L])

		then:
		r.members.a == [1L]
	}

	def "missing servers are ignored and labels are cleaned"() {
		expect:
		GroupMembership.resolveWith([[id: 'a', name: 'A', serverIds: [99L]]], [1L], labels).members.a == []
		GroupMembership.cleanLabels(' web, Web ,prod,, ') == ['web', 'prod']
		GroupMembership.cleanLabels(['a', 'A', ' b ']) == ['a', 'b']
		GroupMembership.splitLabels('x, y') == ['x', 'y']
	}
}
