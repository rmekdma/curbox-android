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
        onError = { errors += it },
        sendHome = { events += "home" },
        scheduleOpenFallback = { scheduledFallbacks += it },
        openGuardianScreen = { events += "open $it" },
        liftGraceMs = 500L
    )
    /** Order matters: the guardian screen must start after Home. */
    private val events = mutableListOf<String>()
    private val scheduledFallbacks = mutableListOf<Long>()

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
        assertEquals(listOf(500L), scheduledChecks)

        coordinator.onCheck(nowMs = 1_499L)
        assertEquals(setOf(APP), windows.covered)

        coordinator.onCheck(nowMs = 1_500L)
        assertEquals(emptySet<String>(), windows.covered)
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
    fun tapSendsHomeFirstAndStartsTheGuardianScreenOnlyOnceTheAppIsGone() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onOpenGuardianRequested(APP)
        assertEquals(listOf("home"), events)

        // Home has not taken effect yet: the denied app is still in front.
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 50L)
        assertEquals(listOf("home"), events)

        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 120L)
        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun unreliableWindowReadNeverStartsTheGuardianScreen() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)

        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView(DisplayState.UNLOCKED, emptySet(), windowsReliable = false),
            nowMs = 50L
        )

        assertEquals(listOf("home"), events)
    }

    @Test
    fun fallbackStartsTheGuardianScreenWhenNoObservationArrives() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)
        assertEquals(listOf(BlockOverlayCoordinator.OPEN_FALLBACK_MS), scheduledFallbacks)

        coordinator.onOpenFallback()

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun fallbackAfterAnObservationAlreadyStartedTheScreenStartsNothingMore() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)

        coordinator.onOpenFallback()
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 200L)

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun secondTapWhileOneIsPendingStartsOnlyOneScreen() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onOpenGuardianRequested(APP)
        coordinator.onOpenGuardianRequested(APP)
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)
        coordinator.onOpenFallback()

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun tapOverTheCoverAfterTheScreenStartedDoesNotSendHomeAgain() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)

        // The cover is still up for the grace period while the guardian screen is in front.
        coordinator.onOpenGuardianRequested(APP)
        coordinator.onOpenFallback()

        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun tapWorksAgainWhenTheScreenNeverCameAndTheAppIsStillInFront() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)
        coordinator.onOpenFallback()

        coordinator.onObservation(emptyMap(), view(APP), nowMs = 1_000L)
        coordinator.onOpenGuardianRequested(APP)

        assertEquals(listOf("home", "open $APP", "home"), events)
    }

    @Test
    fun appAlreadyLeavingAtTheTapIsStartedByTheFallbackNotByTheNextRead() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)

        coordinator.onOpenGuardianRequested(APP)
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 150L)
        assertEquals("a read that predates Home proves nothing", listOf("home"), events)

        coordinator.onOpenFallback()
        assertEquals(listOf("home", "open $APP"), events)
    }

    @Test
    fun tapAfterThePreviousOneFinishedWorksAgain() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)
        coordinator.onOpenFallback()
        // The OEM pushed the guardian screen away and the cover is back.
        coordinator.onObservation(denied(APP), view(APP), nowMs = 5_000L)

        coordinator.onOpenGuardianRequested(APP)
        coordinator.onOpenFallback()

        assertEquals(listOf("home", "open $APP", "home", "open $APP"), events)
    }

    @Test
    fun clearCancelsAPendingStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)

        coordinator.clear()
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)
        coordinator.onOpenFallback()

        assertEquals(listOf("home"), events)
    }

    @Test
    fun screenOffObservationCancelsAPendingStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)

        coordinator.onObservation(
            emptyMap(),
            ForegroundWindowView(DisplayState.SCREEN_OFF, emptySet(), windowsReliable = false),
            nowMs = 50L
        )
        coordinator.onOpenFallback()
        coordinator.onObservation(emptyMap(), view(LAUNCHER), nowMs = 100L)

        assertEquals(listOf("home"), events)
    }

    @Test
    fun allowedVerdictForThePendingAppCancelsTheStart() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)

        coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 50L)
        coordinator.onOpenFallback()

        assertEquals(listOf("home"), events)
    }

    @Test
    fun tapOnAppThatIsNotCoveredDoesNothingAtAll() {
        coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 0L)

        coordinator.onOpenGuardianRequested(APP)
        coordinator.onOpenFallback()

        assertTrue(events.isEmpty())
        assertTrue(scheduledFallbacks.isEmpty())
    }

    @Test
    fun failureSendingHomeIsReportedAndNothingIsStarted() {
        val failing = BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = {},
            onError = { errors += it },
            sendHome = { throw IllegalStateException("no home") },
            scheduleOpenFallback = {},
            openGuardianScreen = { events += "open $it" }
        )
        failing.onObservation(denied(APP), view(APP), nowMs = 0L)

        failing.onOpenGuardianRequested(APP)
        failing.onOpenFallback()

        assertEquals(1, errors.size)
        assertTrue(events.isEmpty())
        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun appStaysCoveredWhenTheGuardianScreenNeverReportsAnything() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)
        coordinator.onOpenFallback()

        // No acknowledgement of any kind arrives. The app window is still listed.
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 2_000L)
        coordinator.onCheck(nowMs = 60_000L)

        assertEquals(setOf(APP), windows.covered)
        assertFalse(windows.log.any { it.startsWith("hide") })
    }

    @Test
    fun coverHidesWhileGuardianScreenIsInFrontAndCoversAgainWhenItIsPushedAway() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)

        coordinator.onObservation(emptyMap(), view(CURBOX), nowMs = 100L)
        coordinator.onCheck(nowMs = 600L)
        assertEquals("hidden while the guardian screen is in front", emptySet<String>(), windows.covered)

        // The OEM pushes the guardian screen away and the denied app is in front again.
        coordinator.onObservation(denied(APP), view(APP), nowMs = 5_000L)

        assertEquals(setOf(APP), windows.covered)
    }

    @Test
    fun appBroughtBackByTheOemInsideTheGracePeriodIsNeverUncovered() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)

        coordinator.onObservation(emptyMap(), view(CURBOX), nowMs = 100L)
        coordinator.onObservation(emptyMap(), view(APP), nowMs = 300L)
        coordinator.onCheck(nowMs = 700L)

        assertEquals(setOf(APP), windows.covered)
        assertFalse(windows.log.any { it.startsWith("hide") })
    }

    @Test
    fun observationsNeverOpenTheGuardianScreenWithoutATap() {
        repeat(5) { i ->
            coordinator.onObservation(denied(APP), view(APP), nowMs = i * 1_000L)
            coordinator.onObservation(emptyMap(), view(CURBOX), nowMs = i * 1_000L + 100)
            coordinator.onCheck(nowMs = i * 1_000L + 700)
        }

        assertTrue(events.isEmpty())
    }

    @Test
    fun failureOpeningTheGuardianScreenIsReportedAndTheAppStaysCovered() {
        val failing = BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = {},
            onError = { errors += it },
            sendHome = {},
            scheduleOpenFallback = {},
            openGuardianScreen = { throw IllegalStateException("no activity") }
        )
        failing.onObservation(denied(APP), view(APP), nowMs = 0L)

        failing.onOpenGuardianRequested(APP)
        failing.onOpenFallback()

        assertEquals(1, errors.size)
        assertEquals(setOf(APP), windows.covered)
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
