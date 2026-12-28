package neth.iecal.curbox.utils

import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 삭제 방지 해제 대기는 기기 시계를 앞으로 옮겨도 끝나지 않는다. */
class AntiUninstallUnlockClockTest {

    private var enforcementNow = 0L

    @Before
    fun moveDeviceClockThreeHoursAhead() {
        // Anchored to the real clock: a fixed date would not be behind the clock the code could read.
        enforcementNow = System.currentTimeMillis() - 3 * HOUR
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

    private fun requestedForCompletionAt(completesAt: Long) = AntiUninstallConfig(
        isEnabled = true,
        mode = AntiUninstallMode.COOLDOWN,
        unlockRequestedAtMs = completesAt - AntiUninstallManager.COOLDOWN_DURATION_MS
    )

    @Test
    fun aWaitThatIsOverOnlyByTheDeviceClockIsNotComplete() {
        assertFalse(
            AntiUninstallManager.isUnlockComplete(requestedForCompletionAt(enforcementNow + HOUR))
        )
    }

    @Test
    fun aWaitThatIsOverByEnforcementTimeIsComplete() {
        assertTrue(
            AntiUninstallManager.isUnlockComplete(requestedForCompletionAt(enforcementNow - 1_000L))
        )
    }

    private companion object {
        const val HOUR = 60 * 60_000L
    }
}
