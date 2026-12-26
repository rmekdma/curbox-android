package neth.iecal.curbox.domain.apprules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockOverlayCoordinatorTest {
    private val windows = RecordingWindows()
    private val scheduledChecks = mutableListOf<Long>()
    private val errors = mutableListOf<Throwable>()
    private val coordinator = BlockOverlayCoordinator(
        windows = windows,
        scheduleCheck = { scheduledChecks += it },
        readScreen = {},
        onError = { errors += it },
        sendHome = { events += "home" },
        scheduleOpen = { scheduledOpens += it },
        openGuardianScreen = { events += "open $it" },
        canOpenNow = { canOpen },
        liftGraceMs = 500L
    )
    private var canOpen = true
    /** Order matters: the guardian screen must start after Home. */
    private val events = mutableListOf<String>()
    private val scheduledOpens = mutableListOf<Long>()

    @Test
    fun deniedAppIsCoveredAndStaysCoveredWhileItsWindowIsStillListed() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 5_000L)
        coordinator.onCheck(nowMs = 10_000L)

        assertEquals(setOf(APP), windows.covered)
        assertEquals(listOf("show $APP"), windows.log)
    }

    @Test
    fun deniedAppWithoutAnyWindowFactsIsStillCovered() {
        coordinator.onObservation(denied(APP), ForegroundWindowView.UNOBSERVED, nowMs = 0L)

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun goingHomeLiftsTheCoverOnlyAfterTheGracePeriod() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 1_000L)
        assertEquals("not lifted at the first sign of leaving", setOf(APP), windows.covered)
        assertEquals(500L, scheduledChecks.last())

        coordinator.onCheck(nowMs = 1_499L)
        assertEquals(setOf(APP), windows.covered)

        coordinator.onCheck(nowMs = 1_500L)
        assertEquals(emptySet<String>(), windows.covered)
    }

    @Test
    fun coverLiftsWhenTheAppLeftWithoutAnySignal() {
        val screen = QuietScreen(listed = APP)
        screen.coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        screen.listed = LAUNCHER
        screen.passTime(untilMs = 1_600L)

        assertEquals(emptySet<String>(), windows.covered)
    }

    @Test
    fun coverStaysAndHomeIsSentOnceWhileTheDeniedAppStaysOnAQuietScreen() {
        val screen = QuietScreen(listed = APP)
        screen.coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        screen.passTime(untilMs = 60_000L)

        assertEquals(setOf(APP), windows.covered)
        assertEquals(1, events.count { it == "home" })
    }

    @Test
    fun aQuietScreenIsNotReadOnceNothingIsCovered() {
        val screen = QuietScreen(listed = APP)
        screen.coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        screen.coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 10L)

        screen.passTime(untilMs = 60_000L)

        assertEquals(0, screen.reads)
    }

    @Test
    fun transientWindowFromAnotherPackageNeverUncoversTheDeniedApp() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        // Cold start: for a moment only a Play services window is listed and it is allowed.
        coordinator.onObservation(mapOf(GMS to true), view(GMS), nowMs = 100L)
        coordinator.onCheck(nowMs = 300L)
        // The app comes back and is denied again before the grace period ends.
        coordinator.onObservation(denied(APP), view(APP), nowMs = 350L)
        coordinator.onCheck(nowMs = 700L)

        assertEquals(setOf(APP), windows.covered)
        assertFalse("the cover must never have been removed", windows.log.any { it.startsWith("hide") })
    }

    @Test
    fun allowedVerdictForTheCoveredAppItselfLiftsImmediately() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 10L)

        assertEquals(emptySet<String>(), windows.covered)
    }

    @Test
    fun unreliableWindowReadDoesNotLiftAndCancelsPendingLift() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)

        coordinator.onObservation(emptyMap(), ForegroundWindowView.UNOBSERVED, nowMs = 200L)
        coordinator.onCheck(nowMs = 1_000L)

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun keyguardAndScreenOffRemoveTheCoverImmediately() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView(DisplayState.KEYGUARD, emptySet(), windowsReliable = false),
            nowMs = 10L
        )
        assertEquals(emptySet<String>(), windows.covered)

        coordinator.onObservation(denied(APP), view(APP), nowMs = 20L)
        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView(DisplayState.SCREEN_OFF, emptySet(), windowsReliable = false),
            nowMs = 30L
        )
        assertEquals(emptySet<String>(), windows.covered)
    }

    @Test
    fun unlockWithTheAppStillInFrontCoversItAgainWithoutADenyVerdict() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 10L)
        assertEquals("never shown over keyguard", emptySet<String>(), windows.covered)

        // The first unlocked observation has no verdict yet, but the app's window is listed.
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 800L)

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun screenOffClearFollowedByUnlockCoversTheAppAgain() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.clear()
        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 10L)

        coordinator.onObservation(emptyMap(), view(APP), nowMs = 800L)

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun unlockWithTheAppGoneDoesNotCoverItAndForgetsIt() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 10L)

        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 800L)
        assertEquals(emptySet<String>(), windows.covered)

        // Coming back later is the rules' call, not the memory's.
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 5_000L)
        assertEquals(emptySet<String>(), windows.covered)
    }

    @Test
    fun unlockWithAnAllowedVerdictForTheRememberedAppDoesNotCoverIt() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 10L)

        coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 800L)

        assertEquals(emptySet<String>(), windows.covered)
    }

    @Test
    fun unreliableWindowReadAfterUnlockKeepsTheMemoryForTheNextReliableRead() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 10L)

        coordinator.onObservation(emptyMap(), ForegroundWindowView.UNOBSERVED, nowMs = 700L)
        assertEquals(emptySet<String>(), windows.covered)
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 800L)

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun stillLockedObservationsNeverCoverTheRememberedApp() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 10L)

        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 20L)

        assertEquals(emptySet<String>(), windows.covered)
    }

    @Test
    fun keyguardGoneButUserPresentNotYetReceivedCoversTheRememberedAppAtOnce() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), keyguardView(), nowMs = 10L)

        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView.from(factsWithApp(DisplayState.KEYGUARD, keyguardLatchedAfterWake = true)),
            nowMs = 100L
        )

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun realKeyguardFactsStayKeyguardForTheOverlay() {
        val view = ForegroundWindowView.from(
            factsWithApp(DisplayState.KEYGUARD, keyguardLatchedAfterWake = false)
        )

        assertEquals(DisplayState.KEYGUARD, view.displayState)
    }

    @Test
    fun splitScreenNeverCoversTheAllowedApp() {
        coordinator.onObservation(
            mapOf(APP to false, OTHER_APP to true),
            view(APP, OTHER_APP),
            nowMs = 0L
        )

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun splitScreenCoversBothWhenBothAreDenied() {
        coordinator.onObservation(
            mapOf(APP to false, OTHER_APP to false),
            view(APP, OTHER_APP),
            nowMs = 0L
        )

        assertEquals(setOf(APP, OTHER_APP), windows.covered)
    }

    @Test
    fun leavingSplitScreenLiftsOnlyTheAppThatLeft() {
        coordinator.onObservation(
            mapOf(APP to false, OTHER_APP to false),
            view(APP, OTHER_APP),
            nowMs = 0L
        )

        coordinator.onObservation(denied(OTHER_APP), view(OTHER_APP), nowMs = 100L)
        coordinator.onCheck(nowMs = 600L)

        assertEquals(setOf(OTHER_APP), windows.covered)
    }

    @Test
    fun windowFailureIsReportedAndSwallowedAndTheNextObservationRetries() {
        windows.failNextShow = true

        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        assertEquals(1, errors.size)
        assertEquals(emptySet<String>(), windows.covered)

        coordinator.onObservation(denied(APP), view(APP), nowMs = 10L)
        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun clearRemovesEveryCover() {
        coordinator.onObservation(
            mapOf(APP to false, OTHER_APP to false),
            view(APP, OTHER_APP),
            nowMs = 0L
        )

        coordinator.clear()

        assertEquals(emptySet<String>(), windows.covered)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun denialSendsHomeThenStartsTheGuardianScreenOnlyAfterTheDelay() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        assertEquals(listOf("home"), events)
        assertEquals(listOf(BlockOverlayCoordinator.OPEN_DELAY_MS), scheduledOpens)

        // No window read starts the screen, even one that no longer lists the app.
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)
        assertEquals(listOf("home"), events)

        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun startIsDroppedWhenTheDeviceCannotShowItWhenTheDelayElapses() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        canOpen = false

        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home"), events)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun droppedStartIsNotRevivedByALaterTimerCall() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        canOpen = false
        coordinator.onOpenDelayElapsed()
        canOpen = true

        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home"), events)
    }

    @Test
    fun reopeningTheAppAfterWakeGetsHomeAndTheScreenOnce() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        canOpen = false
        coordinator.onOpenDelayElapsed()
        // The screen off cleanup reaches the coordinator late. Then the device wakes.
        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView(DisplayState.SCREEN_OFF, emptySet(), windowsReliable = true),
            nowMs = 2_000L
        )
        canOpen = true

        coordinator.onObservation(denied(APP), view(APP), nowMs = 10_000L)
        coordinator.onOpenDelayElapsed()
        coordinator.onObservation(denied(APP), view(APP), nowMs = 10_100L)
        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home", "home", "open $APP"), events)
    }

    @Test
    fun deniedVerdictAfterADroppedStartRetriesTheWholeFlow() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        canOpen = false
        coordinator.onOpenDelayElapsed()
        canOpen = true

        coordinator.onObservation(denied(APP), view(APP), nowMs = 100L)
        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home", "home", "open $APP"), events)
    }

    @Test
    fun repeatedDeniedVerdictsWhilePendingSendHomeOnce() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(denied(APP), view(APP), nowMs = 50L)
        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun coverLiftingAfterHomeDoesNotCancelThePendingStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)
        coordinator.onCheck(nowMs = 700L)
        assertEquals(emptySet<String>(), windows.covered)

        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun nothingRepeatsWhileTheGuardianScreenIsShownAndTheAppStaysAway() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenDelayElapsed()
        repeat(5) { i ->
            coordinator.onObservation(emptyMap(), view(CURBOX), nowMs = 1_000L * (i + 1))
            coordinator.onCheck(nowMs = 1_000L * (i + 1) + 700)
        }

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun childReopeningTheAppAfterTheScreenIsClosedGetsHomeAndTheScreenAgain() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenDelayElapsed()
        coordinator.onObservation(emptyMap(), view(CURBOX), nowMs = 100L)
        coordinator.onCheck(nowMs = 700L)

        coordinator.onObservation(denied(APP), view(APP), nowMs = 5_000L)
        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home", "open $APP", "home", "open $APP"), events)
    }

    @Test
    fun lateDeniedVerdictsWithTheAppStillListedNeverSendHomeAgain() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenDelayElapsed()

        // Outcomes read before Home can arrive after the screen started. A second Home would
        // push the guardian screen away.
        repeat(3) { i ->
            coordinator.onObservation(denied(APP), view(APP), nowMs = 400L + i * 100L)
            coordinator.onOpenDelayElapsed()
        }

        assertEquals(listOf("home", "open $APP"), events)
        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun clearCancelsAPendingStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.clear()
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)
        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home"), events)
    }

    @Test
    fun screenOffObservationCancelsAPendingStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView(DisplayState.SCREEN_OFF, emptySet(), windowsReliable = false),
            nowMs = 50L
        )
        coordinator.onOpenDelayElapsed()
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)

        assertEquals(listOf("home"), events)
    }

    @Test
    fun keyguardObservationCancelsAPendingStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView(DisplayState.KEYGUARD, emptySet(), windowsReliable = false),
            nowMs = 50L
        )
        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home"), events)
    }

    @Test
    fun allowedVerdictForThePendingAppCancelsTheStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 50L)
        coordinator.onOpenDelayElapsed()

        assertEquals(listOf("home"), events)
    }

    @Test
    fun allowedAppNeverSendsHomeOrStartsTheScreen() {
        coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 0L)
        coordinator.onOpenDelayElapsed()

        assertTrue(events.isEmpty())
        assertTrue(scheduledOpens.isEmpty())
    }

    @Test
    fun failureSendingHomeIsReportedAndNothingIsStarted() {
        val failing = BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = {},
            readScreen = {},
            onError = { errors += it },
            sendHome = { throw IllegalStateException("no home") },
            scheduleOpen = {},
            openGuardianScreen = { events += "open $it" },
            canOpenNow = { true }
        )

        failing.onObservation(denied(APP), view(APP), nowMs = 0L)
        failing.onOpenDelayElapsed()

        assertEquals(1, errors.size)
        assertTrue(events.isEmpty())
        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun appStaysCoveredWhenTheGuardianScreenNeverReportsAnything() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenDelayElapsed()

        // No acknowledgement of any kind arrives. The app window is still listed.
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 2_000L)
        coordinator.onCheck(nowMs = 60_000L)

        assertEquals(setOf(APP), windows.covered)
        assertFalse(windows.log.any { it.startsWith("hide") })
    }

    @Test
    fun appBroughtBackByTheOemInsideTheGracePeriodIsNeverUncovered() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onObservation(emptyMap(), view(CURBOX), nowMs = 100L)
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 300L)
        coordinator.onCheck(nowMs = 700L)

        assertEquals(setOf(APP), windows.covered)
        assertFalse(windows.log.any { it.startsWith("hide") })
    }

    @Test
    fun failureOpeningTheGuardianScreenIsReportedAndTheAppStaysCovered() {
        val failing = BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = {},
            readScreen = {},
            onError = { errors += it },
            sendHome = {},
            scheduleOpen = {},
            openGuardianScreen = { throw IllegalStateException("no activity") },
            canOpenNow = { true }
        )
        failing.onObservation(denied(APP), view(APP), nowMs = 0L)

        failing.onOpenDelayElapsed()

        assertEquals(1, errors.size)
        assertEquals(setOf(APP), windows.covered)
    }

    /** A screen that sends no signal. Only a read that the coordinator asks for shows what is on it. */
    private inner class QuietScreen(var listed: String) {
        var reads = 0
        private var nowMs = 0L
        private var checkAtMs: Long? = null
        val coordinator: BlockOverlayCoordinator = BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = { checkAtMs = nowMs + it },
            readScreen = ::read,
            onError = { errors += it },
            sendHome = { events += "home" },
            scheduleOpen = {},
            openGuardianScreen = {},
            canOpenNow = { true },
            liftGraceMs = 500L
        )

        /** The app that is listed is still denied, as when the worker evaluates the read. */
        private fun read() {
            reads++
            coordinator.onScreenRead(view(listed), nowMs)
            if (listed == APP) coordinator.onObservation(denied(APP), view(APP), nowMs)
        }

        fun passTime(untilMs: Long) {
            while (true) {
                nowMs = checkAtMs?.takeIf { it <= untilMs } ?: break
                checkAtMs = null
                coordinator.onCheck(nowMs)
            }
            nowMs = untilMs
        }
    }

    private fun denied(packageName: String) = mapOf(packageName to false)

    private fun factsWithApp(displayState: DisplayState, keyguardLatchedAfterWake: Boolean) =
        ForegroundFacts(
            capturedAtWallMs = 1L,
            capturedAtElapsedMs = 1L,
            applicationWindows = ApplicationWindowsFact(
                packages = setOf(APP),
                readState = ForegroundReadState.AVAILABLE
            ),
            displayState = displayState,
            keyguardLatchedAfterWake = keyguardLatchedAfterWake
        )

    private fun keyguardView() =
        ForegroundWindowView(DisplayState.KEYGUARD, emptySet(), windowsReliable = false)

    private fun view(vararg packages: String) = ForegroundWindowView(
        displayState = DisplayState.UNLOCKED,
        applicationPackages = packages.toSet(),
        windowsReliable = true
    )

    private class RecordingWindows : BlockOverlayWindows {
        val covered = linkedSetOf<String>()
        val log = mutableListOf<String>()
        var failNextShow = false

        override fun show(packageName: String) {
            if (failNextShow) {
                failNextShow = false
                throw IllegalStateException("window manager refused")
            }
            log += "show $packageName"
            covered += packageName
        }

        override fun hide(packageName: String) {
            log += "hide $packageName"
            covered -= packageName
        }
    }

    private companion object {
        const val APP = "com.kigle.cocobi.playone"
        const val OTHER_APP = "com.example.other"
        const val GMS = "com.google.android.gms"
        const val CURBOX = "neth.iecal.curbox"
        const val LAUNCHER = "com.android.launcher3"
    }
}
