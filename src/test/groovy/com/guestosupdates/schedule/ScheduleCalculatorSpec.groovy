package com.guestosupdates.schedule

import spock.lang.Specification

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleCalculatorSpec extends Specification {

	static final ZoneId NY = ZoneId.of('America/New_York')

	Map patchTuesday = [applyEnabled: true, frequency: 'monthly', daysOfWeek: ['TUE'], weekOfMonth: '2', offsetDays: 0,
	                    time: '02:00', timezone: 'America/New_York', windowMinutes: 240]

	def "monthly schedule matches the nth weekday"() {
		expect:
		ScheduleCalculator.isOccurrenceDate(patchTuesday, LocalDate.of(2026, 12, 8))
		!ScheduleCalculator.isOccurrenceDate(patchTuesday, LocalDate.of(2026, 12, 1))
		!ScheduleCalculator.isOccurrenceDate(patchTuesday, LocalDate.of(2026, 12, 15))
	}

	def "offset days shift the monthly anchor (Patch Tuesday + 3)"() {
		given:
		Map sched = patchTuesday + [offsetDays: 3]

		expect:
		ScheduleCalculator.isOccurrenceDate(sched, LocalDate.of(2026, 12, 11))
		!ScheduleCalculator.isOccurrenceDate(sched, LocalDate.of(2026, 12, 8))
	}

	def "last weekday of month"() {
		expect:
		ScheduleCalculator.isOccurrenceDate([frequency: 'monthly', daysOfWeek: ['SUN'], weekOfMonth: 'last'], LocalDate.of(2026, 12, 27))
		!ScheduleCalculator.isOccurrenceDate([frequency: 'monthly', daysOfWeek: ['SUN'], weekOfMonth: 'last'], LocalDate.of(2026, 12, 20))
	}

	def "active window honours start, length and time zone"() {
		expect:
		ScheduleCalculator.activeWindow(patchTuesday, at(2026, 12, 8, 3, 30))?.key == '2026-12-08'
		ScheduleCalculator.activeWindow(patchTuesday, at(2026, 12, 8, 1, 59)) == null
		ScheduleCalculator.activeWindow(patchTuesday, at(2026, 12, 8, 6, 0)) == null
		ScheduleCalculator.activeWindow(patchTuesday + [applyEnabled: false], at(2026, 12, 8, 3, 30)) == null
	}

	def "window that crosses midnight is still found the next day"() {
		given:
		Map sched = [applyEnabled: true, frequency: 'weekly', daysOfWeek: ['SUN'], time: '23:00', timezone: 'UTC', windowMinutes: 120]

		expect:
		ScheduleCalculator.activeWindow(sched, Instant.parse('2026-12-28T00:30:00Z'))?.key == '2026-12-27'
	}

	def "next run finds the following occurrence"() {
		expect:
		Instant.ofEpochMilli(ScheduleCalculator.nextRun(patchTuesday, Instant.parse('2026-12-02T13:00:00Z'))) == at(2026, 12, 8, 2, 0)
		Instant.ofEpochMilli(ScheduleCalculator.nextRun(patchTuesday, Instant.parse('2026-12-09T00:00:00Z'))).atZone(NY).toLocalDate() == LocalDate.of(2027, 1, 12)
		ScheduleCalculator.nextRun([applyEnabled: true, daysOfWeek: []], Instant.now()) == null
	}

	def "group check interval falls back to the global default"() {
		expect:
		ScheduleCalculator.scanIntervalHours([schedule: [scanIntervalHours: 6]], 24) == 6
		ScheduleCalculator.scanIntervalHours([schedule: [scanIntervalHours: null]], 24) == 24
		ScheduleCalculator.scanIntervalHours(null, 12) == 12
	}

	private static Instant at(int y, int m, int d, int h, int min) {
		ZonedDateTime.of(y, m, d, h, min, 0, 0, NY).toInstant()
	}
}
