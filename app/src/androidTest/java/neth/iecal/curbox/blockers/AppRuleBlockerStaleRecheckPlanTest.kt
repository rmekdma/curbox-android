package neth.iecal.curbox.blockers

import android.content.BroadcastReceiver
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleWakeScheduler
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * A recheck plan post that is already waiting on main when the world moves on registers no wake.
 *
 * The worker posts a plan for the foreground app. If a screen off or a new runtime publication
 * runs on main before that post, the plan was made for a screen or a rule set that is gone. A
 * wake it registered would fire for a boundary the new state never asked for. Each test holds the
 * plan post, makes one real entry point run first, and counts the wake registrations of the
 * target made while the held post runs. The pair test runs the same held post with nothing in
 * front of it, so a zero cannot come from a post that never ran.
 *
 * Counting starts after the trigger and ends in the same main task that runs the held post.
 * A newer update for the target, applied first, would refuse the held post on its source order
 * and hide the checks under test. So before the held post runs, each test checks that no update
 * for the target was delivered since the hold. The screen off result of the worker cannot come
 * back inside the one main task. A runtime publication does make a newer update for the target:
 * its request has no window facts, but the evidence module keeps the last real event of the
 * target and treats it as recent, so the worker evaluates the target again. That update is
 * posted after the publication, so the old plan post always runs first. The publication test
 * therefore runs the held post as the very next main task after the one that raised the
 * revision, queued at the front, before any worker result can arrive.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerStaleRecheckPlanTest {
    @Test
    fun aHeldRecheckPlanPostRegistersItsWakeWhenNothingChangedBeforeIt() {
        Fixture().use { fixture ->
            val held = fixture.connectAndHoldPlanPost()

            val registered = fixture.registrationsWhileRunning(held)

            assertTrue("the held recheck plan registered no wake", registered > 0)
        }
    }

    @Test
    fun recheckPlanPostPendingAtScreenOffRegistersNoWake() {
        Fixture().use { fixture ->
            val held = fixture.connectAndHoldPlanPost(withReceivers = true)
            val screenOff = fixture.screenReceiver()

            val registered = fixture.registrationsWhileRunning(held) {
                screenOff.onReceive(fixture.service, Intent(Intent.ACTION_SCREEN_OFF))
            }

            assertEquals("a plan made before screen off registered a wake", 0, registered)
        }
    }

    @Test
    fun recheckPlanPostPendingAtRuntimePublicationRegistersNoWake() {
        Fixture().use { fixture ->
            val held = fixture.connectAndHoldPlanPost()

            val registered = fixture.registrationsRightAfterPublication(held)

            assertEquals("a plan made for the old rules registered a wake", 0, registered)
        }
    }

    /** The settings a test pushes. A value is taken by the real collector, in order. */
    private class PushedSettings(initial: Settings) : AppRuleSettingsInput {
        private val values = MutableSharedFlow<Settings>(replay = 1, extraBufferCapacity = 16)

        init {
            check(values.tryEmit(initial))
        }

        override val updates: Flow<Settings> = values

        override suspend fun readCurrent(): Settings = values.replayCache.last()

        fun emit(settings: Settings): Boolean = values.tryEmit(settings)
    }

    private class NoEffects : AppRuleEffects {
        override fun pressHome() = Unit

        override fun startActivity(intent: Intent) = Unit
    }

    private class EmptySessions : CurrentUseDaySessionRepository {
        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long) = 1L
        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> = emptyList()
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = emptyList()
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    /**
     * A blocker connected through the production setup, so the first settings, the screen
     * receiver and every later runtime publication reach it the way they do in the app. Its
     * delayed visible checks are swallowed, so the only plan the worker makes is the one the
     * test's window event asks for.
     */
    private class Fixture : AutoCloseable {
        private val ownerPost = HoldingOwnerPost()
        private val input = PushedSettings(settings(allowedMinutes = 60L))
        private val registrations = AtomicInteger(0)
        private val afterPublication = AtomicReference<Runnable?>(null)
        private val deliveredPlans = AtomicInteger(0)
        val service = RecordingService().also {
            it.attach(InstrumentationRegistry.getInstrumentation().targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        private val blocker: AppRuleBlocker

        init {
            val delegate = FakeWakeScheduler()
            val countingScheduler = object : AppRuleWakeScheduler by delegate {
                override fun schedule(key: String, dueAtWallClockMs: Long, token: Long) {
                    if (key == TARGET) registrations.incrementAndGet()
                    delegate.schedule(key, dueAtWallClockMs, token)
                }
            }
            val windows = RecordingBlockOverlayWindows()
            val source = DeterministicForegroundObservationSource { trigger ->
                facts(trigger.requestedAtWallMs, trigger.requestedAtElapsedMs, trigger.kind)
            }
            blocker = AppRuleBlocker(
                depsFactory = { host, context ->
                    DefaultAppRuleDepsFactory.create(host, context).copy(
                        settingsInput = input,
                        sessionRepository = EmptySessions(),
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(TARGET) },
                            essentialReader = { emptySet() }
                        ),
                        foregroundObservationSource = source,
                        effects = NoEffects(),
                        newWakeScheduler = { countingScheduler },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                },
                ownerPost = ownerPost
            ).apply {
                screenInteractiveProvider = { true }
                keyguardLockedProvider = { false }
                visibleApplicationCheckPostDelayed = { _, _ -> true }
                visibleApplicationCheckRemoveCallbacks = {}
                runtimePublicationBeforeWorkerHandoff = {
                    // Still inside the main task that raised the revision. A task queued at the
                    // front runs right after it and before anything the worker posts later.
                    afterPublication.getAndSet(null)?.let {
                        Handler(Looper.getMainLooper()).postAtFrontOfQueue(it)
                    }
                }
                recheckPlanDeliveryObserver = { update ->
                    if (update.packageName == TARGET) deliveredPlans.incrementAndGet()
                }
            }
        }

        /** The screen receiver the blocker registered with the service on `setupReceivers`. */
        fun screenReceiver(): BroadcastReceiver =
            service.registeredReceivers
                .first { (_, filter) -> filter.hasAction(Intent.ACTION_SCREEN_OFF) }
                .first

        /**
         * Connects, sends one window event for the target, and returns the worker's plan post
         * for it, held on the owner queue. Every other post is settled before it returns.
         */
        fun connectAndHoldPlanPost(withReceivers: Boolean = false): Runnable {
            val armed = AtomicBoolean(true)
            blocker.decisionOutcomeSinkObserver = { outcome ->
                if (outcome is DecisionOutcome.RecheckPlanReady &&
                    outcome.update.packageName == TARGET &&
                    outcome.update.plan != null &&
                    armed.compareAndSet(true, false)
                ) {
                    // Runs on the worker right before its post, so that post is the held one.
                    ownerPost.holdNextPostOf(Thread.currentThread())
                }
            }
            onMain { blocker.setup(service) }
            awaitReady(blocker)
            if (withReceivers) onMain { blocker.setupReceivers() }
            sendWindowEvent()
            val held = ownerPost.awaitHeld()
            awaitQuiescent(blocker)
            return held
        }

        /**
         * Pushes a changed rule set through the real settings collector. The task that applies it
         * raises the revision and hands it to the worker. The next main task is [held], counted
         * like in [registrationsWhileRunning]. Waits for that task and rethrows what it threw,
         * because a throw on main would end the test process.
         */
        fun registrationsRightAfterPublication(held: Runnable): Int {
            val result = AtomicInteger(-1)
            val failure = AtomicReference<Throwable?>(null)
            val done = CountDownLatch(1)
            afterPublication.set(Runnable {
                try {
                    result.set(registrationsWhileRunningOnMain(held))
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    done.countDown()
                }
            })
            check(input.emit(settings(allowedMinutes = 30L))) { "settings were not accepted" }
            check(done.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the new settings were not applied" }
            failure.get()?.let { throw it }
            return result.get()
        }

        /**
         * Runs [beforeHeld] and then [held] in one main task, and returns the wakes the target
         * registered while [held] ran.
         */
        fun registrationsWhileRunning(held: Runnable, beforeHeld: () -> Unit = {}): Int = onMain {
            beforeHeld()
            registrationsWhileRunningOnMain(held)
        }

        private fun registrationsWhileRunningOnMain(held: Runnable): Int {
            check(deliveredPlans.get() == 0) {
                "an update for the target was applied before the held post, so its source order " +
                    "would refuse the held post instead of the checks under test"
            }
            val before = registrations.get()
            held.run()
            return registrations.get() - before
        }

        private fun sendWindowEvent() {
            val event = AccessibilityFrameworkTestObjects.createEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            )
            try {
                event.packageName = TARGET
                onMain { blocker.doAppRuleCheck(event) }
            } finally {
                AccessibilityFrameworkTestObjects.releaseEvent(event)
            }
        }

        override fun close() {
            onMain { blocker.onDestroy() }
        }
    }

    private companion object {
        const val TARGET = "com.example.target"
        const val GROUP = "target-group"
        const val WAIT_MS = 10_000L

        /** A rule that still has allowance, so a plan exists at any time of day. */
        fun settings(allowedMinutes: Long) = Settings(
            appRuleSnapshot = AppRuleSnapshot(
                appGroups = listOf(
                    AppRuleAppGroup(id = GROUP, name = "Target", selectedPackages = listOf(TARGET))
                ),
                appRules = listOf(
                    AppRule(
                        id = "target-rule",
                        name = "Target rule",
                        weekdays = (0..6).toSet(),
                        startMinute = 0,
                        endMinute = 0,
                        scope = AppRuleScope.forGroup(GROUP),
                        allowedMinutes = allowedMinutes
                    )
                )
            )
        )

        fun facts(
            wallMs: Long,
            elapsedMs: Long,
            kind: neth.iecal.curbox.domain.apprules.ObservationKind
        ): ForegroundFacts {
            val eventPackage = TARGET.takeIf {
                kind == neth.iecal.curbox.domain.apprules.ObservationKind.REAL_EVENT
            }
            return ForegroundFacts(
                capturedAtWallMs = wallMs,
                capturedAtElapsedMs = elapsedMs,
                signal = SignalFact(
                    kind = kind,
                    eventPackage = eventPackage,
                    eventWallMs = eventPackage?.let { wallMs },
                    eventElapsedMs = eventPackage?.let { elapsedMs }
                ),
                activeRoot = ActiveRootFact(
                    packageName = TARGET,
                    readState = ForegroundReadState.AVAILABLE
                ),
                applicationWindows = ApplicationWindowsFact(
                    packages = setOf(TARGET),
                    readState = ForegroundReadState.AVAILABLE
                ),
                displayState = DisplayState.UNLOCKED
            )
        }
    }
}
