package neth.iecal.curbox.blockers

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleRestConfig
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.AtomicRestCycleStore
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * A result that a decision worker posted before it was replaced changes nothing when it arrives.
 * The connection stays the same and stays ready, so only the worker's identity can refuse it.
 *
 * The worker dies the way it can in production: the session store cancels one write. The next
 * event then makes the blocker start a new worker. The second test
 * holds the same post and sends the same events without the death, and must see the effect.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerReplacedWorkerOutcomeTest {
    @Test
    fun aRestBoundaryOfAReplacedWorkerSetsNoWake() {
        Fixture().use { fixture ->
            val (held, staleDueMs) = fixture.holdRestBoundary(killWorker = true)
            // Later than the first event, so the new worker's boundary is not the old one.
            fixture.advance(20_000L)
            fixture.open(OTHER)
            assertFalse("the wake was set before the post ran", staleDueMs in fixture.wakeTimes())

            fixture.run(held)

            assertFalse("a replaced worker set a wake", staleDueMs in fixture.wakeTimes())
        }
    }

    @Test
    fun aHeldRestBoundarySetsItsWakeWhileItsWorkerLives() {
        Fixture().use { fixture ->
            val (held, dueMs) = fixture.holdRestBoundary(killWorker = false)
            fixture.advance(20_000L)
            fixture.open(OTHER)
            assertFalse("the wake was set before the post ran", dueMs in fixture.wakeTimes())

            fixture.run(held)

            assertTrue("no wake for the rest boundary", dueMs in fixture.wakeTimes())
        }
    }

    /** Writes succeed until [cancelNextStart] is set. The next new session then cancels. */
    private class CancellingSessions : CurrentUseDaySessionRepository {
        val cancelNextStart = AtomicBoolean()

        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long): Long {
            if (cancelNextStart.compareAndSet(true, false)) {
                throw CancellationException("the session store cancelled a write")
            }
            return 1L
        }

        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> = emptyList()
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = emptyList()
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    /** Delivers the rest rule once and then stays subscribed, so no second value ever arrives. */
    private class RestRuleInput : AppRuleSettingsInput {
        private val settings = Settings(
            appRuleSnapshot = AppRuleSnapshot(
                appGroups = listOf(AppRuleAppGroup(id = GROUP, name = "Rest", selectedPackages = listOf(TARGET))),
                appRules = listOf(
                    AppRule(
                        id = "rest-rule",
                        name = "Rest rule",
                        scope = AppRuleScope.forGroup(GROUP),
                        guardianExtraTimeAllowed = false,
                        restConfig = AppRuleRestConfig(1L, 2L, 1L)
                    )
                )
            )
        )

        override val updates: Flow<Settings> = flow {
            emit(settings)
            awaitCancellation()
        }

        override suspend fun readCurrent(): Settings = settings
    }

    private object NoEffects : AppRuleEffects {
        override fun pressHome() = Unit
        override fun startActivity(intent: android.content.Intent) = Unit
    }

    private class Fixture : AutoCloseable {
        private val service = RecordingService().also {
            it.attach(InstrumentationRegistry.getInstrumentation().targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        private val restDirectory = File(service.cacheDir, "replaced-worker-${System.nanoTime()}").apply { mkdirs() }
        private val wakes = FakeWakeScheduler(
            // Noon, so no use day boundary falls inside a test.
            initialWallClockMs = LocalDate.now().atTime(12, 0)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        )
        private val sessions = CancellingSessions()
        // No real timer may replace the worker or read the screen between the steps of a test.
        private val ownerPost = HoldingOwnerPost().apply { freezeDelayedPosts = true }
        private val input = RestRuleInput()
        @Volatile private var front: String? = null
        private val blocker = AppRuleBlocker(
            depsFactory = { host, context ->
                DefaultAppRuleDepsFactory.create(host, context).copy(
                    settingsInput = input,
                    sessionRepository = sessions,
                    // Never reads or writes the device's settings, and stores no settlement, so
                    // no plugin work starts.
                    rolloverCoordinator = AppRuleRolloverCoordinator(
                        sessionRepository = sessions,
                        readSettings = { input.readCurrent() },
                        writeRolloverState = { _, _ -> false }
                    ),
                    packageScopeReader = AppRulePackageScopeReader(
                        launchableReader = { setOf(TARGET, OTHER) },
                        essentialReader = { emptySet() }
                    ),
                    foregroundObservationSource = DeterministicForegroundObservationSource { trigger ->
                        facts(trigger.requestedAtWallMs, trigger.requestedAtElapsedMs, trigger.kind, front)
                    },
                    effects = NoEffects,
                    newWakeScheduler = { wakes },
                    newBlockOverlayWindows = { _, _, _ -> RecordingBlockOverlayWindows() }
                )
            },
            ownerPost = ownerPost
        ).apply {
            restCycleStoreProvider = { AtomicRestCycleStore(restDirectory) }
            wallClockMsProvider = { wakes.currentWallClockMs }
            elapsedRealtimeMsProvider = { wakes.currentElapsedRealtimeMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }

        init {
            onMain { blocker.setup(service) }
            wakes.deliverWakesOnMain(blocker)
            awaitReady(blocker)
        }

        /**
         * Opens the target app and keeps the post of its rest boundary. With [killWorker] the
         * same event also ends the worker, after that post was made. Returns the post and the
         * wake time it carries.
         */
        fun holdRestBoundary(killWorker: Boolean): Pair<Runnable, Long> {
            val dueMs = AtomicReference<Long?>()
            holdNextOutcome { outcome ->
                val due = (outcome as? DecisionOutcome.RestBoundaryReady)?.dueAtWallMs
                if (due != null) dueMs.set(due)
                due != null
            }
            openTarget(killWorker)
            return ownerPost.awaitHeld() to checkNotNull(dueMs.get())
        }

        private fun openTarget(killWorker: Boolean) {
            sessions.cancelNextStart.set(killWorker)
            open(TARGET)
            assertFalse("the worker was not cancelled", sessions.cancelNextStart.get())
        }

        fun open(packageName: String) {
            sendEvent(packageName)
            awaitQuiescent(blocker)
        }

        fun advance(millis: Long) = wakes.advanceWhenQuiescent(blocker, millis)

        fun run(held: Runnable) {
            onMain { held.run() }
            awaitQuiescent(blocker)
        }

        /** Every wake except the settlement one, whose retry can fall on the same moment. */
        fun wakeTimes(): List<Long> = onMain {
            wakes.scheduledKeys()
                .filter { it != AppRuleBlocker.SETTLEMENT_WAKE_KEY }
                .mapNotNull { wakes.getScheduled(it)?.dueAtWallClockMs }
        }

        private fun holdNextOutcome(matches: (DecisionOutcome) -> Boolean) {
            val armed = AtomicBoolean(true)
            blocker.decisionOutcomeSinkObserver = { outcome ->
                if (matches(outcome) && armed.compareAndSet(true, false)) {
                    ownerPost.holdNextPostOf(Thread.currentThread())
                }
            }
        }

        private fun sendEvent(packageName: String) {
            front = packageName
            val event = AccessibilityFrameworkTestObjects.createEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            )
            try {
                event.packageName = packageName
                onMain { blocker.doAppRuleCheck(event) }
            } finally {
                AccessibilityFrameworkTestObjects.releaseEvent(event)
            }
        }

        override fun close() {
            onMain { blocker.onDestroy() }
            restDirectory.deleteRecursively()
        }
    }

    private companion object {
        const val TARGET = "com.example.target"
        const val OTHER = "com.example.other"
        const val GROUP = "rest-group"

        fun facts(wallMs: Long, elapsedMs: Long, kind: ObservationKind, front: String?): ForegroundFacts {
            val eventPackage = front.takeIf { kind == ObservationKind.REAL_EVENT }
            val readState = if (front == null) ForegroundReadState.EMPTY else ForegroundReadState.AVAILABLE
            return ForegroundFacts(
                capturedAtWallMs = wallMs,
                capturedAtElapsedMs = elapsedMs,
                signal = SignalFact(
                    kind = kind,
                    eventPackage = eventPackage,
                    eventWallMs = eventPackage?.let { wallMs },
                    eventElapsedMs = eventPackage?.let { elapsedMs }
                ),
                activeRoot = ActiveRootFact(packageName = front, readState = readState),
                applicationWindows = ApplicationWindowsFact(
                    packages = setOfNotNull(front),
                    readState = readState
                ),
                displayState = DisplayState.UNLOCKED
            )
        }
    }
}
