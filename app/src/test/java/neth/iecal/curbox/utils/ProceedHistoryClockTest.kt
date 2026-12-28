package neth.iecal.curbox.utils

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** 경고 화면의 '계속' 횟수 제한은 기기 시계를 앞으로 옮겨도 풀리지 않는다. */
class ProceedHistoryClockTest {

    private var enforcementNow = 0L

    @Before
    fun moveDeviceClockThreeHoursAhead() {
        enforcementNow = System.currentTimeMillis() - 3 * 60 * 60_000L
        var anchor: ClockAnchor? = null
        val clock = BootAnchoredClock({ enforcementNow }, { 0L }, { 1 }, object : ClockAnchorStore {
            override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? =
                decide(anchor)?.also { anchor = it }
        })
        clock.nowMs()
        EnforcementClock.installForTest(clock)
    }

    @After
    fun restoreDeviceClock() {
        EnforcementClock.installForTest(null)
    }

    @Test
    fun aProceedInsideTheWindowByEnforcementTimeStillCounts() {
        val oneMinuteAgo = enforcementNow - 60_000L

        val recent = recentProceeds("$oneMinuteAgo", windowMinutes = 60)

        assertEquals(listOf(oneMinuteAgo), recent.times)
        assertEquals(enforcementNow, recent.now)
    }
}
