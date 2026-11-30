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
        openGuardianScreen = { opened += it },
        liftGraceMs = 500L
    )
    private val opened = mutableListOf<String>()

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
    fun tappingTheCoverOpensTheGuardianScreenOnceForThatApp() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)

        coordinator.onOpenGuardianRequested(APP)

        assertEquals(listOf(APP), opened)
    }

    @Test
    fun tapOnAppThatIsNotCoveredOpensNothing() {
        coordinator.onObservation(mapOf(APP to true), view(APP), nowMs = 0L)

        coordinator.onOpenGuardianRequested(APP)

        assertTrue(opened.isEmpty())
    }

    @Test
    fun appStaysCoveredWhenTheGuardianScreenNeverReportsAnything() {
        coordinator.onObservation(denied(APP), view(APP), nowMs = 0L)
        coordinator.onOpenGuardianRequested(APP)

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

        assertTrue(opened.isEmpty())
    }

    @Test
    fun failureOpeningTheGuardianScreenIsReportedAndTheAppStaysCovered() {
        val failing = BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = {},
            onError = { errors += it },
            openGuardianScreen = { throw IllegalStateException("no activity") }
        )
        failing.onObservation(denied(APP), view(APP), nowMs = 0L)

        failing.onOpenGuardianRequested(APP)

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
