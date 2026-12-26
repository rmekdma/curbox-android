package neth.iecal.curbox.domain.apprules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FO1 reproduction, coordinator half only. The blocker half (applyBlockOverlay letting a result
 * for A through after the foreground moved to B) cannot run on the JVM: see the FO1 report.
 */
class BlockOverlayStaleForegroundReproTest {
    private class Windows : BlockOverlayWindows {
        val shown = mutableListOf<String>()
        override fun show(packageName: String) { shown += packageName }
        override fun hide(packageName: String) {}
    }

    private class Fixture {
        val windows = Windows()
        var homeCount = 0
        val scheduledOpen = mutableListOf<Long>()
        val guardianOpened = mutableListOf<String>()
        val coordinator = BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = {},
            readScreen = {},
            onError = { throw it },
            sendHome = { homeCount++ },
            scheduleOpen = { scheduledOpen += it },
            openGuardianScreen = { guardianOpened += it },
            canOpenNow = { true }
        )
        /** Reliable window read in which only [visible] is on screen. */
        fun view(visible: String) = ForegroundWindowView(
            displayState = DisplayState.UNLOCKED,
            applicationPackages = setOf(visible),
            windowsReliable = true
        )
    }

    @Test
    fun deniedVerdictForAIsCoveredAndSentHomeWhileOnlyBIsVisible() {
        val f = Fixture()
        f.coordinator.onObservation(mapOf(A to false), f.view(B), nowMs = 1_000L)
        f.coordinator.onOpenDelayElapsed()

        assertEquals(listOf(A), f.windows.shown)
        assertEquals(1, f.homeCount)
        assertEquals(listOf(BlockOverlayCoordinator.OPEN_DELAY_MS), f.scheduledOpen)
        assertEquals(listOf(A), f.guardianOpened)
    }

    @Test
    fun positiveControlAllowedVerdictForAWhileBIsVisibleDoesNothing() {
        val f = Fixture()
        f.coordinator.onObservation(mapOf(A to true), f.view(B), nowMs = 1_000L)
        f.coordinator.onOpenDelayElapsed()

        assertTrue(f.windows.shown.isEmpty())
        assertEquals(0, f.homeCount)
        assertTrue(f.guardianOpened.isEmpty())
    }

    private companion object {
        const val A = "com.example.denied"
        const val B = "com.example.other"
    }
}
