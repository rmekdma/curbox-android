package neth.iecal.curbox.blockers

import neth.iecal.curbox.domain.apprules.sinceGeneration
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.AppRulesEvaluation
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AcceptedRuleRuntimeSnapshot
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.AtomicConnectionScopedSourceOrderSequencer
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionRequest
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.LifecycleGeneration
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.RecoveryOnlyStop
import neth.iecal.curbox.domain.apprules.RuntimePublication
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.RuntimeRevision
import neth.iecal.curbox.domain.apprules.SerializedDecisionWorker
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.domain.apprules.SourceOrderIdentity
import neth.iecal.curbox.domain.apprules.StopReason
import neth.iecal.curbox.domain.apprules.SubmissionResult
import neth.iecal.curbox.services.BaseBlockingService
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Deterministic AR010 regression for source-time runtime publication ordering. */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerRefreshOrderingRedTest {
    @Test
    fun eachPublicationTakesANewerRevisionAndAnUnchangedValueSupersedesAnInFlightEvaluationWithoutAWarning() = runBlocking {
        val initialSnapshot = snapshot(allowedMinutes = 1L, ruleName = "initial")
        val staleSnapshot = snapshot(allowedMinutes = 0L, ruleName = "stale")
        val latestSnapshot = snapshot(allowedMinutes = 10L, ruleName = "latest")
        val fixture = createProductionHandoffFixture(initialSnapshot)
        val blocker = fixture.blocker
        val snapshotCoordinator = fixture.snapshotCoordinator
        val lifecycleGeneration = getField(blocker, "lifecycleGeneration") as AtomicLong
        val recheckGeneration = getField(blocker, "recheckGeneration") as AtomicLong
        val timeline = fixture.timeline
        val visibleChecks = fixture.visibleChecks
        val postedChecks = fixture.postedChecks
        val releaseOldEvaluation = CompletableDeferred<Unit>()

        try {
            // The collector posts values in the order it receives them, and the owner applies
            // them in that order, so the later value is the one that stays applied.
            timeline += "stale settings value arrives first"
            assertTrue(
                "the stale settings value was not accepted",
                publish(
                    fixture = fixture,
                    source = "stale settings value",
                    settings = Settings(appRuleSnapshot = staleSnapshot)
                )
            )
            val staleRevision = hostRuntimeRevision(blocker)
            timeline += "latest settings value arrives after it"
            assertTrue(
                "the latest settings value was not accepted",
                publish(
                    fixture = fixture,
                    source = "latest settings value",
                    settings = Settings(appRuleSnapshot = latestSnapshot)
                )
            )
            val latestRevision = hostRuntimeRevision(blocker)
            assertTrue(
                "the owner must take a higher revision for the later value",
                latestRevision.value > staleRevision.value
            )
            val finalSnapshot = snapshotCoordinator.snapshot()
            val generationAfterLatestRefresh = recheckGeneration.get()
            val finalGeneration = generationAfterLatestRefresh
            timeline += "latest value applied generation=$finalGeneration"

            // Each publication posted its own visible check. The stale value's check belongs to an
            // older generation and does nothing, so one evaluation follows.
            assertEquals(2, postedChecks.size)
            postedChecks.runAll()
            assertTrue(
                "visible reconciliation did not reach the worker outcome",
                awaitCondition { visibleChecks.size == 1 }
            )
            val acceptedRuntime = acceptedRuntime(blocker)
            assertEquals(latestRevision, acceptedRuntime.runtimeRevision)
            assertEquals(
                1L,
                getField(getField(blocker, "decisionWorker")!!, "currentLifecycleGeneration")
            )
            timeline += "visible reconciliation allowed=" +
                visibleChecks.singleOrNull()?.isAllowed +
                " warningActivities=${fixture.covers.size}"

            val failures = mutableListOf<String>()
            if (finalSnapshot != latestSnapshot.normalized()) {
                failures += "final snapshot regressed to ${snapshotLabel(finalSnapshot)}"
            }
            if (finalGeneration != generationAfterLatestRefresh) {
                failures += "final generation $finalGeneration differs from latest generation " +
                    generationAfterLatestRefresh
            }
            if (lifecycleGeneration.get() != 1L) {
                failures += "lifecycle generation changed to ${lifecycleGeneration.get()}"
            }
            if (visibleChecks.size != 1) {
                failures += "expected one visible check, observed ${visibleChecks.size}"
            }
            if (visibleChecks.singleOrNull()?.isAllowed != true) {
                failures += "visible reconciliation used stale denial instead of latest allow"
            }
            if (fixture.covers.isNotEmpty()) {
                failures += "visible user outcome launched ${fixture.covers.size} " +
                    "warning activity instead of allowing the latest snapshot"
            }

            if (failures.isNotEmpty()) {
                throw AssertionError(
                    "AR010 deterministic interleaving reproduced:\n" +
                        failures.joinToString(separator = "\n") { "- $it" } +
                        "\nforced timeline:\n" +
                        timeline.joinToString(separator = "\n") { "- $it" }
                )
            }

            visibleChecks.clear()
            val oldEvaluationStarted = CompletableDeferred<Unit>()
            val blockFirstEvaluation = AtomicBoolean(true)
            val acceptReplacementEvaluation = AtomicBoolean(false)
            val oldEvaluationRevision = AtomicReference<RuntimeRevision?>(null)
            val currentEvaluationOutcomes = AtomicInteger(0)
            val observerCalls = AtomicInteger(0)
            val oldOutcomeReleased = AtomicBoolean(false)
            // This runs on the worker before the outcome is posted to main, so holding the
            // old evaluation here leaves main free for the publication below.
            blocker.decisionOutcomeSinkObserver = { outcome ->
                if (outcome is DecisionOutcome.EvaluationReady) {
                    if (blockFirstEvaluation.compareAndSet(true, false)) {
                        oldEvaluationRevision.set(outcome.accepted.runtimeRevision)
                        oldEvaluationStarted.complete(Unit)
                        runBlocking { releaseOldEvaluation.await() }
                        oldOutcomeReleased.set(true)
                    } else {
                        currentEvaluationOutcomes.incrementAndGet()
                    }
                }
            }
            blocker.evaluationResultObserver = { evaluation ->
                observerCalls.incrementAndGet()
                timeline += "visible evaluation callback allowed=${evaluation.isAllowed} " +
                    "latest=${getField(blocker, "latestRuntimeRevision")} " +
                    "worker=${acceptedRuntime(blocker).runtimeRevision}"
                if (acceptReplacementEvaluation.get()) {
                    visibleChecks += evaluation
                }
            }
            onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }
            assertTrue(
                "old visible evaluation did not enter the deterministic interleaving",
                awaitCondition { oldEvaluationStarted.isCompleted }
            )

            val noOpAccepted = publish(
                fixture = fixture,
                source = "unrelated settings emission",
                settings = Settings(appRuleSnapshot = latestSnapshot)
            )
            val noOpRevision = hostRuntimeRevision(blocker)
            assertTrue("the no-op settings emission was not accepted", noOpAccepted)
            assertTrue(
                "an unchanged value must still take a higher revision",
                noOpRevision.value > latestRevision.value
            )
            assertEquals(
                "the held evaluation must be the one from the older revision",
                latestRevision,
                oldEvaluationRevision.get()
            )
            assertEquals("the publication must post a visible check", 1, postedChecks.size)
            timeline += "replacement visible reconciliation posted"
            releaseOldEvaluation.complete(Unit)
            timeline += "old visible evaluation released"
            // The worker posts the old outcome right after it is released. Waiting for main to
            // pass a marker after that post means a late delivery of it would already show in
            // the calls. The remaining gap is narrow and can only miss a failure, never invent one.
            assertTrue(
                "the old evaluation was not released",
                awaitCondition { oldOutcomeReleased.get() }
            )
            onMain { }
            val callsAfterOldOutcome = observerCalls.get()
            assertTrue(
                "the old evaluation reached the observer after a newer revision was applied: " +
                    "calls=$callsAfterOldOutcome, current=${currentEvaluationOutcomes.get()}, " +
                    "timeline=$timeline",
                callsAfterOldOutcome <= currentEvaluationOutcomes.get()
            )
            assertTrue(
                "the no-op runtime publication did not reach the serialized worker: " +
                    "timeline=$timeline",
                awaitCondition {
                    acceptedRuntime(blocker).runtimeRevision == noOpRevision
                }
            )
            acceptReplacementEvaluation.set(true)
            postedChecks.runAll()

            assertTrue(
                "accepted no-op revision lost the visible replacement evaluation: " +
                    "observed=${visibleChecks.size}, activities=${fixture.covers.size}, " +
                    "timeline=$timeline",
                awaitCondition { visibleChecks.size == 1 }
            )
            assertEquals(noOpRevision, acceptedRuntime(blocker).runtimeRevision)
            assertEquals(
                1L,
                getField(getField(blocker, "decisionWorker")!!, "currentLifecycleGeneration")
            )
            assertTrue(
                "the replacement visible evaluation must use the unchanged allow result",
                visibleChecks.single().isAllowed
            )
            assertEquals(latestSnapshot.normalized(), snapshotCoordinator.snapshot())
            assertEquals(generationAfterLatestRefresh, recheckGeneration.get())
            assertEquals(
                latestSnapshot.normalized(),
                acceptedRuntime(blocker).runtime.snapshot
            )
            assertTrue(
                "a no-op superseding revision must not show a warning",
                fixture.covers.isEmpty()
            )
        } finally {
            releaseOldEvaluation.complete(Unit)
            onMain { blocker.onDestroy() }
        }
    }

    @Test
    fun replacementWorkerInheritsPublishedRuntimeAndPublishesItsEvaluation() = runBlocking {
        val initialSnapshot = snapshot(allowedMinutes = 0L, ruleName = "initial")
        val publishedSnapshot = snapshot(allowedMinutes = 10L, ruleName = "published")
        val fixture = createProductionHandoffFixture(initialSnapshot)
        try {
            stopWorker(fixture.blocker)

            publish(
                fixture = fixture,
                source = "publication N after worker rejection",
                settings = Settings(appRuleSnapshot = publishedSnapshot)
            )
            // The visible check that the publication posted. Running it here shows the worker
            // handoff and the visible result without relying on a Handler timing window.
            fixture.postedChecks.runAll()
            assertTrue(
                "replacement did not publish an evaluation: timeline=${fixture.timeline}",
                awaitCondition { fixture.visibleChecks.size == 1 }
            )
            awaitQuiescent(fixture.blocker)

            // The initial snapshot allows 0 minutes, so a replacement that did not inherit the
            // published runtime would deny and cover the target.
            assertTrue(
                "the replacement evaluated the initial snapshot instead of the published one",
                fixture.visibleChecks.single().isAllowed
            )
            assertTrue(
                "an allowed target must not be covered: ${fixture.covers}",
                fixture.covers.isEmpty()
            )

            // Pair: the same fixture covers the target when the published runtime denies it.
            publish(
                fixture = fixture,
                source = "publication N+1 denies",
                settings = Settings(appRuleSnapshot = initialSnapshot)
            )
            fixture.postedChecks.runAll()
            assertTrue(
                "the denying publication was not evaluated: timeline=${fixture.timeline}",
                awaitCondition { fixture.visibleChecks.size == 2 }
            )
            awaitQuiescent(fixture.blocker)
            assertFalse(fixture.visibleChecks.last().isAllowed)
            assertTrue(
                "a denied target must be covered: ${fixture.covers}",
                TARGET_PACKAGE in fixture.covers
            )
        } finally {
            onMain { fixture.blocker.onDestroy() }
        }
    }

    @Test
    fun olderRuntimePublicationSentToTheWorkerCannotRollbackSameGenerationReplacement() = runBlocking {
        val initialSnapshot = snapshot(allowedMinutes = 1L, ruleName = "initial")
        val staleSnapshot = snapshot(allowedMinutes = 0L, ruleName = "revision1")
        val latestSnapshot = snapshot(allowedMinutes = 10L, ruleName = "revision2")
        val fixture = createProductionHandoffFixture(initialSnapshot)
        try {
            // Revision 1 is applied first, then revision 2. Only the worker can still see an
            // older one afterwards, so that is where it is sent below.
            assertTrue(
                publish(
                    fixture = fixture,
                    source = "revision 1",
                    settings = Settings(appRuleSnapshot = staleSnapshot)
                )
            )
            val revision1 = hostRuntimeRevision(fixture.blocker)
            assertTrue(
                publish(
                    fixture = fixture,
                    source = "revision 2",
                    settings = Settings(appRuleSnapshot = latestSnapshot)
                )
            )
            val revision2 = hostRuntimeRevision(fixture.blocker)
            assertTrue(revision1.value < revision2.value)
            // Both values changed the snapshot, so each advanced the generation. Only what
            // happens after revision 2 is under test.
            val generationAfterRevision2 =
                (getField(fixture.blocker, "recheckGeneration") as AtomicLong).get()
            fixture.postedChecks.runAll()
            val revision2Published = awaitCondition {
                acceptedRuntime(fixture.blocker).runtimeRevision == revision2 &&
                    fixture.visibleChecks.size == 1
            }
            assertTrue(
                "revision 2 did not publish its allow evaluation: " +
                    "host=${hostRuntimeRevision(fixture.blocker)}, " +
                    "worker=${acceptedRuntime(fixture.blocker).runtimeRevision}, " +
                    "visible=${fixture.visibleChecks.size}, timeline=${fixture.timeline}",
                revision2Published
            )
            assertTrue(fixture.visibleChecks.single().isAllowed)

            // Force same-generation recovery through the real foreground handoff path.
            stopWorker(fixture.blocker)
            val replacementRequest = foregroundRequest(
                sourceOrderIdentity = fixture.sourceOrderSequencer.nextSourceOrderIdentity(),
                lifecycleGeneration = LifecycleGeneration(1L)
            )
            val replacementSubmission = onMain {
                invokePrivateResult(
                    fixture.blocker,
                    "submitDecisionRequest",
                    replacementRequest,
                    1L,
                    "foreground decision"
                ) as SubmissionResult
            }
            assertEquals(SubmissionResult.ACCEPTED, replacementSubmission)
            assertTrue(
                "replacement did not retain revision 2",
                awaitCondition {
                    acceptedRuntime(fixture.blocker).runtimeRevision == revision2
                }
            )
            assertTrue(
                "replacement changed the visible allow result",
                awaitCondition { fixture.visibleChecks.size == 2 }
            )

            // Send the older revision through the production decision handoff after
            // replacement. The worker must retain revision 2 and drop revision 1 before the
            // following fresh request is allowed to evaluate.
            val staleRuntime = acceptedRuntime(fixture.blocker).runtime.copy(
                snapshot = staleSnapshot.normalized()
            )
            val staleWorkerSubmission = onMain {
                invokePrivateResult(
                    fixture.blocker,
                    "submitDecisionRequest",
                    foregroundRequest(
                        sourceOrderIdentity = fixture.sourceOrderSequencer.nextSourceOrderIdentity(),
                        lifecycleGeneration = LifecycleGeneration(1L),
                        runtimePublication = RuntimePublication(
                            runtimeRevision = revision1,
                            candidateRuntime = staleRuntime
                        )
                    ),
                    1L,
                    "delayed revision 1 worker handoff"
                ) as SubmissionResult
            }
            assertEquals(SubmissionResult.ACCEPTED, staleWorkerSubmission)
            val freshWorkerSubmission = onMain {
                invokePrivateResult(
                    fixture.blocker,
                    "submitDecisionRequest",
                    foregroundRequest(
                        sourceOrderIdentity = fixture.sourceOrderSequencer.nextSourceOrderIdentity(),
                        lifecycleGeneration = LifecycleGeneration(1L)
                    ),
                    1L,
                    "post-stale foreground decision"
                ) as SubmissionResult
            }
            assertEquals(SubmissionResult.ACCEPTED, freshWorkerSubmission)
            assertTrue(
                "the worker did not drain the delayed revision before the fresh request",
                awaitCondition { fixture.visibleChecks.size == 3 }
            )

            val acceptedRuntime = acceptedRuntime(fixture.blocker)
            val finalSnapshot = (getField(fixture.blocker, "snapshot") as AppRuleSnapshotCoordinator)
                .snapshot()
            val finalGeneration = (getField(fixture.blocker, "recheckGeneration") as AtomicLong).get()
            val hostRevision = hostRuntimeRevision(fixture.blocker)
            val failures = mutableListOf<String>()
            if (hostRevision != revision2) {
                failures += "host accepted stale revision ${hostRevision.value}"
            }
            if (acceptedRuntime.runtimeRevision != revision2) {
                failures += "worker rolled back to ${acceptedRuntime.runtimeRevision.value}"
            }
            if (acceptedRuntime.runtime.snapshot != latestSnapshot.normalized()) {
                failures += "worker snapshot rolled back to ${snapshotLabel(acceptedRuntime.runtime.snapshot)}"
            }
            if (finalSnapshot != latestSnapshot.normalized()) {
                failures += "host snapshot rolled back to ${snapshotLabel(finalSnapshot)}"
            }
            if (finalGeneration != generationAfterRevision2) {
                failures += "host recheck generation moved from $generationAfterRevision2 to $finalGeneration"
            }
            val replacementWorker = getField(fixture.blocker, "decisionWorker") as SerializedDecisionWorker
            if ((getField(replacementWorker, "currentLifecycleGeneration") as Number).toLong() != 1L) {
                failures += "worker lifecycle generation was not 1"
            }
            if (fixture.visibleChecks.size != 3 || fixture.visibleChecks.any { !it.isAllowed }) {
                failures += "visible results were ${fixture.visibleChecks.map { it.isAllowed }}"
            }
            if (fixture.covers.isNotEmpty()) {
                failures += "stale revision launched ${fixture.covers.size} warning activities"
            }
            if (failures.isNotEmpty()) {
                throw AssertionError(
                    "production handoff B failed:\n" +
                        failures.joinToString(separator = "\n") { "- $it" } +
                        "\ntimeline:\n" +
                        fixture.timeline.joinToString(separator = "\n") { "- $it" }
                )
            }
        } finally {
            onMain { fixture.blocker.onDestroy() }
        }
    }

    /**
     * Delivers [settings] through the real collector, the way the settings flow does, and returns
     * once the owner applied them: the host revision rose and the main task that took it is done.
     * False when no publication was accepted in time.
     */
    private fun publish(
        fixture: ProductionHandoffFixture,
        source: String,
        settings: Settings
    ): Boolean {
        val before = hostRuntimeRevision(fixture.blocker)
        fixture.timeline += "$source emitted"
        check(fixture.input.emit(settings)) { "the settings flow did not take $source" }
        val accepted = awaitCondition { hostRuntimeRevision(fixture.blocker).value > before.value }
        // The revision is taken in the middle of the owner task. A marker behind it means the
        // rest of the publication, including its visible check post, has run.
        onMain { }
        fixture.timeline += "$source applied accepted=$accepted " +
            "revision=${hostRuntimeRevision(fixture.blocker).value}"
        return accepted
    }

    private fun acceptedRuntime(blocker: AppRuleBlocker): AcceptedRuleRuntimeSnapshot {
        val worker = getField(blocker, "decisionWorker")
            ?: error("runtime publication did not create a decision worker")
        return getField(worker, "currentAcceptedRuntime") as AcceptedRuleRuntimeSnapshot
    }

    private fun hostRuntimeRevision(blocker: AppRuleBlocker): RuntimeRevision =
        RuntimeRevision((getField(blocker, "latestRuntimeRevision") as Number).toLong())

    private class ProductionHandoffFixture(
        val blocker: AppRuleBlocker,
        val service: RecordingService,
        val snapshotCoordinator: AppRuleSnapshotCoordinator,
        val input: PushedSettings,
        val windows: RecordingBlockOverlayWindows,
        val sourceOrderSequencer: AtomicConnectionScopedSourceOrderSequencer,
        val visibleChecks: CopyOnWriteArrayList<AppRulesEvaluation>,
        val postedChecks: HeldVisibleChecks,
        val timeline: CopyOnWriteArrayList<String>
    ) {
        /** Apps the block overlay covered, one entry per cover. */
        val covers: List<String> get() = windows.shown
    }

    /** The settings flow of a test. [emit] is a value the collector takes in order. */
    private class PushedSettings(initial: Settings) : AppRuleSettingsInput {
        private val values = MutableSharedFlow<Settings>(replay = 1, extraBufferCapacity = 16)

        init {
            check(values.tryEmit(initial))
        }

        override val updates: Flow<Settings> = values

        override suspend fun readCurrent(): Settings = values.replayCache.last()

        fun emit(settings: Settings): Boolean = values.tryEmit(settings)
    }

    private class RecordingEffects : AppRuleEffects {
        override fun pressHome() = Unit

        override fun startActivity(intent: Intent) = Unit
    }

    /**
     * Holds the visible application checks that [blocker] posts until [runAll], so a test decides
     * when they run. Every runtime publication posts one.
     */
    private class HeldVisibleChecks(blocker: AppRuleBlocker) {
        private val held = CopyOnWriteArrayList<Runnable>()
        val size: Int get() = held.size

        init {
            blocker.visibleApplicationCheckPostDelayed = { runnable, _ -> held.add(runnable) }
        }

        fun runAll() = onMain {
            val due = held.toList()
            held.removeAll(due)
            due.forEach { it.run() }
        }

        /** Drops what is held without running it. */
        fun discard() = held.clear()
    }

    /**
     * A connected blocker through the production setup, so every settings value reaches it
     * through the real collector. The first value, [initialSnapshot], makes it ready, and the
     * visible check that readiness posts is dropped: a test then starts from nothing posted.
     */
    private fun createProductionHandoffFixture(
        initialSnapshot: AppRuleSnapshot
    ): ProductionHandoffFixture {
        val service = RecordingService().also {
            it.attach(InstrumentationRegistry.getInstrumentation().targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        val input = PushedSettings(Settings(appRuleSnapshot = initialSnapshot))
        val windows = RecordingBlockOverlayWindows()
        val effects = RecordingEffects()
        val observation = SnapshotForegroundObservation(
            activeWindow = { AppRuleBlocker.ActiveWindowSnapshot(packageName = TARGET_PACKAGE) },
            applicationWindows = {
                AppRuleBlocker.ApplicationWindowSnapshot(
                    packages = setOf(TARGET_PACKAGE),
                    hasApplicationWindow = true,
                    hasUnknownApplicationWindow = false,
                    applicationWindowCount = 1
                )
            },
            displayState = { DisplayState.UNLOCKED }
        )
        val blocker = AppRuleBlocker(
            depsFactory = { host, context ->
                DefaultAppRuleDepsFactory.create(host, context).copy(
                    settingsInput = input,
                    sessionRepository = EmptySessionRepository(),
                    packageScopeReader = AppRulePackageScopeReader(
                        launchableReader = { setOf(TARGET_PACKAGE) },
                        essentialReader = { emptySet() }
                    ),
                    foregroundObservationSource = observation.source,
                    effects = effects,
                    newWakeScheduler = { FakeWakeScheduler() },
                    newBlockOverlayWindows = { _, _, _ -> windows }
                )
            }
        )
        val visibleChecks = CopyOnWriteArrayList<AppRulesEvaluation>()
        blocker.wallClockMsProvider = { NOW_MS }
        blocker.screenInteractiveProvider = { true }
        blocker.keyguardLockedProvider = { false }
        blocker.evaluationResultObserver = { evaluation -> visibleChecks += evaluation }
        val postedChecks = HeldVisibleChecks(blocker)
        onMain { blocker.setup(service) }
        awaitReady(blocker)
        postedChecks.discard()
        setField(blocker, "currentForegroundPackage", TARGET_PACKAGE)

        return ProductionHandoffFixture(
            blocker = blocker,
            service = service,
            snapshotCoordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator,
            input = input,
            windows = windows,
            sourceOrderSequencer =
                getField(blocker, "sourceOrderSequencer") as AtomicConnectionScopedSourceOrderSequencer,
            visibleChecks = visibleChecks,
            postedChecks = postedChecks,
            timeline = CopyOnWriteArrayList()
        )
    }

    private fun stopWorker(blocker: AppRuleBlocker) {
        (getField(blocker, "decisionWorker") as SerializedDecisionWorker).stop(
            RecoveryOnlyStop(
                requestedAtElapsedMs = NOW_MS,
                reason = StopReason.REPLACEMENT,
                lifecycleGeneration = LifecycleGeneration(1L)
            )
        )
    }

    private fun foregroundRequest(
        sourceOrderIdentity: SourceOrderIdentity,
        lifecycleGeneration: LifecycleGeneration,
        runtimePublication: RuntimePublication? = null
    ): DecisionRequest = DecisionRequest(
        sourceOrderIdentity = sourceOrderIdentity,
        lifecycleGeneration = lifecycleGeneration,
        reason = ObservationKind.REAL_EVENT,
        observation = ForegroundFacts(
            capturedAtWallMs = NOW_MS,
            capturedAtElapsedMs = NOW_MS,
            signal = SignalFact(
                kind = ObservationKind.REAL_EVENT,
                eventPackage = TARGET_PACKAGE,
                eventWallMs = NOW_MS,
                eventElapsedMs = NOW_MS
            ),
            activeRoot = ActiveRootFact(
                packageName = TARGET_PACKAGE,
                readState = ForegroundReadState.AVAILABLE
            ),
            applicationWindows = ApplicationWindowsFact(
                packages = setOf(TARGET_PACKAGE),
                readState = ForegroundReadState.AVAILABLE
            ),
            displayState = DisplayState.UNLOCKED
        ),
        runtimePublication = runtimePublication
    )

    private fun snapshot(allowedMinutes: Long, ruleName: String): AppRuleSnapshot {
        val group = AppRuleAppGroup(
            id = GROUP_ID,
            name = "Target",
            selectedPackages = listOf(TARGET_PACKAGE)
        )
        return AppRuleSnapshot(
            appGroups = listOf(group),
            appRules = listOf(
                AppRule(
                    id = RULE_ID,
                    name = ruleName,
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(GROUP_ID),
                    allowedMinutes = allowedMinutes
                )
            )
        )
    }

    private fun snapshotLabel(snapshot: AppRuleSnapshot): String =
        snapshot.appRules.singleOrNull()?.name ?: "<empty>"

    private class RecordingService : BaseBlockingService() {
        val startedActivities = CopyOnWriteArrayList<Intent>()

        fun attach(context: Context) {
            attachBaseContext(context)
        }

        override fun startActivity(intent: Intent) {
            startedActivities += intent
        }

        override fun getSystemService(name: String): Any? = null

        override fun getWindows(): MutableList<AccessibilityWindowInfo> = mutableListOf()
    }

    private class EmptySessionRepository : CurrentUseDaySessionRepository {
        override suspend fun startSession(
            useDayId: String,
            packageName: String,
            startedAtMs: Long
        ): Long = 1L

        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit

        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit

        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> = emptyList()

        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = emptyList()

        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply {
            isAccessible = true
            set(target, value)
        }
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun invokePrivate(target: Any, name: String, vararg args: Any?) {
        val method = target.javaClass.declaredMethods.first {
            (it.name == name || it.name.startsWith("$name-")) &&
                it.parameterTypes.size == args.size
        }
        method.isAccessible = true
        method.invoke(target, *args)
    }

    private fun invokePrivateResult(target: Any, name: String, vararg args: Any?): Any? {
        val method = target.javaClass.declaredMethods.first {
            (it.name == name || it.name.startsWith("$name-")) &&
                it.parameterTypes.size == args.size
        }
        method.isAccessible = true
        return method.invoke(target, *args)
    }

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + WAIT_TIMEOUT_MS * 1_000_000L
        while (System.nanoTime() < deadline && !condition()) {
            Thread.yield()
        }
        return condition()
    }

    private companion object {
        const val TARGET_PACKAGE = "com.example.reader"
        const val GROUP_ID = "target-group"
        const val RULE_ID = "target-rule"
        const val NOW_MS = 1_756_642_800_000L
        const val WAIT_TIMEOUT_MS = 2_000L
    }
}
