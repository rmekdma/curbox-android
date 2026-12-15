package neth.iecal.curbox.blockers

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.GuardianApprovalGrantOrigin
import neth.iecal.curbox.data.models.GuardianApprovalGrantReceipt
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFreshness
import neth.iecal.curbox.domain.apprules.BlockOverlayWindows
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DecisionRequest
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Reproductions of the three FinalOwner findings (FO1, FO2, FO3) against the real
 * [AppRuleBlocker], seen only through its injected ports and the guardian broadcasts.
 *
 * Each finding test asserts the behavior a user would want, so a failure is the finding
 * reproduced. The fo3Gap test is the exception: it records a known gap. Each has a control that
 * differs in one step and must pass, which shows the asserts can see the effects at all.
 *
 * Timing seam: [HeldEvaluationRepository] holds one evaluation inside the injected session
 * repository (`AppRuleDeps.sessionRepository`, read by the worker at AppRuleEnforcement.kt:44).
 * The request, with the facts of the moment it was submitted, is already in the worker then.
 *
 * FO2 has no test: see the note at the end of this file.
 */
@RunWith(AndroidJUnit4::class)
class FinalOwnerFindingsReproTest {
    // FO1 ----------------------------------------------------------------------------------

    /** Control: the denied app is still in front when its result arrives. */
    @Test
    fun fo1Control_deniedResultForTheAppStillInFrontCoversSendsHomeAndOpensGuardian() {
        Fixture().use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.held.release()
            fixture.settle()

            assertEquals(
                fixture.timelineText(),
                listOf("cover:$DENIED", "guardian:$DENIED", "home@front=$DENIED"),
                fixture.observedEffects()
            )
        }
    }

    /**
     * The denied result for A arrives after the foreground moved to B (allowed, A has no window).
     * Wanted: B is not covered or sent Home, and no guardian screen opens for A.
     */
    @Test
    fun fo1_deniedResultArrivingAfterForegroundMovedToAllowedAppHasNoEffect() {
        Fixture().use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.bringToFront(ALLOWED)
            fixture.held.release()
            fixture.settle()

            assertEquals(fixture.timelineText(), emptyList<String>(), fixture.observedEffects())
        }
    }

    /**
     * Convergence: the stale denial for A is dropped, then the user opens A again. That is a new
     * observation with a new evaluation, so A is covered and sent Home exactly once.
     */
    @Test
    fun fo1Convergence_afterTheStaleDropAReturningToFrontIsCoveredAndSentHomeOnce() {
        Fixture().use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.bringToFront(ALLOWED)
            fixture.held.release()
            fixture.settle()
            assertEquals(fixture.timelineText(), emptyList<String>(), fixture.observedEffects())

            fixture.bringToFront(DENIED)
            fixture.settle()

            assertEquals(
                fixture.timelineText(),
                listOf("cover:$DENIED", "guardian:$DENIED", "home@front=$DENIED"),
                fixture.observedEffects()
            )
        }
    }

    /**
     * Fail closed: B's window read is not reliable (one window slot is unknown), so main cannot
     * tell that A is gone and A's denial applies as before, the same as the control.
     */
    @Test
    fun fo1FailClosed_unreliableLatestWindowReadStillAppliesTheDenial() {
        Fixture().use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.windowsReliable = false
            fixture.bringToFront(ALLOWED)
            fixture.held.release()
            fixture.settle()

            assertEquals(
                fixture.timelineText(),
                listOf("cover:$DENIED", "guardian:$DENIED", "home@front=$ALLOWED"),
                fixture.observedEffects()
            )
        }
    }

    /**
     * The denied result for A arrives while A is still the active root. The newest real event
     * names B, and the window list is reliable and nonempty, but it names only B and omits A. This
     * is the input of AppRuleBlockerRecheckTest#recentForegroundEvidenceSurvivesAStaleOtherApplicationWindow:
     * a stale other-app window beside the front app. The worker still evaluates A through the
     * active root, so A's denial must cover A. Dropping it on the list alone is fail-open.
     *
     * Wake and reconnect variants are not here. The worker never receives those observation kinds
     * (see the FO3 gap test), and the JVM test DropDeniedVerdictsForGonePackagesTest covers a null
     * last event.
     */
    @Test
    fun fo1ActiveRoot_deniedAppInFrontStaysCoveredWhenAReliableListNamesOnlyAnotherAppAndTheLastEventIsThatApp() {
        Fixture().use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.bringToFront(DENIED, eventPackage = ALLOWED, windowPackages = setOf(ALLOWED))
            fixture.held.release()
            fixture.settle()

            assertEquals(
                fixture.timelineText(),
                listOf("cover:$DENIED", "guardian:$DENIED", "home@front=$DENIED"),
                fixture.observedEffects()
            )
        }
    }

    /**
     * Control: same list and last event, but the active root moved to B. A is gone. The input is
     * the same as in the first test of this class that sends A's result after the foreground
     * moved to the allowed app, so the pair differs only in the active root of the second event.
     */
    @Test
    fun fo1ActiveRootControl_deniedResultIsDroppedWhenTheActiveRootMovedToAnotherApp() {
        Fixture().use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.bringToFront(ALLOWED, eventPackage = ALLOWED, windowPackages = setOf(ALLOWED))
            fixture.held.release()
            fixture.settle()

            assertEquals(fixture.timelineText(), emptyList<String>(), fixture.observedEffects())
        }
    }

    /**
     * Reproduces the state measured on a device with the notification shade open over A. The
     * active root and the event are SystemUI (essential). The application window read is EMPTY,
     * and the provenance cache carries A as a stale package, so the read is not reliable
     * (ApplicationWindowProvenanceCache.resolve, ForegroundSignalsProbeTest). A's denial cannot
     * be proven gone by an unreliable read, so it applies. Wanted: A is covered.
     */
    @Test
    fun fo1Shade_deniedResultStillCoversWhenTheShadeIsOpenAndTheWindowReadIsEmptyWithAStaleA() {
        Fixture(essentialPackages = ESSENTIAL).use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.bringToFront(SYSTEM_UI, staleWindowsCarrying = setOf(DENIED))
            fixture.held.release()
            fixture.settle()

            val effects = fixture.observedEffects()
            Log.i(LOG_TAG, "fo1Shade effects=$effects\n${fixture.timelineText()}")
            assertTrue(
                "A was not covered after the shade result was released, effects=$effects\n" +
                    fixture.timelineText(),
                "cover:$DENIED" in effects
            )
        }
    }

    /**
     * A's evaluation is held. The user presses Home: the launcher (essential) is the active root,
     * the event, and the whole reliable list. Pins today's behavior, which is that A's denial is
     * dropped and nothing happens. The exact effects are logged. If the FO1 rule changes so an
     * essential event no longer replaces the last real event, this test is expected to change: A
     * would be covered and sent Home while the launcher is in front.
     */
    @Test
    fun fo1HomePress_deniedResultIsDroppedAndHasNoEffectWhenTheLauncherCameToFront() {
        Fixture(essentialPackages = ESSENTIAL).use { fixture ->
            fixture.held.arm()
            fixture.bringToFront(DENIED)
            fixture.held.awaitEntered()
            fixture.bringToFront(LAUNCHER, windowPackages = setOf(LAUNCHER))
            fixture.held.release()
            fixture.settle()

            val effects = fixture.observedEffects()
            Log.i(LOG_TAG, "fo1HomePress effects=$effects\n${fixture.timelineText()}")
            assertEquals(fixture.timelineText(), emptyList<String>(), effects)
        }
    }

    // FO3 ----------------------------------------------------------------------------------

    /**
     * Control: same guardian screen open for the guardian target, same held evaluation of A, same
     * close with REASON_CONFIRMED. The only difference from the finding test is that no approval
     * check is sent, so the runtime revision does not move and A's result is applied.
     */
    @Test
    fun fo3Control_withoutApprovalCheckADeniedResultCoversAWithinTheBound() {
        Fixture(withGuardianScreen = true).use { fixture ->
            fixture.runFo3Sequence(Bump.NONE)

            val coveredAfterMs = fixture.awaitCoverOf(DENIED, FO3_MEASURE_LIMIT_MS)
            fixture.reportMeasurement("fo3Control", coveredAfterMs)
            fixture.assertCoversExplainedByCurrentRevision()
            assertTrue(
                "A was not covered within $FO3_USER_BOUND_MS ms (covered after $coveredAfterMs ms)\n" +
                    fixture.timelineText(),
                coveredAfterMs != null && coveredAfterMs <= FO3_USER_BOUND_MS
            )
        }
    }

    /**
     * A is in front and denied, its evaluation is in flight, and the guardian approval check
     * moves the runtime revision (ARB:3104-3126), so A's result is dropped. No further events.
     * Wanted: A ends up covered within [FO3_USER_BOUND_MS]. The test keeps measuring up to
     * [FO3_MEASURE_LIMIT_MS] and reports when, and by which outcome, A gets covered.
     *
     * Preconditions (a failure is an error, not a finding): the held read belongs to A's own
     * request, and a publication happened strictly while it was held.
     * The assert after them, [Fixture.assertCoversExplainedByCurrentRevision], fails when a cover
     * came from an outcome of an older revision, which would mean the drop did not happen.
     */
    @Test
    fun fo3_deniedFrontAppIsCoveredAfterGuardianRefreshDropsItsInFlightResult() {
        Fixture(withGuardianScreen = true).use { fixture ->
            fixture.runFo3Sequence(Bump.APPROVAL_CHECK)

            val coveredAfterMs = fixture.awaitCoverOf(DENIED, FO3_MEASURE_LIMIT_MS)
            fixture.reportMeasurement("fo3", coveredAfterMs)
            fixture.assertCoversExplainedByCurrentRevision()
            assertTrue(
                "A was not covered within $FO3_USER_BOUND_MS ms (covered after $coveredAfterMs ms)\n" +
                    fixture.timelineText(),
                coveredAfterMs != null && coveredAfterMs <= FO3_USER_BOUND_MS
            )
        }
    }

    /**
     * Mechanism control for the drop. Same held evaluation of A, but the revision moves through the
     * settings collector (ARB:826-845), which bumps the revision and also posts a REFRESH visible
     * check. The test waits for that REFRESH observation before it releases the hold, so both the
     * publication and the REFRESH check are queued behind A's request.
     *
     * Timeline order cannot tell the causes apart here, because the REFRESH check exists before
     * the release. The cause is read from the outcome that passes the revision rule: its request
     * is either the runtime publication (no window facts) or the REFRESH visible check (window
     * facts). The assert is only that the cover is explained by an outcome of the latest revision.
     */
    @Test
    fun fo3Mechanism_settingsChangeWhileHeldDropsTheStaleResultAndTheCoverComesFromACurrentRevisionOutcome() {
        Fixture(withGuardianScreen = true).use { fixture ->
            fixture.runFo3Sequence(Bump.SETTINGS_CHANGE)

            val coveredAfterMs = fixture.awaitCoverOf(DENIED, FO3_MEASURE_LIMIT_MS)
            fixture.reportMeasurement("fo3Mechanism", coveredAfterMs)
            fixture.assertCoversExplainedByCurrentRevision()
            assertTrue(
                "A was not covered within $FO3_USER_BOUND_MS ms (covered after $coveredAfterMs ms)\n" +
                    fixture.timelineText(),
                coveredAfterMs != null && coveredAfterMs <= FO3_USER_BOUND_MS
            )
        }
    }

    /**
     * Control for the gap test: the same sequence, without the approval check. The revision does
     * not move, so A's result is applied and A is covered within the bound.
     */
    @Test
    fun fo3GapControl_withoutRevisionBumpADeniedResultFromTheReconnectCheckCoversAWithinTheBound() {
        Fixture(withGuardianScreen = true, frontAtSetup = DENIED, holdAtReconnect = true).use { fixture ->
            fixture.runFo3GapSequence(Bump.NONE)

            val coveredAfterMs = fixture.awaitCoverOf(DENIED, FO3_GAP_MEASURE_LIMIT_MS)
            val report = fixture.reportGap("fo3GapControl", coveredAfterMs)
            assertTrue(
                "$report\n" + fixture.timelineText(),
                coveredAfterMs != null && coveredAfterMs <= FO3_USER_BOUND_MS
            )
            fixture.assertCoversExplainedByCurrentRevision()
        }
    }

    /**
     * The gap. The service connects with A in front and no accessibility event names A. Setup's
     * RECONNECT check finds A through the active root and dispatches a SYNTHETIC_RECHECK request.
     * Its evaluation is held, a guardian approval check republishes the runtime (ARB:3122-3144),
     * so A's result carries an older revision and main drops it (ARB:1432-1441).
     *
     * A runtime publication request has no root and no windows. The worker re-judges A from it
     * only through the last real signal of its own evidence module, and no REAL_EVENT ever
     * reached this worker, so nothing names A. The guardian refresh posts no visible check, and a
     * CONFIRMED guardian close posts none either. The next re-judge is the minute ticker, which
     * covered A after 59.9 s in both measured device runs.
     *
     * This records today's behavior, it is not the wanted one. The state is the fixture's: on a
     * device the guardian screen closes its owner in onStop, so with a single window no approval
     * check runs while A is in front. Once every revision bump also posts a visible check, this
     * fails: then assert a cover within [FO3_USER_BOUND_MS], as the control does.
     *
     * Wake is not driven here. The worker never receives SCREEN_WAKE, USER_PRESENT or RECONNECT
     * (only REAL_EVENT, SCREEN_OFF, SYNTHETIC_RECHECK and the REFRESH publication are submitted,
     * ARB:1307 and 1763), so ForegroundEvidenceModule:23-28 clears only the host's own module,
     * and a wake after an earlier A event leaves the worker's last real signal on A. The screen
     * broadcasts are protected, so a test cannot send them. Setup's RECONNECT check is the one
     * entry that reaches the same worker state without a real event.
     */
    @Test
    fun fo3Gap_deniedFrontAppFromTheReconnectCheckStaysUncoveredAfterGuardianRefreshDropsItsInFlightResult() {
        Fixture(withGuardianScreen = true, frontAtSetup = DENIED, holdAtReconnect = true).use { fixture ->
            fixture.runFo3GapSequence(Bump.APPROVAL_CHECK)

            val coveredAfterMs = fixture.awaitCoverOf(DENIED, FO3_GAP_MEASURE_LIMIT_MS)
            val report = fixture.reportGap("fo3Gap", coveredAfterMs)
            assertNull("$report\n" + fixture.timelineText(), coveredAfterMs)
        }
    }

    /** What moves the runtime revision while A's evaluation is held. */
    private enum class Bump { NONE, APPROVAL_CHECK, SETTINGS_CHANGE }

    private enum class HoldPhase { IDLE, ARMED, HELD, RELEASED }

    private data class PublicationRecord(val revision: Long, val phase: HoldPhase)

    /** [origin] names the request that produced the evaluation: reason, publication or not, source order. */
    private data class EvaluationRecord(
        val sourceOrder: Long,
        val origin: String,
        val reason: ObservationKind,
        val fromPublication: Boolean,
        val acceptedRevision: Long,
        val packageName: String,
        val allowed: Boolean
    )

    private data class EnforcementRecord(
        val sourceOrder: Long,
        val origin: String,
        val acceptedRevision: Long,
        val denied: Set<String>,
        val allowed: Set<String>,
        val status: String
    )

    /** [cause] is the first outcome that denied the package at the latest revision, or null. */
    private data class CoverCause(
        val packageName: String,
        val latestRevision: Long,
        val cause: EnforcementRecord?
    )

    // Fixture ------------------------------------------------------------------------------

    /** Holds the first evaluation read (session list for a use day) after [arm], until [release]. */
    private class HeldEvaluationRepository(
        private val delegate: CurrentUseDaySessionRepository,
        private val timeline: Timeline
    ) : CurrentUseDaySessionRepository by delegate {
        private val armed = AtomicBoolean(false)
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        /** Read by the publication hook and the outcome observer to say where the hold stood. */
        @Volatile var phase = HoldPhase.IDLE
            private set

        fun arm() {
            phase = HoldPhase.ARMED
            armed.set(true)
        }

        fun awaitEntered() {
            check(entered.await(ENTER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                "the evaluation never reached the held read within $ENTER_TIMEOUT_MS ms\n" +
                    timeline.text()
            }
        }

        fun release() {
            phase = HoldPhase.RELEASED
            released.countDown()
        }

        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> {
            if (armed.compareAndSet(true, false)) {
                // The read has no request argument. Which request owns it is decided from the
                // first EvaluationReady after the release; the frames are extra evidence only.
                val frames = Thread.currentThread().stackTrace
                    .filter { it.className.contains("apprules") && !it.className.contains("HeldEvaluation") }
                    .take(6)
                    .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                phase = HoldPhase.HELD
                timeline.add(
                    "eval held (session read) useDay=$useDayId thread=${Thread.currentThread().name} " +
                        "frames=[$frames]"
                )
                entered.countDown()
                // Blocks the IO thread of the decision worker, which is the point. The limit only
                // keeps a test that forgot to release from hanging the instrumentation run.
                released.await(HOLD_LIMIT_MS, TimeUnit.MILLISECONDS)
                timeline.add("eval released")
            }
            return delegate.sessionsForUseDay(useDayId, generationStartedAtMs)
        }
    }

    private class Timeline {
        private val startedAt = SystemClock.elapsedRealtime()
        private val lines = CopyOnWriteArrayList<String>()

        fun now(): Long = SystemClock.elapsedRealtime() - startedAt

        fun add(line: String) {
            lines += "%6d ms  %s".format(now(), line)
        }

        fun text(): String = "timeline:\n" + lines.joinToString("\n")
    }

    /** One spent session of [DENIED], so the group allowance of one minute is gone. */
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

    private class ChangingSettings(initial: Settings) : AppRuleSettingsInput {
        private val current = MutableStateFlow(initial)
        override suspend fun readInitial(): Settings = current.value
        override suspend fun readCurrent(): Settings = current.value
        override val updates: Flow<Settings> get() = current

        /**
         * Emits a different Settings value that no rule input reads (ARB:4097-4102 compares the
         * rule snapshot, reset time, generation, override and rollover state, usage tracking),
         * so the collector bumps the revision and nothing else moves. The flow drops equal values.
         */
        fun change() {
            current.value = current.value.copy(
                nextWebsiteRecheckTime = current.value.nextWebsiteRecheckTime + 1L
            )
        }
    }

    private class RecordingWindows(
        private val timeline: Timeline,
        private val onShown: (String) -> Unit
    ) : BlockOverlayWindows {
        val coverHistory = CopyOnWriteArrayList<String>()
        private val covered = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        override fun show(packageName: String) {
            if (covered.add(packageName)) {
                coverHistory += packageName
                onShown(packageName)
                timeline.add("cover shown: $packageName")
            }
        }

        override fun hide(packageName: String) {
            if (covered.remove(packageName)) timeline.add("cover hidden: $packageName")
        }
    }

    private class RecordingEffects(
        private val timeline: Timeline,
        private val front: () -> String?
    ) : AppRuleEffects {
        val homePresses = CopyOnWriteArrayList<String>()
        val guardianStarts = CopyOnWriteArrayList<String>()

        override fun pressHome() {
            val at = front().orEmpty()
            homePresses += at
            timeline.add("HOME pressed, front=$at")
        }

        override fun startActivity(intent: Intent) {
            if (intent.component?.className != GuardianApprovalActivity::class.java.name) return
            val target = intent.getStringExtra(GuardianApprovalActivity.EXTRA_PACKAGE).orEmpty()
            guardianStarts += target
            timeline.add("guardian screen started for $target")
        }
    }

    /**
     * [essentialPackages] is what the package scope reader reports as essential (launcher, SystemUI, Curbox).
     *
     * [frontAtSetup] is the app in front before `setup`, with no accessibility event for it. With
     * [holdAtReconnect] the first session read that follows setup's own RECONNECT check is held
     * before [setup] returns control to the test, so the held evaluation is the one that check
     * dispatches. The fixture then skips every wait that needs an idle worker (a held read keeps
     * the worker busy), and the test releases the hold itself.
     */
    private class Fixture(
        withGuardianScreen: Boolean = false,
        private val essentialPackages: Set<String> = emptySet(),
        frontAtSetup: String? = null,
        private val holdAtReconnect: Boolean = false
    ) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val context = instrumentation.targetContext
        private val service = RecordingService().also {
            it.attach(context)
            it.lastBackPressTimeStamp = 0L
        }
        private val timeline = Timeline()
        private val wakes = FakeWakeScheduler()
        private val publications = AtomicInteger()
        private val settings = ChangingSettings(Settings(appRuleSnapshot = deniedAppRule()))

        // Records from the existing seams. Nothing here reads a private field.
        private val latestPublishedRevision = AtomicLong(0L)
        private val publicationLog = CopyOnWriteArrayList<PublicationRecord>()
        private val refreshObservations = AtomicInteger()
        private val evaluationRequests = java.util.concurrent.ConcurrentHashMap<Long, DecisionRequest>()
        private val evaluations = CopyOnWriteArrayList<EvaluationRecord>()
        private val enforcements = CopyOnWriteArrayList<EnforcementRecord>()
        private val firstEvaluationAfterRelease = AtomicReference<EvaluationRecord?>(null)
        private val firstOutcomeAfterRelease = AtomicReference<String?>(null)
        private val mainAcceptedEvaluations = AtomicInteger()
        private val coverCauses = CopyOnWriteArrayList<CoverCause>()

        /** Every capture the blocker asked the source for, in order: kind and source order. */
        private val captures = CopyOnWriteArrayList<Pair<ObservationKind, Long>>()

        @Volatile private var front: String? = null

        /** False makes later window reads partial (an unknown slot), which proves nothing about absence. */
        @Volatile var windowsReliable = true

        /**
         * When set, the application window packages of later reads, whatever the front app is
         * (a launcher is in front, or the list names another app and omits the front one). Always
         * a nonempty reliable list: production never reports an available read with no package.
         */
        @Volatile private var windowPackagesOverride: Set<String>? = null

        /**
         * When set, later window reads are what the provenance cache reports after an EMPTY read:
         * no package, STALE freshness, and these packages carried from the last good read. The
         * read is not reliable. Wins over [windowPackagesOverride].
         */
        @Volatile private var staleWindowsCarrying: Set<String>? = null

        /** The package of the next real events, when it differs from the front app. */
        @Volatile private var eventPackage: String? = null
        val windows = RecordingWindows(timeline) { attributeCover(it) }
        val effects = RecordingEffects(timeline) { front }
        val held: HeldEvaluationRepository
        val blocker: AppRuleBlocker
        private var guardianScreenRequestId: String? = null
        private var connectionId: String? = null

        init {
            val now = System.currentTimeMillis()
            held = HeldEvaluationRepository(SpentSessions(now), timeline)
            front = frontAtSetup
            eventPackage = null
            val source = DeterministicForegroundObservationSource { trigger ->
                // Armed here, on main, before the check's request exists, so no earlier read can
                // take the hold. Only the first RECONNECT capture, which is setup's own.
                if (holdAtReconnect && trigger.kind == ObservationKind.RECONNECT &&
                    held.phase == HoldPhase.IDLE
                ) {
                    held.arm()
                }
                captures += trigger.kind to trigger.sourceOrderIdentity.value
                if (trigger.kind == ObservationKind.REFRESH) refreshObservations.incrementAndGet()
                timeline.add("observation ${trigger.kind} event=${trigger.eventPackage} front=$front")
                facts(
                    trigger.requestedAtWallMs,
                    trigger.requestedAtElapsedMs,
                    trigger.kind,
                    front,
                    windowsReliable,
                    eventPackage ?: front,
                    windowPackagesOverride,
                    staleWindowsCarrying
                )
            }
            blocker = AppRuleBlocker(
                depsFactory = { host, depsContext ->
                    DefaultAppRuleDepsFactory.create(host, depsContext).copy(
                        settingsInput = settings,
                        sessionRepository = held,
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(DENIED, ALLOWED, GUARDIAN_WORKER_TARGET_PACKAGE) },
                            essentialReader = { essentialPackages }
                        ),
                        foregroundObservationSource = source,
                        effects = effects,
                        newWakeScheduler = { wakes },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                }
            ).apply {
                // Fixed so the guardian screen start does not depend on the device being awake.
                screenInteractiveProvider = { true }
                keyguardLockedProvider = { false }
                runtimePublicationBeforeWorkerHandoff = { revision ->
                    publications.incrementAndGet()
                    latestPublishedRevision.set(revision.value)
                    publicationLog += PublicationRecord(revision.value, held.phase)
                    timeline.add("runtime revision published: $revision (hold ${held.phase})")
                }
                // Worker thread, before the post to main (ARB:1104). Must not block.
                decisionOutcomeSinkObserver = { outcome -> recordOutcome(outcome) }
                // Main thread, only for an evaluation that passed the main revision check
                // (ARB:1436, 1493). The closest existing view of main accepting or dropping one.
                evaluationResultObserver = { evaluation ->
                    val n = mainAcceptedEvaluations.incrementAndGet()
                    timeline.add("main accepted evaluation #$n allowed=${evaluation.isAllowed}")
                }
            }
            instrumentation.runOnMainSync { blocker.setup(service) }
            if (holdAtReconnect) {
                // awaitReady would wait for an idle worker. The held read implies the blocker is
                // ready: the RECONNECT check only runs after setup finished.
                held.awaitEntered()
                check(blocker.isReady) { "the read was held but the blocker is not ready\n" + timeline.text() }
            } else {
                awaitReady(blocker)
            }
            if (withGuardianScreen) {
                instrumentation.runOnMainSync { blocker.setupReceivers() }
                openGuardianScreenForTarget(awaitIdle = !holdAtReconnect)
            }
            timeline.add("fixture ready")
        }

        /**
         * [eventPackage] names the event's package when it is not the app that comes to front.
         * [windowPackages], when not null, is the whole application window list of later reads.
         * [staleWindowsCarrying], when not null, makes later reads EMPTY with these stale packages.
         */
        fun bringToFront(
            packageName: String,
            eventPackage: String = packageName,
            windowPackages: Set<String>? = null,
            staleWindowsCarrying: Set<String>? = null
        ) {
            front = packageName
            this.eventPackage = eventPackage
            windowPackagesOverride = windowPackages
            this.staleWindowsCarrying = staleWindowsCarrying
            timeline.add(
                "event: $eventPackage (front $packageName, window list $windowPackages, " +
                    "empty read carrying $staleWindowsCarrying)"
            )
            instrumentation.runOnMainSync {
                val event = AccessibilityFrameworkTestObjects.createEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                )
                try {
                    event.packageName = eventPackage
                    blocker.doAppRuleCheck(event)
                } finally {
                    AccessibilityFrameworkTestObjects.releaseEvent(event)
                }
            }
        }

        /**
         * Waits for everything the blocker accepted, then past the guardian open delay (300 ms,
         * BlockOverlayCoordinator.OPEN_DELAY_MS) and its main post, which [awaitQuiescent] cannot
         * see, then for anything that delay handed back to the worker. The pause is a lower bound
         * for "nothing more is coming" in the finding tests, and an upper bound on how long the
         * controls wait for the guardian start.
         */
        fun settle() {
            awaitQuiescent(blocker)
            SystemClock.sleep(SETTLE_PAST_OPEN_DELAY_MS)
            awaitQuiescent(blocker)
        }

        /** Effects the user can see, sorted so the order of Home and the guardian start does not matter. */
        fun observedEffects(): List<String> = (
            windows.coverHistory.map { "cover:$it" } +
                effects.guardianStarts.map { "guardian:$it" } +
                effects.homePresses.map { "home@front=$it" }
            ).sorted()

        fun timelineText(): String =
            timeline.text() + "\nscheduled wake keys: " + wakes.scheduledKeys() + "\n" + summaryText()

        /**
         * FO3 sequence. The guardian screen for the guardian target is open (setup step). A
         * comes to front and its evaluation is held. With [bump] something moves the runtime
         * revision while A is held: the approval check for the guardian target (guardian refresh,
         * ARB:3104-3126), or a settings change through the collector (also posts a REFRESH visible
         * check). Then A's result is released, the guardian screen closes as confirmed, and
         * nothing else happens.
         *
         * Preconditions are `check`s, so a broken precondition is an error and not a finding:
         * a publication happened strictly while the read was held (none for [Bump.NONE]), and the
         * held read belonged to A's own REAL_EVENT request, which carries a lower revision than
         * the bump.
         */
        fun runFo3Sequence(bump: Bump) {
            awaitQuiescent(blocker)
            held.arm()
            bringToFront(DENIED)
            held.awaitEntered()
            val before = publications.get()
            val refreshBefore = refreshObservations.get()
            when (bump) {
                Bump.NONE -> Unit
                Bump.APPROVAL_CHECK -> sendApprovalStoredCheck()
                Bump.SETTINGS_CHANGE -> {
                    timeline.add("settings change emitted")
                    settings.change()
                }
            }
            if (bump != Bump.NONE) {
                awaitCondition("the $bump did not republish the runtime") { publications.get() > before }
            }
            if (bump == Bump.SETTINGS_CHANGE) {
                // The REFRESH visible check is posted right after the publication. Wait for it, then
                // for its hand-off to the queue, which has no signal the test can wait on.
                awaitCondition("the settings change did not post a REFRESH observation") {
                    refreshObservations.get() > refreshBefore
                }
                SystemClock.sleep(QUEUE_HANDOFF_PAUSE_MS)
            }
            val publishedWhileHeld = publicationLog.filter { it.phase == HoldPhase.HELD }
            check(publishedWhileHeld.isEmpty() == (bump == Bump.NONE)) {
                "publications while the read was held: $publishedWhileHeld for $bump\n" + timelineText()
            }
            timeline.add(
                "before release: publications while held=$publishedWhileHeld, " +
                    "REFRESH observations during the hold=${refreshObservations.get() - refreshBefore}"
            )
            held.release()
            val heldEvaluation = awaitFirstEvaluationAfterRelease()
            check(
                heldEvaluation.reason == ObservationKind.REAL_EVENT &&
                    !heldEvaluation.fromPublication &&
                    heldEvaluation.packageName == DENIED
            ) {
                "the held read did not belong to A's own REAL_EVENT request, first evaluation after " +
                    "the release was $heldEvaluation\n" + timelineText()
            }
            val bumpedTo = publishedWhileHeld.maxOfOrNull { it.revision }
            check(bumpedTo == null || heldEvaluation.acceptedRevision < bumpedTo) {
                "A's request carries revision ${heldEvaluation.acceptedRevision}, not below the " +
                    "bump $bumpedTo\n" + timelineText()
            }
            timeline.add(
                "held read belonged to A: $heldEvaluation, bumped to ${bumpedTo ?: "nothing"}"
            )
            awaitQuiescent(blocker)
            sendBroadcast(
                guardianLifecycleIntent(
                    GuardianApprovalActivity.INTENT_ACTION_CLOSED,
                    GUARDIAN_WORKER_TARGET_PACKAGE,
                    checkNotNull(guardianScreenRequestId),
                    checkNotNull(connectionId)
                ).putExtra(
                    GuardianApprovalActivity.EXTRA_CLOSE_REASON,
                    GuardianApprovalActivity.REASON_CONFIRMED
                )
            )
            // Broadcast dispatch to the main looper has no signal the test can wait on. Anything
            // the close sets off is handled in well under this pause, and the measurement below
            // runs far longer.
            SystemClock.sleep(BROADCAST_DISPATCH_PAUSE_MS)
            awaitQuiescent(blocker)
            measurementStartedAtMs = timeline.now()
            timeline.add("sequence done, measuring")
        }

        /**
         * FO3 gap sequence, for a fixture built with `frontAtSetup = DENIED, holdAtReconnect = true`.
         * A is in front when the blocker connects and no accessibility event ever names it, like
         * a service reconnect (or a wake, see the test KDoc) with A already on screen. Setup's
         * RECONNECT check classifies on the host module, finds A through the active root, and
         * dispatches a SYNTHETIC_RECHECK request, whose first session read is held. While it is
         * held the guardian screen opens and, for [Bump.APPROVAL_CHECK], the approval check
         * republishes the runtime. Then the hold is released and nothing else is sent: no event,
         * no guardian close, no settings change.
         *
         * Preconditions are `check`s, so a broken precondition is an error and not a finding:
         * no REAL_EVENT was ever captured, the held request is the SYNTHETIC_RECHECK dispatched
         * by the RECONNECT check (same source order), and for the approval check a publication
         * happened strictly while the read was held, above the held request's revision.
         */
        fun runFo3GapSequence(bump: Bump) {
            require(bump != Bump.SETTINGS_CHANGE) { "a settings change posts its own visible check" }
            check(holdAtReconnect && held.phase == HoldPhase.HELD) {
                "the fixture is not holding the RECONNECT evaluation\n" + timelineText()
            }
            val before = publications.get()
            if (bump == Bump.APPROVAL_CHECK) {
                sendApprovalStoredCheck()
                awaitCondition("the $bump did not republish the runtime") { publications.get() > before }
            }
            val publishedWhileHeld = publicationLog.filter { it.phase == HoldPhase.HELD }
            check(publishedWhileHeld.isEmpty() == (bump == Bump.NONE)) {
                "publications while the read was held: $publishedWhileHeld for $bump\n" + timelineText()
            }
            val realEvents = captures.count { it.first == ObservationKind.REAL_EVENT }
            check(realEvents == 0) { "$realEvents REAL_EVENT captures before the release\n" + timelineText() }
            val reconnectAt = captures.indexOfFirst { it.first == ObservationKind.RECONNECT }
            check(reconnectAt >= 0) { "no RECONNECT capture\n" + timelineText() }
            val dispatched = captures.drop(reconnectAt + 1)
                .firstOrNull { it.first == ObservationKind.SYNTHETIC_RECHECK }
            check(dispatched != null) { "the RECONNECT check dispatched no request\n" + timelineText() }
            timeline.add(
                "before release: RECONNECT capture then SYNTHETIC_RECHECK order=${dispatched.second}, " +
                    "REAL_EVENT captures=$realEvents, publications while held=$publishedWhileHeld"
            )
            held.release()
            val heldEvaluation = awaitFirstEvaluationAfterRelease()
            check(
                heldEvaluation.reason == ObservationKind.SYNTHETIC_RECHECK &&
                    !heldEvaluation.fromPublication &&
                    heldEvaluation.packageName == DENIED &&
                    heldEvaluation.sourceOrder == dispatched.second
            ) {
                "the held read is not the request dispatched by the RECONNECT check " +
                    "(order ${dispatched.second}), first evaluation after the release was " +
                    "$heldEvaluation\n" + timelineText()
            }
            val bumpedTo = publishedWhileHeld.maxOfOrNull { it.revision }
            check(bumpedTo == null || heldEvaluation.acceptedRevision < bumpedTo) {
                "A's request carries revision ${heldEvaluation.acceptedRevision}, not below the " +
                    "bump $bumpedTo\n" + timelineText()
            }
            timeline.add("held read belonged to A: $heldEvaluation, bumped to ${bumpedTo ?: "nothing"}")
            awaitQuiescent(blocker)
            measurementStartedAtMs = timeline.now()
            timeline.add("sequence done, measuring")
        }

        /**
         * One line for the log and for a failure message: how long A stayed uncovered and which
         * outcome covered it, or that none did. The origin of the time is the end of the sequence.
         */
        fun describeGap(name: String, coveredAfterMs: Long?): String {
            val cover = coverCauses.firstOrNull { it.packageName == DENIED }
            val cause = when {
                cover == null -> "cover cause: none, no cover of A was shown"
                cover.cause == null ->
                    "cover cause: absent, no outcome of the latest revision (${cover.latestRevision}) denies A"
                else -> "cover cause: outcome rev=${cover.cause.acceptedRevision} from ${cover.cause.origin}"
            }
            val uncovered = if (coveredAfterMs == null) {
                "A stayed uncovered for the whole wait of $FO3_GAP_MEASURE_LIMIT_MS ms after the sequence"
            } else {
                "A was covered $coveredAfterMs ms after the sequence"
            }
            return "$name: $uncovered; $cause. Scheduled wakes are never delivered by the fake " +
                "scheduler, production would deliver them; the minute ticker is not in this window."
        }

        fun reportGap(name: String, coveredAfterMs: Long?): String =
            describeGap(name, coveredAfterMs).also {
                Log.i(LOG_TAG, it + "\n" + timelineText() + "\n" + summaryText())
            }

        private fun awaitCondition(what: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + REVISION_BUMP_TIMEOUT_MS
            while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10L)
            check(condition()) { "$what within $REVISION_BUMP_TIMEOUT_MS ms\n" + timelineText() }
        }

        /**
         * The worker is serial, so the first EvaluationReady after the release belongs to the
         * request that held the read: the read comes before that request's own EvaluationReady.
         */
        private fun awaitFirstEvaluationAfterRelease(): EvaluationRecord {
            awaitCondition("no EvaluationReady followed the release") {
                firstEvaluationAfterRelease.get() != null
            }
            return checkNotNull(firstEvaluationAfterRelease.get())
        }

        /** Worker thread. Joins an outcome to its request through the source order identity. */
        private fun recordOutcome(outcome: DecisionOutcome) {
            val afterRelease = held.phase == HoldPhase.RELEASED
            val description: String = when (outcome) {
                is DecisionOutcome.EvaluationReady -> {
                    val request = outcome.request
                    val order = request.sourceOrderIdentity.value
                    evaluationRequests[order] = request
                    val record = EvaluationRecord(
                        sourceOrder = order,
                        origin = describeRequest(request),
                        reason = request.reason,
                        fromPublication = request.runtimePublication != null,
                        acceptedRevision = outcome.accepted.runtimeRevision.value,
                        packageName = outcome.packageName,
                        allowed = outcome.evaluation.isAllowed
                    )
                    evaluations += record
                    if (afterRelease) firstEvaluationAfterRelease.compareAndSet(null, record)
                    "EvaluationReady $record"
                }
                is DecisionOutcome.EnforcementOutcome -> {
                    val order = outcome.sourceOrderIdentity.value
                    val record = EnforcementRecord(
                        sourceOrder = order,
                        origin = evaluationRequests[order]?.let(::describeRequest)
                            ?: "order=$order (no EvaluationReady, nothing evaluable)",
                        acceptedRevision = outcome.acceptedRuntimeRevision.value,
                        denied = outcome.packageDecisions.filter { !it.isAllowed }.map { it.packageName }.toSet(),
                        allowed = outcome.packageDecisions.filter { it.isAllowed }.map { it.packageName }.toSet(),
                        status = outcome.publicationStatus.name
                    )
                    enforcements += record
                    "EnforcementOutcome $record"
                }
                is DecisionOutcome.GuardianDismissalReady ->
                    "GuardianDismissalReady pkg=${outcome.request.packageName} " +
                        "rev=${outcome.runtimeRevision.value} allowed=${outcome.allowed}"
                is DecisionOutcome.GuardianApprovalEvaluationReady ->
                    "GuardianApprovalEvaluationReady pkg=${outcome.request.packageName} " +
                        "rev=${outcome.acceptedRuntimeRevision.value} status=${outcome.status}"
                is DecisionOutcome.RecheckPlanReady ->
                    "RecheckPlanReady pkg=${outcome.update.packageName} " +
                        "rev=${outcome.update.acceptedRuntimeRevision.value}"
                is DecisionOutcome.RestBoundaryReady ->
                    "RestBoundaryReady rev=${outcome.runtimeRevision.value}"
                else -> outcome::class.java.simpleName
            }
            if (afterRelease) firstOutcomeAfterRelease.compareAndSet(null, description)
            timeline.add("outcome (worker, hold ${held.phase}): $description")
        }

        private fun describeRequest(request: DecisionRequest): String =
            "${request.reason}${if (request.runtimePublication != null) "+publication" else ""} " +
                "order=${request.sourceOrderIdentity.value}"

        /**
         * Main thread, at the moment a cover is first shown. Takes the first outcome that denies
         * the package at the latest published revision, which is the only kind the main check
         * (ARB:1424) lets through. Nothing exposes which outcome main applied, so this is derived.
         */
        private fun attributeCover(packageName: String) {
            val latest = latestPublishedRevision.get()
            val cause = enforcements.firstOrNull {
                packageName in it.denied && it.acceptedRevision == latest
            }
            coverCauses += CoverCause(packageName, latest, cause)
            timeline.add(
                "cover cause for $packageName: latest revision=$latest, " +
                    (cause?.let { "outcome rev=${it.acceptedRevision} from ${it.origin}" }
                        ?: "NO outcome of the latest revision denies it; denying outcomes seen: " +
                            enforcements.filter { packageName in it.denied }.map { "${it.origin} rev=${it.acceptedRevision}" })
            )
        }

        /**
         * Fails when a cover appeared that no outcome of the latest revision explains. That would
         * mean the main revision check did not drop an older result, so it is a finding.
         */
        fun assertCoversExplainedByCurrentRevision() {
            val unexplained = coverCauses.filter { it.cause == null }
            assertTrue(
                "cover shown without an outcome of the latest revision (older result applied): " +
                    "$unexplained\n" + timelineText(),
                unexplained.isEmpty()
            )
        }

        /** Per-fixture facts that decide how to read a device run. */
        fun summaryText(): String = buildString {
            appendLine("summary:")
            appendLine("  publications (revision, hold phase): $publicationLog")
            appendLine("  first outcome after release: ${firstOutcomeAfterRelease.get()}")
            appendLine("  first EvaluationReady after release: ${firstEvaluationAfterRelease.get()}")
            appendLine("  EvaluationReady in worker order: ${evaluations.map { "${it.origin} rev=${it.acceptedRevision} ${it.packageName} allowed=${it.allowed}" }}")
            appendLine("  EnforcementOutcome in worker order: ${enforcements.map { "${it.origin} rev=${it.acceptedRevision} denied=${it.denied} ${it.status}" }}")
            appendLine("  main accepted evaluations (evaluationResultObserver): ${mainAcceptedEvaluations.get()} of ${evaluations.size}")
            appendLine("  cover causes: $coverCauses")
        }

        private var measurementStartedAtMs = 0L

        /** Milliseconds after the sequence until [packageName] is first covered, or null at the limit. */
        fun awaitCoverOf(packageName: String, limitMs: Long): Long? {
            val deadline = SystemClock.elapsedRealtime() + limitMs
            while (SystemClock.elapsedRealtime() < deadline) {
                if (packageName in windows.coverHistory) return (timeline.now() - measurementStartedAtMs).coerceAtLeast(0L)
                SystemClock.sleep(50L)
            }
            return if (packageName in windows.coverHistory) (timeline.now() - measurementStartedAtMs).coerceAtLeast(0L) else null
        }

        fun reportMeasurement(name: String, coveredAfterMs: Long?) {
            Log.i(LOG_TAG, "$name coveredAfterMs=$coveredAfterMs\n${timelineText()}\n${summaryText()}")
        }

        private fun openGuardianScreenForTarget(awaitIdle: Boolean) {
            val screenId = "fo-guardian-screen-${UUID.randomUUID()}"
            // Without a connection id the blocker answers with a state request that carries its id.
            val stateRequest = service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_STATE_REQUEST
            }
            sendBroadcast(
                guardianLifecycleIntent(
                    GuardianApprovalActivity.INTENT_ACTION_OPENED,
                    GUARDIAN_WORKER_TARGET_PACKAGE,
                    screenId,
                    connectionId = ""
                )
            )
            val id = stateRequest.awaitBroadcast("state request", 5_000L)
                .getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
            connectionId = checkNotNull(id) { "state request carried no connection id" }
            val registered = service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID) == screenId
            }
            sendBroadcast(
                guardianLifecycleIntent(
                    GuardianApprovalActivity.INTENT_ACTION_OPENED,
                    GUARDIAN_WORKER_TARGET_PACKAGE,
                    screenId,
                    connectionId = checkNotNull(connectionId)
                )
            )
            registered.awaitBroadcast("guardian screen registered", 5_000L)
            guardianScreenRequestId = screenId
            // The open enqueues a dismissal check on the worker. Let it finish before any hold.
            if (awaitIdle) awaitQuiescent(blocker)
            timeline.add("guardian screen open for $GUARDIAN_WORKER_TARGET_PACKAGE")
        }

        private fun sendApprovalStoredCheck() {
            val now = System.currentTimeMillis()
            val receipt = GuardianApprovalWorkReceipt.Grant(
                grant = GuardianApprovalGrantReceipt(
                    ruleId = RULE_ID,
                    useDayId = "fo-use-day",
                    grantedAtMs = now,
                    grantedMillis = 60_000L
                ),
                origin = GuardianApprovalGrantOrigin.DIRECT,
                useDayGenerationStartedAtMs = 0L
            )
            timeline.add("approval check sent for $GUARDIAN_WORKER_TARGET_PACKAGE")
            sendBroadcast(
                approvalCheckIntent(
                    action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED,
                    screenRequestId = checkNotNull(guardianScreenRequestId),
                    operationId = "fo-operation-${UUID.randomUUID()}",
                    checkId = "fo-check-${UUID.randomUUID()}",
                    receipt = receipt,
                    connectionId = checkNotNull(connectionId)
                )
            )
        }

        private fun sendBroadcast(intent: Intent) {
            context.sendBroadcast(intent.setPackage(context.packageName))
        }

        override fun close() {
            // A held read would block the worker through onDestroy.
            held.release()
            instrumentation.runOnMainSync { blocker.onDestroy() }
        }
    }

    private companion object {
        const val LOG_TAG = "FinalOwnerFindings"
        const val DENIED = "com.example.denied"
        const val ALLOWED = "com.example.allowed"
        const val GROUP = "denied-group"
        const val RULE_ID = "denied-rule"
        const val SYSTEM_UI = "com.android.systemui"
        const val LAUNCHER = "com.example.launcher"
        val ESSENTIAL = setOf(SYSTEM_UI, LAUNCHER)

        /** The wait for the held read to start. Setup is done, so seconds are plenty. */
        const val ENTER_TIMEOUT_MS = 10_000L

        /** A held read that nobody released. Only keeps a broken test from hanging the run. */
        const val HOLD_LIMIT_MS = 60_000L

        /** 300 ms open delay, plus a worker round and a main post. */
        const val SETTLE_PAST_OPEN_DELAY_MS = 1_000L

        const val REVISION_BUMP_TIMEOUT_MS = 10_000L
        const val BROADCAST_DISPATCH_PAUSE_MS = 1_000L

        /** After the REFRESH observation line: the request reaches the worker queue right after it. */
        const val QUEUE_HANDOFF_PAUSE_MS = 300L

        /** What a user would call "covered": the denial is shown while they still look at A. */
        const val FO3_USER_BOUND_MS = 5_000L

        /**
         * The notification ticker fires once a minute (ARB:1823-1840), so this covers one full
         * tick plus the time already spent. It is a measuring window, not a pass bound.
         */
        const val FO3_MEASURE_LIMIT_MS = 75_000L

        /** The gap tests stop well before the first minute tick, which would re-judge A. */
        const val FO3_GAP_MEASURE_LIMIT_MS = 10_000L

        fun deniedAppRule() = AppRuleSnapshot(
            appGroups = listOf(
                AppRuleAppGroup(
                    id = GROUP,
                    name = "Denied",
                    // The guardian target is in the group so its guardian screen is not auto
                    // dismissed as an allowed app.
                    selectedPackages = listOf(DENIED, GUARDIAN_WORKER_TARGET_PACKAGE)
                )
            ),
            appRules = listOf(
                AppRule(
                    id = RULE_ID,
                    name = "Denied rule",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(GROUP),
                    allowedMinutes = 1L
                )
            )
        )

        fun facts(
            wallMs: Long,
            elapsedMs: Long,
            kind: ObservationKind,
            front: String?,
            windowsReliable: Boolean = true,
            realEventPackage: String? = front,
            windowPackages: Set<String>? = null,
            staleWindowsCarrying: Set<String>? = null
        ): ForegroundFacts {
            val eventPackage = realEventPackage.takeIf { kind == ObservationKind.REAL_EVENT }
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
                applicationWindows = if (staleWindowsCarrying != null) {
                    // What ApplicationWindowProvenanceCache.resolve returns for an EMPTY read.
                    ApplicationWindowsFact(
                        packages = emptySet(),
                        readState = ForegroundReadState.EMPTY,
                        freshness = ApplicationWindowsFreshness.STALE,
                        stalePackages = staleWindowsCarrying
                    )
                } else {
                    val packages = windowPackages ?: setOfNotNull(front)
                    val unknownSlotCount = if (windowsReliable) 0 else 1
                    ApplicationWindowsFact(
                        packages = packages,
                        unknownSlotCount = unknownSlotCount,
                        // No application window and no unknown slot is an EMPTY read, as on a device.
                        readState = if (packages.isEmpty() && unknownSlotCount == 0) {
                            ForegroundReadState.EMPTY
                        } else {
                            readState
                        }
                    )
                },
                displayState = DisplayState.UNLOCKED
            )
        }
    }
}

/*
 * FO2 has no test. The path is AppRuleBlocker.onRepeatedRejection (ARB:1797-1809), reached only
 * when a worker rejects a submission twice in one call (ARB:5254-5268). Through the ports:
 *  - The first submit is rejected only by a worker that is not accepting or whose job is dead
 *    (SerializedDecisionWorker.kt:436-452). A test can make that happen, for example by throwing a
 *    CancellationException from the injected session repository.
 *  - The retry then calls ensureDecisionWorker (ARB:1176-1203), which replaces the dead worker with
 *    a fresh one: `accepting` starts true (SDW:346), the channel is UNLIMITED (SDW:347), and the
 *    job is a child of the blocker's own SupervisorJob scope (ARB:279). The fresh worker has
 *    run nothing yet, so nothing can have stopped it, and the retry is accepted.
 *  - Every submit runs on the main thread (postToOwner), and ensureDecisionWorker holds
 *    decisionWorkerLock, so no other thread can stop the fresh worker between install and submit.
 * A second rejection therefore needs a product change or a race the ports do not reach.
 */
