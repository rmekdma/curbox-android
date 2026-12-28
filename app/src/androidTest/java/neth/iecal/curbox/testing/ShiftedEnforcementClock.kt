package neth.iecal.curbox.testing

import android.content.Context
import android.os.SystemClock
import neth.iecal.curbox.utils.BootAnchoredClock
import neth.iecal.curbox.utils.ClockAnchor
import neth.iecal.curbox.utils.ClockAnchorStore
import neth.iecal.curbox.utils.EnforcementClock

/**
 * Puts enforcement time apart from the device clock, as after a child moved the device clock.
 * Only this process is changed. Call [restore] after the test.
 */
object ShiftedEnforcementClock {
    const val DAY_MS = 24 * 60 * 60_000L

    /** Enforcement time runs [shiftMs] ahead of the device clock, behind it when negative. */
    fun install(shiftMs: Long) {
        var anchor: ClockAnchor? = null
        val clock = BootAnchoredClock(
            { System.currentTimeMillis() + shiftMs },
            SystemClock::elapsedRealtime,
            { 1 },
            object : ClockAnchorStore {
                override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? =
                    decide(anchor)?.also { anchor = it }
            }
        )
        // The first read fixes the value the clock runs from.
        clock.nowMs()
        EnforcementClock.installForTest(clock)
    }

    fun restore(context: Context) {
        EnforcementClock.installForTest(null)
        EnforcementClock.init(context)
    }
}
