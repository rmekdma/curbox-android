package neth.iecal.curbox.utils

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Calendar
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EnforcementClockTest {

    @get:Rule
    val folder = TemporaryFolder()

    private var deviceWall = at("2027-03-10T09:00:00Z")
    private var elapsed = 100_000L
    private var bootCount: Int? = 7
    private var deviceZone = "Asia/Seoul"
    private val errors = ArrayList<Exception>()

    private fun clock(
        store: ClockAnchorStore = FileClockAnchorStore(folder.root)
    ) = BootAnchoredClock(
        { deviceWall }, { elapsed }, { bootCount }, store, { errors += it }, { deviceZone }
    )

    @After
    fun restoreDeviceClock() {
        EnforcementClock.installForTest(null)
    }

    private fun pass(ms: Long) {
        deviceWall += ms
        elapsed += ms
    }

    private fun reboot(downtimeMs: Long) {
        deviceWall += downtimeMs
        bootCount = bootCount!! + 1
        elapsed = 30_000L
    }

    @Test
    fun deviceClockChangesWithinOneBootAreIgnored() {
        val clock = clock()
        val start = deviceWall
        assertEquals(start, clock.nowMs())
        val random = Random(1)
        var passed = 0L
        repeat(200) { step ->
            val ms = random.nextLong(1, 600_000)
            pass(ms)
            passed += ms
            deviceWall += random.nextLong(-40 * DAY, 40 * DAY)
            assertEquals("seed=1 step=$step", start + passed, clock.nowMs())
        }
    }

    @Test
    fun rebootFollowsTheDeviceClockAgain() {
        clock().nowMs()
        pass(HOUR)
        deviceWall += 3 * DAY
        reboot(HOUR)

        assertEquals(deviceWall, clock().nowMs())
    }

    @Test
    fun smallerElapsedMeansAnotherBootEvenWithTheSameBootCount() {
        clock().nowMs()
        elapsed = 50_000L
        deviceWall += 3 * DAY

        assertEquals(deviceWall, clock().nowMs())
    }

    @Test
    fun twoProcessesReadTheSameTime() {
        val first = clock()
        val firstAnswer = first.nowMs()
        pass(1_234L)
        // The second process starts after the device clock was moved.
        deviceWall += DAY
        val second = clock()

        assertEquals(firstAnswer + 1_234L, second.nowMs())
        assertEquals(first.nowMs(), second.nowMs())
    }

    @Test
    fun theStoredAnchorWinsOverADeviceClockBeforeTheFloor() {
        val start = clock().nowMs()
        pass(HOUR)
        deviceWall = at("2025-01-01T00:00:00Z")

        assertEquals(start + HOUR, clock().nowMs())
    }

    @Test
    fun aBootAt1970IsNotKeptOnceTheClockIsCorrected() {
        deviceWall = 40_000L
        val clock = clock()
        assertEquals(40_000L, clock.nowMs())

        pass(HOUR)
        deviceWall = at("2027-03-10T12:00:00Z")
        assertEquals(deviceWall, clock.nowMs())

        val corrected = deviceWall
        pass(HOUR)
        deviceWall += DAY
        assertEquals(corrected + HOUR, clock.nowMs())
    }

    @Test
    fun clockChangesBelowTheFloorAreIgnoredAfterABootBelowTheFloor() {
        deviceWall = at("2026-11-10T20:00:00Z")
        val start = deviceWall
        val clock = clock()
        assertEquals(start, clock.nowMs())

        pass(HOUR)
        deviceWall += DAY
        assertEquals("forward", start + HOUR, clock.nowMs())
        pass(HOUR)
        deviceWall -= 3 * DAY
        assertEquals("back", start + 2 * HOUR, clock.nowMs())
        assertEquals("another process", start + 2 * HOUR, clock().nowMs())
    }

    @Test
    fun aClockCorrectedByAnotherProcessIsFollowedWithinAMinute() {
        deviceWall = 40_000L
        val service = clock()
        service.nowMs()
        pass(HOUR)
        val beforeCorrection = deviceWall
        deviceWall = at("2027-03-10T12:00:00Z")
        val corrected = clock().nowMs()
        deviceWall = beforeCorrection

        pass(BootAnchoredClock.RETRY_AFTER_MS)
        assertEquals(corrected + BootAnchoredClock.RETRY_AFTER_MS, service.nowMs())
    }

    @Test
    fun aBootBelowTheFloorDoesNotReadTheStoreOnEveryCall() {
        deviceWall = 40_000L
        val files = FileClockAnchorStore(folder.root)
        var reads = 0
        val clock = clock(object : ClockAnchorStore {
            override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? {
                reads++
                return files.update(decide)
            }
        })
        repeat(5) {
            clock.nowMs()
            pass(1L)
        }
        assertEquals(1, reads)
    }

    @Test
    fun theFloorIsTheFirstOfDecember2026() {
        assertEquals(at("2026-12-01T00:00:00Z"), BootAnchoredClock.MIN_TRUSTED_WALL_MS)
    }

    @Test
    fun withoutABootCountTheDeviceClockIsUsed() {
        bootCount = null
        val clock = clock()
        clock.nowMs()
        deviceWall += DAY
        elapsed += BootAnchoredClock.RETRY_AFTER_MS

        assertEquals(deviceWall, clock.nowMs())
        assertEquals("reported once", 1, errors.size)
    }

    @Test
    fun aFailingStoreGivesTheDeviceClockAndIsReportedOnce() {
        var attempts = 0
        val clock = clock(object : ClockAnchorStore {
            override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? {
                attempts++
                throw IOException("disk")
            }
        })
        repeat(5) {
            assertEquals(deviceWall, clock.nowMs())
            pass(1L)
        }
        assertEquals("a broken store is not asked on every call", 1, attempts)

        pass(BootAnchoredClock.RETRY_AFTER_MS)
        assertEquals(deviceWall, clock.nowMs())
        assertEquals(2, attempts)
        assertEquals(1, errors.size)
    }

    @Test
    fun aDamagedAnchorFileIsReplaced() {
        File(folder.root, "enforcement_clock").writeText("7 12")
        val start = clock().nowMs()
        assertEquals(deviceWall, start)
        deviceWall += DAY

        assertEquals(start, clock().nowMs())
    }

    @Test
    fun aZoneChangeWithinOneBootIsIgnored() {
        // 10:00 on the 10th in Seoul, 17:00 on the 9th in Los Angeles.
        deviceWall = at("2027-03-10T01:00:00Z")
        val clock = clock()
        clock.nowMs()
        EnforcementClock.installForTest(clock)
        deviceZone = "America/Los_Angeles"

        assertEquals(ZoneId.of("Asia/Seoul"), EnforcementClock.zone())
        assertEquals(LocalDate.of(2027, 3, 10), EnforcementClock.today())
        assertEquals(10, EnforcementClock.calendar().get(Calendar.DAY_OF_MONTH))
        assertEquals(10, EnforcementClock.calendar().get(Calendar.HOUR_OF_DAY))
    }

    @Test
    fun anotherProcessReadsThePinnedZone() {
        clock().nowMs()
        deviceZone = "America/Los_Angeles"

        assertEquals(ZoneId.of("Asia/Seoul"), clock().zone())
    }

    @Test
    fun rebootFollowsTheDeviceZoneAgain() {
        clock().nowMs()
        reboot(HOUR)
        deviceZone = "America/Los_Angeles"

        assertEquals(ZoneId.of("America/Los_Angeles"), clock().zone())
    }

    @Test
    fun aReplacedImplausibleAnchorTakesTheZoneAnew() {
        deviceWall = 40_000L
        val clock = clock()
        clock.nowMs()
        deviceZone = "America/Los_Angeles"
        assertEquals("before the clock is set", ZoneId.of("Asia/Seoul"), clock.zone())

        deviceWall = at("2027-03-10T12:00:00Z")
        assertEquals(ZoneId.of("America/Los_Angeles"), clock.zone())
        deviceZone = "Asia/Seoul"
        assertEquals(ZoneId.of("America/Los_Angeles"), clock.zone())
    }

    @Test
    fun withoutAnAnchorTheDeviceZoneIsUsed() {
        bootCount = null
        val clock = clock()
        clock.nowMs()
        deviceZone = "America/Los_Angeles"

        assertEquals(ZoneId.of("America/Los_Angeles"), clock.zone())
    }

    @Test
    fun aZoneIdThatJavaTimeDoesNotKnowIsReadAsUtc() {
        for (id in listOf("Nowhere/Nothing", "No Such Zone", "")) {
            File(folder.root, "enforcement_clock").delete()
            deviceZone = id
            val start = clock().nowMs()
            deviceWall += DAY
            deviceZone = "Asia/Seoul"

            assertEquals(id, ZoneOffset.UTC, clock().zone())
            assertEquals("the anchor is still read: $id", start, clock().nowMs())
        }
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        fun at(instant: String) = Instant.parse(instant).toEpochMilli()
    }
}
