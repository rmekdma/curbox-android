package neth.iecal.curbox.blockers

import neth.iecal.curbox.utils.AppLog
import neth.iecal.curbox.domain.apprules.AtomicRestCycleStore
import neth.iecal.curbox.domain.apprules.BlockOverlayCoordinator
import neth.iecal.curbox.domain.apprules.ForegroundPresenceEvidence
import neth.iecal.curbox.domain.apprules.dropDeniedVerdictsForGonePackages
import neth.iecal.curbox.domain.apprules.overlayVerdicts
import neth.iecal.curbox.ui.overlay.BlockOverlayWindowManager

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import neth.iecal.curbox.Constants
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.R
import neth.iecal.curbox.domain.apprules.UsageResetRepository
import neth.iecal.curbox.domain.apprules.ForegroundObservationSource
import neth.iecal.curbox.data.models.AppBlockerWarningScreenConfig
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.GuardianApprovalGrantReceipt
import neth.iecal.curbox.data.models.GuardianApprovalGrantOrigin
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AppRuleEvaluation
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRuleEnforcement
import neth.iecal.curbox.domain.apprules.AppRuleMembershipResolver
import neth.iecal.curbox.domain.apprules.AppRulesEvaluation
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleReceiverLifecycle
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.AppRuleWallClockScheduler
import neth.iecal.curbox.domain.apprules.AppRuleWakeScheduler
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppUsageTrackingDecision
import neth.iecal.curbox.domain.apprules.AppUsageTrackingPolicy
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFreshness
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.AtomicConnectionScopedSourceOrderSequencer
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.PublicationStatus
import neth.iecal.curbox.domain.apprules.ForegroundEvidenceModule
import neth.iecal.curbox.domain.apprules.ForegroundEvidenceOutcome
import neth.iecal.curbox.domain.apprules.ForegroundEvidencePolicySnapshot
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.FollowUpKind
import neth.iecal.curbox.domain.apprules.AcceptedRuleRuntimeSnapshot
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DecisionOutcomeSink
import neth.iecal.curbox.domain.apprules.DecisionRequest
import neth.iecal.curbox.domain.apprules.DeadlineDrainStop
import neth.iecal.curbox.domain.apprules.DrainResult
import neth.iecal.curbox.domain.apprules.LifecycleGeneration
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.ObservationTrigger
import neth.iecal.curbox.domain.apprules.RecoveryOnlyStop
import neth.iecal.curbox.domain.apprules.RecheckPlanUpdate
import neth.iecal.curbox.domain.apprules.RuleRuntimeSnapshot
import neth.iecal.curbox.domain.apprules.RuntimePublication
import neth.iecal.curbox.domain.apprules.RuntimeRevision
import neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator
import neth.iecal.curbox.domain.apprules.GuardianApprovalCoordinator
import neth.iecal.curbox.domain.apprules.GuardianApprovalEvaluationRequest
import neth.iecal.curbox.domain.apprules.GuardianApprovalEvaluationStatus
import neth.iecal.curbox.domain.apprules.GuardianApprovalEvaluationWindow
import neth.iecal.curbox.domain.apprules.GuardianDismissalRequest
import neth.iecal.curbox.domain.apprules.GuardianApprovalPolicyFingerprint
import neth.iecal.curbox.domain.apprules.SettlementRequest
import neth.iecal.curbox.domain.apprules.SerializedDecisionWorker
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.domain.apprules.SubmissionResult
import neth.iecal.curbox.domain.apprules.StopReason
import neth.iecal.curbox.domain.apprules.SourceOrderIdentity
import neth.iecal.curbox.domain.apprules.TotalDrainDeadline
import neth.iecal.curbox.domain.apprules.UsageResetCommandPolicy
import neth.iecal.curbox.domain.apprules.UsageResetRequest
import neth.iecal.curbox.domain.apprules.LiveRuleNotificationFormatter
import neth.iecal.curbox.domain.apprules.LiveRuleNotificationModel
import neth.iecal.curbox.domain.apprules.LiveRuleNotificationStateCalculator
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.services.runAppRuleCheckAtSynchronousServiceBoundary
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import neth.iecal.curbox.ui.activity.GuardianApprovalTextFormatter
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.UseDayResetTime
import neth.iecal.curbox.utils.UsageResetManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID

/** Adapter-local identity for one installed worker instance. */
@JvmInline
private value class AppRuleWorkerInstanceToken(val value: Long)

private class GuardianApprovalEvaluationTestGate(
    val id: String,
    val acknowledgementPackage: String,
    val expiresAtElapsedMs: Long
) {
    val released = CompletableDeferred<Unit>()
    var consumed = false
    var operationId: String? = null
    var checkId: String? = null
}

/** Shares the DEBUG test gate across overlapping AppBlockerService feature instances. */
private object GuardianApprovalEvaluationTestGates {
    const val TIMEOUT_MS = 60_000L

    private val lock = Any()
    private var gate: GuardianApprovalEvaluationTestGate? = null

    fun arm(id: String, acknowledgementPackage: String): Boolean = synchronized(lock) {
        if (gate?.expiresAtElapsedMs?.let { it > SystemClock.elapsedRealtime() } == true) {
            return@synchronized false
        }
        gate = GuardianApprovalEvaluationTestGate(
            id = id,
            acknowledgementPackage = acknowledgementPackage,
            expiresAtElapsedMs = SystemClock.elapsedRealtime() + TIMEOUT_MS
        )
        true
    }

    fun release(id: String): GuardianApprovalEvaluationTestGate? = synchronized(lock) {
        val current = gate?.takeIf {
            it.id == id && it.expiresAtElapsedMs > SystemClock.elapsedRealtime()
        } ?: return@synchronized null
        if (!current.consumed) gate = null
        current
    }

    fun takePending(
        operationId: String,
        checkId: String
    ): GuardianApprovalEvaluationTestGate? = synchronized(lock) {
        val current = gate?.takeIf {
            !it.consumed && it.expiresAtElapsedMs > SystemClock.elapsedRealtime()
        } ?: gate?.takeIf {
            it.consumed && it.expiresAtElapsedMs > SystemClock.elapsedRealtime() &&
                it.operationId == operationId && it.checkId == checkId
        }
        if (current == null) {
            if (gate?.expiresAtElapsedMs?.let { it <= SystemClock.elapsedRealtime() } == true) {
                gate = null
            }
            return@synchronized null
        }
        if (!current.consumed) {
            current.consumed = true
            current.operationId = operationId
            current.checkId = checkId
        }
        current
    }

    fun finish(completed: GuardianApprovalEvaluationTestGate) = synchronized(lock) {
        if (gate === completed) gate = null
    }
}

/** Enforces the new atomic app-rule snapshot without changing the legacy blocker. */
class AppRuleBlocker(
    wakeScheduler: AppRuleWakeScheduler? = null,
    /** Builds the ports on every [setup]. Production uses [DefaultAppRuleDepsFactory]. */
    private val depsFactory: AppRuleDepsFactory = DefaultAppRuleDepsFactory,
    /** Runs owner work on the main looper. Tests pass a queue they run themselves. */
    private val ownerPost: OwnerPost = MainHandlerOwnerPost()
) {
    companion object {
        const val INTENT_ACTION_REFRESH_APP_RULES = "neth.iecal.curbox.refresh.app_rules"
        private const val MILLIS_PER_MINUTE = 60_000L
        internal const val OWNER_VIOLATION_TAG = "AppRuleOwner"
        private const val MAX_VISIBILITY_RETRIES = 3
        private const val SETTINGS_RETRY_BASE_DELAY_MS = 1_000L
        private const val SETTINGS_RETRY_CEILING_DELAY_MS = 30_000L
        private const val MAX_SCHEDULER_POST_ATTEMPTS = 3
        private const val VISIBILITY_RETRY_DELAY_MS = 250L
        private const val UNKNOWN_VISIBILITY_RECOVERY_DELAY_MS = 20_000L
        private const val EXTERNAL_EFFECT_RESERVED = 0
        private const val EXTERNAL_EFFECT_STARTING = 1
        private const val EXTERNAL_EFFECT_ARMED = 2
        private const val EXTERNAL_EFFECT_RUNNING = 3
        private const val EXTERNAL_EFFECT_FINISHED = 4
        private const val OBSERVATION_RECHECK_KEY = "\u0000foreground-observation"
        const val SETTLEMENT_WAKE_KEY = "\u0000app-rule-rollover-settlement"
        private const val REST_WAKE_KEY = "\u0000app-rule-rest"
        private const val GUARDIAN_DISMISSAL_WAKE_KEY = "\u0000app-rule-guardian-dismissal"
        private const val SCHEDULER_WAKE_ACTION =
            "neth.iecal.curbox.blockers.APP_RULE_SCHEDULER_WAKE"
        private const val EXTRA_SCHEDULER_PACKAGE =
            "neth.iecal.curbox.blockers.EXTRA_SCHEDULER_PACKAGE"
        private const val EXTRA_SCHEDULER_TOKEN =
            "neth.iecal.curbox.blockers.EXTRA_SCHEDULER_TOKEN"
        internal const val INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE =
            "neth.iecal.curbox.blockers.TEST_ARM_GUARDIAN_EVALUATION_GATE"
        internal const val INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE =
            "neth.iecal.curbox.blockers.TEST_RELEASE_GUARDIAN_EVALUATION_GATE"
        internal const val INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED =
            "neth.iecal.curbox.blockers.TEST_GUARDIAN_EVALUATION_GATE_REACHED"
        internal const val INTENT_ACTION_TEST_START_GUARDIAN_APPROVAL =
            "neth.iecal.curbox.blockers.TEST_START_GUARDIAN_APPROVAL"
        internal const val EXTRA_TEST_GATE_ID = "guardian_test_gate_id"
        internal const val EXTRA_TEST_ACK_PACKAGE = "guardian_test_ack_package"
        internal const val EXTRA_TEST_GUARDIAN_PACKAGE = "guardian_test_package"
        internal const val EXTRA_TEST_SCREEN_REQUEST_ID = "guardian_test_screen_request_id"
        internal const val EXTRA_TEST_RULE_ID = "guardian_test_rule_id"
        internal const val EXTRA_TEST_RULE_NAME = "guardian_test_rule_name"
        internal const val EXTRA_TEST_REASON = "guardian_test_reason"
        internal const val EXTRA_TEST_OPERATION_ID = "guardian_test_operation_id"
        internal const val EXTRA_TEST_CHECK_ID = "guardian_test_check_id"
        private const val GUARDIAN_APPROVAL_TEST_LOG_TAG = "GuardianApprovalE2E"

        /** Separate from [OWNER_VIOLATION_TAG]: owner log counts cited elsewhere must not move. */
        private const val SETUP_REJECTED_TAG = "AppRuleSetup"

        internal fun createGuardianApprovalIntent(
            context: Context,
            packageName: String,
            denials: List<AppRuleGuardianDenial>,
            screenRequestId: String = UUID.randomUUID().toString()
        ): Intent = Intent(context, GuardianApprovalActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(GuardianApprovalActivity.EXTRA_PACKAGE, packageName)
            putExtra(GuardianApprovalActivity.EXTRA_DENIALS, Gson().toJson(denials))
            putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
        }
    }

    internal var restCycleStoreProvider: (java.io.File) -> neth.iecal.curbox.domain.apprules.RestCycleStore = { AtomicRestCycleStore(it) }
    private lateinit var service: BaseBlockingService
    /** Captured outside runtimeLock; direct framework property reads never occur under the lock. */
    @Volatile private var servicePackageName: String = BuildConfig.APPLICATION_ID
    private lateinit var crashLogger: CrashLogger
    private lateinit var sessionRepository: CurrentUseDaySessionRepository
    private lateinit var usageResetRepository: UsageResetRepository
    private lateinit var settingsInput: AppRuleSettingsInput
    private lateinit var effects: AppRuleEffects
    internal var rolloverCoordinator: AppRuleRolloverCoordinator? = null

    private lateinit var enforcement: AppRuleEnforcement
    private val snapshot = AppRuleSnapshotCoordinator()
    private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val refreshMutex = Mutex()
    private val runtimeLock = Any()
    /** Serializes readiness, runtime capture, replacement, and installation as one handoff. */
    private val decisionWorkerLock = Any()
    @Volatile private var handlerInstance: Handler? = null
    private fun getHandler(): Handler {
        var h = handlerInstance
        if (h == null) {
            h = Handler(Looper.getMainLooper())
            handlerInstance = h
        }
        return h
    }

    /**
     * Runs [block] on the main looper, the only thread that touches wake scheduling. The caller
     * does not wait for it. A failure in one task never reaches the service or the next task:
     * cancellation is dropped silently and anything else is logged as non fatal. Nothing is
     * rethrown, because a Runnable on the main looper has no coroutine to catch it and the
     * process would die.
     */
    internal fun postToOwner(name: String, block: () -> Unit) {
        ownerPost.post(
            ownerTask(block) { logNonFatal(IllegalStateException("Owner task failed: $name", it)) }
        )
    }

    /**
     * Debug only. Warns when a wake scheduling access runs off the main looper. It only logs
     * because reflection tests still call these paths from the test thread.
     */
    private fun checkOwner(site: String) {
        if (!BuildConfig.DEBUG) return
        // A check must never break the caller. JVM unit tests have no Looper at all.
        runCatching {
            if (!ownerPost.isOwnerThread()) {
                // The stack tells a test driven call from a production one, because IO and
                // Default coroutine threads share their names.
                Log.w(
                    OWNER_VIOLATION_TAG,
                    "$site off main thread=${Thread.currentThread().name}",
                    Throwable()
                )
            }
        }
    }

    /** Main thread only. Created in [setup] and cleared in [destroyInternal]. */
    private var blockOverlay: BlockOverlayCoordinator? = null
    /**
     * Presence evidence of the newest observation submitted. Main thread only: every submit runs
     * on the main looper and the overlay block that reads it is posted there. Never set by the
     * worker.
     */
    private var latestPresenceEvidence = ForegroundPresenceEvidence()
    /** Denial rows of each covered app. The guardian screen opens with them after Home. */
    private val overlayDenials = java.util.concurrent.ConcurrentHashMap<String, List<AppRuleGuardianDenial>>()
    private val blockOverlayCheck = Runnable {
        try {
            blockOverlay?.onCheck(observationElapsedRealtimeMs())
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }
    private val blockOverlayOpenDelay = Runnable {
        try {
            blockOverlay?.onOpenDelayElapsed()
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }
    private val pluginSettlementWake = Channel<Unit>(Channel.CONFLATED)
    private var pluginSettlementJob: Job? = null
    private var settingsJob: kotlinx.coroutines.Job? = null

    /** Main thread. The last settings value that was applied. A refresh trigger publishes it again. */
    private var appliedSettings: Settings? = null
    private var notificationTickJob: kotlinx.coroutines.Job? = null
    private var liveNotificationJob: kotlinx.coroutines.Job? = null
    private val guardianApprovalCoordinator = GuardianApprovalCoordinator()
    @Volatile private var guardianConfirmationTimeoutJob: Job? = null
    @Volatile private var guardianConfirmationDeadlineElapsedRealtimeMs = 0L

    private val guardianEvaluationTestGateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!BuildConfig.DEBUG) return
            if (intent?.action == INTENT_ACTION_TEST_START_GUARDIAN_APPROVAL) {
                val targetPackage = intent.getStringExtra(EXTRA_TEST_GUARDIAN_PACKAGE)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: return
                val screenRequestId = intent.getStringExtra(EXTRA_TEST_SCREEN_REQUEST_ID)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: return
                val ruleId = intent.getStringExtra(EXTRA_TEST_RULE_ID)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: return
                val ruleName = intent.getStringExtra(EXTRA_TEST_RULE_NAME)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: return
                val reason = intent.getStringExtra(EXTRA_TEST_REASON)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: return
                runCatching {
                    service.startActivity(
                        createGuardianApprovalIntent(
                            context = service,
                            packageName = targetPackage,
                            denials = listOf(
                                AppRuleGuardianDenial(
                                    ruleId = ruleId,
                                    ruleName = ruleName,
                                    reason = reason
                                )
                            ),
                            screenRequestId = screenRequestId
                        )
                    )
                }.onSuccess {
                    AppLog.i(
                        GUARDIAN_APPROVAL_TEST_LOG_TAG,
                        "test_live_screen_started screen=$screenRequestId package=$targetPackage"
                    )
                }.onFailure(::logNonFatal)
                return
            }
            val gateId = intent?.getStringExtra(EXTRA_TEST_GATE_ID)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return
            when (intent.action) {
                INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE -> {
                    val acknowledgementPackage = intent.getStringExtra(EXTRA_TEST_ACK_PACKAGE)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val armed = GuardianApprovalEvaluationTestGates.arm(
                        id = gateId,
                        acknowledgementPackage = acknowledgementPackage
                    )
                    AppLog.i(
                        GUARDIAN_APPROVAL_TEST_LOG_TAG,
                        "service_gate_armed id=$gateId accepted=$armed pid=${android.os.Process.myPid()} instance=${System.identityHashCode(this@AppRuleBlocker)}"
                    )
                    sendGuardianEvaluationTestGateAcknowledgement(
                        action = INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE,
                        gateId = gateId,
                        acknowledgementPackage = acknowledgementPackage,
                        accepted = armed
                    )
                }
                INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE -> {
                    val gate = GuardianApprovalEvaluationTestGates.release(gateId) ?: return
                    gate.released.complete(Unit)
                    AppLog.i(
                        GUARDIAN_APPROVAL_TEST_LOG_TAG,
                        "service_gate_released id=$gateId accepted=true consumed=${gate.consumed} pid=${android.os.Process.myPid()} instance=${System.identityHashCode(this@AppRuleBlocker)}"
                    )
                    sendGuardianEvaluationTestGateAcknowledgement(
                        action = INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE,
                        gateId = gateId,
                        acknowledgementPackage = gate.acknowledgementPackage,
                        accepted = true
                    )
                }
            }
        }
    }

    @Volatile private var launchablePackages: Set<String> = emptySet()
    @Volatile private var essentialPackages: Set<String> = emptySet()
    private var packageScopeReader: AppRulePackageScopeReader? = null
    private var receiverLifecycle: AppRuleReceiverLifecycle? = null
    @Volatile private var setupReady = false
    /** The connection generation that has set up but not yet applied its first settings; 0 if none. */
    @Volatile private var awaitingSettingsGeneration = 0L
    @Volatile private var destroyed = false
    /** Set by the first [setup]. It never resets, so a blocker serves one connection. */
    private val setupStarted = AtomicBoolean(false)
    @Volatile private var resetTime = UseDayResetTime()
    @Volatile private var useDayGenerationStartedAtMs = 0L
    @Volatile private var overrideState = AppRuleOverrideState()
    @Volatile private var rolloverState = neth.iecal.curbox.data.models.AppRuleRolloverState()
    @Volatile
    private var usageTrackingDecision: AppUsageTrackingDecision = AppUsageTrackingPolicy.decide(
        statisticsTrackingEnabled = true,
        hasActiveTimeBasedRules = true
    )
    @Volatile private var lastPostedNotificationModel: LiveRuleNotificationModel? = null
    private data class PendingNotificationPublication(
        val token: Long,
        val model: LiveRuleNotificationModel
    )
    private val notificationPublicationSequence = AtomicLong(0L)
    private var pendingNotificationPublication: PendingNotificationPublication? = null
    @Volatile private var currentForegroundPackage: String? = null
    @Volatile private var lastNonessentialForegroundPackage: String? = null
    @Volatile private var currentForegroundEvidenceAtElapsedMs = 0L
    @Volatile private var suspendedForegroundPackage: String? = null
    @Volatile private var foregroundEvidenceSuspended = false
    @Volatile private var screenOnAwaitingUserPresent = false
    private val recheckGeneration = AtomicLong(0L)
    private val lifecycleGeneration = AtomicLong(0L)
    @Volatile private var serviceConnectionId: String = ""
    private val schedulerTokenSequence = AtomicLong(0L)
    private data class ScheduledWakeRegistration(
        val token: Long,
        val dueAtWallClockMs: Long
    )
    private val wakeSchedulerLock = Any()
    private val scheduledWakeRegistrations = mutableMapOf<String, ScheduledWakeRegistration>()
    private val latestRecheckPlanSourceOrderByPackage = mutableMapOf<String, SourceOrderIdentity>()
    private var pendingSchedulerWakeGeneration: Long? = null
    private val pendingSchedulerWakeByPackage = mutableMapOf<String, ScheduledWakeRegistration>()
    private var foregroundEvidenceModule = ForegroundEvidenceModule()
    private var foregroundObservationSource: ForegroundObservationSource? = null
    private var sourceOrderSequencer = AtomicConnectionScopedSourceOrderSequencer()
    private var decisionWorker: SerializedDecisionWorker? = null
    /** Distinguishes replacement workers that share one connection generation. */
    @Volatile private var currentWorkerInstanceToken: AppRuleWorkerInstanceToken? = null
    private val workerInstanceSequence = AtomicLong(0L)
    @Volatile private var latestRuntimeRevision = RuntimeRevision(0L)
    private val inFlightCallbacks = AtomicInteger(0)
    /** External calls reserve a permit here before leaving the lifecycle lock. */
    private val pendingExternalEffects = mutableSetOf<ExternalEffectPermit>()
    private val drainMonitor = Object()

    private data class RuleRuntime(
        val snapshot: AppRuleSnapshot,
        val resetTime: UseDayResetTime,
        val useDayGenerationStartedAtMs: Long,
        val overrideState: AppRuleOverrideState,
        val launchablePackages: Set<String>,
        val generation: Long
    )

    private data class CapturedForegroundObservation(
        val sourceOrderIdentity: neth.iecal.curbox.domain.apprules.SourceOrderIdentity,
        val facts: ForegroundFacts
    )

    private data class CapturedLifecycleBoundary(
        val connectionGeneration: Long,
        val recheckGeneration: Long,
        val foregroundEvidenceSuspended: Boolean
    )

    private class ExternalEffectPermit {
        val state = AtomicInteger(EXTERNAL_EFFECT_RESERVED)
        /** Guarded by runtimeLock; true only while the external invocation is executing. */
        var externalInvocationInProgress = false
        /** Guarded by runtimeLock; covers a synchronous or asynchronous posted callback body. */
        var postedCallbackInProgress = false
    }

    internal data class AppRuleDrainWorkSnapshot(
        val callbacks: Int
    ) {
        val hasWork: Boolean
            get() = callbacks > 0
    }

    internal data class DestroyDrainMeasurement(
        val requestedAtElapsedMs: Long,
        val deadlineElapsedMs: Long,
        val workAtInvalidation: AppRuleDrainWorkSnapshot,
        val workAtCompletion: AppRuleDrainWorkSnapshot,
        val workerResult: DrainResult.DeadlineDrain?,
        val schedulerCleanupCompleted: Boolean,
        val handlerCleanupCompleted: Boolean,
        val workerCleanupCompleted: Boolean,
        val scopeCleanupCompleted: Boolean,
        val receiverCleanupCompleted: Boolean,
        val effectDrainCompleted: Boolean,
        val completedAtElapsedMs: Long
    ) {
        val completed: Boolean
            get() = workerResult?.completed != false &&
                schedulerCleanupCompleted &&
                handlerCleanupCompleted &&
                workerCleanupCompleted &&
                scopeCleanupCompleted &&
                receiverCleanupCompleted &&
                effectDrainCompleted &&
                !workAtCompletion.hasWork &&
                completedAtElapsedMs <= deadlineElapsedMs

        val timedOut: Boolean
            get() = !completed
    }

    private data class ObservedForegroundOutcome(
        val outcome: ForegroundEvidenceOutcome?,
        val facts: ForegroundFacts,
        val capturedBoundary: CapturedLifecycleBoundary
    )

    /** Evidence snapshot kept internal so Android tests can exercise OEM failure combinations. */
    internal data class ApplicationWindowSnapshot(
        val packages: Set<String>,
        val stalePackages: Set<String> = emptySet(),
        val hasApplicationWindow: Boolean,
        val hasUnknownApplicationWindow: Boolean,
        val providerFailed: Boolean = false,
        /** Number of application windows, including windows whose root package is unavailable. */
        val applicationWindowCount: Int = packages.size,
        /** Exact number of application-window slots whose package could not be read. */
        val unknownSlotCount: Int = if (hasUnknownApplicationWindow) {
            (applicationWindowCount - packages.size).coerceAtLeast(1)
        } else {
            0
        },
        val freshness: ApplicationWindowsFreshness = ApplicationWindowsFreshness.FRESH,
        val capturedAtElapsedMs: Long = 0L
    )

    internal data class ActiveWindowSnapshot(
        val packageName: String?,
        val readFailed: Boolean = false
    )

    /** Test seams model framework snapshots that cannot be constructed with public setters. */
    internal var applicationWindowSnapshotProvider: (() -> ApplicationWindowSnapshot)? = null
    internal var activeWindowSnapshotProvider: (() -> ActiveWindowSnapshot)? = null

    internal var wallClockMsProvider: () -> Long = { System.currentTimeMillis() }
    internal var elapsedRealtimeMsProvider: () -> Long = { SystemClock.elapsedRealtime() }
    internal var recheckPostDelayed: ((Runnable, Long) -> Boolean)? = null
    /** Failure recovery uses an independent post seam so a dead primary adapter can re-arm. */
    internal var recheckRecoveryPostDelayed: ((Runnable, Long) -> Boolean)? = null
    internal var recheckRemoveCallback: ((Runnable) -> Unit)? = null
    /** Temporary seam for deterministic wake-reconciliation contract tests. */
    internal var visibleApplicationCheckPostDelayed: ((Runnable, Long) -> Boolean)? = null
    /** Temporary seam for observing removal of virtual wake-reconciliation callbacks. */
    internal var visibleApplicationCheckRemoveCallbacks: (() -> Unit)? = null
    /** Deterministic seam immediately before a Handler-backed callback is posted. */
    internal var handlerBeforeFrameworkPostObserver: (() -> Unit)? = null
    /** Temporary seams for deterministic screen and keyguard recovery contract tests. */
    internal var screenInteractiveProvider: (() -> Boolean)? = null
    internal var keyguardLockedProvider: (() -> Boolean)? = null
    internal var evaluationResultObserver: ((AppRulesEvaluation) -> Unit)? = null
    /** Deterministic seam for observing evaluator request cancellation at its child boundary. */
    internal var decisionRequestCancellationObserver: ((CancellationException) -> Unit)? = null
    /** Records the foreground-evidence state mutation after a provider-backed handler read. */
    internal var foregroundEvidenceRecordObserver: ((String) -> Unit)? = null
    /** Deterministic seam after an accessibility event read and before evidence mutation. */
    internal var foregroundEvidenceBeforeRecordObserver: (() -> Unit)? = null
    /** Temporary seam for forcing concurrent same-lifecycle worker recovery interleavings. */
    internal var decisionWorkerRecoveryAfterCapture: (() -> Unit)? = null
    /** Temporary seam for observing host publication before it reaches the worker handoff lock. */
    internal var runtimePublicationBeforeWorkerHandoff: ((RuntimeRevision) -> Unit)? = null
    /** Temporary seam for observing the external notification publication boundary. */
    internal var notificationPostObserver: ((LiveRuleNotificationModel) -> Unit)? = null
    /** Deterministic seam immediately before the real notification manager publication. */
    internal var notificationUpdateObserver: ((LiveRuleNotificationModel) -> Unit)? = null
    /** Deterministic seam after the final notification recheck and before manager publication. */
    internal var notificationBeforeFrameworkCallObserver:
        ((LiveRuleNotificationModel) -> Unit)? = null
    /** Test-only recorder immediately after the real notification manager publication returns. */
    internal var notificationPublicationObserver: ((LiveRuleNotificationModel) -> Unit)? = null
    /** Deterministic seam immediately before usage-reset completion broadcasts. */
    internal var usageResetCompletionPostObserver: ((UsageResetRequest, Boolean) -> Unit)? = null
    /** Records each actual completion broadcast immediately before Context.sendBroadcast. */
    internal var usageResetBroadcastObserver: ((Intent) -> Unit)? = null
    /** Deterministic seam after the final completion recheck and before Context.sendBroadcast. */
    internal var usageResetBeforeFrameworkCallObserver: ((Intent) -> Unit)? = null
    /** Deterministic seam immediately before scheduler Handler/alarm publication. */
    internal var recheckBeforeFrameworkPostObserver: ((String) -> Unit)? = null
    /** Deterministic seam immediately before AlarmManager publication. */
    internal var alarmBeforeFrameworkCallObserver: ((String) -> Unit)? = null
    /** Test-only recorder after AlarmManager publication returns. */
    internal var alarmPublicationObserver: ((String) -> Unit)? = null
    /** Deterministic seam at worker-generated recheck-plan delivery. */
    internal var recheckPlanDeliveryObserver: ((RecheckPlanUpdate) -> Unit)? = null
    /** Passive seam immediately at DecisionOutcomeSink.publish entry before external effects. */
    internal var decisionOutcomeSinkObserver: ((DecisionOutcome) -> Unit)? = null
    /** DEBUG-only signal after the guardian timeout delay and before its runtimeLock transition. */
    @VisibleForTesting
    @Volatile
    internal var guardianTimeoutPostDelayObserverForTest:
        ((GuardianApprovalCoordinator.CheckIdentity) -> Unit)? = null
    /** DEBUG-only completion signal after the real worker outcome handler returns. */
    @VisibleForTesting
    @Volatile
    internal var guardianOutcomeHandlerFinishedObserverForTest:
        ((GuardianApprovalCoordinator.CheckIdentity) -> Unit)? = null

    private var isDefaultWakeScheduler = false
    internal var wakeScheduler: AppRuleWakeScheduler? = wakeScheduler
        set(value) {
            field = value
            isDefaultWakeScheduler = false
            value?.onWake = { key, token ->
                onWakeFromScheduler(key, token)
            }
        }

    init {
        this.wakeScheduler = wakeScheduler
    }

    /**
     * Whether app rule enforcement is running. The service reads this one flag to choose between
     * the app rule path and the legacy usage tracker.
     */
    val isReady: Boolean get() = setupReady

    /**
     * Connects the blocker to [service]. It returns before the blocker is ready: the connection
     * becomes ready on the main looper when its first settings arrive, and until then every
     * input is dropped. [onReady] runs once in that same main looper task, after [isReady] turns
     * true and before the current screen is checked. It never runs for a connection that ended
     * first. If the first settings cannot be read, the connection stays not ready.
     *
     * A blocker serves one connection. Call [setup] once per instance, and never after
     * [onDestroy]. A rejected call does nothing but log: it neither touches the running
     * connection nor revives a destroyed one. Build a new blocker for a new connection.
     * AppBlockerService builds one blocker per service object and calls setup only from
     * onServiceConnected. That relies on the framework connecting a service object once, which
     * was read in the Android 13 AccessibilityServiceConnection source and seen across device
     * toggles. A rejection therefore means that reliance failed.
     */
    fun setup(service: BaseBlockingService, onReady: () -> Unit = {}) {
        if (destroyed || !setupStarted.compareAndSet(false, true)) {
            rejectSetup(if (destroyed) "after destroy" else "second setup")
            return
        }
        servicePackageName = service.packageName
        val nextServiceConnectionId = UUID.randomUUID().toString()
        val connectionGeneration = lifecycleGeneration.incrementAndGet()
        serviceConnectionId = nextServiceConnectionId
        val cancelledExternalEffects = synchronized(runtimeLock) {
            destroyed = false
            setupReady = false
            awaitingSettingsGeneration = 0L
            currentWorkerInstanceToken = null
            latestRecheckPlanSourceOrderByPackage.clear()
            pendingSchedulerWakeByPackage.clear()
            pendingSchedulerWakeGeneration = null
            // A reconnect must invalidate work captured by the previous service connection.
            recheckGeneration.incrementAndGet()
            pendingNotificationPublication = null
            cancelPendingExternalEffectsLocked()
        }
        repeat(cancelledExternalEffects) { finishDrainWork() }
        synchronized(decisionWorkerLock) {
            decisionWorker?.stop(
                RecoveryOnlyStop(
                    requestedAtElapsedMs = observationElapsedRealtimeMs(),
                    reason = StopReason.RECONNECT,
                    lifecycleGeneration = LifecycleGeneration(connectionGeneration)
                )
            )
            decisionWorker = null
        }
        settingsJob?.cancel()
        notificationTickJob?.cancel()
        cancelScheduledRechecks()
        handlerInstance?.removeCallbacksAndMessages(null)
        ownerPost.removeAll()
        receiverLifecycle?.unregister()?.forEach(::logNonFatal)
        receiverLifecycle = null
        // A reconnect owns a fresh scope. This cancels untracked refresh/notification jobs from
        // the previous connection instead of relying only on their generation checks.
        scope.cancel()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        currentForegroundPackage = null
        lastNonessentialForegroundPackage = null
        currentForegroundEvidenceAtElapsedMs = 0L
        suspendedForegroundPackage = null
        foregroundEvidenceSuspended = false
        screenOnAwaitingUserPresent = false
        lastPostedNotificationModel = null
        guardianApprovalCoordinator.currentOwner()?.let {
            guardianApprovalCoordinator.closeScreen(it.screenRequestId)
        }
        guardianConfirmationTimeoutJob?.cancel()
        guardianConfirmationTimeoutJob = null
        pendingSchedulerWakeGeneration = null
        this.service = service
        // Before the factory runs: if it throws, the old cover must already be gone.
        clearBlockOverlay()
        val deps = depsFactory.create(
            service,
            AppRuleDepsContext(
                wallClockMs = { wallClockMsProvider() },
                elapsedRealtimeMs = { elapsedRealtimeMsProvider() },
                rolloverWallClockMs = { observationWallClockMs() },
                onNonFatalError = ::logNonFatal
            )
        )
        if (wakeScheduler == null || isDefaultWakeScheduler) {
            isDefaultWakeScheduler = true
            wakeScheduler = deps.newWakeScheduler()
        }
        crashLogger = deps.crashLogger
        blockOverlay = try {
            BlockOverlayCoordinator(
                windows = deps.newBlockOverlayWindows(
                    ::overlayBoundsFor,
                    ::overlayReasonFor,
                    // A later cover must not show an old reason.
                    { packageName -> overlayDenials.remove(packageName) }
                ),
                scheduleCheck = { delayMs ->
                    getHandler().removeCallbacks(blockOverlayCheck)
                    getHandler().postDelayed(blockOverlayCheck, delayMs)
                },
                onError = ::logNonFatal,
                sendHome = { effects.pressHome() },
                scheduleOpen = { delayMs ->
                    getHandler().removeCallbacks(blockOverlayOpenDelay)
                    getHandler().postDelayed(blockOverlayOpenDelay, delayMs)
                },
                openGuardianScreen = ::openGuardianScreenFromOverlay,
                // Unknown state (null) allows the start, as before.
                canOpenNow = {
                    isScreenInteractive() != false && isDeviceKeyguardLocked() != true
                }
            )
        } catch (error: Throwable) {
            logNonFatal(error)
            null
        }
        foregroundEvidenceModule = ForegroundEvidenceModule()
        sourceOrderSequencer = AtomicConnectionScopedSourceOrderSequencer()
        foregroundObservationSource = deps.foregroundObservationSource
        sessionRepository = deps.sessionRepository
        usageResetRepository = deps.usageResetRepository
        enforcement = AppRuleEnforcement(sessionRepository)
        rolloverCoordinator = deps.rolloverCoordinator
        packageScopeReader = deps.packageScopeReader
        settingsInput = deps.settingsInput
        effects = deps.effects

        refreshPackageScope()
        // Enforcement starts when the first settings are applied. Until then every input is
        // dropped at captureLifecycleBoundary and the legacy usage tracker keeps recording.
        awaitingSettingsGeneration = connectionGeneration
        settingsJob = scope.launch {
            try {
                collectSettingsWithRetry(
                    input = settingsInput,
                    baseDelayMs = SETTINGS_RETRY_BASE_DELAY_MS,
                    ceilingDelayMs = SETTINGS_RETRY_CEILING_DELAY_MS,
                    onFailure = ::logNonFatal
                ) { settings ->
                    if (!acceptsSettings(connectionGeneration)) return@collectSettingsWithRetry
                    // Serialize settings emissions with the explicit refresh receiver. The
                    // post happens under the mutex, so the main looper applies publications in
                    // the same order the mutex admitted them.
                    refreshMutex.withLock {
                        postToOwner("settings refresh") {
                            // The first settings may be this change instead of the initial
                            // read. Newer than the initial value, so it is the one applied.
                            if (applyFirstSettings(connectionGeneration, settings, onReady)) {
                                return@postToOwner
                            }
                            val accepted = applyAndSubmitRuntimePublication(
                                connectionGeneration = connectionGeneration,
                                settings = settings
                            )
                            if (!isReadyForChecks(connectionGeneration)) return@postToOwner
                            if (accepted) {
                                postVisibleApplicationCheck(
                                    connectionGeneration = connectionGeneration,
                                    observationKind = ObservationKind.REFRESH
                                )
                            }
                            updateLiveNotification()
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logNonFatal(error)
            }
        }
        scope.launch {
            try {
                val initialSettings = settingsInput.readInitial()
                postToOwner("initial settings") {
                    // Dropped when a change already made this connection ready, or when the
                    // connection ended while the read was running.
                    applyFirstSettings(connectionGeneration, initialSettings, onReady)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Not ready. The change flow may still deliver the first settings.
                logNonFatal(error)
            }
        }
    }

    /** True while [connectionGeneration] is the live connection and can still take settings. */
    private fun acceptsSettings(connectionGeneration: Long): Boolean =
        !destroyed && lifecycleGeneration.get() == connectionGeneration &&
            (setupReady || awaitingSettingsGeneration == connectionGeneration)

    /**
     * Main thread. Returns false when this connection is not waiting for settings: it is already
     * ready, or it ended. Otherwise [settings] is consumed and the result is true, including
     * when applying them failed and the connection keeps waiting.
     * The generation is checked here, in the same task that makes the transition, so a read
     * that finishes after [onDestroy] or a reconnect changes nothing.
     */
    private fun applyFirstSettings(
        connectionGeneration: Long,
        settings: Settings,
        onReady: () -> Unit
    ): Boolean {
        if (destroyed ||
            lifecycleGeneration.get() != connectionGeneration ||
            awaitingSettingsGeneration != connectionGeneration
        ) return false
        try {
            synchronized(runtimeLock) {
                resetTime = safeResetTime(settings.useDayResetHour, settings.useDayResetMinute)
                useDayGenerationStartedAtMs = settings.useDayGenerationStartedAtMs
                overrideState = settings.appRuleOverrideState
                val initial = settings.appRuleSnapshot
                snapshot.accept(initial)
                usageTrackingDecision = AppUsageTrackingPolicy.decide(
                    statisticsTrackingEnabled = settings.isAppUsageTrackingEnabled,
                    hasActiveTimeBasedRules = initial.appRules.any { it.isActive }
                )
            }
            createDecisionWorker(connectionGeneration)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Still waiting. A later settings value tries again.
            logNonFatal(error)
            return true
        }
        appliedSettings = settings
        awaitingSettingsGeneration = 0L
        setupReady = true
        startNotificationTicker(connectionGeneration)
        updateLiveNotification()
        scheduleNextSettlementAlarm()
        startPluginSettlement()
        // The work that needs a ready blocker, then one look at what is already on screen.
        // Reconnection does not guarantee a new window event, and an app that the rules deny
        // may have opened while the settings were loading.
        onReady()
        postVisibleApplicationCheck(connectionGeneration = connectionGeneration)
        return true
    }


    fun setupReceivers() {
        if (!setupReady) return
        val filter = IntentFilter(INTENT_ACTION_REFRESH_APP_RULES)
        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val guardianFilter = IntentFilter().apply {
            addAction(GuardianApprovalActivity.INTENT_ACTION_CLOSED)
            addAction(GuardianApprovalActivity.INTENT_ACTION_OPENED)
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED)
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY)
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER)
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_OFFER_INVALIDATED)
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_LAUNCH_FAILED)
        }
        val lifecycle = AppRuleReceiverLifecycle(
            registrations = listOf(
                AppRuleReceiverLifecycle.Registration(
                    register = {
                        ContextCompat.registerReceiver(
                            service,
                            refreshReceiver,
                            filter,
                            ContextCompat.RECEIVER_EXPORTED
                        )
                    },
                    unregister = { service.unregisterReceiver(refreshReceiver) }
                ),
                AppRuleReceiverLifecycle.Registration(
                    register = {
                        ContextCompat.registerReceiver(
                            service,
                            packageReceiver,
                            packageFilter,
                            ContextCompat.RECEIVER_EXPORTED
                        )
                    },
                    unregister = { service.unregisterReceiver(packageReceiver) }
                ),
                AppRuleReceiverLifecycle.Registration(
                    register = {
                        ContextCompat.registerReceiver(
                            service,
                            screenReceiver,
                            screenFilter,
                            ContextCompat.RECEIVER_EXPORTED
                        )
                    },
                    unregister = { service.unregisterReceiver(screenReceiver) }
                ),
                AppRuleReceiverLifecycle.Registration(
                    register = {
                        ContextCompat.registerReceiver(
                            service,
                            schedulerWakeReceiver,
                            IntentFilter(SCHEDULER_WAKE_ACTION),
                            ContextCompat.RECEIVER_NOT_EXPORTED
                        )
                    },
                    unregister = { service.unregisterReceiver(schedulerWakeReceiver) }
                ),
                AppRuleReceiverLifecycle.Registration(
                    register = {
                        ContextCompat.registerReceiver(
                            service,
                            guardianReceiver,
                            guardianFilter,
                            ContextCompat.RECEIVER_NOT_EXPORTED
                        )
                    },
                    unregister = { service.unregisterReceiver(guardianReceiver) }
                )
            ) + if (BuildConfig.DEBUG) {
                listOf(
                    AppRuleReceiverLifecycle.Registration(
                        register = {
                            ContextCompat.registerReceiver(
                                service,
                                guardianEvaluationTestGateReceiver,
                                IntentFilter().apply {
                                    addAction(INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE)
                                    addAction(INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE)
                                    addAction(INTENT_ACTION_TEST_START_GUARDIAN_APPROVAL)
                                },
                                ContextCompat.RECEIVER_EXPORTED
                            )
                        },
                        unregister = {
                            service.unregisterReceiver(guardianEvaluationTestGateReceiver)
                        }
                    )
                )
            } else {
                emptyList()
            },
            isReady = { setupReady }
        )
        receiverLifecycle?.unregister()?.forEach(::logNonFatal)
        receiverLifecycle = lifecycle
        try {
            lifecycle.register()
            service.sendBroadcast(
                Intent(GuardianApprovalActivity.INTENT_ACTION_STATE_REQUEST)
                    .setPackage(service.packageName)
                    .putExtra(
                        GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                        serviceConnectionId
                    )
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logNonFatal(error)
        }
    }

    /** Fresh connection initialization only; setup has just reset its connection-scoped sequencer. */
    private fun createDecisionWorker(connectionGeneration: Long): SerializedDecisionWorker =
        synchronized(decisionWorkerLock) {
            val acceptedRuntime = synchronized(runtimeLock) {
                val initialRevision = RuntimeRevision(0L)
                latestRuntimeRevision = initialRevision
                AcceptedRuleRuntimeSnapshot(
                    runtime = ruleRuntimeSnapshotLocked(),
                    runtimeRevision = initialRevision
                )
            }
            checkNotNull(installDecisionWorkerLocked(connectionGeneration, acceptedRuntime))
        }

    /** Same-lifecycle recovery must inherit host freshness instead of reinitializing it. */
    private fun installDecisionWorkerLocked(
        connectionGeneration: Long,
        acceptedRuntime: AcceptedRuleRuntimeSnapshot,
        requireReadyForSubmission: Boolean = false
    ): SerializedDecisionWorker? {
        synchronized(runtimeLock) {
            if (requireReadyForSubmission && !isReadyForChecks(connectionGeneration)) {
                return null
            }
            // Invalidate the old instance before stopping it. A replacement can share this
            // connection generation, so lifecycle and runtime revisions are not sufficient.
            currentWorkerInstanceToken = null
        }
        decisionWorker?.stop(
            RecoveryOnlyStop(
                requestedAtElapsedMs = observationElapsedRealtimeMs(),
                reason = StopReason.RECONNECT,
                lifecycleGeneration = LifecycleGeneration(connectionGeneration)
            )
        )
        val worker = synchronized(runtimeLock) {
            if (requireReadyForSubmission && !isReadyForChecks(connectionGeneration)) {
                return null
            }
            val workerInstanceToken =
                AppRuleWorkerInstanceToken(workerInstanceSequence.incrementAndGet())
            SerializedDecisionWorker(
                lifecycleGeneration = LifecycleGeneration(connectionGeneration.coerceAtLeast(1L)),
                acceptedRuntime = acceptedRuntime,
                repository = sessionRepository,
                outcomeSink = object : DecisionOutcomeSink {
                    override fun publish(outcome: DecisionOutcome) {
                        // Observers run on the worker before the post. A test that waits inside
                        // one must not hold the main looper.
                        decisionOutcomeSinkObserver?.invoke(outcome)
                        // The whole body moves together so outcomes keep their arrival order.
                        postToOwner("decision outcome") {
                        when (outcome) {
                            is DecisionOutcome.EnforcementOutcome -> {
                                applyBlockOverlay(outcome, workerInstanceToken)
                            }
                            is DecisionOutcome.EvaluationReady -> {
                                observeWorkerEvaluation(
                                    workerInstanceToken,
                                    outcome.request,
                                    outcome.accepted,
                                    outcome.packageName,
                                    outcome.evaluation
                                )
                            }
                            is DecisionOutcome.GuardianApprovalEvaluationReady -> {
                                publishGuardianApprovalEvaluation(
                                    outcome,
                                    workerInstanceToken
                                )
                            }
                            is DecisionOutcome.RestBoundaryReady -> {
                                synchronized(runtimeLock) {
                                    if (isReadyForChecks() && workerInstanceMatchesLocked(workerInstanceToken) &&
                                        outcome.lifecycleGeneration == currentLifecycleGeneration() &&
                                        outcome.runtimeRevision == latestRuntimeRevision
                                    ) {
                                        if (outcome.dueAtWallMs == null) cancelScheduledRecheck(REST_WAKE_KEY)
                                        else scheduleRecheckAtWallClock(REST_WAKE_KEY, outcome.dueAtWallMs)
                                    }
                                }
                            }
                            is DecisionOutcome.GuardianDismissalReady -> {
                                publishGuardianDismissal(outcome, workerInstanceToken)
                            }
                            is DecisionOutcome.RecheckPlanReady -> {
                                applyRecheckPlan(workerInstanceToken, outcome.update)
                            }
                            is DecisionOutcome.UsageResetFinished -> {
                                publishUsageResetComplete(
                                    workerInstanceToken,
                                    outcome.request,
                                    outcome.succeeded
                                )
                            }
                            is DecisionOutcome.SettlementFinished -> {
                                onSettlementFinished(workerInstanceToken, outcome)
                            }
                        }
                        }
                    }
                },
                workerScope = scope,
                onNonFatalError = ::logNonFatal,
                onRequestCancellation = { error ->
                    decisionRequestCancellationObserver?.invoke(error)
                },
                usageResetRepository = usageResetRepository,
                enforcement = enforcement,
                elapsedRealtimeMs = { observationElapsedRealtimeMs() },
                coordinator = rolloverCoordinator,
                restStore = restCycleStoreProvider(service.filesDir)
            ).also {

                currentWorkerInstanceToken = workerInstanceToken
            }
        }
        decisionWorker = worker
        return worker
    }

    private fun ensureDecisionWorker(connectionGeneration: Long): SerializedDecisionWorker? =
        synchronized(decisionWorkerLock) {
            if (!isReadyForChecks(connectionGeneration)) return@synchronized null
            decisionWorker?.let { worker ->
                if (worker.isReadyForSubmission()) return@synchronized worker
                worker.stop(
                    RecoveryOnlyStop(
                        requestedAtElapsedMs = observationElapsedRealtimeMs(),
                        reason = StopReason.REPLACEMENT,
                        lifecycleGeneration = LifecycleGeneration(connectionGeneration)
                    )
                )
                decisionWorker = null
            }
            check(::sessionRepository.isInitialized) { "app-rule session repository is not ready" }
            val acceptedRuntime = synchronized(runtimeLock) {
                AcceptedRuleRuntimeSnapshot(
                    runtime = ruleRuntimeSnapshotLocked(),
                    runtimeRevision = latestRuntimeRevision
                )
            }
            decisionWorkerRecoveryAfterCapture?.invoke()
            installDecisionWorkerLocked(
                connectionGeneration = connectionGeneration,
                acceptedRuntime = acceptedRuntime,
                requireReadyForSubmission = true
            )
        }

    private fun ruleRuntimeSnapshot(): RuleRuntimeSnapshot = synchronized(runtimeLock) {
        ruleRuntimeSnapshotLocked()
    }

    private fun ruleRuntimeSnapshotLocked(): RuleRuntimeSnapshot =
        RuleRuntimeSnapshot(
            snapshot = snapshot.snapshot(),
            resetTime = resetTime,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            overrideState = overrideState,
            launchablePackages = launchablePackages,
            evidencePolicy = ForegroundEvidencePolicySnapshot(
                essentialPackages = essentialPackages +
                    setOf(servicePackageName, Constants.SYSTEM_UI_PACKAGE_NAME)
            ),
            usageTrackingDecision = usageTrackingDecision
        )

    /**
     * Main thread. The one place a runtime publication gets its source order identity and
     * revision, in the same task that applies [settings], so both follow apply order. False when
     * the connection is not ready or ended, and then nothing is published.
     */
    private fun applyAndSubmitRuntimePublication(
        connectionGeneration: Long,
        settings: Settings
    ): Boolean {
        checkOwner("applyAndSubmitRuntimePublication")
        if (!isReadyForChecks(connectionGeneration)) return false
        val sourceOrderIdentity = sourceOrderSequencer.nextSourceOrderIdentity()
        val runtimeRevision = RuntimeRevision(latestRuntimeRevision.value + 1L)
        applySettingsSnapshot(
            settings = settings,
            runtimeRevision = runtimeRevision,
            connectionGeneration = connectionGeneration
        )
        val accepted = isAcceptedRuntimeRevision(runtimeRevision)
        if (accepted) {
            appliedSettings = settings
            runtimePublicationBeforeWorkerHandoff?.invoke(runtimeRevision)
            submitRuntimePublication(
                connectionGeneration = connectionGeneration,
                sourceOrderIdentity = sourceOrderIdentity,
                runtimeRevision = runtimeRevision
            )
            enqueueCurrentGuardianApprovalEvaluation(connectionGeneration)
            enqueueGuardianDismissalCheck()
            scheduleNextSettlementAlarm()
        }
        return accepted
    }

    /**
     * Main thread. A publication without a settings value: it takes a new identity and revision
     * here and runs the same publication steps as a settings value, with the settings that were
     * last applied. Does nothing before the first settings were applied.
     */
    private fun publishRefreshTrigger(connectionGeneration: Long) {
        checkOwner("publishRefreshTrigger")
        publishTriggerPublication(connectionGeneration)
        if (!isReadyForChecks(connectionGeneration)) return
        // A refresh is also useful when the package reader returned the same set: the
        // window/root provider may have recovered since the last event.
        postVisibleApplicationCheck(
            connectionGeneration = connectionGeneration,
            observationKind = ObservationKind.REFRESH
        )
        updateLiveNotification()
    }

    /**
     * Main thread. The publication steps of a trigger without the visible application check.
     * False when nothing was published: not ready, no settings applied yet, or the connection
     * ended.
     */
    private fun publishTriggerPublication(connectionGeneration: Long): Boolean {
        checkOwner("publishTriggerPublication")
        if (!isReadyForChecks(connectionGeneration)) return false
        val settings = appliedSettings ?: return false
        return applyAndSubmitRuntimePublication(
            connectionGeneration = connectionGeneration,
            settings = settings
        )
    }

    private fun submitRuntimePublication(
        connectionGeneration: Long,
        sourceOrderIdentity: SourceOrderIdentity,
        runtimeRevision: RuntimeRevision
    ) {
        val normalizedConnectionGeneration = connectionGeneration.coerceAtLeast(1L)
        if (!isReadyForChecks(normalizedConnectionGeneration)) return
        val nowWallMs = observationWallClockMs()
        val nowElapsedMs = observationElapsedRealtimeMs()
        val request = DecisionRequest(
            sourceOrderIdentity = sourceOrderIdentity,
            lifecycleGeneration = LifecycleGeneration(normalizedConnectionGeneration),
            reason = ObservationKind.REFRESH,
            observation = ForegroundFacts(
                capturedAtWallMs = nowWallMs,
                capturedAtElapsedMs = nowElapsedMs,
                signal = SignalFact(kind = ObservationKind.REFRESH),
                displayState = DisplayState.UNLOCKED
            ),
            runtimePublication = RuntimePublication(
                runtimeRevision = runtimeRevision,
                candidateRuntime = ruleRuntimeSnapshot()
            )
        )
        submitDecisionRequest(
            request = request,
            connectionGeneration = normalizedConnectionGeneration,
            operation = "runtime publication"
        )
    }

    /**
     * Takes DEFERRED outcomes on purpose. Launcher, Curbox and keyguard observations are DEFERRED
     * with no package decision, and they are exactly the ones that lift the cover.
     */
    private fun applyBlockOverlay(
        outcome: DecisionOutcome.EnforcementOutcome,
        workerInstanceToken: AppRuleWorkerInstanceToken
    ) {
        try {
            if (!isCurrentWorkerOutcome(outcome, workerInstanceToken)) return
            val verdicts = outcome.overlayVerdicts()
            // Built on its own guard: a failure here may cost the guardian screen its payload, never the cover.
            val denials = try {
                outcome.packageDecisions
                    .filter { !it.isAllowed }
                    .associate { it.packageName to guardianDenialRows(it.evaluation, it.denyingRuleNames) }
            } catch (error: Throwable) {
                logNonFatal(error)
                emptyMap()
            }
            getHandler().post {
                try {
                    if (!isCurrentWorkerOutcome(outcome, workerInstanceToken)) {
                        return@post
                    }
                    // The outcome's own window view is from submit time. A newer observation may
                    // have moved the screen on while the worker evaluated, so a denial for an app
                    // that main already saw leave must not cover the app now in front.
                    val applied = dropDeniedVerdictsForGonePackages(
                        verdicts,
                        latestPresenceEvidence
                    )
                    applied.keys.forEach { overlayDenials.remove(it) }
                    overlayDenials += denials.filterKeys { it in applied }
                    blockOverlay?.onObservation(
                        applied,
                        outcome.windowView,
                        observationElapsedRealtimeMs()
                    )
                } catch (error: Throwable) {
                    logNonFatal(error)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }

    /**
     * Runs after the overlay has sent Home. The only place that opens the guardian screen for a
     * denial. It does not reserve a coordinator owner: the Activity reports OPENED itself, and a
     * screen that never opens must not block the next denial.
     */
    private fun openGuardianScreenFromOverlay(packageName: String) {
        val denials = overlayDenials[packageName]?.takeIf { it.isNotEmpty() }
        if (denials == null) {
            // The app stays denied without a guardian screen, so make that visible.
            logNonFatal(IllegalStateException("No denial rows to open the guardian screen for $packageName"))
            return
        }
        effects.startActivity(createGuardianApprovalIntent(service, packageName, denials))
    }

    /**
     * Text for the cover, from the same denial snapshot the guardian screen opens with. A
     * formatting failure is logged and the cover shows without text.
     */
    private fun overlayReasonFor(packageName: String): CharSequence? = try {
        overlayDenials[packageName]?.takeIf { it.isNotEmpty() }
            ?.let { GuardianApprovalTextFormatter.formatDenials(service, it, includeStatus = false) }
    } catch (error: Throwable) {
        logNonFatal(error)
        null
    }

    private fun clearBlockOverlay() {
        overlayDenials.clear()
        try {
            handlerInstance?.removeCallbacks(blockOverlayCheck)
            handlerInstance?.removeCallbacks(blockOverlayOpenDelay)
            blockOverlay?.clear()
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }

    /**
     * Bounds of the denied app's own window, or null to cover the whole screen. Only a split
     * screen needs bounds; a lone app window fills the display.
     */
    private fun overlayBoundsFor(packageName: String): Rect? {
        val applicationWindows = service.windows
            ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .orEmpty()
        if (applicationWindows.size <= 1) return null
        val window = applicationWindows.firstOrNull { packageNameForWindow(it) == packageName }
            ?: return null
        return Rect().also { window.getBoundsInScreen(it) }
    }

    /** DEFERRED outcomes count too: they carry the launcher, Curbox and keyguard observations. */
    private fun isCurrentWorkerOutcome(
        outcome: DecisionOutcome.EnforcementOutcome,
        workerInstanceToken: AppRuleWorkerInstanceToken
    ): Boolean = synchronized(runtimeLock) {
        isReadyForChecks() &&
            outcome.lifecycleGeneration == currentLifecycleGeneration() &&
            workerInstanceMatchesLocked(workerInstanceToken) &&
            outcome.acceptedRuntimeRevision == latestRuntimeRevision &&
            (outcome.publicationStatus == PublicationStatus.PUBLISHED ||
                outcome.publicationStatus == PublicationStatus.DEFERRED)
    }

    private fun observeWorkerEvaluation(
        workerInstanceToken: AppRuleWorkerInstanceToken,
        request: DecisionRequest,
        accepted: AcceptedRuleRuntimeSnapshot,
        packageName: String,
        evaluation: AppRulesEvaluation
    ) {
        if (!isCurrentWorkerRequest(workerInstanceToken, request, accepted)) return
        val evidenceAtElapsedMs = observationElapsedRealtimeMs()
        synchronized(runtimeLock) {
            if (!isCurrentWorkerRequestLocked(workerInstanceToken, request, accepted) ||
                foregroundEvidenceSuspended
            ) return
            if (request.reason != ObservationKind.SYNTHETIC_RECHECK) {
                recordForegroundEvidence(
                    packageName = packageName,
                    evidenceAtElapsedMs = evidenceAtElapsedMs
                )
            }
        }
        if (!isCurrentWorkerRequest(workerInstanceToken, request, accepted)) return
        val observer = evaluationResultObserver ?: return
        val permit = synchronized(runtimeLock) {
            reserveExternalEffectLocked {
                isCurrentWorkerRequestLocked(workerInstanceToken, request, accepted)
            }
        } ?: return
        try {
            if (!startExternalEffect(permit) {
                    isCurrentWorkerRequestLocked(workerInstanceToken, request, accepted)
                }
            ) return
            if (!isCurrentWorkerRequest(workerInstanceToken, request, accepted)) return
            if (!beginExternalEffectCall(permit) {
                    isCurrentWorkerRequestLocked(workerInstanceToken, request, accepted)
                }
            ) return
            observer(evaluation)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        } finally {
            completeExternalEffectCall(permit)
            finishExternalEffect(permit)
        }
    }

    private fun isCurrentWorkerRequest(
        workerInstanceToken: AppRuleWorkerInstanceToken,
        request: DecisionRequest,
        accepted: AcceptedRuleRuntimeSnapshot
    ): Boolean = synchronized(runtimeLock) {
        isCurrentWorkerRequestLocked(workerInstanceToken, request, accepted)
    }

    private fun isCurrentWorkerRequestLocked(
        workerInstanceToken: AppRuleWorkerInstanceToken,
        request: DecisionRequest,
        accepted: AcceptedRuleRuntimeSnapshot
    ): Boolean =
        isReadyForChecks() &&
            request.lifecycleGeneration == currentLifecycleGeneration() &&
            workerInstanceMatchesLocked(workerInstanceToken) &&
            accepted.runtimeRevision == latestRuntimeRevision

    /** Private compatibility seam for the direct scheduler tests; production supplies the token. */
    private fun applyRecheckPlan(update: RecheckPlanUpdate) {
        applyRecheckPlan(workerInstanceToken = null, update = update)
    }

    private fun applyRecheckPlan(
        workerInstanceToken: AppRuleWorkerInstanceToken?,
        update: RecheckPlanUpdate
    ) {
        val permit = synchronized(runtimeLock) {
            if (!isCurrentWorkerRecheckBaseLocked(workerInstanceToken, update)) {
                return@synchronized null
            }
            val latestSourceOrder = latestRecheckPlanSourceOrderByPackage[update.packageName]
            if (latestSourceOrder != null &&
                update.sourceOrderIdentity.value < latestSourceOrder.value
            ) {
                return@synchronized null
            }
            latestRecheckPlanSourceOrderByPackage[update.packageName] =
                update.sourceOrderIdentity
            reserveExternalEffectLocked {
                isCurrentWorkerRecheckLocked(workerInstanceToken, update)
            }
        } ?: return
        try {
            recheckPlanDeliveryObserver?.let { observer ->
                observer(update)
            }
            if (!startExternalEffect(permit) {
                    isCurrentWorkerRecheckLocked(workerInstanceToken, update)
                }
            ) return
            // Revalidate immediately after the delivery barrier and before scheduler state or
            // registration changes. Destroy can cancel the reserved permit while the observer is
            // blocked.
            checkOwner("applyRecheckPlan")
            synchronized(wakeSchedulerLock) {
                if (!isCurrentWorkerRecheck(workerInstanceToken, update)) return
                val plan = update.plan
                if (plan == null) {
                    cancelScheduledRecheckLocked(update.packageName)
                } else {
                    scheduleRecheckAtWallClockLocked(
                        packageName = update.packageName,
                        dueAtWallClockMs = plan.dueAtWallClockMs
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        } finally {
            finishExternalEffect(permit)
        }
    }

    private fun isCurrentWorkerRecheck(
        workerInstanceToken: AppRuleWorkerInstanceToken?,
        update: RecheckPlanUpdate
    ): Boolean = synchronized(runtimeLock) {
        isCurrentWorkerRecheckLocked(workerInstanceToken, update)
    }

    private fun isCurrentWorkerRecheckLocked(
        workerInstanceToken: AppRuleWorkerInstanceToken?,
        update: RecheckPlanUpdate
    ): Boolean =
        isCurrentWorkerRecheckBaseLocked(workerInstanceToken, update) &&
            latestRecheckPlanSourceOrderByPackage[update.packageName] ==
                update.sourceOrderIdentity

    private fun isCurrentWorkerRecheckBaseLocked(
        workerInstanceToken: AppRuleWorkerInstanceToken?,
        update: RecheckPlanUpdate
    ): Boolean =
        isReadyForChecks() &&
            !foregroundEvidenceSuspended &&
            update.lifecycleGeneration == currentLifecycleGeneration() &&
            (workerInstanceToken == null || workerInstanceMatchesLocked(workerInstanceToken)) &&
            latestRuntimeRevision == update.acceptedRuntimeRevision

    fun doAppRuleCheck(event: AccessibilityEvent?) {
        if (event == null) return
        val capturedBoundary = captureLifecycleBoundary() ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val eventPackageName = event.packageName?.toString()?.trim().orEmpty()
        if (eventPackageName.isBlank()) return

        val packageChanged = eventPackageName != currentForegroundPackage
        if (isNonessentialPackage(eventPackageName)) {
            // Keep the last concrete target available for a concurrent SCREEN_OFF callback. The
            // worker still owns the authoritative classification; this is only raw evidence.
            foregroundEvidenceBeforeRecordObserver?.invoke()
            recordForegroundEvidenceIfCurrent(
                packageName = eventPackageName,
                evidenceAtElapsedMs = observationElapsedRealtimeMs(),
                expectedConnectionGeneration = capturedBoundary.connectionGeneration,
                expectedRecheckGeneration = capturedBoundary.recheckGeneration,
                requireSuspended = capturedBoundary.foregroundEvidenceSuspended
            )
        }
        if (packageChanged) {
            updateLiveNotification(eventPackageName)
        }
        submitForegroundDecision(
            event = event,
            kind = ObservationKind.REAL_EVENT,
            capturedBoundary = capturedBoundary
        )
    }

    /** Called by the scheduler adapter when a delayed wall-clock plan becomes runnable. */
    internal fun onSchedulerWake() {
        onSchedulerWake(recheckGeneration.get())
    }

    private fun onSchedulerWake(
        expectedGeneration: Long,
        packageName: String? = null,
        registration: ScheduledWakeRegistration? = null
    ) {
        val connectionGeneration = synchronized(runtimeLock) {
            if (!isReadyForChecks() || recheckGeneration.get() != expectedGeneration) return
            packageName?.let { key ->
                registration?.let { pendingWake ->
                    pendingSchedulerWakeByPackage[key] = pendingWake
                }
            }
            if (pendingSchedulerWakeGeneration == expectedGeneration) return
            pendingSchedulerWakeGeneration = expectedGeneration
            lifecycleGeneration.get()
        }
        postVisibleApplicationCheck(
            connectionGeneration = connectionGeneration,
            observationKind = ObservationKind.REFRESH
        )
    }

    /** Enqueues a reset behind the worker's already accepted foreground observations. */
    internal fun submitUsageReset(packages: Set<String>, requestId: String): Boolean {
        val normalizedPackages = packages.map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
        if (normalizedPackages.isEmpty() || !isReadyForChecks()) return false
        val runtime = captureRuleRuntime()
        val resetAtMs = observationWallClockMs()
        val request = UsageResetRequest(
            useDayId = ConfigurableUseDayCalculator(resetTime = runtime.resetTime).idAt(resetAtMs),
            generationStartedAtMs = runtime.useDayGenerationStartedAtMs,
            packageNames = normalizedPackages,
            resetAtMs = resetAtMs,
            requestId = requestId
        )
        val workerAndToken = synchronized(decisionWorkerLock) {
            decisionWorker to synchronized(runtimeLock) { currentWorkerInstanceToken }
        }
        val worker = workerAndToken.first
        val result = worker?.submitUsageReset(
            request = request,
            resetAtElapsedMs = observationElapsedRealtimeMs()
        )
        if (result == SubmissionResult.ACCEPTED) return true
        workerAndToken.second?.let { token ->
            publishUsageResetComplete(token, request, succeeded = false)
        }
        return true
    }

    private fun publishUsageResetComplete(
        workerInstanceToken: AppRuleWorkerInstanceToken,
        request: UsageResetRequest,
        succeeded: Boolean
    ) {
        val permit = synchronized(runtimeLock) {
            reserveExternalEffectLocked {
                isReadyForChecks() && workerInstanceMatchesLocked(workerInstanceToken)
            }
        } ?: return
        try {
            usageResetCompletionPostObserver?.let { observer ->
                observer(request, succeeded)
            }
            if (!startExternalEffect(permit) {
                    isReadyForChecks() && workerInstanceMatchesLocked(workerInstanceToken)
                }
            ) return
            fun publishBroadcast(intent: Intent): Boolean {
                synchronized(runtimeLock) {
                    if (!isReadyForChecks() || !workerInstanceMatchesLocked(workerInstanceToken)) {
                        return false
                    }
                }
                usageResetBroadcastObserver?.invoke(intent)
                usageResetBeforeFrameworkCallObserver?.invoke(intent)
                if (!beginExternalEffectCall(permit) {
                        isReadyForChecks() && workerInstanceMatchesLocked(workerInstanceToken)
                    }
                ) return false
                try {
                    service.sendBroadcast(intent)
                    return true
                } finally {
                    completeExternalEffectCall(permit)
                }
            }
            val completionIntent = Intent(UsageResetManager.ACTION_USAGE_RESET)
                .setPackage(service.packageName)
                .putStringArrayListExtra(
                    UsageResetManager.EXTRA_PACKAGES,
                    ArrayList(request.packageNames)
                )
                .putExtra(UsageResetManager.EXTRA_RESET_AT_MS, request.resetAtMs)
                .putExtra(UsageResetManager.EXTRA_REQUEST_ID, request.requestId)
                .putExtra(UsageResetManager.EXTRA_RESULT_OK, succeeded)
            if (!publishBroadcast(completionIntent)) return
            if (succeeded) {
                val refreshIntent = Intent(INTENT_ACTION_REFRESH_APP_RULES)
                    .setPackage(service.packageName)
                if (!rearmExternalEffect(permit) {
                        isReadyForChecks() && workerInstanceMatchesLocked(workerInstanceToken)
                    }
                ) return
                publishBroadcast(refreshIntent)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        } finally {
            finishExternalEffect(permit)
        }
    }

    private fun submitForegroundDecision(
        event: AccessibilityEvent?,
        kind: ObservationKind,
        screenOffPackage: String? = null,
        capturedBoundary: CapturedLifecycleBoundary? = null
    ) {
        try {
            val connectionGeneration = capturedBoundary?.connectionGeneration
                ?: lifecycleGeneration.get().coerceAtLeast(1L)
            val captured = if (kind == ObservationKind.SCREEN_OFF) {
                captureScreenOffObservation(screenOffPackage)
            } else {
                captureForegroundObservation(
                    event = event,
                    kind = kind
                )
            }
            latestPresenceEvidence = latestPresenceEvidence.after(captured.facts)
            val request = DecisionRequest(
                sourceOrderIdentity = captured.sourceOrderIdentity,
                lifecycleGeneration = LifecycleGeneration(connectionGeneration),
                reason = kind,
                observation = captured.facts,
                guardianShowing = guardianApprovalCoordinator.currentOwner() != null
            )
            if (kind == ObservationKind.REAL_EVENT) {
                // The serialized worker remains the decision authority. Keep the host-side
                // scheduler classifier's raw signal history aligned with the same captured
                // facts so a later synthetic recheck can reach the approved R5 candidate after
                // the existing evidence age expires.
                foregroundEvidenceModule.classify(
                    facts = captured.facts,
                    policy = synchronized(runtimeLock) {
                        ForegroundEvidencePolicySnapshot(
                            essentialPackages = essentialPackages +
                                setOf(servicePackageName, Constants.SYSTEM_UI_PACKAGE_NAME)
                        )
                    }
                )
            }
            submitDecisionRequest(
                request = request,
                connectionGeneration = connectionGeneration,
                operation = "foreground decision"
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }

    private fun submitDecisionRequest(
        request: DecisionRequest,
        connectionGeneration: Long,
        operation: String
    ): SubmissionResult {
        val initialWorker = ensureDecisionWorker(connectionGeneration)
            ?: return SubmissionResult.REJECTED_NOT_READY
        val initialResult = initialWorker.submit(request)
        var retryWorker: SerializedDecisionWorker? = null
        return retryRejectedWorkerSubmission(
            initialResult = initialResult,
            canRetry = { isReadyForChecks(connectionGeneration) },
            retry = {
                retryWorker = ensureDecisionWorker(connectionGeneration)
                retryWorker?.submit(request) ?: SubmissionResult.REJECTED_NOT_READY
            },
            onRepeatedRejection = {
                val failedWorker = retryWorker
                if (failedWorker != null) {
                    synchronized(decisionWorkerLock) {
                        if (decisionWorker === failedWorker) {
                            failedWorker.stop(
                                RecoveryOnlyStop(
                                    requestedAtElapsedMs = observationElapsedRealtimeMs(),
                                    reason = StopReason.REPLACEMENT,
                                    lifecycleGeneration = LifecycleGeneration(connectionGeneration)
                                )
                            )
                            decisionWorker = null
                        }
                    }
                }
                logNonFatal(
                    IllegalStateException(
                        "$operation submission was rejected twice while the app-rule " +
                            "lifecycle remained ready"
                    )
                )
            }
        )
    }

    private fun startNotificationTicker(connectionGeneration: Long) {
        notificationTickJob?.cancel()
        notificationTickJob = scope.launch {
            while (isActive) {
                delay(MILLIS_PER_MINUTE)
                try {
                    if (!isReadyForChecks(connectionGeneration)) return@launch
                    // Handler delays use uptime and may be held during doze. A light, once per
                    // minute reconciliation repairs a missed wall-clock boundary after wake;
                    // screen-on/user-present also trigger this path immediately.
                    postToOwner("notification tick") {
                        if (captureRuleRuntime().snapshot.appRules.any { it.isActive }) {
                            postVisibleApplicationCheck(
                                connectionGeneration = connectionGeneration,
                                observationKind = ObservationKind.REFRESH
                            )
                        }
                        updateLiveNotification()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logNonFatal(error)
                }
            }
        }
    }

    fun updateLiveNotification(foregroundPackage: String? = null) {
        if (!isReadyForChecks()) return
        val runtime = captureRuleRuntime()
        val generation = runtime.generation
        val connectionGeneration = lifecycleGeneration.get()
        val notificationForeground = foregroundPackage ?: currentForegroundPackage
        liveNotificationJob?.cancel()
        liveNotificationJob = scope.launch(Dispatchers.IO) {
            try {
                if (!isReadyForChecks(connectionGeneration) || recheckGeneration.get() != generation) {
                    return@launch
                }
                val currentSnapshot = runtime.snapshot
                val now = wallClockMsProvider()
                val calculator = ConfigurableUseDayCalculator(resetTime = runtime.resetTime)
                val useDayId = calculator.idAt(now)
                val evaluationEssentialPackages =
                    readEssentialPackagesForEvaluation(connectionGeneration)

                val defaultTitle = service.getString(
                    R.string.blocking_service_notification_title,
                    service::class.simpleName
                )
                val defaultText = service.getString(R.string.blocking_service_notification_text)

                val sessions = sessionRepository.sessionsForUseDay(useDayId)
                val items = LiveRuleNotificationStateCalculator.computeNotificationItems(
                    snapshot = currentSnapshot,
                    sessions = sessions,
                    useDayId = useDayId,
                    nowMs = now,
                    zone = java.time.ZoneId.systemDefault(),
                    useDayCalculator = calculator,
                    useDayGenerationStartedAtMs = runtime.useDayGenerationStartedAtMs,
                    availablePackages = runtime.launchablePackages,
                    essentialExcludedPackages = evaluationEssentialPackages,
                    overrides = runtime.overrideState
                )
                val membershipResolver = AppRuleMembershipResolver(currentSnapshot)
                val model = LiveRuleNotificationStateCalculator.buildNotificationModel(
                    items = items,
                    defaultTitle = defaultTitle,
                    defaultText = defaultText,
                    formatter = { item ->
                        LiveRuleNotificationFormatter.formatNotificationItem(service, item)
                    },
                    foregroundPackage = notificationForeground,
                    rulePackageResolver = { ruleId ->
                        val rule = currentSnapshot.appRules.find { it.id == ruleId }
                        if (rule != null) {
                            membershipResolver.targetPackagesAt(
                                rule = rule,
                                atMs = now,
                                launchablePackages = runtime.launchablePackages,
                                essentialExcludedPackages = evaluationEssentialPackages,
                                foregroundPackageFallback = notificationForeground
                            )
                        } else {
                            emptySet()
                        }
                    },
                    titleFormatter = { ruleName ->
                        LiveRuleNotificationFormatter.formatNotificationTitle(service, ruleName)
                    }
                )

                val publicationCandidate = synchronized(runtimeLock) {
                    if (isReadyForChecks(connectionGeneration) &&
                        recheckGeneration.get() == generation &&
                        model != lastPostedNotificationModel &&
                        model != pendingNotificationPublication?.model
                    ) {
                        val candidate = PendingNotificationPublication(
                            token = notificationPublicationSequence.incrementAndGet(),
                            model = model
                        )
                        pendingNotificationPublication = candidate
                        val permit = reserveExternalEffectLocked {
                            isReadyForChecks(connectionGeneration) &&
                                recheckGeneration.get() == generation &&
                                pendingNotificationPublication == candidate
                        }
                        if (permit == null) {
                            pendingNotificationPublication = null
                            null
                        } else {
                            candidate to permit
                        }
                    } else {
                        null
                    }
                }
                if (publicationCandidate != null) {
                    publishLiveNotificationIfCurrent(
                        candidate = publicationCandidate.first,
                        publication = publicationCandidate.second,
                        model = model,
                        connectionGeneration = connectionGeneration,
                        generation = generation
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logNonFatal(error)
            }
        }
    }

    private suspend fun publishLiveNotificationIfCurrent(
        candidate: PendingNotificationPublication,
        publication: ExternalEffectPermit,
        model: LiveRuleNotificationModel,
        connectionGeneration: Long,
        generation: Long
    ) {
        try {
            if (!startExternalEffect(publication) {
                    isNotificationPublicationCurrentLocked(candidate, connectionGeneration, generation)
                }
            ) return
            notificationPostObserver?.let { postObserver ->
                runInterruptible { postObserver(model) }
            }
            if (!isNotificationPublicationCurrent(candidate, connectionGeneration, generation)) {
                return
            }
            notificationUpdateObserver?.let { updateObserver ->
                runInterruptible { updateObserver(model) }
            }
            if (!isNotificationPublicationCurrent(candidate, connectionGeneration, generation)) {
                return
            }
            notificationBeforeFrameworkCallObserver?.invoke(model)
            if (!beginExternalEffectCall(publication) {
                    isNotificationPublicationCurrentLocked(candidate, connectionGeneration, generation)
                }
            ) return
            service.updateForegroundNotification(model)
            finalizeLiveNotificationSuccess(candidate, model, connectionGeneration, generation)
            notificationPublicationObserver?.invoke(model)
        } finally {
            completeExternalEffectCall(publication)
            finishExternalEffect(publication)
            cleanupPendingNotificationCandidate(candidate)
        }
    }

    private fun isNotificationPublicationCurrentLocked(
        candidate: PendingNotificationPublication,
        connectionGeneration: Long,
        generation: Long
    ): Boolean {
        return isReadyForChecks(connectionGeneration) &&
            recheckGeneration.get() == generation &&
            pendingNotificationPublication == candidate
    }

    private fun isNotificationPublicationCurrent(
        candidate: PendingNotificationPublication,
        connectionGeneration: Long,
        generation: Long
    ): Boolean {
        return synchronized(runtimeLock) {
            isNotificationPublicationCurrentLocked(candidate, connectionGeneration, generation)
        }
    }

    private fun finalizeLiveNotificationSuccess(
        candidate: PendingNotificationPublication,
        model: LiveRuleNotificationModel,
        connectionGeneration: Long,
        generation: Long
    ) {
        synchronized(runtimeLock) {
            if (isNotificationPublicationCurrentLocked(candidate, connectionGeneration, generation)) {
                lastPostedNotificationModel = model
                pendingNotificationPublication = null
            }
        }
    }

    private fun cleanupPendingNotificationCandidate(candidate: PendingNotificationPublication) {
        synchronized(runtimeLock) {
            if (pendingNotificationPublication == candidate) {
                pendingNotificationPublication = null
            }
        }
    }

    private fun currentLifecycleGeneration(): LifecycleGeneration =
        LifecycleGeneration(lifecycleGeneration.get().coerceAtLeast(1L))

    private fun workerInstanceMatchesLocked(token: AppRuleWorkerInstanceToken): Boolean {
        return currentWorkerInstanceToken?.value == token.value
    }

    private fun warningStatus(evaluation: AppRuleEvaluation): String = if (evaluation.conditionEnabled) {
        service.getString(
            R.string.app_rules_warning_status,
            evaluation.contributorUsageMillis / MILLIS_PER_MINUTE,
            evaluation.conditionRequiredMillis / MILLIS_PER_MINUTE,
            evaluation.earnedAllowanceMillis / MILLIS_PER_MINUTE,
            evaluation.directAllowanceMillis / MILLIS_PER_MINUTE,
            (evaluation.remainingMillis / MILLIS_PER_MINUTE).coerceAtLeast(0L)
        )
    } else {
        service.getString(
            R.string.app_rules_warning_status_no_condition,
            evaluation.earnedAllowanceMillis / MILLIS_PER_MINUTE,
            evaluation.directAllowanceMillis / MILLIS_PER_MINUTE,
            (evaluation.remainingMillis / MILLIS_PER_MINUTE).coerceAtLeast(0L)
        )
    }

    fun onDestroy() {
        destroyInternal(totalDrainBudgetMs = null)
    }

    /** Candidate-only measurement seam; production teardown continues to use recovery-only stop. */
    internal fun onDestroyForMeasurement(totalDrainBudgetMs: Long): DestroyDrainMeasurement {
        require(totalDrainBudgetMs >= 0L) { "drain budget must not be negative" }
        return requireNotNull(destroyInternal(totalDrainBudgetMs))
    }

    private fun destroyInternal(totalDrainBudgetMs: Long?): DestroyDrainMeasurement? {
        val requestedAtElapsedMs = observationElapsedRealtimeMs()
        val deadline = totalDrainBudgetMs?.let {
            TotalDrainDeadline(safeElapsedRealtimeAdd(requestedAtElapsedMs, it))
        }
        val nextLifecycleGeneration = lifecycleGeneration.incrementAndGet()
        val cancelledExternalEffects = synchronized(runtimeLock) {
            setupReady = false
            awaitingSettingsGeneration = 0L
            destroyed = true
            currentWorkerInstanceToken = null
            recheckGeneration.incrementAndGet()
            currentForegroundPackage = null
            lastNonessentialForegroundPackage = null
            guardianApprovalCoordinator.currentOwner()?.let {
                guardianApprovalCoordinator.closeScreen(it.screenRequestId)
            }
            serviceConnectionId = ""
            guardianConfirmationTimeoutJob?.cancel()
            guardianConfirmationTimeoutJob = null
            currentForegroundEvidenceAtElapsedMs = 0L
            suspendedForegroundPackage = null
            foregroundEvidenceSuspended = true
            screenOnAwaitingUserPresent = false
            pendingSchedulerWakeGeneration = null
            pendingNotificationPublication = null
            cancelPendingExternalEffectsLocked()
        }
        repeat(cancelledExternalEffects) { finishDrainWork() }
        // Window removal is synchronous so no cover outlives the service.
        clearBlockOverlay()
        blockOverlay = null
        val workAtInvalidation = drainWorkSnapshot()
        if (deadline == null) {
            settingsJob?.cancel()
            notificationTickJob?.cancel()
            liveNotificationJob?.cancel()
            cancelScheduledRechecks()
            try {
                visibleApplicationCheckRemoveCallbacks?.invoke()
            } catch (error: Throwable) {
                logNonFatal(error)
            }
            handlerInstance?.removeCallbacksAndMessages(null)
            ownerPost.removeAll()
            synchronized(decisionWorkerLock) {
                val worker = decisionWorker
                decisionWorker = null
                worker?.stop(
                    RecoveryOnlyStop(
                        requestedAtElapsedMs = requestedAtElapsedMs,
                        reason = StopReason.DESTROY,
                        lifecycleGeneration = LifecycleGeneration(nextLifecycleGeneration)
                    )
                )
            }
            scope.cancel()
            receiverLifecycle?.unregister()?.forEach(::logNonFatal)
            receiverLifecycle = null
            if (isDefaultWakeScheduler) {
                wakeScheduler = null
                isDefaultWakeScheduler = false
            } else {
                wakeScheduler?.onWake = null
            }
            return null
        }

        // Candidate measurement uses one absolute endpoint. Each stage records whether it
        // completed within that endpoint; no stage receives a restarted timeout.
        val schedulerCleanupCompleted = runCandidateCleanupStage(deadline) {
            settingsJob?.cancel()
            notificationTickJob?.cancel()
            liveNotificationJob?.cancel()
            cancelScheduledRechecks()
        }
        val handlerCleanupCompleted = runCandidateCleanupStage(deadline) {
            try {
                visibleApplicationCheckRemoveCallbacks?.invoke()
            } catch (error: Throwable) {
                logNonFatal(error)
            }
            handlerInstance?.removeCallbacksAndMessages(null)
            ownerPost.removeAll()
        }
        val workerStartedAtElapsedMs = observationElapsedRealtimeMs()
        val workerResult = synchronized(decisionWorkerLock) {
            val worker = decisionWorker
            decisionWorker = null
            worker?.stop(
                DeadlineDrainStop(
                    requestedAtElapsedMs = requestedAtElapsedMs,
                    deadline = deadline,
                    reason = StopReason.DESTROY,
                    lifecycleGeneration = LifecycleGeneration(nextLifecycleGeneration)
                )
            )
        }
        val workerFinishedAtElapsedMs = observationElapsedRealtimeMs()
        val workerCleanupCompleted = workerStartedAtElapsedMs <= deadline.elapsedRealtimeMs &&
            workerFinishedAtElapsedMs <= deadline.elapsedRealtimeMs &&
            workerResult?.completed != false
        val scopeStartedAtElapsedMs = observationElapsedRealtimeMs()
        // Scope cancellation is nonblocking and is still required after a worker timeout so
        // evaluator and notification observers receive coroutine cancellation.
        scope.cancel()
        val scopeCleanupCompleted = scopeStartedAtElapsedMs <= deadline.elapsedRealtimeMs &&
            observationElapsedRealtimeMs() <= deadline.elapsedRealtimeMs
        val receiverCleanupCompleted = runCandidateCleanupStage(deadline) {
            receiverLifecycle?.unregister()?.forEach(::logNonFatal)
            receiverLifecycle = null
            if (isDefaultWakeScheduler) {
                wakeScheduler = null
                isDefaultWakeScheduler = false
            } else {
                wakeScheduler?.onWake = null
            }
        }
        val effectDrainCompleted = awaitDrainWorkUntil(deadline.elapsedRealtimeMs)
        val completedAtElapsedMs = observationElapsedRealtimeMs()
        return DestroyDrainMeasurement(
            requestedAtElapsedMs = requestedAtElapsedMs,
            deadlineElapsedMs = deadline.elapsedRealtimeMs,
            workAtInvalidation = workAtInvalidation,
            workAtCompletion = drainWorkSnapshot(),
            workerResult = workerResult,
            schedulerCleanupCompleted = schedulerCleanupCompleted,
            handlerCleanupCompleted = handlerCleanupCompleted,
            workerCleanupCompleted = workerCleanupCompleted,
            scopeCleanupCompleted = scopeCleanupCompleted,
            receiverCleanupCompleted = receiverCleanupCompleted,
            effectDrainCompleted = effectDrainCompleted,
            completedAtElapsedMs = completedAtElapsedMs
        )
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != INTENT_ACTION_REFRESH_APP_RULES) return
            if (!isReadyForChecks()) return
            val connectionGeneration = lifecycleGeneration.get()
            // The settings flow is the only source of settings values. This broadcast re-reads
            // the package scope and posts a trigger without a value. Identity and revision are
            // taken on the owner, in the trigger task.
            scope.launch {
                try {
                    if (!isReadyForChecks(connectionGeneration)) return@launch
                    refreshMutex.withLock {
                        if (!isReadyForChecks(connectionGeneration)) return@withLock
                        refreshPackageScope(
                            connectionGeneration = connectionGeneration,
                            writeOnOwner = true
                        )
                        postToOwner("refresh broadcast") {
                            publishRefreshTrigger(connectionGeneration)
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logNonFatal(error)
                }
            }
        }
    }

    private fun checkCurrentlyVisibleApplications() {
        checkCurrentlyVisibleApplications(ObservationKind.RECONNECT)
    }

    private fun checkCurrentlyVisibleApplications(observationKind: ObservationKind) {
        checkCurrentlyVisibleApplications(observationKind, observationAttempt = 0)
    }

    private fun checkCurrentlyVisibleApplications(
        observationKind: ObservationKind,
        observationAttempt: Int = 0
    ) {
        val observationBoundary = captureLifecycleBoundary() ?: return
        val connectionGeneration = observationBoundary.connectionGeneration
        val observationGeneration = observationBoundary.recheckGeneration
        checkOwner("checkCurrentlyVisibleApplications")
        val scheduledTokensBeforeObservation = synchronized(wakeSchedulerLock) {
            scheduledWakeRegistrations.mapValues { (_, registration) -> registration.token }
        }
        val pendingWakeByPackage = synchronized(runtimeLock) {
            pendingSchedulerWakeByPackage.toMap()
        }
        val pendingWakePackages = pendingWakeByPackage.keys
        try {
            val configuredEssentialPackages =
                readEssentialPackagesForEvaluation(connectionGeneration)
            val policy = ForegroundEvidencePolicySnapshot(
                essentialPackages = configuredEssentialPackages +
                    setOf(service.packageName, Constants.SYSTEM_UI_PACKAGE_NAME)
            )
            val facts = captureForegroundFacts(
                event = null,
                kind = observationKind
            )
            val result = foregroundEvidenceModule.classify(facts, policy)
            val moduleVisiblePackages = result.outcomes
                .filterIsInstance<ForegroundEvidenceOutcome.Visible>()
                .mapNotNull { it.packageName }
                .distinct()
            val suspendedPackage = synchronized(runtimeLock) {
                suspendedForegroundPackage.takeIf { foregroundEvidenceSuspended }
            }
            // A suspended package is only resumed when the module reports that exact package.
            // If it disappeared while the display was off, a new package may be adopted only
            // from the module's own direct visible outcomes, never from caller state.
            val resumedPackage = moduleVisiblePackages.firstOrNull { it == suspendedPackage }
                ?: moduleVisiblePackages.firstOrNull()
            if (foregroundEvidenceSuspended && resumedPackage != null) {
                recordForegroundEvidenceIfCurrent(
                    packageName = resumedPackage,
                    evidenceAtElapsedMs = facts.capturedAtElapsedMs,
                    expectedConnectionGeneration = connectionGeneration,
                    expectedRecheckGeneration = observationGeneration,
                    requireSuspended = true
                )
            } else if (!foregroundEvidenceSuspended) {
                moduleVisiblePackages.firstOrNull { it == facts.activeRoot.packageName }
                    ?.let { packageName ->
                        recordForegroundEvidenceIfCurrent(
                            packageName = packageName,
                            evidenceAtElapsedMs = facts.capturedAtElapsedMs,
                            expectedConnectionGeneration = connectionGeneration,
                            expectedRecheckGeneration = observationGeneration,
                            requireSuspended = false
                        )
                    }
                    ?: moduleVisiblePackages.firstOrNull()?.let { packageName ->
                        recordForegroundEvidenceIfCurrent(
                            packageName = packageName,
                            evidenceAtElapsedMs = facts.capturedAtElapsedMs,
                            expectedConnectionGeneration = connectionGeneration,
                            expectedRecheckGeneration = observationGeneration,
                            requireSuspended = false
                        )
                    }
            }
            val generation = observationGeneration
            val hasUnknownOutcome = result.outcomes.any { outcome ->
                outcome is ForegroundEvidenceOutcome.Unknown
            }
            val needsObservationRetry = result.outcomes.any { outcome ->
                outcome is ForegroundEvidenceOutcome.Unknown &&
                    outcome.followUp == FollowUpKind.RETRY_FOR_RELIABLE_EVIDENCE
            }
            val resolvedPackages = (
                result.outcomes.filterIsInstance<ForegroundEvidenceOutcome.Visible>() +
                    result.outcomes.filterIsInstance<ForegroundEvidenceOutcome.NotVisible>()
                ).mapNotNullTo(mutableSetOf<String>()) { it.packageName }
            val unknownCandidatePackages = result.outcomes
                .filterIsInstance<ForegroundEvidenceOutcome.Unknown>()
                .mapNotNullTo(mutableSetOf<String>()) { it.candidatePackage }
            result.outcomes.forEach { outcome ->
                if (!isReadyForChecks() || recheckGeneration.get() != generation) return
                when (outcome) {
                    is ForegroundEvidenceOutcome.NotVisible -> {
                        scheduledTokensBeforeObservation[outcome.packageName]?.let { token ->
                            cancelScheduledRecheck(
                                packageName = outcome.packageName,
                                expectedToken = token
                            )
                        }
                    }
                    is ForegroundEvidenceOutcome.Visible -> {
                        if (outcome.decisionPermission ==
                                neth.iecal.curbox.domain.apprules.DecisionPermission.EVALUATE
                        ) {
                            dispatchSyntheticCheck(outcome.packageName, observationBoundary)
                        }
                    }
                    is ForegroundEvidenceOutcome.Unknown -> {
                        if (outcome.decisionPermission ==
                                neth.iecal.curbox.domain.apprules.DecisionPermission.EVALUATE_FAIL_CLOSED &&
                            (outcome.followUp != FollowUpKind.RETRY_FOR_RELIABLE_EVIDENCE ||
                                observationAttempt >= MAX_VISIBILITY_RETRIES)
                        ) {
                            outcome.candidatePackage?.let { packageName ->
                                dispatchSyntheticCheck(packageName, observationBoundary)
                            }
                        }
                    }
                }
            }
            val canRetryUnknownVisibility = needsObservationRetry &&
                !observationBoundary.foregroundEvidenceSuspended &&
                observationAttempt < MAX_VISIBILITY_RETRIES
            if (canRetryUnknownVisibility) {
                val posted = postVisibleApplicationCheck(
                    delayMillis = VISIBILITY_RETRY_DELAY_MS * (observationAttempt + 1),
                    connectionGeneration = connectionGeneration,
                    observationKind = ObservationKind.SYNTHETIC_RECHECK,
                    observationAttempt = observationAttempt + 1
                )
                if (!posted && isCurrentLifecycleBoundary(observationBoundary)) {
                    result.outcomes.filterIsInstance<ForegroundEvidenceOutcome.Unknown>()
                        .filter {
                            it.decisionPermission ==
                                neth.iecal.curbox.domain.apprules.DecisionPermission.EVALUATE_FAIL_CLOSED &&
                                it.followUp == FollowUpKind.RETRY_FOR_RELIABLE_EVIDENCE
                        }
                        .mapNotNull { it.candidatePackage }
                        .distinct()
                        .forEach { dispatchSyntheticCheck(it, observationBoundary) }
                }
            } else {
                val recoveryPackage = synchronized(runtimeLock) {
                    if (foregroundEvidenceSuspended) {
                        suspendedForegroundPackage
                    } else {
                        currentForegroundPackage
                    }
                }
                val recoveryCandidates = pendingWakePackages + unknownCandidatePackages +
                    if (unknownCandidatePackages.isEmpty()) {
                        listOfNotNull(recoveryPackage)
                    } else {
                        emptyList()
                    }
                val recoveryPackages = recoveryCandidates - resolvedPackages
                val needsRecoveryBoundary = hasUnknownOutcome && recoveryPackages.isNotEmpty()
                if (needsRecoveryBoundary) {
                    val recoveryDueAt = safeWallClockAdd(
                        observationWallClockMs(),
                        UNKNOWN_VISIBILITY_RECOVERY_DELAY_MS
                    )
                    recoveryPackages.forEach { packageName ->
                        scheduleRecoveryRecheckIfUnchanged(
                            packageName = packageName,
                            dueAtWallClockMs = recoveryDueAt,
                            expectedToken = scheduledTokensBeforeObservation[packageName],
                            connectionGeneration = connectionGeneration,
                            observationGeneration = observationGeneration
                        )
                    }
                }
                if (pendingWakePackages.isNotEmpty()) {
                    synchronized(runtimeLock) {
                        pendingWakeByPackage.forEach { (packageName, registration) ->
                            if (pendingSchedulerWakeByPackage[packageName] == registration) {
                                pendingSchedulerWakeByPackage.remove(packageName)
                            }
                        }
                    }
                }
            }
        } catch (error: CancellationException) {
            return
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    internal fun onWakeFromScheduler(key: String, token: Long) {
        if (!isReadyForChecks()) return
        checkOwner("onWakeFromScheduler")
        val registration = synchronized(wakeSchedulerLock) {
            val registration = scheduledWakeRegistrations[key] ?: return
            if (registration.token != token) return
            scheduledWakeRegistrations.remove(key)
            try {
                wakeScheduler?.cancel(key)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
            }
            registration
        }
        if (key == SETTLEMENT_WAKE_KEY) {
            onSettlementWake()
        } else if (key == REST_WAKE_KEY) {
            if (isScreenInteractive() == false) {
                submitForegroundDecision(null, ObservationKind.SCREEN_OFF, suspendedForegroundPackage)
            } else {
                submitForegroundDecision(null, ObservationKind.SYNTHETIC_RECHECK)
            }
            enqueueGuardianDismissalCheck()
        } else if (key == GUARDIAN_DISMISSAL_WAKE_KEY) {
            enqueueGuardianDismissalCheck()
        } else {
            onSchedulerWake(
                expectedGeneration = recheckGeneration.get(),
                packageName = key,
                registration = registration
            )
        }
    }

    internal fun onSettlementWake() {
        if (!isReadyForChecks()) return
        triggerSettlementCatchup()
    }

    internal fun triggerSettlementCatchup(wallClockMs: Long = observationWallClockMs()) {
        val request = SettlementRequest(wallClockMs = wallClockMs)
        val worker = synchronized(decisionWorkerLock) { decisionWorker }
        val result = worker?.submitSettlement(request)
        if (result == SubmissionResult.ACCEPTED) {
            return
        }
        val coordinator = rolloverCoordinator ?: return
        scope.launch {
            // Stays false when the reconcile throws, so a failed catchup never starts plugin work.
            var committed = false
            try {
                committed = coordinator.reconcileSettlement(wallClockMs).committed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logNonFatal(e)
            } finally {
                postToOwner("settlement catchup") {
                    if (committed) startPluginSettlement()
                    scheduleNextSettlementAlarm()
                    postVisibleApplicationCheck(observationKind = ObservationKind.REFRESH)
                }
            }
        }
    }

    private fun onSettlementFinished(
        workerInstanceToken: AppRuleWorkerInstanceToken,
        @Suppress("UNUSED_PARAMETER") outcome: DecisionOutcome.SettlementFinished
    ) {
        synchronized(runtimeLock) {
            if (!isReadyForChecks() || !workerInstanceMatchesLocked(workerInstanceToken)) {
                return
            }
        }
        if (outcome.succeeded && outcome.result?.committed == true) startPluginSettlement()
        scheduleNextSettlementAlarm()
        postVisibleApplicationCheck(observationKind = ObservationKind.REFRESH)
    }

    private fun startPluginSettlement() {
        checkOwner("startPluginSettlement")
        pluginSettlementWake.trySend(Unit)
        synchronized(runtimeLock) {
            if (pluginSettlementJob?.isActive == true) return
            pluginSettlementJob = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    pluginSettlementWake.receive()
                    val pending = try {
                        neth.iecal.curbox.plugins.PluginRuntime(service).settleEnded()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        logNonFatal(IllegalStateException("Plugin settlement failed"))
                        true
                    }
                    if (pending) {
                        withTimeoutOrNull(15 * 60 * 1000L) { pluginSettlementWake.receive() }
                        pluginSettlementWake.trySend(Unit)
                    }
                }
            }
        }
    }

    internal fun scheduleNextSettlementAlarm() {
        if (!isReadyForChecks()) return
        val runtime = captureRuleRuntime()
        val nowMs = observationWallClockMs()
        val nextBoundaryMs = ConfigurableUseDayCalculator(resetTime = runtime.resetTime).nextResetBoundaryAfter(nowMs)
        checkOwner("scheduleNextSettlementAlarm")
        synchronized(wakeSchedulerLock) {
            scheduleWakeAtWallClockLocked(SETTLEMENT_WAKE_KEY, nextBoundaryMs)
        }
    }

    private val schedulerWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isReadyForChecks()) return
            val packageName = intent?.getStringExtra(EXTRA_SCHEDULER_PACKAGE)
                ?.takeIf(String::isNotBlank)
                ?: return
            val token = intent.getLongExtra(EXTRA_SCHEDULER_TOKEN, -1L)
            onWakeFromScheduler(packageName, token)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isReadyForChecks()) return
            val connectionGeneration = lifecycleGeneration.get()
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> handleScreenOff()
                Intent.ACTION_SCREEN_ON -> {
                    // SCREEN_ON can precede USER_PRESENT. Latch the observation until the real
                    // keyguard state says the device is unlocked, and let USER_PRESENT release
                    // an unknown or locked state.
                    val keyguardLocked = isDeviceKeyguardLocked()
                    synchronized(runtimeLock) {
                        if (!isReadyForChecks() || lifecycleGeneration.get() != connectionGeneration) {
                            return
                        }
                        screenOnAwaitingUserPresent = keyguardLocked != false
                    }
                    postVisibleApplicationCheck(
                        delayMillis = 300L,
                        connectionGeneration = connectionGeneration,
                        observationKind = ObservationKind.SCREEN_WAKE
                    )
                }
                Intent.ACTION_USER_PRESENT -> {
                    synchronized(runtimeLock) {
                        if (!isReadyForChecks() || lifecycleGeneration.get() != connectionGeneration) {
                            return
                        }
                        screenOnAwaitingUserPresent = false
                    }
                    postVisibleApplicationCheck(
                        delayMillis = 300L,
                        connectionGeneration = connectionGeneration,
                        observationKind = ObservationKind.USER_PRESENT
                    )
                }
            }
        }
    }

    private val guardianReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED -> {
                    receiveGuardianApprovalCheck(intent, isRetry = false)
                    return
                }
                GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY -> {
                    receiveGuardianApprovalCheck(intent, isRetry = true)
                    return
                }
                GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER -> {
                    receiveGuardianApprovalCheck(intent, isRetry = false, isRecovery = true)
                    return
                }
                GuardianApprovalActivity.INTENT_ACTION_APPROVAL_OFFER_INVALIDATED -> {
                    receiveGuardianOfferInvalidated(intent)
                    return
                }
                GuardianApprovalActivity.INTENT_ACTION_APPROVAL_LAUNCH_FAILED -> {
                    receiveGuardianLaunchFailure(intent)
                    return
                }
                GuardianApprovalActivity.INTENT_ACTION_OPENED,
                GuardianApprovalActivity.INTENT_ACTION_CLOSED -> Unit
                else -> return
            }
            val packageName = intent.getStringExtra(
                GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE
            )?.trim().orEmpty()
            if (packageName.isBlank()) return
            val closeReason = intent.getStringExtra(
                GuardianApprovalActivity.EXTRA_CLOSE_REASON
            ) ?: GuardianApprovalActivity.REASON_INTERRUPTED
            if (action == GuardianApprovalActivity.INTENT_ACTION_OPENED) {
                receiveGuardianScreenOpened(intent, packageName)
            } else {
                receiveGuardianScreenClosed(intent, packageName, closeReason)
            }
        }
    }

    private fun receiveGuardianScreenOpened(intent: Intent, packageName: String) {
        val requestId = guardianScreenRequestId(intent) ?: return
        val incomingConnectionId = guardianServiceConnectionId(intent)
        val replacedRequestId = intent.getStringExtra(
            GuardianApprovalActivity.EXTRA_PREVIOUS_SCREEN_REQUEST_ID
        )?.trim()?.takeIf(String::isNotEmpty)
        var requestCurrentConnection = false
        var replacedOwnerRequestId: String? = null
        val registered = synchronized(runtimeLock) {
            if (!isReadyForChecks()) return
            val connectionId = serviceConnectionId
            if (connectionId.isBlank()) return
            if (incomingConnectionId != null && incomingConnectionId != connectionId) {
                requestCurrentConnection = true
                return@synchronized false
            }

            val owner = guardianApprovalCoordinator.currentOwner()
            val accepted = when {
                owner == null -> {
                    if (incomingConnectionId != connectionId) {
                        requestCurrentConnection = true
                        false
                    } else {
                        guardianApprovalCoordinator.openScreen(
                            screenRequestId = requestId,
                            packageName = packageName,
                            lifecycleGeneration = currentLifecycleGeneration()
                        )
                    }
                }
                owner.screenRequestId == requestId && owner.packageName == packageName &&
                    owner.lifecycleGeneration == currentLifecycleGeneration() -> true
                owner.lifecycleGeneration == currentLifecycleGeneration() &&
                    incomingConnectionId == connectionId &&
                    replacedRequestId == owner.screenRequestId -> {
                    replacedOwnerRequestId = owner.screenRequestId
                    guardianApprovalCoordinator.openScreen(
                        screenRequestId = requestId,
                        packageName = packageName,
                        lifecycleGeneration = currentLifecycleGeneration()
                    )
                }
                else -> false
            }
            if (accepted) {
                if (replacedOwnerRequestId != null) {
                    guardianConfirmationTimeoutJob?.cancel()
                    guardianConfirmationTimeoutJob = null
                }
            }
            accepted
        }
        if (requestCurrentConnection) {
            sendGuardianStateRequest()
            return
        }
        if (!registered) return
        if (BuildConfig.DEBUG) {
            replacedOwnerRequestId?.let { previousRequestId ->
                AppLog.i(
                    GUARDIAN_APPROVAL_TEST_LOG_TAG,
                    "screen_replaced previous=$previousRequestId current=$requestId " +
                        "package=$packageName connection=$serviceConnectionId"
                )
            }
            AppLog.i(
                GUARDIAN_APPROVAL_TEST_LOG_TAG,
                "screen_registered screen=$requestId package=$packageName " +
                    "connection=$serviceConnectionId generation=${lifecycleGeneration.get()} " +
                    "pid=${android.os.Process.myPid()}"
            )
        }
        service.sendBroadcast(
            Intent(GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED)
                .setPackage(service.packageName)
                .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, requestId)
                .putExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE, packageName)
                .putExtra(
                    GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                    serviceConnectionId
                )
        )
        enqueueGuardianDismissalCheck()
    }

    private fun sendGuardianStateRequest() {
        if (!isReadyForChecks()) return
        service.sendBroadcast(
            Intent(GuardianApprovalActivity.INTENT_ACTION_STATE_REQUEST)
                .setPackage(service.packageName)
                .putExtra(
                    GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                    serviceConnectionId
                )
        )
    }

    private fun receiveGuardianScreenClosed(
        intent: Intent,
        packageName: String,
        closeReason: String
    ) {
        val requestId = intent.getStringExtra(
            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID
        )?.trim().orEmpty()
        val incomingConnectionId = guardianServiceConnectionId(intent)
        val checkDelayMs = synchronized(runtimeLock) {
            if (!isReadyForChecks()) return
            if (incomingConnectionId != null && incomingConnectionId != serviceConnectionId) {
                logGuardianScreenCloseIgnored(requestId, packageName, "stale_connection")
                return
            }
            if (requestId.isBlank()) return
            val owner = guardianApprovalCoordinator.currentOwner()
            if (owner?.screenRequestId != requestId || owner.packageName != packageName ||
                owner.lifecycleGeneration != currentLifecycleGeneration()
            ) {
                logGuardianScreenCloseIgnored(
                    requestId,
                    packageName,
                    "stale_owner:${owner?.screenRequestId.orEmpty()}"
                )
                return
            }
            guardianApprovalCoordinator.closeScreen(requestId)
            cancelScheduledRecheck(GUARDIAN_DISMISSAL_WAKE_KEY)
            guardianConfirmationTimeoutJob?.cancel()
            guardianConfirmationTimeoutJob = null
            if (BuildConfig.DEBUG) {
                AppLog.i(
                    GUARDIAN_APPROVAL_TEST_LOG_TAG,
                    "screen_closed screen=$requestId package=$packageName reason=$closeReason"
                )
            }
            when (closeReason) {
                GuardianApprovalActivity.REASON_CONFIRMED -> null
                GuardianApprovalActivity.REASON_CANCELLED -> 300L
                else -> 50L
            }
        }
        checkDelayMs?.let { delay ->
            postVisibleApplicationCheck(
                delayMillis = delay,
                observationKind = ObservationKind.REFRESH
            )
        }
    }

    private fun logGuardianScreenCloseIgnored(
        requestId: String,
        packageName: String,
        reason: String
    ) {
        if (!BuildConfig.DEBUG) return
        val owner = guardianApprovalCoordinator.currentOwner()
        AppLog.i(
            GUARDIAN_APPROVAL_TEST_LOG_TAG,
            "screen_close_ignored screen=$requestId package=$packageName " +
                "owner_screen=${owner?.screenRequestId.orEmpty()} reason=$reason"
        )
    }

    private fun receiveGuardianApprovalCheck(
        intent: Intent,
        isRetry: Boolean,
        isRecovery: Boolean = false
    ) {
        val packageName = guardianPackage(intent) ?: return
        val screenRequestId = guardianScreenRequestId(intent) ?: return
        val operationId = guardianOperationId(intent) ?: return
        val checkId = intent.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        val incomingConnectionId = guardianServiceConnectionId(intent) ?: return
        if (incomingConnectionId != serviceConnectionId) {
            logGuardianCheckTestRejection(operationId, checkId, "stale_connection")
            return
        }
        val receipt = parseGuardianApprovalReceipt(intent)
        if (BuildConfig.DEBUG) {
            AppLog.i(
                GUARDIAN_APPROVAL_TEST_LOG_TAG,
                "service_check_received action=${intent.action} retry=$isRetry operation=$operationId check=$checkId receipt_valid=${receipt != null} pid=${android.os.Process.myPid()} instance=${System.identityHashCode(this)}"
            )
        }
        if (receipt == null) {
            if (BuildConfig.DEBUG) {
                AppLog.i(
                    GUARDIAN_APPROVAL_TEST_LOG_TAG,
                    "service_check_rejected operation=$operationId check=$checkId reason=invalid_receipt"
                )
            }
            sendGuardianConfirmationResult(
                screenRequestId,
                operationId,
                checkId,
                GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED
            )
            return
        }
        val connectionGeneration = lifecycleGeneration.get().coerceAtLeast(1L)
        val checkIdentity = GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId = screenRequestId,
            operationId = operationId,
            checkId = checkId,
            lifecycleGeneration = LifecycleGeneration(connectionGeneration)
        )
        val started = synchronized(runtimeLock) {
            if (!isReadyForChecks(connectionGeneration)) {
                logGuardianCheckTestRejection(operationId, checkId, "not_ready")
                return
            }
            if (!guardianApprovalCoordinator.isActiveFor(packageName)) {
                logGuardianCheckTestRejection(
                    operationId,
                    checkId,
                    "inactive_package:${guardianApprovalCoordinator.currentOwner()?.packageName.orEmpty()}"
                )
                return
            }
            val owner = guardianApprovalCoordinator.currentOwner() ?: run {
                logGuardianCheckTestRejection(operationId, checkId, "no_owner")
                return
            }
            if (owner.packageName != packageName ||
                owner.screenRequestId != screenRequestId ||
                owner.lifecycleGeneration != LifecycleGeneration(connectionGeneration)
            ) {
                logGuardianCheckTestRejection(
                    operationId,
                    checkId,
                    "owner_mismatch:${owner.screenRequestId}:${owner.packageName}:${owner.lifecycleGeneration.value}"
                )
                return
            }
            val accepted = when {
                isRecovery -> guardianApprovalCoordinator.rebindConfirmation(
                    screenRequestId,
                    operationId,
                    checkId,
                    receipt,
                    LifecycleGeneration(connectionGeneration)
                )
                isRetry -> guardianApprovalCoordinator.retryConfirmation(
                    screenRequestId,
                    operationId,
                    checkId,
                    receipt
                )
                else -> guardianApprovalCoordinator.beginConfirmation(
                    screenRequestId,
                    operationId,
                    checkId,
                    receipt
                )
            }
            if (!accepted) {
                val current = guardianApprovalCoordinator.currentOwner()?.confirmation
                logGuardianCheckTestRejection(
                    operationId,
                    checkId,
                    "coordinator_rejected:${current.toString().replace(' ', '_')}"
                )
                return
            }
            if (BuildConfig.DEBUG) {
                AppLog.i(
                    GUARDIAN_APPROVAL_TEST_LOG_TAG,
                    "service_check_accepted operation=$operationId check=$checkId " +
                        "retry=$isRetry recovery=$isRecovery connection=$serviceConnectionId " +
                        "pid=${android.os.Process.myPid()} instance=${System.identityHashCode(this)}"
                )
            }
            guardianConfirmationDeadlineElapsedRealtimeMs =
                observationElapsedRealtimeMs() + GuardianApprovalCoordinator.CONFIRMATION_TIMEOUT_MS
            guardianConfirmationTimeoutJob?.cancel()
            guardianConfirmationTimeoutJob = scope.launch {
                try {
                    delay(GuardianApprovalCoordinator.CONFIRMATION_TIMEOUT_MS)
                    runGuardianApprovalInstrumentationObserver {
                        guardianTimeoutPostDelayObserverForTest?.invoke(checkIdentity)
                    }
                    val timedOut = synchronized(runtimeLock) guardianTimeoutLock@ {
                        if (!isReadyForChecks(connectionGeneration)) return@guardianTimeoutLock false
                        guardianApprovalCoordinator.timeOutConfirmation(checkIdentity)
                    }
                    if (timedOut) {
                        sendGuardianConfirmationResult(
                            screenRequestId,
                            operationId,
                            checkId,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
                        )
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logNonFatal(error)
                }
            }
            true
        }
        if (started) {
            scope.launch {
                try {
                    refreshRuntimeForGuardianCheck(checkIdentity)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logNonFatal(error)
                    postToOwner("guardian check failure") { failGuardianCheckIfCurrent(checkIdentity) }
                }
            }
        }
    }

    private fun receiveGuardianOfferInvalidated(intent: Intent) {
        val packageName = guardianPackage(intent) ?: return
        val screenRequestId = guardianScreenRequestId(intent) ?: return
        val operationId = guardianOperationId(intent) ?: return
        val checkId = intent.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        val offerId = intent.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        if (guardianServiceConnectionId(intent) != serviceConnectionId) return
        val identity = GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId = screenRequestId,
            operationId = operationId,
            checkId = checkId,
            lifecycleGeneration = currentLifecycleGeneration()
        )
        val reopened = synchronized(runtimeLock) {
            val owner = guardianApprovalCoordinator.currentOwner() ?: return
            isReadyForChecks() &&
                guardianApprovalCoordinator.isActiveFor(packageName) &&
                owner.screenRequestId == screenRequestId &&
                owner.packageName == packageName &&
                owner.lifecycleGeneration == identity.lifecycleGeneration &&
                guardianApprovalCoordinator.rejectConfirmationOffer(identity, offerId)
        }
        if (reopened) {
            scope.launch {
                try {
                    refreshRuntimeForGuardianCheck(identity)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logNonFatal(error)
                    postToOwner("guardian check failure") { failGuardianCheckIfCurrent(identity) }
                }
            }
        }
    }

    private fun receiveGuardianLaunchFailure(intent: Intent) {
        val packageName = guardianPackage(intent) ?: return
        val screenRequestId = guardianScreenRequestId(intent) ?: return
        val operationId = guardianOperationId(intent) ?: return
        val checkId = intent.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        val incomingConnectionId = guardianServiceConnectionId(intent) ?: return
        if (incomingConnectionId != serviceConnectionId) return
        val identity = GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId = screenRequestId,
            operationId = operationId,
            checkId = checkId,
            lifecycleGeneration = currentLifecycleGeneration()
        )
        val current = synchronized(runtimeLock) {
            val owner = guardianApprovalCoordinator.currentOwner() ?: return
            val confirmation = owner.confirmation ?: return
            isReadyForChecks() &&
                guardianApprovalCoordinator.isActiveFor(packageName) &&
                owner.screenRequestId == screenRequestId &&
                owner.packageName == packageName &&
                owner.lifecycleGeneration == identity.lifecycleGeneration &&
                confirmation.operationId == operationId &&
                confirmation.checkId == checkId &&
                (confirmation.phase == GuardianApprovalCoordinator.ConfirmationPhase.CHECKING ||
                    confirmation.phase == GuardianApprovalCoordinator.ConfirmationPhase.OFFERED)
        }
        if (current) failGuardianCheckIfCurrent(identity)
    }

    private fun logGuardianCheckTestRejection(
        operationId: String,
        checkId: String,
        reason: String
    ) {
        if (!BuildConfig.DEBUG) return
        AppLog.i(
            GUARDIAN_APPROVAL_TEST_LOG_TAG,
            "service_check_rejected operation=$operationId check=$checkId reason=$reason pid=${android.os.Process.myPid()} instance=${System.identityHashCode(this)}"
        )
    }

    private fun parseGuardianApprovalReceipt(
        intent: Intent
    ): GuardianApprovalWorkReceipt? = runCatching {
        val ruleId = intent.getStringExtra(
            GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID
        ).orEmpty()
        val useDayId = intent.getStringExtra(
            GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID
        ).orEmpty()
        val generation = intent.getLongExtra(
            GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_GENERATION,
            -1L
        )
        if (generation < 0L) return null
        val approvalKind = intent.getStringExtra(GuardianApprovalActivity.EXTRA_APPROVAL_KIND)
        val grantOrigin = when (approvalKind) {
            GuardianApprovalActivity.APPROVAL_KIND_DIRECT -> GuardianApprovalGrantOrigin.DIRECT
            GuardianApprovalActivity.APPROVAL_KIND_ACCUMULATED ->
                GuardianApprovalGrantOrigin.ACCUMULATED_POOL
            else -> null
        }
        when {
            grantOrigin != null -> GuardianApprovalWorkReceipt.Grant(
                grant = GuardianApprovalGrantReceipt(
                    ruleId = ruleId,
                    useDayId = useDayId,
                    grantedAtMs = intent.getLongExtra(
                        GuardianApprovalActivity.EXTRA_RECEIPT_GRANTED_AT_MS,
                        -1L
                    ),
                    grantedMillis = intent.getLongExtra(
                        GuardianApprovalActivity.EXTRA_RECEIPT_GRANTED_MILLIS,
                        -1L
                    )
                ),
                origin = grantOrigin,
                useDayGenerationStartedAtMs = generation
            )
            approvalKind == GuardianApprovalActivity.APPROVAL_KIND_SKIP ->
                GuardianApprovalWorkReceipt.RuleSkip(
                    ruleId = ruleId,
                    useDayId = useDayId,
                    skipFromMs = intent.getLongExtra(
                        GuardianApprovalActivity.EXTRA_SKIP_FROM_MS,
                        -1L
                    ),
                    skipUntilMs = intent.getLongExtra(
                        GuardianApprovalActivity.EXTRA_SKIP_UNTIL_MS,
                        -1L
                    ),
                    useDayGenerationStartedAtMs = generation
                )
            else -> null
        }
    }.getOrNull()

    private suspend fun refreshRuntimeForGuardianCheck(
        checkIdentity: GuardianApprovalCoordinator.CheckIdentity
    ) {
        val connectionGeneration = checkIdentity.lifecycleGeneration.value
        if (!isReadyForChecks(connectionGeneration)) return
        // No settings value here: the trigger republishes the applied settings, and only the
        // settings flow can change them.
        refreshMutex.withLock {
            postToOwner("guardian runtime refresh") {
                val accepted = try {
                    publishTriggerPublication(connectionGeneration)
                } catch (error: CancellationException) {
                    // postToOwner drops it without a record.
                    throw error
                } catch (error: Throwable) {
                    logNonFatal(error)
                    false
                }
                if (!accepted) {
                    failGuardianCheckIfCurrent(checkIdentity)
                }
            }
        }
    }

    private fun enqueueGuardianDismissalCheck() {
        val request = synchronized(runtimeLock) {
            if (!isReadyForChecks() || !::sessionRepository.isInitialized) return
            val owner = guardianApprovalCoordinator.currentOwner() ?: return
            if (owner.lifecycleGeneration != currentLifecycleGeneration()) return
            GuardianDismissalRequest(
                screenRequestId = owner.screenRequestId,
                packageName = owner.packageName,
                lifecycleGeneration = owner.lifecycleGeneration,
                capturedAtWallMs = observationWallClockMs(),
                capturedAtElapsedMs = observationElapsedRealtimeMs()
            )
        }
        ensureDecisionWorker(request.lifecycleGeneration.value)?.submitGuardianDismissal(request)
    }

    /**
     * Runs on the main looper from the posted outcome body.
     *
     * The outcome carries the evaluation's revision and its allowed verdict, not the settings it
     * was built from. A dismissal is sent only if the settings store still matches what the
     * runtime applied, the same rule the ALLOWED confirmation uses ([settingsMatchRuntimeLocked]).
     * The store read suspends, so the first pass only rules out a dismissal and keeps the wake
     * armed, and the second pass decides again after the read. A dropped dismissal is safe: the
     * settings collector applies the newer settings and queues its own dismissal check.
     */
    private fun publishGuardianDismissal(
        outcome: DecisionOutcome.GuardianDismissalReady,
        workerInstanceToken: AppRuleWorkerInstanceToken
    ) {
        if (guardianDismissalIntent(outcome, workerInstanceToken, null, null) == null) return
        scope.launch {
            try {
                val latestSettings = settingsInput.readCurrent()
                val dismissal = guardianDismissalIntent(
                    outcome,
                    workerInstanceToken,
                    latestSettings,
                    normalizedGuardianSnapshot(latestSettings)
                ) ?: return@launch
                service.sendBroadcast(dismissal)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
            }
        }
    }

    /**
     * The dismissal to send, or null. One [runtimeLock] block serves both passes.
     * [latestSettings] null is the first pass: it arms the wake for the next boundary and does not
     * compare the store. A value is the second pass, after the store read: it compares the store
     * and arms nothing, because the first pass did.
     */
    private fun guardianDismissalIntent(
        outcome: DecisionOutcome.GuardianDismissalReady,
        workerInstanceToken: AppRuleWorkerInstanceToken,
        latestSettings: Settings?,
        normalizedLatest: AppRuleSnapshot?
    ): Intent? = synchronized(runtimeLock) {
        val request = outcome.request
        val owner = guardianApprovalCoordinator.currentOwner()
        if (!isReadyForChecks() || !workerInstanceMatchesLocked(workerInstanceToken) ||
            outcome.runtimeRevision != latestRuntimeRevision ||
            request.lifecycleGeneration != currentLifecycleGeneration() ||
            owner?.screenRequestId != request.screenRequestId ||
            owner.packageName != request.packageName
        ) return@synchronized null
        val firstPass = latestSettings == null
        val nextCheckAtMs = outcome.nextCheckAtMs ?: Long.MAX_VALUE
        val windowCurrent = GuardianApprovalEvaluationWindow.isCurrent(
            evaluationZoneId = outcome.zoneId,
            currentZoneId = java.time.ZoneId.systemDefault().id,
            capturedAtWallClockMs = request.capturedAtWallMs,
            capturedAtElapsedRealtimeMs = request.capturedAtElapsedMs,
            validUntilWallClockMs = nextCheckAtMs,
            nowWallClockMs = observationWallClockMs(),
            nowElapsedRealtimeMs = observationElapsedRealtimeMs()
        )
        if (!windowCurrent) {
            if (firstPass) {
                scheduleRecheckAtWallClock(
                    GUARDIAN_DISMISSAL_WAKE_KEY, observationWallClockMs() + 1L
                )
            }
            return@synchronized null
        }
        if (firstPass) {
            outcome.nextCheckAtMs?.let {
                scheduleRecheckAtWallClock(GUARDIAN_DISMISSAL_WAKE_KEY, it)
            }
        }
        if (!outcome.allowed ||
            owner.confirmation?.phase == GuardianApprovalCoordinator.ConfirmationPhase.CHECKING ||
            owner.confirmation?.phase == GuardianApprovalCoordinator.ConfirmationPhase.OFFERED
        ) return@synchronized null
        if (latestSettings != null && !settingsMatchRuntimeLocked(latestSettings, normalizedLatest)) {
            return@synchronized null
        }
        Intent(GuardianApprovalActivity.INTENT_ACTION_AUTO_DISMISS)
            .setPackage(service.packageName)
            .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, request.screenRequestId)
            .putExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE, request.packageName)
            .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, serviceConnectionId)
            .putExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                nextCheckAtMs
            )
    }

    private fun enqueueCurrentGuardianApprovalEvaluation(connectionGeneration: Long) {
        val owner = synchronized(runtimeLock) {
            if (!isReadyForChecks(connectionGeneration)) return
            val current = guardianApprovalCoordinator.currentOwner() ?: return
            val confirmation = current.confirmation ?: return
            if (current.lifecycleGeneration != LifecycleGeneration(connectionGeneration) ||
                confirmation.phase != GuardianApprovalCoordinator.ConfirmationPhase.CHECKING ||
                !guardianApprovalCoordinator.isActiveFor(current.packageName)
            ) return
            current
        }
        val confirmation = owner.confirmation ?: return
        val worker = ensureDecisionWorker(connectionGeneration) ?: run {
            failGuardianCheckIfCurrent(
                GuardianApprovalCoordinator.CheckIdentity(
                    screenRequestId = owner.screenRequestId,
                    operationId = confirmation.operationId,
                    checkId = confirmation.checkId,
                    lifecycleGeneration = owner.lifecycleGeneration
                )
            )
            return
        }
        val request = GuardianApprovalEvaluationRequest(
            sourceOrderIdentity = sourceOrderSequencer.nextSourceOrderIdentity(),
            lifecycleGeneration = owner.lifecycleGeneration,
            screenRequestId = owner.screenRequestId,
            operationId = confirmation.operationId,
            checkId = confirmation.checkId,
            packageName = owner.packageName,
            approvalReceipt = confirmation.receipt,
            capturedAtWallMs = observationWallClockMs(),
            capturedAtElapsedMs = observationElapsedRealtimeMs()
        )
        val submitted = worker.submitGuardianApprovalEvaluation(request)
        if (submitted != SubmissionResult.ACCEPTED) {
            failGuardianCheckIfCurrent(request.checkIdentity())
        }
    }

    private fun publishGuardianApprovalEvaluation(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        workerInstanceToken: AppRuleWorkerInstanceToken
    ) {
        if (!isCurrentGuardianApprovalOutcome(outcome, workerInstanceToken)) return
        scope.launch {
            try {
                awaitGuardianEvaluationTestGate(outcome)
                handleGuardianApprovalEvaluation(outcome, workerInstanceToken)
                runGuardianApprovalInstrumentationObserver {
                    guardianOutcomeHandlerFinishedObserverForTest?.invoke(
                        outcome.request.checkIdentity()
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
                failGuardianCheckIfCurrent(outcome.request.checkIdentity())
            }
        }
    }

    private suspend fun awaitGuardianEvaluationTestGate(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady
    ) {
        if (!BuildConfig.DEBUG) return
        val gate = GuardianApprovalEvaluationTestGates.takePending(
            outcome.request.operationId,
            outcome.request.checkId
        )
        if (gate == null) {
            AppLog.i(
                GUARDIAN_APPROVAL_TEST_LOG_TAG,
                "service_outcome_gate id=none operation=${outcome.request.operationId} check=${outcome.request.checkId} pid=${android.os.Process.myPid()} instance=${System.identityHashCode(this)}"
            )
            return
        }
        AppLog.i(
            GUARDIAN_APPROVAL_TEST_LOG_TAG,
            "service_gate_waiting id=${gate.id} operation=${outcome.request.operationId} check=${outcome.request.checkId} pid=${android.os.Process.myPid()} instance=${System.identityHashCode(this)}"
        )
        sendGuardianEvaluationTestGateAcknowledgement(
            action = INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED,
            gateId = gate.id,
            acknowledgementPackage = gate.acknowledgementPackage,
            accepted = true,
            operationId = outcome.request.operationId,
            checkId = outcome.request.checkId
        )
        try {
            withTimeoutOrNull(GuardianApprovalEvaluationTestGates.TIMEOUT_MS) {
                gate.released.await()
            }
        } finally {
            GuardianApprovalEvaluationTestGates.finish(gate)
        }
    }

    private fun sendGuardianEvaluationTestGateAcknowledgement(
        action: String,
        gateId: String,
        acknowledgementPackage: String,
        accepted: Boolean,
        operationId: String? = null,
        checkId: String? = null
    ) {
        if (!BuildConfig.DEBUG) return
        val acknowledgement = Intent(action)
            .setPackage(acknowledgementPackage)
            .putExtra(EXTRA_TEST_GATE_ID, gateId)
            .putExtra("guardian_test_gate_accepted", accepted)
        operationId?.let { acknowledgement.putExtra(EXTRA_TEST_OPERATION_ID, it) }
        checkId?.let { acknowledgement.putExtra(EXTRA_TEST_CHECK_ID, it) }
        try {
            service.sendBroadcast(acknowledgement)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }

    private inline fun runGuardianApprovalInstrumentationObserver(observer: () -> Unit) {
        if (!BuildConfig.DEBUG) return
        try {
            observer()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }

    private suspend fun handleGuardianApprovalEvaluation(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        workerInstanceToken: AppRuleWorkerInstanceToken
    ) {
        val request = outcome.request
        if (!isCurrentGuardianApprovalCheck(request)) {
            if (BuildConfig.DEBUG) {
                val currentCheck = guardianApprovalCoordinator.currentOwner()?.confirmation
                AppLog.i(
                    GUARDIAN_APPROVAL_TEST_LOG_TAG,
                    "service_outcome_ignored operation=${request.operationId} " +
                        "check=${request.checkId} current_check=${currentCheck?.checkId.orEmpty()} " +
                        "reason=stale_request"
                )
            }
            return
        }
        val latestSettings = settingsInput.readCurrent()
        when (classifyGuardianOutcome(outcome, workerInstanceToken, latestSettings)) {
            GuardianOutcomeGate.WORKER_REPLACED -> {
                refreshRuntimeForGuardianCheck(request.checkIdentity())
                return
            }
            // SUPERSEDED: the publication that raised the revision already queued a new
            // evaluation. SETTINGS_DIFFER: a trigger cannot change the applied settings, so it
            // would loop. Only the settings flow can make them match. Until it does, the check
            // ends by timeout, which is still armed while the check is current.
            GuardianOutcomeGate.CHECK_NOT_CURRENT,
            GuardianOutcomeGate.SUPERSEDED,
            GuardianOutcomeGate.SETTINGS_DIFFER -> return
            GuardianOutcomeGate.MATCH -> Unit
        }
        val evaluation = outcome.evaluation
        if (outcome.status != GuardianApprovalEvaluationStatus.COMPLETED ||
            evaluation == null ||
            (outcome.confirmationState ==
                neth.iecal.curbox.domain.apprules.GuardianApprovalConfirmationState.UNCONFIRMED &&
                !evaluation.isAllowed)
        ) {
            failGuardianCheckIfCurrent(
                request.checkIdentity(),
                confirmationState = outcome.confirmationState
            )
            return
        }
        if (!isGuardianApprovalEvaluationWindowCurrent(outcome)) {
            refreshRuntimeForGuardianCheck(request.checkIdentity())
            return
        }
        if (!evaluation.isAllowed) {
            val completed = completeGuardianCheck(request)
            if (completed) {
                sendGuardianConfirmationResult(
                    screenRequestId = request.screenRequestId,
                    operationId = request.operationId,
                    checkId = request.checkId,
                    status = GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING,
                    denials = guardianDenialRows(evaluation, outcome.denyingRuleNames),
                    confirmationState = outcome.confirmationState
                )
            }
            return
        }
        launchGuardianTargetIfCurrent(outcome, workerInstanceToken, latestSettings)
    }

    private suspend fun launchGuardianTargetIfCurrent(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        workerInstanceToken: AppRuleWorkerInstanceToken,
        latestSettings: Settings
    ) {
        val request = outcome.request
        val offerId = UUID.randomUUID().toString()
        val policyFingerprint = GuardianApprovalPolicyFingerprint.forSettings(latestSettings)
        val normalizedLatest = normalizedGuardianSnapshot(latestSettings)
        // Each gate below stores why it refused, so the end of this function can tell a result
        // that was replaced from one that failed after it matched.
        var gate = GuardianOutcomeGate.MATCH
        val deadlineElapsedRealtimeMs = synchronized(runtimeLock) {
            if (!isCurrentGuardianApprovalOutcomeLocked(outcome, workerInstanceToken)) {
                return
            }
            guardianConfirmationDeadlineElapsedRealtimeMs
        }
        if (legacyDisplayState() != DisplayState.UNLOCKED) {
            failGuardianCheckIfCurrent(request.checkIdentity())
            return
        }
        if (!isCurboxRootForeground()) {
            return
        }
        if (!isGuardianApprovalEvaluationWindowCurrent(outcome)) {
            refreshRuntimeForGuardianCheck(request.checkIdentity())
            return
        }
        val permit = synchronized(runtimeLock) {
            reserveExternalEffectLocked {
                gate = classifyGuardianOutcomeLocked(
                    outcome,
                    workerInstanceToken,
                    latestSettings,
                    normalizedLatest
                )
                gate == GuardianOutcomeGate.MATCH &&
                    legacyDisplayState() == DisplayState.UNLOCKED &&
                    isGuardianApprovalEvaluationWindowCurrent(outcome)
            }
        }
        if (permit == null) {
            refreshAfterUnusableGuardianOutcome(outcome, gate)
            return
        }
        if (!startExternalEffect(permit) {
                gate = classifyGuardianOutcomeLocked(
                    outcome,
                    workerInstanceToken,
                    latestSettings,
                    normalizedLatest
                )
                gate == GuardianOutcomeGate.MATCH &&
                    legacyDisplayState() == DisplayState.UNLOCKED &&
                    isGuardianApprovalEvaluationWindowCurrent(outcome)
            }
        ) {
            refreshAfterUnusableGuardianOutcome(outcome, gate)
            return
        }
        var authorizationSent = false
        var waitingForConfirmationTimeout = false
        try {
            if (!beginExternalEffectCall(permit) {
                    gate = classifyGuardianOutcomeLocked(
                        outcome,
                        workerInstanceToken,
                        latestSettings,
                        normalizedLatest
                    )
                    gate == GuardianOutcomeGate.MATCH &&
                        legacyDisplayState() == DisplayState.UNLOCKED &&
                        isGuardianApprovalEvaluationWindowCurrent(outcome)
                }
            ) {
                return
            }
            if (legacyDisplayState() != DisplayState.UNLOCKED) {
                failGuardianCheckIfCurrent(request.checkIdentity())
                return
            }
            if (!isCurboxRootForeground() ||
                deadlineElapsedRealtimeMs <= observationElapsedRealtimeMs()
            ) {
                waitingForConfirmationTimeout = true
                return
            }
            authorizationSent = synchronized(runtimeLock) {
                gate = classifyGuardianOutcomeLocked(
                    outcome,
                    workerInstanceToken,
                    latestSettings,
                    normalizedLatest
                )
                val stillCurrent = gate == GuardianOutcomeGate.MATCH &&
                    isGuardianApprovalEvaluationWindowCurrent(outcome)
                if (!stillCurrent ||
                    !guardianApprovalCoordinator.offerConfirmation(
                        request.checkIdentity(),
                        offerId
                    )
                ) {
                    false
                } else {
                    sendGuardianConfirmationResult(
                        screenRequestId = request.screenRequestId,
                        operationId = request.operationId,
                        checkId = request.checkId,
                        status = GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED,
                        confirmationState = outcome.confirmationState,
                        offerId = offerId,
                        policyFingerprint = policyFingerprint,
                        runtimeRevision = outcome.acceptedRuntimeRevision.value,
                        deadlineElapsedRealtimeMs = deadlineElapsedRealtimeMs,
                        capturedAtWallClockMs = request.capturedAtWallMs,
                        capturedAtElapsedRealtimeMs = request.capturedAtElapsedMs,
                        evaluationZoneId = outcome.evaluationZoneId,
                        validUntilWallClockMs = outcome.validUntilWallClockMs
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        } finally {
            completeExternalEffectCall(permit)
            finishExternalEffect(permit)
            if (!authorizationSent && !waitingForConfirmationTimeout) {
                when {
                    gate == GuardianOutcomeGate.WORKER_REPLACED ->
                        refreshRuntimeForGuardianCheck(request.checkIdentity())
                    // The check was current when the gate decided, so its timeout is still armed
                    // (every cancel of that job completes or closes the check) and ends it.
                    gate == GuardianOutcomeGate.SUPERSEDED ||
                        gate == GuardianOutcomeGate.SETTINGS_DIFFER -> Unit
                    isCurrentGuardianApprovalCheck(request) &&
                        !isGuardianApprovalEvaluationWindowCurrent(outcome) ->
                        refreshRuntimeForGuardianCheck(request.checkIdentity())
                    else -> failGuardianCheckIfCurrent(request.checkIdentity())
                }
            }
        }
    }

    // The root package only confirms Curbox is foreground. The Activity validates its own
    // request identity and resumed window state before it launches the target.
    private fun isCurboxRootForeground(): Boolean {
        val facts = captureForegroundFacts(null, ObservationKind.SYNTHETIC_RECHECK)
        return facts.activeRoot.readState == ForegroundReadState.AVAILABLE &&
            facts.activeRoot.packageName == servicePackageName &&
            facts.displayState == DisplayState.UNLOCKED
    }

    private fun isGuardianApprovalEvaluationWindowCurrent(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady
    ): Boolean = GuardianApprovalEvaluationWindow.isCurrent(
        evaluationZoneId = outcome.evaluationZoneId,
        currentZoneId = java.time.ZoneId.systemDefault().id,
        capturedAtWallClockMs = outcome.request.capturedAtWallMs,
        capturedAtElapsedRealtimeMs = outcome.request.capturedAtElapsedMs,
        validUntilWallClockMs = outcome.validUntilWallClockMs,
        nowWallClockMs = observationWallClockMs(),
        nowElapsedRealtimeMs = observationElapsedRealtimeMs()
    )

    private fun completeGuardianCheck(request: GuardianApprovalEvaluationRequest): Boolean =
        synchronized(runtimeLock) {
            val completed = guardianApprovalCoordinator.completeConfirmation(
                request.checkIdentity()
            )
            if (completed) {
                guardianConfirmationTimeoutJob?.cancel()
                guardianConfirmationTimeoutJob = null
            }
            completed
        }

    private fun GuardianApprovalEvaluationRequest.checkIdentity() =
        GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId = screenRequestId,
            operationId = operationId,
            checkId = checkId,
            lifecycleGeneration = lifecycleGeneration
        )

    private fun failGuardianCheckIfCurrent(
        identity: GuardianApprovalCoordinator.CheckIdentity,
        confirmationState: neth.iecal.curbox.domain.apprules.GuardianApprovalConfirmationState? = null
    ) {
        checkOwner("failGuardianCheckIfCurrent")
        val failed = synchronized(runtimeLock) {
            val completed = guardianApprovalCoordinator.completeConfirmation(identity)
            if (completed) {
                guardianConfirmationTimeoutJob?.cancel()
                guardianConfirmationTimeoutJob = null
            }
            completed
        }
        if (failed) {
            sendGuardianConfirmationResult(
                identity.screenRequestId,
                identity.operationId,
                identity.checkId,
                GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED,
                confirmationState = confirmationState
            )
        }
    }

    private fun isCurrentGuardianApprovalCheck(
        request: GuardianApprovalEvaluationRequest
    ): Boolean = synchronized(runtimeLock) {
        isCurrentGuardianApprovalCheckLocked(request)
    }

    private fun isCurrentGuardianApprovalCheckLocked(
        request: GuardianApprovalEvaluationRequest
    ): Boolean {
        if (!isReadyForChecks() ||
            request.lifecycleGeneration != currentLifecycleGeneration() ||
            !guardianApprovalCoordinator.isActiveFor(request.packageName)
        ) return false
        val owner = guardianApprovalCoordinator.currentOwner() ?: return false
        val confirmation = owner.confirmation ?: return false
        return owner.screenRequestId == request.screenRequestId &&
            owner.packageName == request.packageName &&
            owner.lifecycleGeneration == request.lifecycleGeneration &&
            confirmation.operationId == request.operationId &&
            confirmation.checkId == request.checkId &&
            confirmation.receipt == request.approvalReceipt &&
            confirmation.phase == GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
    }

    private fun isCurrentGuardianApprovalOutcome(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        workerInstanceToken: AppRuleWorkerInstanceToken
    ): Boolean = synchronized(runtimeLock) {
        isCurrentGuardianApprovalOutcomeLocked(outcome, workerInstanceToken)
    }

    private fun isCurrentGuardianApprovalOutcomeLocked(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        workerInstanceToken: AppRuleWorkerInstanceToken
    ): Boolean = isReadyForChecks() &&
        outcome.request.lifecycleGeneration == currentLifecycleGeneration() &&
        workerInstanceMatchesLocked(workerInstanceToken) &&
        outcome.acceptedRuntimeRevision == latestRuntimeRevision &&
        isCurrentGuardianApprovalCheckLocked(outcome.request)

    /**
     * Why a guardian evaluation outcome cannot be used, checked in this order. The answer comes
     * from one [runtimeLock] block, so it cannot change between two reads.
     */
    private enum class GuardianOutcomeGate {
        /** The check ended, is no longer CHECKING, or the connection ended. Nothing is owed. */
        CHECK_NOT_CURRENT,

        /**
         * A worker that was replaced made it. It publishes no guardian result, and a submission
         * that is not a publication can replace it without queuing a new evaluation, so only a
         * trigger queues one.
         */
        WORKER_REPLACED,

        /** Same worker, older runtime revision. The newer publication already queued a new one. */
        SUPERSEDED,

        /** Current, but the settings store differs from what the runtime applied. */
        SETTINGS_DIFFER,

        MATCH
    }

    private fun classifyGuardianOutcome(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        workerInstanceToken: AppRuleWorkerInstanceToken,
        settings: Settings
    ): GuardianOutcomeGate {
        val normalizedSnapshot = normalizedGuardianSnapshot(settings)
        return synchronized(runtimeLock) {
            classifyGuardianOutcomeLocked(outcome, workerInstanceToken, settings, normalizedSnapshot)
        }
    }

    private fun normalizedGuardianSnapshot(settings: Settings): AppRuleSnapshot? =
        runCatching { settings.appRuleSnapshot.normalized().takeIf { it.isValid } }.getOrNull()

    private fun classifyGuardianOutcomeLocked(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        workerInstanceToken: AppRuleWorkerInstanceToken,
        settings: Settings,
        normalizedSnapshot: AppRuleSnapshot?
    ): GuardianOutcomeGate = when {
        !isCurrentGuardianApprovalCheckLocked(outcome.request) ->
            GuardianOutcomeGate.CHECK_NOT_CURRENT
        // Before the revision: a replaced worker can also be a stale revision, and only the
        // replacement needs a trigger.
        !workerInstanceMatchesLocked(workerInstanceToken) -> GuardianOutcomeGate.WORKER_REPLACED
        outcome.acceptedRuntimeRevision != latestRuntimeRevision -> GuardianOutcomeGate.SUPERSEDED
        !settingsMatchRuntimeLocked(settings, normalizedSnapshot) ->
            GuardianOutcomeGate.SETTINGS_DIFFER
        else -> GuardianOutcomeGate.MATCH
    }

    private fun settingsMatchRuntimeLocked(
        settings: Settings,
        normalizedSnapshot: AppRuleSnapshot?
    ): Boolean {
        if (normalizedSnapshot == null) return false
        val runtime = ruleRuntimeSnapshotLocked()
        return normalizedSnapshot == runtime.snapshot &&
            safeResetTime(settings.useDayResetHour, settings.useDayResetMinute) == runtime.resetTime &&
            settings.useDayGenerationStartedAtMs == runtime.useDayGenerationStartedAtMs &&
            settings.appRuleOverrideState == runtime.overrideState &&
            AppUsageTrackingPolicy.decide(
                statisticsTrackingEnabled = settings.isAppUsageTrackingEnabled,
                hasActiveTimeBasedRules = settings.appRuleSnapshot.appRules.any { it.isActive }
            ) == runtime.usageTrackingDecision
    }

    /** What to do when the launch gates refused an outcome. Only these three need a trigger. */
    private suspend fun refreshAfterUnusableGuardianOutcome(
        outcome: DecisionOutcome.GuardianApprovalEvaluationReady,
        gate: GuardianOutcomeGate
    ) {
        val request = outcome.request
        when (gate) {
            GuardianOutcomeGate.WORKER_REPLACED ->
                refreshRuntimeForGuardianCheck(request.checkIdentity())
            GuardianOutcomeGate.MATCH ->
                if (isCurrentGuardianApprovalCheck(request) &&
                    !isGuardianApprovalEvaluationWindowCurrent(outcome)
                ) {
                    refreshRuntimeForGuardianCheck(request.checkIdentity())
                }
            GuardianOutcomeGate.CHECK_NOT_CURRENT,
            GuardianOutcomeGate.SUPERSEDED,
            GuardianOutcomeGate.SETTINGS_DIFFER -> Unit
        }
    }

    private fun guardianDenialRows(
        evaluation: AppRulesEvaluation,
        names: Map<String, String>
    ): List<AppRuleGuardianDenial> = evaluation.denyingRules.map { denial ->
        AppRuleGuardianDenial(
            ruleId = denial.ruleId,
            ruleName = names[denial.ruleId] ?: denial.ruleId,
            reason = warningStatus(denial),
            conditionProgresses = denial.conditionProgresses,
            isAllowanceExhausted = denial.isAllowanceExhausted,
            usedMinutes = (denial.usedMillis / MILLIS_PER_MINUTE).coerceAtLeast(0L),
            totalAllowedMinutes = (
                denial.effectiveAllowanceMillis / MILLIS_PER_MINUTE
            ).coerceAtLeast(0L),
            earnedAllowanceEnabled = denial.earnedAllowanceEnabled
        )
    }

    private fun sendGuardianConfirmationResult(
        screenRequestId: String,
        operationId: String,
        checkId: String,
        status: String,
        denials: List<AppRuleGuardianDenial> = emptyList(),
        confirmationState: neth.iecal.curbox.domain.apprules.GuardianApprovalConfirmationState? = null,
        offerId: String? = null,
        policyFingerprint: String? = null,
        runtimeRevision: Long? = null,
        deadlineElapsedRealtimeMs: Long? = null,
        capturedAtWallClockMs: Long? = null,
        capturedAtElapsedRealtimeMs: Long? = null,
        evaluationZoneId: String? = null,
        validUntilWallClockMs: Long? = null
    ): Boolean {
        val result = Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
            .setPackage(service.packageName)
            .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
            .putExtra(
                GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                serviceConnectionId
            )
            .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
            .putExtra(GuardianApprovalActivity.EXTRA_CHECK_ID, checkId)
            .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS, status)
            .putExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS,
                Gson().toJson(denials)
            )
        offerId?.let {
            result.putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID, it)
        }
        policyFingerprint?.let {
            result.putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT, it)
        }
        runtimeRevision?.let {
            result.putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION, it)
        }
        deadlineElapsedRealtimeMs?.let {
            result.putExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                it
            )
        }
        capturedAtWallClockMs?.let {
            result.putExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                it
            )
        }
        capturedAtElapsedRealtimeMs?.let {
            result.putExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                it
            )
        }
        evaluationZoneId?.let {
            result.putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID, it)
        }
        validUntilWallClockMs?.let {
            result.putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS, it)
        }
        confirmationState?.let {
            result.putExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_STATE,
                it.name.lowercase()
            )
        }
        try {
            service.sendBroadcast(result)
            return true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
            return false
        }
    }

    private fun guardianPackage(intent: Intent): String? = intent.getStringExtra(
        GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE
    )?.trim()?.takeIf(String::isNotEmpty)

    private fun guardianScreenRequestId(intent: Intent): String? = intent.getStringExtra(
        GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID
    )?.trim()?.takeIf(String::isNotEmpty)

    private fun guardianServiceConnectionId(intent: Intent): String? = intent.getStringExtra(
        GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID
    )?.trim()?.takeIf(String::isNotEmpty)

    private fun guardianOperationId(intent: Intent): String? = intent.getStringExtra(
        GuardianApprovalActivity.EXTRA_OPERATION_ID
    )?.trim()?.takeIf(String::isNotEmpty)

    @VisibleForTesting
    internal fun closeGuardianForInstrumentation(packageName: String): Boolean =
        synchronized(runtimeLock) {
            guardianApprovalCoordinator.currentOwner()
                ?.takeIf { it.packageName == packageName }
                ?.let { guardianApprovalCoordinator.closeScreen(it.screenRequestId) }
            guardianApprovalCoordinator.currentOwner() == null
        }

    private fun handleScreenOff() {
        val screenOffPackage = synchronized(runtimeLock) {
            val packageName = currentForegroundPackage
                ?: lastNonessentialForegroundPackage
                ?: suspendedForegroundPackage
            screenOnAwaitingUserPresent = false
            // Invalidate both keyed boundary callbacks and any reconciliation callback already
            // posted for the visible display. The screen-off broadcast is the terminal signal for
            // this foreground observation; no provider retry may run until wake.
            recheckGeneration.incrementAndGet()
            suspendedForegroundPackage = packageName
            currentForegroundPackage = null
            currentForegroundEvidenceAtElapsedMs = 0L
            foregroundEvidenceSuspended = true
            pendingSchedulerWakeByPackage.clear()
            pendingSchedulerWakeGeneration = null
            packageName
        }
        cancelScheduledRechecks()
        scheduleNextSettlementAlarm()
        // The worker's SCREEN_OFF outcome also clears the cover, but it is skipped when the
        // session write fails. A cover must never be left on a screen that wakes into keyguard.
        getHandler().post { clearBlockOverlay() }
        submitForegroundDecision(
            event = null,
            kind = ObservationKind.SCREEN_OFF,
            screenOffPackage = screenOffPackage
        )
        enqueueGuardianDismissalCheck()
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isReadyForChecks()) return
            val connectionGeneration = lifecycleGeneration.get()
            // A new launchable app is part of an all-apps scope without requiring a rule edit.
            scope.launch {
                try {
                    if (!isReadyForChecks(connectionGeneration)) return@launch
                    refreshMutex.withLock {
                        if (isReadyForChecks(connectionGeneration)) {
                            refreshPackageScope(
                                connectionGeneration = connectionGeneration,
                                writeOnOwner = true
                            )
                        }
                    }
                    if (!isReadyForChecks(connectionGeneration)) return@launch
                    postToOwner("package change") {
                        // Package broadcasts must not erase unrelated boundary jobs. Visible
                        // apps are reconciled and will replace only their own keyed job when
                        // needed.
                        postVisibleApplicationCheck(
                            connectionGeneration = connectionGeneration,
                            observationKind = ObservationKind.REFRESH
                        )
                        updateLiveNotification()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logNonFatal(error)
                }
            }
        }
    }

    /** Keep the existing private no-argument test seam for the unversioned setup refresh. */
    private fun refreshPackageScope(): Boolean = refreshPackageScope(
        connectionGeneration = null
    )

    /**
     * Reads the package sets where it is called. With [writeOnOwner] the sets are written by a
     * main looper task posted before the caller's later publication, so the post order keeps the
     * write ahead of it. The result is then always false because nothing has changed yet.
     */
    private fun refreshPackageScope(
        connectionGeneration: Long? = null,
        writeOnOwner: Boolean = false
    ): Boolean {
        if (!::service.isInitialized) return false
        if (connectionGeneration != null && !isReadyForChecks(connectionGeneration)) return false
        val reader = packageScopeReader ?: return false
        fun commit(launchable: Set<String>?, essential: Set<String>): Boolean {
            if (!writeOnOwner) {
                return writePackageScope(launchable, essential, connectionGeneration)
            }
            postToOwner("package scope") {
                writePackageScope(launchable, essential, connectionGeneration)
            }
            return false
        }
        return try {
            // Read both sets before publishing either one so a transient PackageManager failure
            // cannot expose a half-updated all-apps scope.
            val nextLaunchable = reader.readLaunchablePackages()
            val nextEssential = reader.readEssentialPackages()
            commit(nextLaunchable, nextEssential)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // Keep the last successful launcher listing. Only the always-safe exclusions need a
            // conservative fallback when the package provider is unavailable.
            logNonFatal(error)
            commit(null, setOf(service.packageName, Constants.SYSTEM_UI_PACKAGE_NAME))
        }
    }

    /** A null [launchable] keeps the current launcher listing. Returns true when a set changed. */
    private fun writePackageScope(
        launchable: Set<String>?,
        essential: Set<String>,
        connectionGeneration: Long?
    ): Boolean {
        checkOwner("writePackageScope")
        return synchronized(runtimeLock) {
            if (connectionGeneration != null && lifecycleGeneration.get() != connectionGeneration) {
                return false
            }
            val changed = (launchable != null && launchable != launchablePackages) ||
                essential != essentialPackages
            if (launchable != null) launchablePackages = launchable
            essentialPackages = essential
            changed
        }
    }

    private fun readEssentialPackagesForEvaluation(
        expectedConnectionGeneration: Long? = null
    ): Set<String> {
        val reader = packageScopeReader ?: return essentialPackages
        return try {
            val packages = reader.readEssentialPackages()
            synchronized(runtimeLock) {
                if (expectedConnectionGeneration != null &&
                    lifecycleGeneration.get() != expectedConnectionGeneration
                ) return essentialPackages
                essentialPackages = packages
            }
            packages
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logNonFatal(error)
            essentialPackages
        }
    }

    /**
     * Publishes the settings inputs as one generation. DataStore also emits for unrelated
     * settings, so only a real rule, override, or use-day clock change invalidates boundary jobs.
     */
    /** Keep the existing private one-argument test seam for direct snapshot checks. */
    private fun applySettingsSnapshot(settings: Settings): Boolean =
        applySettingsSnapshot(
            settings = settings,
            runtimeRevision = null,
            connectionGeneration = null
        )

    private fun applySettingsSnapshot(
        settings: Settings,
        runtimeRevision: RuntimeRevision?,
        connectionGeneration: Long? = null
    ): Boolean {
        if (connectionGeneration != null && !isReadyForChecks(connectionGeneration)) return false
        val candidate = try {
            settings.appRuleSnapshot.normalized().takeIf { it.isValid }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logNonFatal(error)
            null
        }
        val nextReset = safeResetTime(settings.useDayResetHour, settings.useDayResetMinute)
        val nextUsageTrackingDecision = AppUsageTrackingPolicy.decide(
            statisticsTrackingEnabled = settings.isAppUsageTrackingEnabled,
            hasActiveTimeBasedRules = settings.appRuleSnapshot.appRules.any { it.isActive }
        )
        val changed = synchronized(runtimeLock) {
            if (destroyed) return@synchronized false
            if (connectionGeneration != null &&
                lifecycleGeneration.get() != connectionGeneration
            ) return@synchronized false
            // The owner takes latest + 1 in this same task, so no older revision can arrive here.
            runtimeRevision?.let { latestRuntimeRevision = it }
            val previousSnapshot = snapshot.snapshot()
            val nextSnapshot = candidate ?: previousSnapshot
            val changed = nextSnapshot != previousSnapshot ||
                nextReset != resetTime ||
                settings.useDayGenerationStartedAtMs != useDayGenerationStartedAtMs ||
                settings.appRuleOverrideState != overrideState ||
                settings.appRuleRolloverState != rolloverState ||
                nextUsageTrackingDecision != usageTrackingDecision
            if (!changed) return@synchronized false

            resetTime = nextReset
            useDayGenerationStartedAtMs = settings.useDayGenerationStartedAtMs
            overrideState = settings.appRuleOverrideState
            rolloverState = settings.appRuleRolloverState
            usageTrackingDecision = nextUsageTrackingDecision
            if (candidate != null) snapshot.accept(candidate)
            recheckGeneration.incrementAndGet()
            true
        }
        if (changed) {
            cancelScheduledRechecks()
            scheduleNextSettlementAlarm()
        }
        return changed
    }

    private fun isAcceptedRuntimeRevision(runtimeRevision: RuntimeRevision): Boolean =
        synchronized(runtimeLock) {
            latestRuntimeRevision == runtimeRevision
        }

    private fun captureRuleRuntime(): RuleRuntime = synchronized(runtimeLock) {
        RuleRuntime(
            snapshot = snapshot.snapshot(),
            resetTime = resetTime,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            overrideState = overrideState,
            launchablePackages = launchablePackages,
            generation = recheckGeneration.get()
        )
    }

    private fun captureForegroundFacts(
        event: AccessibilityEvent?,
        kind: ObservationKind
    ): ForegroundFacts = captureForegroundObservation(event, kind).facts

    private fun captureForegroundObservation(
        event: AccessibilityEvent?,
        kind: ObservationKind
    ): CapturedForegroundObservation {
        val trigger = ObservationTrigger(
            sourceOrderIdentity = sourceOrderSequencer.nextSourceOrderIdentity(),
            kind = kind,
            eventPackage = event?.packageName
                ?.toString()
                ?.trim()
                ?.takeIf(String::isNotEmpty),
            requestedAtWallMs = observationWallClockMs(),
            requestedAtElapsedMs = observationElapsedRealtimeMs(),
            eventElapsedMs = event?.eventTime?.takeIf { it > 0L }
        )
        val source = foregroundObservationSource
        val facts = if (source != null) {
            source.capture(trigger)
        } else {
            captureLegacyForegroundFacts(event, trigger)
        }
        val normalizedFacts = if (screenOnAwaitingUserPresent &&
            facts.displayState == DisplayState.UNLOCKED
        ) {
            facts.copy(displayState = DisplayState.KEYGUARD, keyguardLatchedAfterWake = true)
        } else {
            facts
        }
        return CapturedForegroundObservation(trigger.sourceOrderIdentity, normalizedFacts)
    }

    /**
     * SCREEN_OFF is a terminal framework signal. Its evidence must not be downgraded by a
     * concurrent display/keyguard read returning UNKNOWN or UNLOCKED.
     */
    private fun captureScreenOffObservation(
        packageName: String?
    ): CapturedForegroundObservation {
        val trigger = ObservationTrigger(
            sourceOrderIdentity = sourceOrderSequencer.nextSourceOrderIdentity(),
            kind = ObservationKind.SCREEN_OFF,
            eventPackage = packageName?.trim()?.takeIf(String::isNotEmpty),
            requestedAtWallMs = observationWallClockMs(),
            requestedAtElapsedMs = observationElapsedRealtimeMs()
        )
        val normalizedPackage = trigger.eventPackage
        return CapturedForegroundObservation(
            sourceOrderIdentity = trigger.sourceOrderIdentity,
            facts = ForegroundFacts(
                capturedAtWallMs = trigger.requestedAtWallMs,
                capturedAtElapsedMs = trigger.requestedAtElapsedMs,
                signal = SignalFact(
                    kind = ObservationKind.SCREEN_OFF,
                    eventPackage = normalizedPackage
                ),
                activeRoot = ActiveRootFact(
                    packageName = normalizedPackage,
                    readState = if (normalizedPackage == null) {
                        ForegroundReadState.EMPTY
                    } else {
                        ForegroundReadState.AVAILABLE
                    }
                ),
                applicationWindows = ApplicationWindowsFact(),
                displayState = DisplayState.SCREEN_OFF
            )
        )
    }

    private fun captureLegacyForegroundFacts(
        event: AccessibilityEvent?,
        trigger: ObservationTrigger
    ): ForegroundFacts {
        val eventPackage = event?.packageName
            ?.toString()
            ?.trim()
            ?.takeIf(String::isNotEmpty)
        val eventElapsedMs = event?.eventTime?.takeIf { it > 0L }
        val activeWindow = readActiveWindowSnapshot()
        val applicationWindows = readApplicationWindowSnapshot()
        return ForegroundFacts(
            capturedAtWallMs = trigger.requestedAtWallMs,
            capturedAtElapsedMs = trigger.requestedAtElapsedMs,
            signal = SignalFact(
                kind = trigger.kind,
                eventPackage = eventPackage,
                eventWallMs = eventPackage?.let { trigger.requestedAtWallMs },
                eventElapsedMs = eventPackage?.let {
                    eventElapsedMs ?: trigger.requestedAtElapsedMs
                }
            ),
            activeRoot = ActiveRootFact(
                packageName = activeWindow.packageName,
                readState = when {
                    activeWindow.readFailed -> ForegroundReadState.FAILED
                    activeWindow.packageName == null -> ForegroundReadState.EMPTY
                    else -> ForegroundReadState.AVAILABLE
                }
            ),
            applicationWindows = applicationWindows.toForegroundFact(),
            displayState = legacyDisplayState()
        )
    }

    private fun ApplicationWindowSnapshot.toForegroundFact(): ApplicationWindowsFact =
        ApplicationWindowsFact(
            packages = packages,
            unknownSlotCount = unknownSlotCount,
            readState = when {
                providerFailed -> ForegroundReadState.FAILED
                !hasApplicationWindow -> ForegroundReadState.EMPTY
                else -> ForegroundReadState.AVAILABLE
            },
            freshness = freshness,
            stalePackages = stalePackages
        )

    private fun legacyDisplayState(): DisplayState {
        val interactive = isScreenInteractive() ?: return DisplayState.UNKNOWN
        if (!interactive) return DisplayState.SCREEN_OFF
        if (screenOnAwaitingUserPresent) return DisplayState.KEYGUARD
        return when (isDeviceKeyguardLocked()) {
            null -> DisplayState.UNKNOWN
            true -> DisplayState.KEYGUARD
            false -> DisplayState.UNLOCKED
        }
    }

    private fun observationWallClockMs(): Long = try {
        wallClockMsProvider().coerceAtLeast(0L)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        logNonFatal(error)
        System.currentTimeMillis().coerceAtLeast(0L)
    }

    private fun observationElapsedRealtimeMs(): Long = try {
        elapsedRealtimeMsProvider().coerceAtLeast(0L)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        logNonFatal(error)
        SystemClock.elapsedRealtime().coerceAtLeast(0L)
    }

    /** Compatibility overload for the existing private scheduler test seam. */
    private fun postVisibleApplicationCheck(
        delayMillis: Long,
        connectionGeneration: Long
    ) {
        postVisibleApplicationCheck(
            delayMillis = delayMillis,
            connectionGeneration = connectionGeneration,
            observationKind = ObservationKind.RECONNECT
        )
    }

    /** Returns true when a post is accepted, including synchronous completion; false means
     *  no post was accepted or the generation was invalidated. */
    private fun postVisibleApplicationCheck(
        delayMillis: Long = 0L,
        connectionGeneration: Long = lifecycleGeneration.get(),
        observationKind: ObservationKind = ObservationKind.RECONNECT,
        observationAttempt: Int = 0
    ): Boolean {
        if (!isReadyForChecks(connectionGeneration)) return false
        val observationGeneration = recheckGeneration.get()
        return postVisibleApplicationAttempt(
            delayMillis = delayMillis,
            connectionGeneration = connectionGeneration,
            observationGeneration = observationGeneration,
            observationKind = observationKind,
            observationAttempt = observationAttempt,
            postAttempt = 1
        )
    }

    /** Uses the same post acceptance result while retrying without stale-generation callbacks. */
    private fun postVisibleApplicationAttempt(
        delayMillis: Long,
        connectionGeneration: Long,
        observationGeneration: Long,
        observationKind: ObservationKind,
        observationAttempt: Int,
        postAttempt: Int
    ): Boolean {
        var attempt = postAttempt
        while (attempt <= MAX_SCHEDULER_POST_ATTEMPTS &&
            isReadyForChecks(connectionGeneration) &&
            recheckGeneration.get() == observationGeneration
        ) {
            val attemptNumber = attempt
            lateinit var postPermit: ExternalEffectPermit
            val callback = Runnable {
                if (!enterPostedEffect(postPermit)) return@Runnable
                try {
                    if (!isReadyForChecks(connectionGeneration) ||
                        recheckGeneration.get() != observationGeneration
                    ) return@Runnable
                    runVisibleApplicationCheck(
                        connectionGeneration = connectionGeneration,
                        observationGeneration = observationGeneration,
                        observationKind = observationKind,
                        observationAttempt = observationAttempt,
                        postAttempt = attemptNumber
                    )
                } finally {
                    finishExternalEffect(postPermit)
                }
            }
            val retryDelay = if (attempt == 1) {
                delayMillis.coerceAtLeast(0L)
            } else {
                VISIBILITY_RETRY_DELAY_MS * (attempt - 1)
            }
            val permit = synchronized(runtimeLock) {
                reserveExternalEffectLocked {
                    isReadyForChecks(connectionGeneration) &&
                        recheckGeneration.get() == observationGeneration
                }
            } ?: break
            postPermit = permit
            if (!startExternalEffect(permit) {
                    isReadyForChecks(connectionGeneration) &&
                        recheckGeneration.get() == observationGeneration
                }
            ) {
                attempt++
                continue
            }
            try {
                handlerBeforeFrameworkPostObserver?.invoke()
            } catch (error: CancellationException) {
                finishExternalEffect(permit)
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
                finishExternalEffect(permit)
                attempt++
                continue
            }
            if (!beginExternalEffectCall(permit) {
                    isReadyForChecks(connectionGeneration) &&
                        recheckGeneration.get() == observationGeneration
                }
            ) {
                attempt++
                continue
            }
            val posted = try {
                visibleApplicationCheckPostDelayed?.invoke(callback, retryDelay)
                    ?: getHandler().postDelayed(callback, retryDelay)
            } catch (error: CancellationException) {
                finishExternalEffect(permit)
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
                false
            }
            armPostedEffect(permit, posted) {
                isReadyForChecks(connectionGeneration) &&
                    recheckGeneration.get() == observationGeneration
            }
            if (posted) return true
            attempt++
        }
        val shouldRearmPendingWake = synchronized(runtimeLock) {
            if (pendingSchedulerWakeGeneration == observationGeneration) {
                pendingSchedulerWakeGeneration = null
            }
            isReadyForChecks(connectionGeneration) &&
                recheckGeneration.get() == observationGeneration &&
                pendingSchedulerWakeByPackage.isNotEmpty()
        }
        if (shouldRearmPendingWake) {
            rearmPendingSchedulerWakeAfterPostFailure(
                connectionGeneration = connectionGeneration,
                observationGeneration = observationGeneration
            )
        }
        return false
    }

    /** Keeps a keyed boundary alive when every main-thread post for its scheduler wake fails. */
    private fun rearmPendingSchedulerWakeAfterPostFailure(
        connectionGeneration: Long,
        observationGeneration: Long
    ) {
        val pendingWakes = synchronized(runtimeLock) {
            if (!isReadyForChecks(connectionGeneration) ||
                recheckGeneration.get() != observationGeneration
            ) return
            pendingSchedulerWakeByPackage.toMap()
        }
        if (pendingWakes.isEmpty()) return

        val nowWallClockMs = observationWallClockMs()
        pendingWakes.forEach { (packageName, wakeRegistration) ->
            val originalDueAtWallClockMs = wakeRegistration.dueAtWallClockMs
            val nextDueAtWallClockMs = if (originalDueAtWallClockMs > nowWallClockMs) {
                originalDueAtWallClockMs
            } else {
                safeWallClockAdd(nowWallClockMs, UNKNOWN_VISIBILITY_RECOVERY_DELAY_MS)
            }
            try {
                checkOwner("rearmPendingSchedulerWakeAfterPostFailure")
                synchronized(wakeSchedulerLock) {
                    if (isReadyForChecks(connectionGeneration) &&
                        recheckGeneration.get() == observationGeneration &&
                        packageName !in scheduledWakeRegistrations
                    ) {
                        scheduleRecheckAtWallClockLocked(
                            packageName = packageName,
                            dueAtWallClockMs = nextDueAtWallClockMs
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
            }
            synchronized(runtimeLock) {
                if (pendingSchedulerWakeByPackage[packageName] == wakeRegistration) {
                    pendingSchedulerWakeByPackage.remove(packageName)
                }
            }
        }
    }

    private fun runVisibleApplicationCheck(
        connectionGeneration: Long,
        observationGeneration: Long,
        observationKind: ObservationKind,
        observationAttempt: Int,
        postAttempt: Int
    ) {
        if (!isReadyForChecks(connectionGeneration) ||
            recheckGeneration.get() != observationGeneration
        ) return
        synchronized(runtimeLock) {
            if (pendingSchedulerWakeGeneration == observationGeneration) {
                pendingSchedulerWakeGeneration = null
            }
        }
        try {
            checkCurrentlyVisibleApplications(observationKind, observationAttempt)
        } catch (_: CancellationException) {
            return
        } catch (error: Throwable) {
            // Handler callbacks have no coroutine parent to contain a feature failure. Keep the
            // recovery bounded and tied to the generation that posted this callback.
            logNonFatal(error)
            postVisibleApplicationAttempt(
                delayMillis = VISIBILITY_RETRY_DELAY_MS * postAttempt,
                connectionGeneration = connectionGeneration,
                observationGeneration = observationGeneration,
                observationKind = observationKind,
                observationAttempt = observationAttempt,
                postAttempt = postAttempt + 1
            )
        }
    }

    private fun isScreenInteractive(): Boolean? = try {
        screenInteractiveProvider?.invoke() ?: run {
            val powerManager = service.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return@run null
            powerManager.isInteractive
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        logNonFatal(error)
        null
    }

    private fun isDeviceKeyguardLocked(): Boolean? = try {
        keyguardLockedProvider?.invoke() ?: run {
            val keyguardManager = service.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                ?: return@run null
            keyguardManager.isKeyguardLocked
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        logNonFatal(error)
        null
    }

    @Suppress("UNUSED_PARAMETER")
    private fun scheduleRecheck(
        packageName: String,
        remainingMillis: Long,
        maxDelayMillis: Long = 20_000L,
        generation: Long = recheckGeneration.get()
    ) {
        if (!isReadyForChecks() || packageName.isBlank()) return
        scheduleRecheckAtWallClock(
            packageName = packageName,
            dueAtWallClockMs = safeWallClockAdd(
                observationWallClockMs(),
                remainingMillis
            )
        )
    }

    private fun scheduleRecheckAtWallClock(
        packageName: String,
        dueAtWallClockMs: Long
    ) {
        checkOwner("scheduleRecheckAtWallClock")
        synchronized(wakeSchedulerLock) {
            scheduleRecheckAtWallClockLocked(packageName, dueAtWallClockMs)
        }
    }

    /**
     * Recovery does not replace a tracked registration for this package. A registration present
     * at the snapshot is not refreshed or restored after cancellation, and a concurrently
     * published registration is left untouched. Recovery is installed only when no tracked
     * registration existed for the package at the snapshot and none exists now.
     */
    private fun scheduleRecoveryRecheckIfUnchanged(
        packageName: String,
        dueAtWallClockMs: Long,
        expectedToken: Long?,
        connectionGeneration: Long,
        observationGeneration: Long
    ) {
        checkOwner("scheduleRecoveryRecheckIfUnchanged")
        synchronized(wakeSchedulerLock) {
            if (!isReadyForChecks(connectionGeneration) ||
                recheckGeneration.get() != observationGeneration
            ) return
            val currentToken = scheduledWakeRegistrations[packageName]?.token
            // An already registered boundary can still wake on its own. When the observation
            // started with a plan, do not refresh it or resurrect it if it was cancelled while
            // the observation ran. When no plan existed, only install recovery if none appeared.
            if (expectedToken == null && currentToken == null) {
                scheduleRecheckAtWallClockLocked(packageName, dueAtWallClockMs)
            }
        }
    }

    private fun scheduleRecheckAtWallClockLocked(
        packageName: String,
        dueAtWallClockMs: Long
    ) {
        if (!isReadyForChecks() || packageName.isBlank()) return
        scheduleWakeAtWallClockLocked(packageName, dueAtWallClockMs)
    }

    private fun scheduleWakeAtWallClockLocked(
        key: String,
        dueAtWallClockMs: Long
    ) {
        val token = schedulerTokenSequence.incrementAndGet()
        scheduledWakeRegistrations[key] = ScheduledWakeRegistration(
            token = token,
            dueAtWallClockMs = dueAtWallClockMs
        )
        wakeScheduler?.schedule(key, dueAtWallClockMs, token)
    }

    @Suppress("DEPRECATION")
    private fun dispatchSyntheticCheck(
        packageName: String,
        generation: Long
    ) {
        val capturedBoundary = captureLifecycleBoundary(generation) ?: return
        dispatchSyntheticCheck(packageName, capturedBoundary)
    }

    private fun dispatchSyntheticCheck(
        packageName: String,
        capturedBoundary: CapturedLifecycleBoundary
    ) {
        if (!isCurrentLifecycleBoundary(capturedBoundary)) return
        val event = try {
            obtainWindowStateEvent()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
            return
        }
        try {
            if (!isCurrentLifecycleBoundary(capturedBoundary)) return
            event.packageName = packageName
            submitForegroundDecision(
                event = event,
                kind = ObservationKind.SYNTHETIC_RECHECK,
                capturedBoundary = capturedBoundary
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
        } finally {
            try {
                @Suppress("DEPRECATION")
                event.recycle()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
            }
        }
    }

    private fun observeForegroundOutcome(
        packageName: String,
        expectedRecheckGeneration: Long
    ): ObservedForegroundOutcome? {
        val capturedBoundary = captureLifecycleBoundary(expectedRecheckGeneration) ?: return null
        val configuredEssentialPackages = readEssentialPackagesForEvaluation(
            capturedBoundary.connectionGeneration
        )
        val facts = captureForegroundFacts(
            event = null,
            kind = ObservationKind.SYNTHETIC_RECHECK
        )
        val result = foregroundEvidenceModule.classify(
            facts = facts,
            policy = ForegroundEvidencePolicySnapshot(
                essentialPackages = configuredEssentialPackages +
                    setOf(servicePackageName, Constants.SYSTEM_UI_PACKAGE_NAME)
            )
        )
        return ObservedForegroundOutcome(
            outcome = result.outcomes.firstOrNull { it.packageName == packageName },
            facts = facts,
            capturedBoundary = capturedBoundary
        )
    }

    private fun shouldUseRecentForegroundEvidence(
        packageName: String,
        facts: ForegroundFacts
    ): Boolean {
        if (facts.displayState != DisplayState.UNLOCKED) return false
        val activeRoot = facts.activeRoot
        if (activeRoot.readState == ForegroundReadState.AVAILABLE &&
            !activeRoot.packageName.isNullOrBlank() &&
            activeRoot.packageName != packageName
        ) return false
        val nowElapsedMs = observationElapsedRealtimeMs()
        return synchronized(runtimeLock) {
            if (currentForegroundPackage != packageName) return@synchronized false
            val ageMs = nowElapsedMs - currentForegroundEvidenceAtElapsedMs
            ageMs in 0L..ForegroundEvidenceModule.RECENT_EVENT_MAX_AGE_MS
        }
    }

    private fun readApplicationWindowSnapshot(): ApplicationWindowSnapshot {
        applicationWindowSnapshotProvider?.let { provider ->
            return try {
                provider()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
                ApplicationWindowSnapshot(
                    packages = emptySet(),
                    hasApplicationWindow = false,
                    hasUnknownApplicationWindow = true,
                    providerFailed = true
                )
            }
        }
        val windows = try {
            service.windows
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
            return ApplicationWindowSnapshot(
                packages = emptySet(),
                hasApplicationWindow = false,
                hasUnknownApplicationWindow = true,
                providerFailed = true
            )
        }
        if (windows.isNullOrEmpty()) {
            return ApplicationWindowSnapshot(
                packages = emptySet(),
                hasApplicationWindow = false,
                hasUnknownApplicationWindow = true,
                providerFailed = false
            )
        }

        val packages = linkedSetOf<String>()
        var hasApplicationWindow = false
        var hasUnknownPackage = false
        var unknownSlotCount = 0
        var applicationWindowCount = 0
        var providerFailed = false
        try {
            for (window in windows) {
                val isApplicationWindow = try {
                    window.type == AccessibilityWindowInfo.TYPE_APPLICATION
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logNonFatal(error)
                    hasUnknownPackage = true
                    unknownSlotCount++
                    providerFailed = true
                    false
                }
                if (!isApplicationWindow) continue
                hasApplicationWindow = true
                applicationWindowCount++
                val packageName = packageNameForWindow(window)
                if (packageName.isNullOrBlank()) {
                    hasUnknownPackage = true
                    unknownSlotCount++
                } else {
                    packages += packageName
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
            providerFailed = true
            hasUnknownPackage = true
            unknownSlotCount++
        }
        return ApplicationWindowSnapshot(
            packages = packages,
            hasApplicationWindow = hasApplicationWindow || applicationWindowCount > 0,
            hasUnknownApplicationWindow = !hasApplicationWindow || hasUnknownPackage,
            providerFailed = providerFailed,
            applicationWindowCount = applicationWindowCount,
            unknownSlotCount = unknownSlotCount
        )
    }

    @Suppress("DEPRECATION")
    private fun readActiveWindowSnapshot(): ActiveWindowSnapshot {
        activeWindowSnapshotProvider?.let { provider ->
            return try {
                provider()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logNonFatal(error)
                ActiveWindowSnapshot(packageName = null, readFailed = true)
            }
        }
        val root = try {
            service.rootInActiveWindow
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logNonFatal(error)
            return ActiveWindowSnapshot(packageName = null, readFailed = true)
        } ?: return ActiveWindowSnapshot(packageName = null)
        var readFailed = false
        val packageName = try {
            root.packageName?.toString()?.trim()?.takeIf(String::isNotEmpty)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logNonFatal(error)
            readFailed = true
            null
        } finally {
            try {
                root.recycle()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logNonFatal(error)
                readFailed = true
            }
        }
        return ActiveWindowSnapshot(packageName = packageName, readFailed = readFailed)
    }

    private fun recordForegroundEvidence(packageName: String) {
        recordForegroundEvidence(
            packageName = packageName,
            evidenceAtElapsedMs = observationElapsedRealtimeMs()
        )
    }

    private fun recordForegroundEvidence(
        packageName: String,
        evidenceAtElapsedMs: Long
    ) {
        if (!isNonessentialPackage(packageName)) return
        synchronized(runtimeLock) {
            currentForegroundPackage = packageName
            lastNonessentialForegroundPackage = packageName
            currentForegroundEvidenceAtElapsedMs = evidenceAtElapsedMs
            suspendedForegroundPackage = null
            foregroundEvidenceSuspended = false
        }
    }

    /** Revalidates every lifecycle input captured before a framework/provider read. */
    private fun recordForegroundEvidenceIfCurrent(
        packageName: String,
        evidenceAtElapsedMs: Long,
        expectedConnectionGeneration: Long,
        expectedRecheckGeneration: Long,
        requireSuspended: Boolean
    ): Boolean {
        if (!isNonessentialPackage(packageName)) return false
        val recorded = synchronized(runtimeLock) {
            if (!isReadyForChecks() ||
                lifecycleGeneration.get().coerceAtLeast(1L) != expectedConnectionGeneration ||
                recheckGeneration.get() != expectedRecheckGeneration ||
                foregroundEvidenceSuspended != requireSuspended
            ) return false
            currentForegroundPackage = packageName
            lastNonessentialForegroundPackage = packageName
            currentForegroundEvidenceAtElapsedMs = evidenceAtElapsedMs
            suspendedForegroundPackage = null
            foregroundEvidenceSuspended = false
            true
        }
        if (recorded) foregroundEvidenceRecordObserver?.invoke(packageName)
        return recorded
    }

    private fun isNonessentialPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val configuredEssential = essentialPackages
        val servicePackage = servicePackageName
        return packageName !in configuredEssential &&
            packageName != servicePackage &&
            packageName != Constants.SYSTEM_UI_PACKAGE_NAME
    }

    private fun cancelScheduledRecheck(
        packageName: String,
        expectedToken: Long? = null
    ) {
        checkOwner("cancelScheduledRecheck")
        synchronized(wakeSchedulerLock) {
            cancelScheduledRecheckLocked(packageName, expectedToken)
        }
    }

    private fun cancelScheduledRecheckLocked(
        packageName: String,
        expectedToken: Long? = null
    ) {
        val current = scheduledWakeRegistrations[packageName] ?: return
        if (expectedToken != null && current.token != expectedToken) return
        scheduledWakeRegistrations.remove(packageName)
        wakeScheduler?.cancel(packageName)
    }

    private fun cancelScheduledRechecks() {
        checkOwner("cancelScheduledRechecks")
        synchronized(wakeSchedulerLock) {
            scheduledWakeRegistrations.clear()
            wakeScheduler?.cancelAll()
        }
    }

    private fun captureLifecycleBoundary(
        expectedRecheckGeneration: Long? = null
    ): CapturedLifecycleBoundary? = synchronized(runtimeLock) {
        if (!isReadyForChecks()) return@synchronized null
        val connectionGeneration = lifecycleGeneration.get().coerceAtLeast(1L)
        val capturedRecheckGeneration = recheckGeneration.get()
        if (expectedRecheckGeneration != null &&
            capturedRecheckGeneration != expectedRecheckGeneration
        ) {
            return@synchronized null
        }
        CapturedLifecycleBoundary(
            connectionGeneration = connectionGeneration,
            recheckGeneration = capturedRecheckGeneration,
            foregroundEvidenceSuspended = foregroundEvidenceSuspended
        )
    }

    private fun isCurrentLifecycleBoundary(boundary: CapturedLifecycleBoundary): Boolean =
        synchronized(runtimeLock) {
            isReadyForChecks() &&
                lifecycleGeneration.get().coerceAtLeast(1L) == boundary.connectionGeneration &&
                recheckGeneration.get() == boundary.recheckGeneration
        }

    private fun isReadyForChecks(): Boolean =
        setupReady && !destroyed && (::service.isInitialized || wakeScheduler != null) && scope.isActive

    private fun isReadyForChecks(connectionGeneration: Long): Boolean =
        isReadyForChecks() &&
            lifecycleGeneration.get().coerceAtLeast(1L) == connectionGeneration.coerceAtLeast(1L)

    /**
     * Reserves an external effect while holding the lifecycle lock. The reservation contains only
     * local state; framework calls happen after the lock has been released.
     */
    private fun reserveExternalEffectLocked(
        isCurrentLocked: () -> Boolean
    ): ExternalEffectPermit? {
        if (!isCurrentLocked()) return null
        return ExternalEffectPermit().also { permit ->
            inFlightCallbacks.incrementAndGet()
            pendingExternalEffects += permit
        }
    }

    private fun finishExternalEffectLocked(permit: ExternalEffectPermit): Boolean {
        if (permit.state.getAndSet(EXTERNAL_EFFECT_FINISHED) == EXTERNAL_EFFECT_FINISHED) {
            return false
        }
        permit.externalInvocationInProgress = false
        permit.postedCallbackInProgress = false
        pendingExternalEffects.remove(permit)
        return true
    }

    private fun finishExternalEffect(permit: ExternalEffectPermit) {
        val finished = synchronized(runtimeLock) {
            finishExternalEffectLocked(permit)
        }
        if (finished) {
            finishDrainWork()
        }
    }

    /** Starts a one-shot effect only after revalidating its captured lifecycle under the lock. */
    private fun startExternalEffect(
        permit: ExternalEffectPermit,
        isCurrentLocked: () -> Boolean
    ): Boolean {
        var finishedByThisCall = false
        val started = synchronized(runtimeLock) {
            if (permit.state.get() != EXTERNAL_EFFECT_RESERVED || !isCurrentLocked()) {
                finishedByThisCall = finishExternalEffectLocked(permit)
                false
            } else {
                permit.state.compareAndSet(
                    EXTERNAL_EFFECT_RESERVED,
                    EXTERNAL_EFFECT_STARTING
                )
                true
            }
        }
        if (finishedByThisCall) {
            finishDrainWork()
        }
        return started
    }

    /**
     * Linearizes the actual framework call immediately before it leaves this adapter. A destroy
     * can cancel STARTING, but once this point is crossed the permit is counted as an in-flight
     * call and destroy drains it instead of racing the call from outside the lock.
     */
    private fun beginExternalEffectCall(
        permit: ExternalEffectPermit,
        isCurrentLocked: () -> Boolean
    ): Boolean {
        var finishedByThisCall = false
        val started = synchronized(runtimeLock) {
            if (permit.state.get() != EXTERNAL_EFFECT_STARTING || !isCurrentLocked()) {
                finishedByThisCall = finishExternalEffectLocked(permit)
                false
            } else {
                permit.state.set(EXTERNAL_EFFECT_RUNNING)
                permit.externalInvocationInProgress = true
                true
            }
        }
        if (finishedByThisCall) finishDrainWork()
        return started
    }

    /** Marks a direct framework call complete while retaining the permit for later work. */
    private fun completeExternalEffectCall(permit: ExternalEffectPermit) {
        synchronized(runtimeLock) {
            permit.externalInvocationInProgress = false
        }
    }

    /** Rearms one multi-call permit only after the previous direct framework call has returned. */
    private fun rearmExternalEffect(
        permit: ExternalEffectPermit,
        isCurrentLocked: () -> Boolean
    ): Boolean {
        var finishedByThisCall = false
        val rearmed = synchronized(runtimeLock) {
            if (permit.state.get() != EXTERNAL_EFFECT_RUNNING ||
                permit.externalInvocationInProgress ||
                !isCurrentLocked()
            ) {
                finishedByThisCall = finishExternalEffectLocked(permit)
                false
            } else {
                permit.state.set(EXTERNAL_EFFECT_STARTING)
                true
            }
        }
        if (finishedByThisCall) finishDrainWork()
        return rearmed
    }

    /** Completes the external post handshake without invoking a framework callback under lock. */
    private fun armPostedEffect(
        permit: ExternalEffectPermit,
        posted: Boolean,
        isCurrentLocked: () -> Boolean
    ): Boolean {
        var finishedByThisCall = false
        synchronized(runtimeLock) {
            permit.externalInvocationInProgress = false
            when {
                !posted -> finishedByThisCall = finishExternalEffectLocked(permit)
                permit.state.get() == EXTERNAL_EFFECT_FINISHED -> Unit
                permit.state.get() == EXTERNAL_EFFECT_RUNNING &&
                    permit.postedCallbackInProgress -> Unit
                permit.state.get() != EXTERNAL_EFFECT_RUNNING -> Unit
                !isCurrentLocked() -> finishedByThisCall = finishExternalEffectLocked(permit)
                else -> {
                    permit.state.compareAndSet(
                        EXTERNAL_EFFECT_RUNNING,
                        EXTERNAL_EFFECT_ARMED
                    )
                }
            }
        }
        if (finishedByThisCall) {
            finishDrainWork()
        }
        if (!posted) return false
        return permit.state.get() == EXTERNAL_EFFECT_ARMED ||
            permit.state.get() == EXTERNAL_EFFECT_RUNNING
    }

    private fun enterPostedEffect(permit: ExternalEffectPermit): Boolean = synchronized(runtimeLock) {
        when (permit.state.get()) {
            EXTERNAL_EFFECT_ARMED -> {
                permit.postedCallbackInProgress = true
                permit.state.compareAndSet(
                    EXTERNAL_EFFECT_ARMED,
                    EXTERNAL_EFFECT_RUNNING
                )
            }
            // Test adapters may deliver a callback synchronously from the external post. The
            // post is already linearized, so keep the same permit counted for its callback body.
            EXTERNAL_EFFECT_RUNNING -> {
                if (!permit.externalInvocationInProgress) {
                    false
                } else {
                    permit.postedCallbackInProgress = true
                    true
                }
            }
            else -> false
        }
    }

    /** Cancels effects that have not crossed the final framework-call linearization point. */
    private fun cancelPendingExternalEffectsLocked(): Int {
        var cancelledCount = 0
        pendingExternalEffects.toList().forEach { permit ->
            val state = permit.state.get()
            if (state == EXTERNAL_EFFECT_RESERVED ||
                state == EXTERNAL_EFFECT_STARTING ||
                state == EXTERNAL_EFFECT_ARMED
            ) {
                if (finishExternalEffectLocked(permit)) cancelledCount++
            }
        }
        return cancelledCount
    }

    private fun finishDrainWork() {
        inFlightCallbacks.decrementAndGet()
        synchronized(drainMonitor) {
            drainMonitor.notifyAll()
        }
    }

    private fun drainWorkSnapshot(): AppRuleDrainWorkSnapshot = AppRuleDrainWorkSnapshot(
        callbacks = inFlightCallbacks.get()
    )

    private fun awaitDrainWorkUntil(deadlineElapsedMs: Long): Boolean {
        synchronized(drainMonitor) {
            while (inFlightCallbacks.get() > 0) {
                val remainingMs = deadlineElapsedMs - observationElapsedRealtimeMs()
                if (remainingMs <= 0L) return false
                try {
                    drainMonitor.wait(remainingMs.coerceAtMost(50L))
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return observationElapsedRealtimeMs() <= deadlineElapsedMs
    }

    private fun runCandidateCleanupStage(
        deadline: TotalDrainDeadline,
        cleanup: () -> Unit
    ): Boolean {
        val startedAtElapsedMs = observationElapsedRealtimeMs()
        return try {
            cleanup()
            startedAtElapsedMs <= deadline.elapsedRealtimeMs &&
                observationElapsedRealtimeMs() <= deadline.elapsedRealtimeMs
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logNonFatal(error)
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun packageNameForWindow(
        window: AccessibilityWindowInfo
    ): String? {
        val root = try {
            window.root
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logNonFatal(error)
            return null
        } ?: return null
        return try {
            root.packageName?.toString()?.trim()?.takeIf(String::isNotEmpty)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logNonFatal(error)
            null
        } finally {
            try {
                root.recycle()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logNonFatal(error)
            }
        }
    }

    private fun removeHandlerCallback(runnable: Runnable) {
        try {
            recheckRemoveCallback?.let {
                it(runnable)
                return
            }
            handlerInstance?.removeCallbacks(runnable)
        } catch (error: Throwable) {
            logNonFatal(error)
        }
    }

    /** Reports a setup that the single-use contract rejected. It must never throw. */
    private fun rejectSetup(cause: String) {
        runCatching {
            val error = IllegalStateException("AppRuleBlocker.setup rejected: $cause")
            Log.w(SETUP_REJECTED_TAG, error.message.orEmpty(), error)
            logNonFatal(error)
        }
    }

    private fun logNonFatal(error: Throwable) {
        if (::crashLogger.isInitialized) {
            runCatching {
                crashLogger.logNonFatalError(
                    if (error is Exception) error else Exception(error)
                )
            }
        }
    }

    private fun safeElapsedRealtimeAdd(baseMs: Long, deltaMs: Long): Long =
        if (deltaMs > 0L && baseMs > Long.MAX_VALUE - deltaMs) {
            Long.MAX_VALUE
        } else {
            (baseMs + deltaMs).coerceAtLeast(0L)
        }

    private fun safeWallClockAdd(baseMs: Long, deltaMs: Long): Long =
        if (deltaMs > 0L && baseMs > Long.MAX_VALUE - deltaMs) {
            Long.MAX_VALUE
        } else {
            baseMs + deltaMs
        }

    private fun safeResetTime(hour: Int, minute: Int): UseDayResetTime = try {
        UseDayResetTime(hour, minute)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        UseDayResetTime()
    }

    @Suppress("DEPRECATION")
    private fun obtainWindowStateEvent(): AccessibilityEvent =
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
}

internal fun retryRejectedWorkerSubmission(
    initialResult: SubmissionResult,
    canRetry: () -> Boolean,
    retry: () -> SubmissionResult,
    onRepeatedRejection: () -> Unit
): SubmissionResult {
    if (initialResult != SubmissionResult.REJECTED_NOT_READY || !canRetry()) {
        return initialResult
    }
    val retryResult = retry()
    if (retryResult == SubmissionResult.REJECTED_NOT_READY) {
        onRepeatedRejection()
    }
    return retryResult
}

/**
 * Builds the main looper task for [AppRuleBlocker.postToOwner]. A failure in one task never
 * reaches the next one: cancellation is dropped silently and anything else goes to [onNonFatal].
 * Nothing is rethrown, because a Runnable on the main looper has no coroutine to catch it.
 */
internal fun ownerTask(block: () -> Unit, onNonFatal: (Throwable) -> Unit): Runnable =
    Runnable {
        runAppRuleCheckAtSynchronousServiceBoundary(
            action = block,
            onCancellation = {},
            onNonFatal = onNonFatal
        )
    }

/**
 * Where [AppRuleBlocker] runs its owner work. [post] runs tasks one at a time in post order on
 * the owner thread. [removeAll] drops every task not yet run; destroy and reconnect call it.
 * Production is [MainHandlerOwnerPost].
 */
interface OwnerPost {
    fun post(task: Runnable)
    fun isOwnerThread(): Boolean
    fun removeAll()
}

class MainHandlerOwnerPost : OwnerPost {
    // Created on first post, so a blocker destroyed before posting never touches the Looper.
    private val handler = java.util.concurrent.atomic.AtomicReference<Handler?>(null)

    override fun post(task: Runnable) {
        // Posts come from IO threads too. Keeping one handler lets removeAll reach every task.
        val current = handler.get() ?: run {
            handler.compareAndSet(null, Handler(Looper.getMainLooper()))
            handler.get()!!
        }
        current.post(task)
    }

    override fun isOwnerThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    override fun removeAll() {
        handler.get()?.removeCallbacksAndMessages(null)
    }
}
