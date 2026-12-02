package com.guestosupdates.schedule

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

/**
 * Maintenance-window maths for update groups. Pure functions (no Morpheus types) so they can be
 * unit tested.
 *
 * Schedule shape (stored on the group as "schedule"):
 *   applyEnabled  Boolean
 *   frequency     weekly | monthly
 *   daysOfWeek    ["MON","WED"]           weekly: every listed day; monthly: the weekday to anchor on
 *   weekOfMonth   1 | 2 | 3 | 4 | last    monthly only, e.g. 2 + TUE = "Patch Tuesday"
 *   offsetDays    0..27                   monthly only, days after the anchor (Patch Tuesday + 3)
 *   time          "HH:mm"                 window start, local to timezone
 *   timezone      IANA id, default UTC
 *   windowMinutes length of the window; servers are not started after it closes
 */
class ScheduleCalculator {

	static final Map<String, DayOfWeek> DAYS = [
		MON: DayOfWeek.MONDAY, TUE: DayOfWeek.TUESDAY, WED: DayOfWeek.WEDNESDAY, THU: DayOfWeek.THURSDAY,
		FRI: DayOfWeek.FRIDAY, SAT: DayOfWeek.SATURDAY, SUN: DayOfWeek.SUNDAY
	]

	static ZoneId zone(Map sched) {
		try {
			return ZoneId.of(sched?.timezone?.toString() ?: 'UTC')
		} catch(Exception ignored) {
			return ZoneId.of('UTC')
		}
	}

	static LocalTime startTime(Map sched) {
		try {
			return LocalTime.parse((sched?.time ?: '02:00').toString())
		} catch(Exception ignored) {
			return LocalTime.of(2, 0)
		}
	}

	static int windowMinutes(Map sched) {
		Integer w = sched?.windowMinutes ? (sched.windowMinutes.toString() as BigDecimal).intValue() : 240
		Math.max(15, Math.min(w, 24 * 60))
	}

	static Set<DayOfWeek> days(Map sched) {
		Collection raw = sched?.daysOfWeek instanceof Collection ? (Collection)sched.daysOfWeek : (sched?.daysOfWeek?.toString()?.split(',') ?: []) as List
		raw.collect { DAYS[it?.toString()?.trim()?.toUpperCase()?.take(3)] }.findAll { it } as Set
	}

	/** True when the schedule describes something that can actually fire. */
	static boolean isValid(Map sched) {
		sched != null && !days(sched).isEmpty()
	}

	/** Does an apply window start on this local date? */
	static boolean isOccurrenceDate(Map sched, LocalDate date) {
		Set<DayOfWeek> dows = days(sched)
		if(dows.isEmpty()) {
			return false
		}
		if((sched.frequency ?: 'weekly') == 'monthly') {
			int offset = sched.offsetDays ? (sched.offsetDays.toString() as BigDecimal).intValue() : 0
			LocalDate anchorDate = date.minusDays(offset)
			if(!dows.contains(anchorDate.dayOfWeek)) {
				return false
			}
			String week = (sched.weekOfMonth ?: '1').toString()
			LocalDate anchor
			if(week == 'last') {
				anchor = anchorDate.with(TemporalAdjusters.lastInMonth(anchorDate.dayOfWeek))
			} else {
				anchor = anchorDate.with(TemporalAdjusters.dayOfWeekInMonth(week as int, anchorDate.dayOfWeek))
			}
			return anchor == anchorDate
		}
		return dows.contains(date.dayOfWeek)
	}

	/**
	 * The window that contains {@code now}, if any.
	 * @return [key: 'yyyy-MM-dd', start: epochMs, end: epochMs] or null
	 */
	static Map activeWindow(Map sched, Instant now) {
		if(!sched?.applyEnabled || !isValid(sched)) {
			return null
		}
		ZoneId z = zone(sched)
		LocalDate today = now.atZone(z).toLocalDate()
		int length = windowMinutes(sched)
		for(LocalDate d in [today, today.minusDays(1)]) {
			if(!isOccurrenceDate(sched, d)) {
				continue
			}
			ZonedDateTime start = ZonedDateTime.of(d, startTime(sched), z)
			ZonedDateTime end = start.plusMinutes(length)
			if(!now.isBefore(start.toInstant()) && now.isBefore(end.toInstant())) {
				return [key: d.toString(), start: start.toInstant().toEpochMilli(), end: end.toInstant().toEpochMilli()]
			}
		}
		return null
	}

	/** Start of the next window at or after now (the current one if a window is open). */
	static Long nextRun(Map sched, Instant now) {
		if(!sched?.applyEnabled || !isValid(sched)) {
			return null
		}
		Map active = activeWindow(sched, now)
		if(active) {
			return active.start as Long
		}
		ZoneId z = zone(sched)
		LocalDate d = now.atZone(z).toLocalDate()
		for(int i = 0; i < 400; i++) {
			LocalDate candidate = d.plusDays(i)
			if(isOccurrenceDate(sched, candidate)) {
				ZonedDateTime start = ZonedDateTime.of(candidate, startTime(sched), z)
				if(start.toInstant().isAfter(now)) {
					return start.toInstant().toEpochMilli()
				}
			}
		}
		return null
	}

	/** Effective scan interval in hours for a group (group override, else the global default). */
	static int scanIntervalHours(Map group, int globalDefault) {
		def v = group?.schedule?.scanIntervalHours
		if(v == null || v.toString().trim() == '') {
			return globalDefault
		}
		try {
			return Math.max(0, (v.toString() as BigDecimal).intValue())
		} catch(Exception ignored) {
			return globalDefault
		}
	}
}
