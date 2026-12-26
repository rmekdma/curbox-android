package neth.iecal.curbox.utils

import neth.iecal.curbox.data.db.WebsiteHourlyUsageCodec
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** How much website time counts inside one time window. */
class WebsiteUsageWindowTest {

    private val day = LocalDate.of(2026, 1, 15)

    private fun at(hour: Int, minute: Int = 0, date: LocalDate = day): Long =
        date.atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun row(
        vararg usageByHour: Pair<Int, Int>,
        date: String = TimeTools.dayKey(day),
        totalTime: Long = 0L,
        lastVisited: Long = 0L
    ): WebsiteStatsEntity {
        val buckets = IntArray(24)
        usageByHour.forEach { (hour, ms) -> buckets[hour] = ms }
        return WebsiteStatsEntity(
            date = date,
            packageName = "com.example.browser",
            urlIdentifier = "example.com",
            domain = "example.com",
            totalTime = totalTime,
            lastVisited = lastVisited,
            hourlyUsage = if (usageByHour.isEmpty()) byteArrayOf() else WebsiteHourlyUsageCodec.encode(buckets)
        )
    }

    @Test
    fun onlyTheHoursInsideTheWindowCountAcrossRows() {
        val rows = listOf(row(8 to 1_000, 9 to 2_000, 11 to 4_000), row(10 to 8_000))

        assertEquals(10_000L, WebsiteUsageWindow.sum(rows, at(9), at(11)))
    }

    @Test
    fun useInTheHourInWhichTheWindowStartsCountsInFull() {
        val rows = listOf(row(9 to 60_000, 10 to 40_000))

        assertEquals(100_000L, WebsiteUsageWindow.sum(rows, at(9, 30), at(11)))
    }

    /** The cost of keeping no finer time than the hour: use before the window can count too. */
    @Test
    fun useBeforeTheWindowNeverCountsForMoreThanTheTimeSinceItOpened() {
        val rows = listOf(row(9 to 25 * MINUTE))

        assertEquals(10L * MINUTE, WebsiteUsageWindow.sum(rows, at(9, 30), at(9, 40)))
        assertEquals(25L * MINUTE, WebsiteUsageWindow.sum(rows, at(9, 30), at(11)))
    }

    @Test
    fun theTimeSinceTheWindowOpenedLimitsAllSitesTogether() {
        val rows = listOf(row(9 to 15 * MINUTE), row(9 to 15 * MINUTE))

        assertEquals(10L * MINUTE, WebsiteUsageWindow.sum(rows, at(9, 30), at(9, 40)))
    }

    @Test
    fun theRunningHourCountsInFull() {
        val rows = listOf(row(10 to 60_000))

        assertEquals(60_000L, WebsiteUsageWindow.sum(rows, at(0), at(10, 10)))
    }

    @Test
    fun aWindowThatStartedInTheRunningHourCountsTheTimeSoFar() {
        val rows = listOf(row(10 to 60_000))

        assertEquals(60_000L, WebsiteUsageWindow.sum(rows, at(10, 10), at(10, 30)))
    }

    @Test
    fun aWindowThatPassesMidnightTakesEachDayFromItsOwnRow() {
        val rows = listOf(
            row(23 to 1_000),
            row(0 to 2_000, 23 to 4_000, date = TimeTools.dayKey(day.plusDays(1)))
        )

        assertEquals(3_000L, WebsiteUsageWindow.sum(rows, at(23), at(1, date = day.plusDays(1))))
    }

    @Test
    fun anOldRowWithoutHoursCountsOnlyWhenItWasLastVisitedInTheWindow() {
        val rows = listOf(
            row(totalTime = 5_000L, lastVisited = at(9)),
            row(totalTime = 7_000L, lastVisited = at(11)),
            row(totalTime = 9_000L, lastVisited = at(8, 59))
        )

        assertEquals(5_000L, WebsiteUsageWindow.sum(rows, at(9), at(11)))
    }

    @Test
    fun aRowWithAnUnreadableDateIsSkipped() {
        val rows = listOf(row(9 to 1_000, date = "not a date"), row(9 to 2_000))

        assertEquals(2_000L, WebsiteUsageWindow.sum(rows, at(9), at(10)))
    }

    private companion object {
        const val MINUTE = 60_000
    }
}
