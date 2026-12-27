package neth.iecal.curbox.utils

import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.domain.apprules.CurrentUseDayUsageAggregator
import neth.iecal.curbox.domain.apprules.UsageResetDeltaCalculator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** How the calendar rows of the statistics tables add up to one use day. */
class CalendarHourlyUsageTest {

    private fun day(vararg usageByHour: Pair<Int, Long>, unexplainedMs: Long = 0L): CalendarDayUsage {
        val hourly = LongArray(24)
        usageByHour.forEach { (hour, ms) -> hourly[hour] = ms }
        return CalendarDayUsage(hourly.sum() + unexplainedMs, hourly)
    }

    @Test
    fun aUseDayRunsFromItsResetTimeToTheNextOne() {
        val onDate = day(3 to 1_000L, 4 to 20_000L, 23 to 300_000L)
        val onNextDate = day(0 to 4_000L, 3 to 50_000L, 4 to 600_000L)

        val usage = CalendarHourlyUsage.ofUseDay(onDate, onNextDate, UseDayResetTime(4, 0))

        assertEquals(374_000L, usage.totalMs)
        val expected = LongArray(24)
        expected[0] = 4_000L
        expected[3] = 50_000L
        expected[4] = 20_000L
        expected[23] = 300_000L
        assertArrayEquals(expected, usage.hourlyMs)
    }

    @Test
    fun midnightResetKeepsTheCalendarDate() {
        val usage = CalendarHourlyUsage.ofUseDay(day(0 to 1_000L, 23 to 2_000L), day(0 to 9_000L), UseDayResetTime(0, 0))

        assertEquals(3_000L, usage.totalMs)
    }

    @Test
    fun theHourOfTheResetIsSharedOutByMinutes() {
        val reset = UseDayResetTime(4, 15)
        val date = day(4 to 60_000L)

        assertEquals(45_000L, CalendarHourlyUsage.ofUseDay(date, null, reset).totalMs)
        assertEquals(15_000L, CalendarHourlyUsage.ofUseDay(null, date, reset).totalMs)
    }

    @Test
    fun noTimeIsLostWhenTheSharedHourDoesNotDivideEvenly() {
        val reset = UseDayResetTime(4, 7)
        val date = day(4 to 1_001L)

        val own = CalendarHourlyUsage.ofUseDay(date, null, reset).totalMs
        val previous = CalendarHourlyUsage.ofUseDay(null, date, reset).totalMs

        assertEquals(1_001L, own + previous)
    }

    @Test
    fun timeWithoutHoursStaysWithItsOwnDate() {
        val oldRow = day(unexplainedMs = 7_000L)
        val reset = UseDayResetTime(4, 0)

        assertEquals(7_000L, CalendarHourlyUsage.ofUseDay(oldRow, null, reset).totalMs)
        assertEquals(0L, CalendarHourlyUsage.ofUseDay(null, oldRow, reset).totalMs)
    }

    /**
     * A use day is read from its sessions while it is the current one and from the calendar rows
     * afterwards. The number on screen must not change when it becomes a past day.
     */
    @Test
    fun aUseDayKeepsItsUsageAfterItsSessionsAreGone() {
        val date = LocalDate.of(2026, 9, 21)
        val previousUseDay = session(date.atTime(3, 0), date.atTime(4, 0))
        val useDay = listOf(
            session(date.atTime(4, 0), date.atTime(4, 30)),
            session(date.atTime(22, 10), date.plusDays(1).atTime(1, 20))
        )
        val nextUseDay = session(date.plusDays(1).atTime(4, 0), date.plusDays(1).atTime(5, 0))
        val rows = calendarRows(useDay + previousUseDay + nextUseDay)

        val fromRows = CalendarHourlyUsage.ofUseDay(
            rows[TimeTools.dayKey(date)],
            rows[TimeTools.dayKey(date.plusDays(1))],
            UseDayResetTime(4, 0)
        )
        val fromSessions = CurrentUseDayUsageAggregator.aggregate(
            sessions = useDay,
            launches = emptyList(),
            nowMs = nextUseDay.startedAtMs,
            zone = zone
        ).single()

        assertEquals(220 * 60_000L, fromRows.totalMs)
        assertEquals(fromSessions.totalTimeMs, fromRows.totalMs)
        assertArrayEquals(fromSessions.hourlyUsage, fromRows.hourlyMs)
    }

    private val zone = ZoneId.of("Asia/Seoul")

    private fun session(start: LocalDateTime, end: LocalDateTime) = ForegroundSession(
        packageName = PACKAGE,
        startedAtMs = start.atZone(zone).toInstant().toEpochMilli(),
        endedAtMs = end.atZone(zone).toInstant().toEpochMilli()
    )

    /** A usage reset takes exactly what these sessions added to the calendar rows. */
    private fun calendarRows(sessions: List<ForegroundSession>): Map<String, CalendarDayUsage> =
        UsageResetDeltaCalculator.calculate(sessions, emptyList(), setOf(PACKAGE), Long.MAX_VALUE, zone)
            .timeByBucketMs.entries.groupBy { it.key.date }
            .mapValues { (_, buckets) -> day(*buckets.map { it.key.hour to it.value }.toTypedArray()) }

    private companion object {
        const val PACKAGE = "com.example.app"
    }
}
