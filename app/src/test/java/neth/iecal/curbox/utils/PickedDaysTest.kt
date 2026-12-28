package neth.iecal.curbox.utils

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Material date picker reports a day as midnight UTC, whatever the zone of the device is. */
class PickedDaysTest {
    private val pickedMs = Instant.parse("2026-08-17T00:00:00Z").toEpochMilli()

    @Test
    fun thePickedDayIsTheOneShownInTheCalendar() {
        assertEquals(LocalDate.of(2026, 8, 17), TimeTools.pickedDay(pickedMs))
    }

    @Test
    fun aPickedDayCoversThatWholeDayOnTheDevice() {
        for (zone in listOf("Asia/Seoul", "America/New_York").map(ZoneId::of)) {
            val range = TimeTools.pickedDaysIn(zone, pickedMs, pickedMs)
            fun at(time: String) = java.time.LocalDateTime.parse(time).atZone(zone).toInstant().toEpochMilli()

            assertTrue("$zone", at("2026-08-17T00:00:00") in range)
            assertTrue("$zone", at("2026-08-17T23:59:59") in range)
            assertFalse("$zone", at("2026-08-16T23:59:59") in range)
            assertFalse("$zone", at("2026-08-18T00:00:00") in range)
        }
    }
}
