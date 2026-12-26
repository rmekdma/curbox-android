package neth.iecal.curbox.blockers

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.BlockOverlayCoordinator
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.LiveRuleNotificationModel
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.ObservationTrigger
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The blocker becomes ready when the first settings value of its collector is applied, not when
 * setup returns, and from no other source. The refresh work that follows runs in the order it
 * was asked for. The settings input is injected, so each test decides
 * when that first value arrives. A value that reaches main after destroy is modelled by holding
 * the owner post, because the collector itself is cancelled by destroy.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleReadyOnFirstSettingsTest {
    @Test
    fun deniedAppOnScreenWhenFirstSettingsArriveIsCovered() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()

            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertTrue(ObservationKind.RECONNECT in fixture.kinds)
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun allowedAppOnScreenWhenFirstSettingsArriveIsNotCovered() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = ALLOWED
            fixture.setup()

            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            awaitQuiescent(fixture.blocker)

            assertTrue("the screen was never looked at", ObservationKind.RECONNECT in fixture.kinds)
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun aRuleThatStartsDenyingWhileTheScreenIsOffWaitsForTheUnlock() =
        ruleStartsDenyingWaitsForTheUnlock(DisplayState.SCREEN_OFF)

    @Test
    fun aRuleThatStartsDenyingBehindTheLockScreenWaitsForTheUnlock() =
        ruleStartsDenyingWaitsForTheUnlock(DisplayState.KEYGUARD)

    @Test
    fun aRuleThatStartsDenyingTheAppInFrontCoversItAndSendsHome() {
        val input = GatedInput(Settings())
        Fixture(listOf(input)).use { fixture ->
            useAllowedApp(fixture, input)

            changeSettings(fixture, input, deniedSettings())

            assertEquals(setOf(DENIED), fixture.windows.shown.toSet())
            assertEquals("Home presses", 1, fixture.effects.homeCount.get())
        }
    }

    private fun ruleStartsDenyingWaitsForTheUnlock(display: DisplayState) {
        val input = GatedInput(Settings())
        Fixture(listOf(input)).use { fixture ->
            useAllowedApp(fixture, input)
            fixture.turnScreenOff()
            awaitQuiescent(fixture.blocker)
            fixture.display = display

            changeSettings(fixture, input, deniedSettings())
            assertTrue("covered ${fixture.windows.shown}", fixture.windows.shown.isEmpty())
            assertEquals("Home presses", 0, fixture.effects.homeCount.get())

            fixture.wakeAndUnlockWithoutUserPresent()
            fixture.deliverUserPresent()
            fixture.awaitCovered(DENIED)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)
            assertEquals("Home presses", 1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun aDeniedAppThatOnlyItsEventNamesIsCovered() = deniedAppNamedOnlyByItsEventIsCovered(sleptMs = 0L)

    @Test
    fun aDeniedAppThatOnlyItsEventNamesIsCoveredAfterTheDeviceSlept() =
        deniedAppNamedOnlyByItsEventIsCovered(sleptMs = 60_000L)

    /**
     * The active root cannot be read and the window list holds only another app, so the event is
     * all that says [DENIED] is in front. [sleptMs] is how far the elapsed clock is ahead of the
     * uptime clock that stamps events.
     */
    private fun deniedAppNamedOnlyByItsEventIsCovered(sleptMs: Long) {
        val input = GatedInput(deniedSettings())
        Fixture(listOf(input), sleptMs = sleptMs).use { fixture ->
            fixture.front = ALLOWED
            fixture.setup()
            input.release()
            awaitReady(fixture.blocker)
            awaitQuiescent(fixture.blocker)

            fixture.listed = setOf(ALLOWED)
            fixture.front = null
            fixture.sendWindowEvent(DENIED, eventTimeMs = SystemClock.uptimeMillis())

            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
        }
    }

    /** [DENIED] is in front and allowed. Its window event is the last one the blocker gets. */
    private fun useAllowedApp(fixture: Fixture, input: GatedInput) {
        fixture.front = DENIED
        fixture.setup()
        input.release()
        awaitReady(fixture.blocker)
        fixture.setupReceivers()
        fixture.sendWindowEvent(DENIED)
        awaitQuiescent(fixture.blocker)
        check(fixture.effects.homeCount.get() == 0) { "the app was denied before the change" }
    }

    private fun changeSettings(fixture: Fixture, input: GatedInput, settings: Settings) {
        check(input.changes.tryEmit(settings)) { "the change was not accepted" }
        Thread.sleep(LATE_POST_MS) // the collector posts the change to main
        awaitQuiescent(fixture.blocker)
    }

    @Test
    fun aSettingsChangeRightAfterWakeKeepsTheDeniedAppCovered() {
        val input = GatedInput(deniedSettings())
        Fixture(listOf(input)).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.release()
            awaitReady(fixture.blocker)
            fixture.setupReceivers()
            fixture.awaitCovered(DENIED)
            fixture.turnScreenOff()
            awaitQuiescent(fixture.blocker)
            check(!fixture.windows.isCovered(DENIED)) { "the cover stayed on the dark screen" }
            fixture.wakeAndUnlockWithoutUserPresent()
            fixture.sendWindowEvent(DENIED)
            fixture.awaitCovered(DENIED)
            awaitQuiescent(fixture.blocker)

            val shownBefore = fixture.windows.shown.size
            changeSettings(fixture, input, deniedSettings())

            assertTrue("the cover was lifted", fixture.windows.isCovered(DENIED))
            assertEquals("the cover blinked", shownBefore, fixture.windows.shown.size)
        }
    }

    @Test
    fun theCoverGoesAwayAfterHomeWhenTheRulesChangeAtThatMoment() = withDeniedAppCovered { fixture, input ->
        fixture.front = HOME
        fixture.sendWindowEvent(HOME)
        changeSettings(fixture, input, deniedSettings())

        fixture.assertCoverGoesAway()
    }

    @Test
    fun theCoverGoesAwayWhenTheRulesChangeBeforeTheHomeResultArrives() = withDeniedAppCovered { fixture, input ->
        // Holds the Home result on the worker until the new rules were applied on main.
        val held = AtomicInteger()
        fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
            val home = (outcome as? DecisionOutcome.EnforcementOutcome)
                ?.windowView?.applicationPackages == setOf(HOME)
            if (home && held.getAndIncrement() == 0) {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (ObservationKind.REFRESH !in fixture.kinds && System.nanoTime() < end) Thread.sleep(5L)
            }
        }
        fixture.front = HOME
        fixture.sendWindowEvent(HOME)
        check(input.changes.tryEmit(deniedSettings())) { "the change was not accepted" }

        fixture.assertCoverGoesAway()
        check(held.get() > 0 && ObservationKind.REFRESH in fixture.kinds) { "the race did not happen" }
    }

    @Test
    fun theCoverStaysWhenTheWindowListOmitsTheAppInFront() = withDeniedAppCovered { fixture, input ->
        // A slow verdict cannot hide a cover that was lifted by the read alone.
        fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
            if (outcome is DecisionOutcome.EnforcementOutcome && outcome.packageDecisions.isNotEmpty()) {
                Thread.sleep(SLOW_VERDICT_MS)
            }
        }
        fixture.listed = setOf(HOME)
        fixture.kinds.clear()
        check(input.changes.tryEmit(deniedSettings())) { "the change was not accepted" }
        Thread.sleep(2 * SLOW_VERDICT_MS)

        check(ObservationKind.REFRESH in fixture.kinds) { "the screen was not read again" }
        assertTrue("the app in front is not covered", fixture.windows.isCovered(DENIED))
        assertEquals("the cover was lifted and put back", listOf(DENIED), fixture.windows.shown)
    }

    @Test
    fun aRuleChangeRightAfterTheCoverLiftedDoesNotBlockTheAppThatLeft() = withDeniedAppCovered { fixture, input ->
        fixture.awaitGuardianStart()
        fixture.front = fixture.curboxPackage
        // The app's own event arrives after it left, so it is the last event that names a package.
        fixture.sendWindowEvent(DENIED)
        awaitQuiescent(fixture.blocker)
        fixture.runOnMain { fixture.blocker.onSchedulerWake() } // reads the screen, changes no rule
        fixture.assertCoverGoesAway()
        awaitQuiescent(fixture.blocker)
        check(fixture.effects.homeCount.get() == 1) { "Home before the change: ${fixture.effects.homeCount}" }
        check(fixture.effects.guardianStarts.get() == 1) { "starts before the change: ${fixture.effects.guardianStarts}" }

        val unreadDenial = CountDownLatch(1)
        fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
            if (outcome is DecisionOutcome.EnforcementOutcome &&
                !outcome.windowView.windowsRead &&
                outcome.packageDecisions.any { it.packageName == DENIED && !it.isAllowed }
            ) {
                unreadDenial.countDown()
            }
        }
        check(input.changes.tryEmit(deniedSettings())) { "the change was not accepted" }
        check(unreadDenial.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the rule change never denied the app" }
        awaitQuiescent(fixture.blocker) // the result has been applied on main
        Thread.sleep(LATE_POST_MS + BlockOverlayCoordinator.OPEN_DELAY_MS) // a second start would be due

        assertEquals("covers", listOf(DENIED), fixture.windows.shown.toList())
        assertEquals("Home presses", 1, fixture.effects.homeCount.get())
        assertEquals("guardian starts", 1, fixture.effects.guardianStarts.get())
    }

    /** Two looks, because a block that needs only one is checked by a second look right after it. */
    @Test
    fun aMomentWithAnUnreadableScreenDoesNotBlockTheAppThatLeft() = withDeniedAppGoneButLastNamed { fixture ->
        fixture.unreadableRereads.set(2)
        fixture.sendRefreshBroadcast()
        fixture.awaitRereads(2)
        Thread.sleep(ALL_REREADS_MS) // a second cover, Home and start would be due

        assertEquals("covers", listOf(DENIED), fixture.windows.shown.toList())
        assertEquals("Home presses", 1, fixture.effects.homeCount.get())
        assertEquals("guardian starts", 1, fixture.effects.guardianStarts.get())
    }

    /** Nothing ever says what is in front, so the app of the last event may still be there. */
    @Test
    fun aScreenThatStaysUnreadableBlocksTheAppOfTheLastEvent() = withDeniedAppGoneButLastNamed { fixture ->
        fixture.unreadableRereads.set(Int.MAX_VALUE)
        fixture.sendRefreshBroadcast()
        fixture.awaitRereads(1)

        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ALL_REREADS_MS)
        while (fixture.effects.homeCount.get() < 2 && System.nanoTime() < end) Thread.sleep(10L)
        assertEquals("Home presses", 2, fixture.effects.homeCount.get())
    }

    /** The denied app was covered and left. Its own late event is the last one that names a package. */
    private fun withDeniedAppGoneButLastNamed(test: (Fixture) -> Unit) = withDeniedAppCovered { fixture, _ ->
        fixture.setupReceivers()
        fixture.awaitGuardianStart()
        fixture.front = fixture.curboxPackage
        fixture.sendWindowEvent(DENIED)
        awaitQuiescent(fixture.blocker)
        fixture.runOnMain { fixture.blocker.onSchedulerWake() } // reads the screen, changes no rule
        fixture.assertCoverGoesAway()
        awaitQuiescent(fixture.blocker)
        check(fixture.effects.homeCount.get() == 1) { "Home before the test: ${fixture.effects.homeCount}" }
        check(fixture.effects.guardianStarts.get() == 1) { "starts before the test: ${fixture.effects.guardianStarts}" }
        fixture.kinds.clear()
        test(fixture)
    }

    /** Home is essential here, as on a real device, so it never gets a verdict of its own. */
    private fun withDeniedAppCovered(test: (Fixture, GatedInput) -> Unit) {
        val input = GatedInput(deniedSettings())
        Fixture(listOf(input), essential = AtomicReference(setOf(HOME))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.release()
            awaitReady(fixture.blocker)
            fixture.awaitCovered(DENIED)
            awaitQuiescent(fixture.blocker)
            test(fixture, input)
        }
    }

    /** No further event comes, so the cover has to go by itself. */
    private fun Fixture.assertCoverGoesAway() {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COVER_LEFT_BEHIND_MS)
        while (windows.isCovered(DENIED) && System.nanoTime() < end) Thread.sleep(20L)
        assertFalse("Home is still covered", windows.isCovered(DENIED))
    }

    @Test
    fun inputBeforeFirstSettingsIsDropped() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()

            fixture.sendWindowEvent(DENIED)
            awaitQuiescent(fixture.blocker)

            assertFalse(fixture.blocker.isReady)
            assertTrue("the event reached the source: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun readyWorkRunsExactlyOnceAtTheReadyMoment() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.setup()
            fixture.inputs[0].awaitSubscribed()
            awaitQuiescent(fixture.blocker)
            assertEquals("ran before the first settings", 0, fixture.readyCount.get())

            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            assertEquals(1, fixture.readyCount.get())

            // Later settings are ordinary changes. They are not another ready moment.
            check(fixture.inputs[0].changes.tryEmit(deniedSettings())) { "the change was not accepted" }
            Thread.sleep(LATE_POST_MS) // the collector posts the change to main
            awaitQuiescent(fixture.blocker)
            assertEquals(1, fixture.readyCount.get())
        }
    }

    @Test
    fun readinessComesOnlyFromTheFirstEmission() {
        // readCurrent returns settings without the rule, as a second source would. It must not
        // make the blocker ready while the collector has not delivered. The wait below gives
        // such a source time to land, so this half of the test is timing based.
        val input = GatedInput(deniedSettings(), current = Settings())
        Fixture(listOf(input)).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.awaitSubscribed()
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)
            assertFalse("ready before the first emission", fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())

            input.release()
            awaitReady(fixture.blocker)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(1, fixture.readyCount.get())
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun collectorRecoversFromAReadFailureAndBecomesReady() {
        val input = GatedInput(deniedSettings(), collectFailures = 1)
        Fixture(listOf(input)).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.awaitCollected(2) // the first collection failed and the retry is running
            input.awaitSubscribed()
            awaitQuiescent(fixture.blocker)
            assertFalse("ready without any settings", fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())

            input.release()
            awaitReady(fixture.blocker)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(1, fixture.readyCount.get())
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
        }
    }

    @Test
    fun destroyWhileRetryingStopsTheRetry() {
        val input = GatedInput(deniedSettings(), collectFailures = Int.MAX_VALUE)
        Fixture(listOf(input)).use { fixture ->
            fixture.setup()
            input.awaitCollected(2) // the retry loop is live before destroy

            fixture.destroy()
            val attempts = input.collectCount()
            Thread.sleep(SECOND_RETRY_WAIT_MS) // longer than the next backoff delay

            assertEquals("the collector kept retrying after destroy", attempts, input.collectCount())
            assertFalse(fixture.blocker.isReady)
        }
    }

    @Test
    fun firstSettingsAfterDestroyDoNothing() {
        // Destroy cancels the collector and clears the owner queue. A first value already
        // taken by the owner can still run later, so hold it until after destroy.
        val ownerPost = HoldingOwnerPost()
        Fixture(listOf(GatedInput(deniedSettings())), ownerPost = ownerPost).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.inputs[0].awaitSubscribed()
            awaitQuiescent(fixture.blocker)
            ownerPost.holdNextPost()
            fixture.inputs[0].release()
            val firstValue = ownerPost.awaitHeld() // the value really reached the owner

            fixture.destroy()
            fixture.runOnMain(firstValue)
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
            assertTrue("a stale value looked at the screen: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
        }
    }

    @Test
    fun aHeldFirstValueMakesTheBlockerReadyWhenItRuns() {
        // Control for the test above: the same hold, without destroy.
        val ownerPost = HoldingOwnerPost()
        Fixture(listOf(GatedInput(deniedSettings())), ownerPost = ownerPost).use { fixture ->
            fixture.setup()
            fixture.inputs[0].awaitSubscribed()
            awaitQuiescent(fixture.blocker)
            ownerPost.holdNextPost()
            fixture.inputs[0].release()
            val firstValue = ownerPost.awaitHeld()
            assertFalse("ready before the owner ran the value", fixture.blocker.isReady)

            fixture.runOnMain(firstValue)

            assertTrue(fixture.blocker.isReady)
            assertEquals(1, fixture.readyCount.get())
        }
    }

    // The "app rules are off" notice. It is up only while the settings cannot be read and the
    // blocker is not ready. The port calls are recorded; the real notification is a device check.

    @Test
    fun readFailureBeforeReadyShowsTheNoticeAndTheFirstValueCancelsIt() {
        val input = GatedInput(deniedSettings(), collectFailures = 1)
        Fixture(listOf(input)).use { fixture ->
            fixture.setup()
            input.awaitCollected(2)
            input.awaitSubscribed()
            awaitQuiescent(fixture.blocker)
            assertEquals(listOf(true), fixture.effects.notices.toList())

            input.release()
            awaitReady(fixture.blocker)
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(true, false), fixture.effects.notices.toList())
        }
    }

    /** A previous service process may have left it showing, so the cancel does not depend on a show. */
    @Test
    fun aReadFailureAfterReadyShowsNoNotice() {
        val input = BreaksAfterFirstValueInput(deniedSettings())
        Fixture(emptyList(), otherInput = input).use { fixture ->
            fixture.setup()
            awaitReady(fixture.blocker)
            awaitQuiescent(fixture.blocker)
            assertEquals(listOf(false), fixture.effects.notices.toList())

            input.breakStore()
            input.awaitRetry()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(false), fixture.effects.notices.toList())
        }
    }

    @Test
    fun destroyCancelsTheNotice() {
        val input = GatedInput(deniedSettings(), collectFailures = Int.MAX_VALUE)
        Fixture(listOf(input)).use { fixture ->
            fixture.setup()
            input.awaitCollected(2)
            awaitQuiescent(fixture.blocker)

            fixture.destroy()

            assertEquals(listOf(true, false), fixture.effects.notices.toList())
        }
    }

    @Test
    fun aNoticeThatCannotBeChangedDoesNotStopReadiness() {
        val input = GatedInput(deniedSettings(), collectFailures = 1)
        Fixture(listOf(input)).use { fixture ->
            fixture.effects.noticeFailure = SecurityException("notifications refused")
            fixture.setup()
            input.awaitCollected(2)
            input.awaitSubscribed()

            input.release()

            awaitReady(fixture.blocker)
            assertEquals(1, fixture.readyCount.get())
        }
    }

    // The service's ready callback may destroy the blocker in the same main task that made it
    // ready (AppBlockerService.onAppRuleBlockerReady when the usage handoff fails). What
    // applyFirstSettings does after the callback must then do nothing.

    @Test
    fun destroyInsideTheReadyCallbackLeavesNoScreenCheckNotificationOrCover() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup(onReady = { fixture.blocker.onDestroy() })

            fixture.inputs[0].release()
            fixture.awaitReadyCallback()
            Thread.sleep(LATE_POST_MS) // a late effect would land within this time
            awaitQuiescent(fixture.blocker)

            assertFalse(fixture.blocker.isReady)
            assertTrue("the destroyed blocker looked at the screen: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
            assertTrue(
                "the destroyed blocker published a notification: ${fixture.publications}",
                fixture.publications.isEmpty()
            )
        }
    }

    @Test
    fun aReadyCallbackThatDoesNotDestroyIsFollowedByTheScreenCheckNotificationAndCover() {
        // Control for the test above: the same callback, without the destroy.
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup(onReady = {})

            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            fixture.awaitHome()
            fixture.awaitPublication()
            awaitQuiescent(fixture.blocker)

            assertTrue(ObservationKind.RECONNECT in fixture.kinds)
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun anOldBlockerWithAStuckRefreshDoesNotDelayANewBlockersReadiness() {
        val read = BlockedPackageReads(emptySet())
        Fixture(listOf(GatedInput(deniedSettings())), essentialReader = read.reader).use { old ->
            Fixture(listOf(GatedInput(deniedSettings()))).use { new ->
                try {
                    old.setup()
                    old.inputs[0].release()
                    awaitReady(old.blocker)
                    old.setupReceivers()
                    read.blockNext()
                    old.sendRefreshBroadcast()
                    read.awaitBlocked()

                    new.front = DENIED
                    new.setup()
                    new.inputs[0].release()
                    awaitReady(new.blocker)
                    new.awaitHome()

                    assertEquals(listOf(DENIED), new.windows.shown.toList())
                } finally {
                    read.release()
                }
            }
        }
    }

    // The blocker is single-use. A rejected setup is an assertion that production never fires.
    // AppBlockerService builds one blocker per service object and calls setup only from
    // onServiceConnected, which relies on the framework connecting a service object once (read in
    // the Android 13 AccessibilityServiceConnection source, seen across device toggles). These
    // tests pin that a rejected setup leaves no trace, so a failed reliance cannot revive a dead
    // connection.

    @Test
    fun setupAfterDestroyIsRejected() {
        Fixture(listOf(GatedInput(deniedSettings()), GatedInput(Settings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.destroy()

            fixture.setup()
            fixture.inputs.forEach { it.release() }
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertEquals("the rejected setup reached the deps factory", 1, fixture.factoryCalls)
            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
            assertTrue("the rejected setup looked at the screen: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
        }
    }

    @Test
    fun setupOnABlockerThatWasOnlyDestroyedIsRejected() {
        Fixture(listOf(GatedInput(Settings()))).use { fixture ->
            fixture.destroy()

            fixture.setup()
            fixture.inputs[0].release()
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertEquals("the rejected setup reached the deps factory", 0, fixture.factoryCalls)
            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
            assertTrue(fixture.windows.shown.isEmpty())
        }
    }

    @Test
    fun secondSetupIsRejectedAndTheFirstConnectionKeepsWorking() {
        val essential = AtomicReference(setOf(DENIED))
        val inputs = listOf(GatedInput(deniedSettings()), GatedInput(Settings()))
        Fixture(inputs, essential).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an essential app was covered", fixture.windows.shown.isEmpty())

            fixture.setup()
            fixture.inputs[1].release()
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertEquals("the rejected setup reached the deps factory", 1, fixture.factoryCalls)
            assertEquals("the rejected setup ran the ready work again", 1, fixture.readyCount.get())
            assertTrue("the first connection stopped being ready", fixture.blocker.isReady)
            val scheduler = fixture.schedulers.single()
            assertTrue(
                "the rejected setup replaced the wake scheduler",
                fixture.blocker.wakeScheduler === scheduler
            )
            assertTrue("the first connection lost its wake callback", scheduler.onWake != null)

            // The first connection still enforces: its receiver is alive, and the rule it holds
            // covers the app once the package scope stops treating it as essential.
            essential.set(emptySet())
            fixture.sendRefreshBroadcast()
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun destroyWhileWaitingStopsTheSettingsCollection() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.setup()
            fixture.inputs[0].awaitSubscribed()

            fixture.destroy()

            assertTrue(
                "the change flow is still being collected",
                fixture.inputs[0].awaitUnsubscribed()
            )
            // A change that arrives now has no collector, so the connection stays down.
            fixture.inputs[0].changes.tryEmit(deniedSettings())
            awaitQuiescent(fixture.blocker)
            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
        }
    }

    @Test
    fun failedFirstReadLeavesTheBlockerNotReady() {
        val input = GatedInput(deniedSettings(), failure = IllegalStateException("store unreadable"))
        Fixture(listOf(input)).use { fixture ->
            fixture.setup()
            input.awaitSubscribed()

            input.release()
            Thread.sleep(SECOND_RETRY_WAIT_MS) // longer than the first backoff delay
            awaitQuiescent(fixture.blocker)

            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
            assertEquals("the collection was retried", 1, input.collectCount())
            assertTrue("the collector is still subscribed", input.awaitUnsubscribed())
        }
    }

    @Test
    fun refreshBroadcastAppliesAnEssentialSetThatNoLongerHoldsTheApp() {
        // The app starts as essential, so its rule is ignored. Once the package reader stops
        // listing it, a refresh broadcast must bring the rule back on the app still on screen.
        val essential = AtomicReference(setOf(DENIED))
        Fixture(listOf(GatedInput(deniedSettings())), essential).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            // The service registers receivers in a separate step once setup is ready.
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an essential app was covered", fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())

            essential.set(emptySet())
            fixture.sendRefreshBroadcast()
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun refreshBroadcastKeepsTheAppliedSettingsAndReadsOnlyThePackageScope() {
        // The store now reads as settings without the rule, as a stale or different read would.
        // The refresh broadcast must not apply that read. Only the collector gives values, so
        // the rule from the first settings still covers the app once the package scope allows it.
        val essential = AtomicReference(setOf(DENIED))
        val input = GatedInput(deniedSettings(), current = Settings())
        Fixture(listOf(input), essential).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.release()
            awaitReady(fixture.blocker)
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an essential app was covered", fixture.windows.shown.isEmpty())

            essential.set(emptySet())
            fixture.sendRefreshBroadcast()
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    // Refresh work reads the package scope and then posts its result to main, as one unit.
    // A request that starts later must wait for a read that is still running. Otherwise its
    // result reaches main first and the older read can write over it.

    @Test
    fun aRefreshBroadcastWaitsForAnEarlierPackageReadThatIsStillRunning() {
        val read = BlockedPackageReads(setOf(DENIED))
        Fixture(listOf(GatedInput(deniedSettings())), essentialReader = read.reader).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an essential app was covered", fixture.windows.shown.isEmpty())

            try {
                read.blockNext()
                fixture.sendRefreshBroadcast()
                read.awaitBlocked()
                // The package scope no longer holds the app, so a refresh that read it now would
                // cover the app.
                read.current = emptySet()
                fixture.sendRefreshBroadcast()
                Thread.sleep(LATE_POST_MS) // a request that overtakes would land within this time
                awaitQuiescent(fixture.blocker)

                assertTrue(
                    "a later refresh finished while an earlier read was running: ${fixture.windows.shown}",
                    fixture.windows.shown.isEmpty()
                )
            } finally {
                read.release()
            }
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
        }
    }

    @Test
    fun aSettingsValueWaitsForAnEarlierPackageReadThatIsStillRunning() {
        val read = BlockedPackageReads(emptySet())
        // Without rules the app on screen is allowed, so a cover can only come from the value
        // that arrives while the read runs.
        val input = GatedInput(Settings())
        Fixture(listOf(input), essentialReader = read.reader).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.release()
            awaitReady(fixture.blocker)
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an app without a rule was covered", fixture.windows.shown.isEmpty())

            try {
                read.blockNext()
                fixture.sendRefreshBroadcast()
                read.awaitBlocked()
                check(input.changes.tryEmit(deniedSettings())) { "the change was not accepted" }
                Thread.sleep(LATE_POST_MS) // a value that overtakes would be applied within this time
                awaitQuiescent(fixture.blocker)

                assertTrue(
                    "a settings value was applied while an earlier read was running: ${fixture.windows.shown}",
                    fixture.windows.shown.isEmpty()
                )
            } finally {
                read.release()
            }
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
        }
    }

    /**
     * [updates] delivers [settings] as its first value once [release] is called, then every value
     * the test emits into [changes]. A change emitted before the first value is kept behind it.
     * The first [collectFailures] collections fail with an IOException before they subscribe. With
     * [failure] the collection throws it at the gate instead of delivering [settings]. The gate
     * suspends, so destroy can cancel a collector that waits at it.
     */
    private class GatedInput(
        private val settings: Settings,
        private val failure: Exception? = null,
        private val collectFailures: Int = 0,
        private val current: Settings? = null
    ) : AppRuleSettingsInput {
        private val gate = CompletableDeferred<Unit>()
        private val collects = AtomicInteger()
        val changes = MutableSharedFlow<Settings>(extraBufferCapacity = 8)

        override val updates: Flow<Settings> = flow {
            if (collects.incrementAndGet() <= collectFailures) throw IOException("store unreadable")
            emitAll(
                changes.onSubscription {
                    gate.await()
                    failure?.let { throw it }
                    emit(settings)
                }
            )
        }

        override suspend fun readCurrent(): Settings = current ?: settings

        fun release() {
            gate.complete(Unit)
        }

        fun collectCount(): Int = collects.get()

        fun awaitCollected(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (collectCount() < count) {
                check(System.nanoTime() < deadline) { "the flow was never collected" }
                Thread.sleep(5L)
            }
        }

        fun awaitSubscribed() = awaitSubscriberCount { it > 0 }

        fun awaitUnsubscribed(): Boolean = runCatching { awaitSubscriberCount { it == 0 } }.isSuccess

        private fun awaitSubscriberCount(accept: (Int) -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (!accept(changes.subscriptionCount.value)) {
                check(System.nanoTime() < deadline) { "the change flow subscriber count never settled" }
                Thread.sleep(5L)
            }
        }
    }

    /** Delivers [settings], then fails with an IOException on [breakStore] and never delivers again. */
    private class BreaksAfterFirstValueInput(private val settings: Settings) : AppRuleSettingsInput {
        private val broken = CompletableDeferred<Unit>()
        private val retried = CountDownLatch(1)
        private val collects = AtomicInteger()

        override val updates: Flow<Settings> = flow {
            if (collects.incrementAndGet() > 1) {
                retried.countDown()
                awaitCancellation()
            }
            emit(settings)
            broken.await()
            throw IOException("store unreadable")
        }

        override suspend fun readCurrent(): Settings = settings

        fun breakStore() {
            broken.complete(Unit)
        }

        fun awaitRetry() = check(retried.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the read was never retried" }
    }

    /**
     * The main looper, except that [holdNextPost] keeps the next post instead of queueing it.
     * [removeAll] reaches only what main still holds, as in production, so a kept task survives
     * destroy and runs only when the test says.
     */
    private class HoldingOwnerPost : OwnerPost {
        private val main = MainHandlerOwnerPost()
        private val holding = AtomicBoolean(false)
        private val held = LinkedBlockingQueue<Runnable>()

        fun holdNextPost() = holding.set(true)

        fun awaitHeld(): Runnable =
            checkNotNull(held.poll(WAIT_MS, TimeUnit.MILLISECONDS)) { "no task was posted to the owner" }

        override fun post(task: Runnable) {
            if (holding.compareAndSet(true, false)) held.add(task) else main.post(task)
        }

        override fun postDelayed(task: Runnable, delayMs: Long): Boolean = main.postDelayed(task, delayMs)

        override fun remove(task: Runnable) = main.remove(task)

        override fun isOwnerThread(): Boolean = main.isOwnerThread()

        override fun removeAll() = main.removeAll()
    }

    private class RecordingEffects : AppRuleEffects {
        val homeCount = AtomicInteger()
        val guardianStarts = AtomicInteger()
        val notices = CopyOnWriteArrayList<Boolean>()

        @Volatile var noticeFailure: RuntimeException? = null

        override fun setRulesOffNotice(shown: Boolean) {
            notices += shown
            noticeFailure?.let { throw it }
        }

        override fun pressHome() {
            homeCount.incrementAndGet()
        }

        override fun startActivity(intent: android.content.Intent) {
            guardianStarts.incrementAndGet()
        }
    }

    /** One spent session of [DENIED] today, so its one minute allowance is gone. */
    private class SpentSessions(now: Long) : CurrentUseDaySessionRepository {
        private val sessions = listOf(
            ForegroundSession(
                id = 1L,
                useDayId = "",
                packageName = DENIED,
                startedAtMs = now - 120_000L,
                endedAtMs = now - 30_000L
            )
        )

        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long) = 2L
        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> =
            sessions.map { it.copy(useDayId = useDayId) }
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = sessions.map {
            it.copy(useDayId = useDayId, useDayGenerationStartedAtMs = generationStartedAtMs)
        }
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    /** Each call of setup that reaches the deps factory takes the next input. */
    private class Fixture(
        val inputs: List<GatedInput>,
        private val essential: AtomicReference<Set<String>> = AtomicReference(emptySet()),
        private val ownerPost: OwnerPost = MainHandlerOwnerPost(),
        private val essentialReader: () -> Set<String> = { essential.get() },
        /** Replaces [inputs] for a test whose store is not a [GatedInput]. */
        private val otherInput: AppRuleSettingsInput? = null,
        /** When set, the blocker's elapsed clock is the uptime clock plus this much sleep. */
        sleptMs: Long? = null
    ) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val service = RecordingService().also {
            it.attach(instrumentation.targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        private val setups = AtomicInteger()
        val factoryCalls: Int get() = setups.get()

        @Volatile var front: String? = null
        /** Set when the window list disagrees with [front], as on devices that omit the app in front. */
        @Volatile var listed: Set<String>? = null
        /** How many of the next looks without an event cannot read the app in front. */
        val unreadableRereads = AtomicInteger()
        @Volatile var display = DisplayState.UNLOCKED
        val kinds = CopyOnWriteArrayList<ObservationKind>()
        val windows = RecordingBlockOverlayWindows()
        val effects = RecordingEffects()
        val readyCount = AtomicInteger()
        val schedulers = CopyOnWriteArrayList<FakeWakeScheduler>()
        val publications = CopyOnWriteArrayList<LiveRuleNotificationModel>()
        val blocker: AppRuleBlocker

        init {
            val now = System.currentTimeMillis()
            val source = DeterministicForegroundObservationSource { trigger ->
                val unreadable = trigger.kind != ObservationKind.REAL_EVENT &&
                    unreadableRereads.getAndUpdate { maxOf(0, it - 1) } > 0
                facts(trigger, front.takeUnless { unreadable }, display, listed ?: setOfNotNull(front))
                    .also { kinds += trigger.kind }
            }
            blocker = AppRuleBlocker(
                depsFactory = { host, context ->
                    DefaultAppRuleDepsFactory.create(host, context).copy(
                        settingsInput = setups.getAndIncrement().let { otherInput ?: inputs[it] },
                        sessionRepository = SpentSessions(now),
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(DENIED, ALLOWED) },
                            essentialReader = essentialReader
                        ),
                        foregroundObservationSource = source,
                        effects = effects,
                        newWakeScheduler = { FakeWakeScheduler().also { schedulers += it } },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                },
                ownerPost = ownerPost
            ).apply {
                notificationPublicationObserver = { publications += it }
                screenInteractiveProvider = { display != DisplayState.SCREEN_OFF }
                keyguardLockedProvider = { display == DisplayState.KEYGUARD }
                if (sleptMs != null) {
                    elapsedRealtimeMsProvider = { SystemClock.uptimeMillis() + sleptMs }
                }
            }
        }

        /**
         * Like the service: on main, and without waiting for the first settings. [onReady] runs
         * on main after the ready count was raised, as the service's callback does.
         */
        fun setup(onReady: () -> Unit = {}) {
            instrumentation.runOnMainSync {
                blocker.setup(service, onReady = {
                    readyCount.incrementAndGet()
                    onReady()
                })
            }
        }

        fun runOnMain(task: Runnable) = instrumentation.runOnMainSync { task.run() }

        fun setupReceivers() = instrumentation.runOnMainSync { blocker.setupReceivers() }

        fun sendRefreshBroadcast() {
            val context = instrumentation.targetContext
            context.sendBroadcast(
                android.content.Intent(AppRuleBlocker.INTENT_ACTION_REFRESH_APP_RULES)
                    .setPackage(context.packageName)
            )
        }

        fun turnScreenOff() {
            display = DisplayState.SCREEN_OFF
            service.deliverScreenOff()
        }

        /** The screen wakes on the lock screen, which is gone right after. USER_PRESENT does not come. */
        fun wakeAndUnlockWithoutUserPresent() {
            display = DisplayState.KEYGUARD
            service.deliverScreenOn()
            display = DisplayState.UNLOCKED
        }

        fun deliverUserPresent() = service.deliverUserPresent()

        fun awaitCovered(packageName: String) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (!windows.isCovered(packageName) && System.nanoTime() < deadline) Thread.sleep(10L)
            assertTrue("$packageName was never covered", windows.isCovered(packageName))
        }

        fun destroy() = instrumentation.runOnMainSync { blocker.onDestroy() }

        /** [eventTimeMs] is on the uptime clock, as the framework stamps it. 0 leaves it unset. */
        fun sendWindowEvent(packageName: String, eventTimeMs: Long = 0L) {
            instrumentation.runOnMainSync {
                val event = AccessibilityFrameworkTestObjects.createEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                )
                try {
                    event.packageName = packageName
                    event.eventTime = eventTimeMs
                    blocker.doAppRuleCheck(event)
                } finally {
                    AccessibilityFrameworkTestObjects.releaseEvent(event)
                }
            }
        }

        /** The ready callback ran. A blocker the callback destroyed is never [AppRuleBlocker.isReady]. */
        fun awaitReadyCallback() {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (readyCount.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10L)
            assertTrue("the ready callback never ran", readyCount.get() > 0)
        }

        fun awaitPublication() {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (publications.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10L)
            assertTrue("no notification was published", publications.isNotEmpty())
        }

        val curboxPackage: String get() = service.packageName

        /** Waits for [count] looks without an event since [kinds] was cleared. */
        fun awaitRereads(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (kinds.count { it != ObservationKind.REAL_EVENT } < count && System.nanoTime() < deadline) Thread.sleep(10L)
            assertTrue("the screen was read fewer than $count times", kinds.count { it != ObservationKind.REAL_EVENT } >= count)
        }

        fun awaitGuardianStart() {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (effects.guardianStarts.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10L)
            assertTrue("the guardian screen was never started", effects.guardianStarts.get() > 0)
        }

        fun awaitHome() {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (effects.homeCount.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10L)
            assertTrue("Home was never sent", effects.homeCount.get() > 0)
        }

        override fun close() {
            inputs.forEach { it.release() }
            instrumentation.runOnMainSync { blocker.onDestroy() }
        }
    }

    private companion object {
        const val DENIED = "com.example.denied"
        const val ALLOWED = "com.example.allowed"
        const val GROUP = "denied-group"
        const val HOME = "com.example.home"
        const val COVER_LEFT_BEHIND_MS = 5_000L
        const val SLOW_VERDICT_MS = 1_500L
        const val WAIT_MS = 10_000L
        const val LATE_POST_MS = 300L
        /** Three rereads end within 1.5 seconds. The rest is room for a slow device. */
        const val ALL_REREADS_MS = 2_500L
        const val SECOND_RETRY_WAIT_MS = 2_500L

        fun deniedSettings() = Settings(
            appRuleSnapshot = AppRuleSnapshot(
                appGroups = listOf(
                    AppRuleAppGroup(id = GROUP, name = "Denied", selectedPackages = listOf(DENIED))
                ),
                appRules = listOf(
                    AppRule(
                        id = "denied-rule",
                        name = "Denied rule",
                        weekdays = (0..6).toSet(),
                        startMinute = 0,
                        endMinute = 0,
                        scope = AppRuleScope.forGroup(GROUP),
                        allowedMinutes = 1L
                    )
                )
            )
        )

        fun facts(
            trigger: ObservationTrigger,
            front: String?,
            display: DisplayState,
            listed: Set<String>?
        ): ForegroundFacts {
            val wallMs = trigger.requestedAtWallMs
            val elapsedMs = trigger.requestedAtElapsedMs
            val eventPackage = trigger.eventPackage.takeIf { trigger.kind == ObservationKind.REAL_EVENT }
            val readState = if (front == null) ForegroundReadState.EMPTY else ForegroundReadState.AVAILABLE
            val listedPackages = listed ?: setOfNotNull(front)
            return ForegroundFacts(
                capturedAtWallMs = wallMs,
                capturedAtElapsedMs = elapsedMs,
                signal = SignalFact(
                    kind = trigger.kind,
                    eventPackage = eventPackage,
                    eventWallMs = eventPackage?.let { wallMs },
                    // As the production source does: the event's own time when it has one.
                    eventElapsedMs = eventPackage?.let { trigger.eventElapsedMs ?: elapsedMs }
                ),
                activeRoot = ActiveRootFact(packageName = front, readState = readState),
                applicationWindows = ApplicationWindowsFact(
                    packages = listedPackages,
                    readState = if (listedPackages.isEmpty()) ForegroundReadState.EMPTY
                    else ForegroundReadState.AVAILABLE
                ),
                displayState = display
            )
        }
    }
}
