package neth.iecal.curbox.ui.activity

import neth.iecal.curbox.utils.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.GradientDrawable
import android.app.KeyguardManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.EditText
import android.widget.RadioButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.blockers.AppRuleBlocker
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.data.models.GuardianApprovalGrantOrigin
import neth.iecal.curbox.data.models.GuardianApprovalGrantReceipt
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.databinding.ActivityGuardianApprovalBinding
import neth.iecal.curbox.databinding.DialogGuardianAccumulatedTimeBinding
import neth.iecal.curbox.domain.apprules.GuardianAccumulatedTimeFormState
import neth.iecal.curbox.domain.apprules.GuardianAccumulatedTimeSubmission
import neth.iecal.curbox.domain.apprules.GuardianAccumulatedTimeValidationError
import neth.iecal.curbox.domain.apprules.GuardianApprovalCoordinator
import neth.iecal.curbox.domain.apprules.GuardianApprovalSelection
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantBasis
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantCandidate
import neth.iecal.curbox.domain.apprules.GuardianApprovalPolicyFingerprint
import neth.iecal.curbox.domain.apprules.GuardianApprovalEvaluationWindow
import neth.iecal.curbox.domain.apprules.GuardianScreenConfirmation
import neth.iecal.curbox.domain.apprules.GuardianScreenConfirmation.Phase
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.GuardianOwnedDialog
import neth.iecal.curbox.utils.GuardianExtraTimeGrantWrite
import neth.iecal.curbox.plugins.PluginRuntime
import neth.iecal.curbox.plugins.PluginTimeAnswer
import neth.iecal.curbox.plugins.PluginTimeNotExhausted
import neth.iecal.curbox.plugins.PluginTimeOffer
import neth.iecal.curbox.utils.GuardianExtraTimeGrantQueryFactory
import neth.iecal.curbox.utils.GuardianContributorApp
import neth.iecal.curbox.utils.GuardianContributorAppsQueryFactory
import java.time.Duration
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Internal approval surface. It has no exported intent or broadcast write path. */
class GuardianApprovalActivity : AppCompatActivity() {
    private data class GuardianApprovalPayload(
        val packageName: String,
        val denials: List<AppRuleGuardianDenial>
    )

    private lateinit var binding: ActivityGuardianApprovalBinding
    private val dataStore by lazy { DataStoreManager(applicationContext) }
    private val grantQuery by lazy {
        GuardianExtraTimeGrantQueryFactory.create(applicationContext, dataStore)
    }
    private val contributorAppsQuery by lazy {
        GuardianContributorAppsQueryFactory.create(
            applicationContext,
            dataStore,
            contributorAppLookupForTest.takeIf { BuildConfig.DEBUG }
        )
    }
    private var contributorAppsLookup: Job? = null
    private val pluginRuntime by lazy { PluginRuntime(applicationContext) }
    private var offerPrefetchKey: String? = null
    private var offerPrefetch = emptyMap<String, Deferred<Pair<GuardianExtraTimeGrantBasis, PluginTimeAnswer?>?>>()
    private var denials: List<AppRuleGuardianDenial> = emptyList()
    private var targetPackageName: String = ""
    private var selectedRuleId: String? = null
    // Null means the settings could not be read, so it must never count as "no password".
    private lateinit var passwordConfigured: Deferred<Boolean?>
    private var settingsUnreadable = false
    private var grantInProgress = false
    private var grantPickerLoading = false
    private var grantDialogOpen = false
    private var grantFormDialog: AlertDialog? = null
    private val ownedDialogs = mutableSetOf<AlertDialog>()
    private var isDestroying = false
    private var guardianClosedBroadcastSent = false
    private var guardianStateReceiverRegistered = false
    private var guardianServiceRegisteredReceiverRegistered = false
    private var closeReason: String = REASON_INTERRUPTED
    private var screenRequestId: String = ""
    private var confirmation: GuardianScreenConfirmation? = null
    private var confirmationAnswerWait: Job? = null
    private var grantInProgressRequestId: String? = null
    private var requestedServiceConnectionId: String? = null
    private var registeredServiceConnectionId: String? = null
    private var pendingApprovalCheckAction: String? = null
    private var pendingApprovalCheckId: String? = null
    private var approvalTestReceiverRegistered = false
    @Volatile private var policyReadFailureForTest = false

    private data class ApprovalWriteFailureGate(val id: String)

    private val approvalTestGateLock = Any()
    @Volatile private var approvalWriteFailureGate: ApprovalWriteFailureGate? = null
    @Volatile private var approvalTestRunId: String? = null

    private val guardianApprovalOfferLaunchWorkflow by lazy(LazyThreadSafetyMode.NONE) {
        GuardianApprovalOfferLaunchWorkflow(
            scope = lifecycleScope,
            host = object : GuardianApprovalLaunchHost<Intent> {
                override fun currentRequestState(): GuardianApprovalLaunchRequestState =
                    currentGuardianApprovalLaunchRequestState()

                override fun currentSnapshot(): GuardianApprovalLaunchSnapshot =
                    currentGuardianApprovalLaunchSnapshot()

                override suspend fun lookupTargetLaunchIntent(targetPackageName: String): Intent? =
                    withContext(Dispatchers.IO) {
                        val testLookup = launchIntentLookupForTest.takeIf { BuildConfig.DEBUG }
                        val launchIntent = testLookup?.invoke(targetPackageName)
                            ?: packageManager.getLaunchIntentForPackage(targetPackageName)
                        launchIntent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }

                override suspend fun readCurrentPolicyFingerprint(
                    offer: GuardianApprovalLaunchOffer
                ): String = withContext(Dispatchers.IO) {
                    if (BuildConfig.DEBUG && policyReadFailureForTest) {
                        policyReadFailureForTest = false
                        throw IOException("Injected policy snapshot read failure")
                    }
                    GuardianApprovalPolicyFingerprint.forSettings(dataStore.settings.first())
                }

                override fun launchIfCurrent(
                    request: GuardianApprovalLaunchRequest,
                    target: Intent,
                    currentPolicyFingerprint: String
                ): GuardianApprovalLaunchEffectResult =
                    launchConfirmedTargetIfCurrent(request, target, currentPolicyFingerprint)

                override fun applyOutcome(
                    request: GuardianApprovalLaunchRequest,
                    outcome: GuardianApprovalLaunchOutcome
                ) = applyGuardianLaunchOutcome(request, outcome)

                override fun logNonFatalError(error: Exception) {
                    CrashLogger(applicationContext).logNonFatalError(error)
                }
            }
        )
    }

    private val approvalTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!BuildConfig.DEBUG) return
            val action = intent?.action ?: return
            when (action) {
                INTENT_ACTION_TEST_FAIL_POLICY_READ -> {
                    policyReadFailureForTest = true
                    sendBroadcast(
                        Intent(INTENT_ACTION_TEST_POLICY_READ_FAILURE_ARMED)
                            .setPackage(this@GuardianApprovalActivity.packageName)
                    )
                }
                INTENT_ACTION_TEST_ARM_WRITE_FAILURE -> {
                    val gateId = intent.getStringExtra(EXTRA_TEST_GATE_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val armed = synchronized(approvalTestGateLock) {
                        if (approvalWriteFailureGate != null) {
                            false
                        } else {
                            approvalWriteFailureGate = ApprovalWriteFailureGate(gateId)
                            approvalTestRunId = gateId
                            true
                        }
                    }
                    if (armed) {
                        DataStoreManager.guardianApprovalWriteCommitObserverForTest = { settings ->
                            val consumed = synchronized(approvalTestGateLock) {
                                approvalWriteFailureGate?.takeIf { it.id == gateId }?.also {
                                    approvalWriteFailureGate = null
                                }
                            }
                            if (consumed != null) {
                                testLog(
                                    "write_committed id=$gateId " +
                                        "grant_count=${settings.appRuleOverrideState.grants.size} " +
                                        "skip_count=${settings.appRuleOverrideState.skips.size}"
                                )
                                throw IOException("Injected failure after the real DataStore commit")
                            }
                        }
                    }
                    testLog("write_failure_armed id=$gateId accepted=$armed")
                }
                INTENT_ACTION_TEST_CLEAR_WRITE_FAILURE -> {
                    synchronized(approvalTestGateLock) {
                        approvalWriteFailureGate = null
                        approvalTestRunId = null
                    }
                    DataStoreManager.guardianApprovalWriteCommitObserverForTest = null
                    testLog("write_failure_cleared")
                }
                INTENT_ACTION_TEST_SEND_STALE_CLOSED -> {
                    val targetPackage = intent.getStringExtra(EXTRA_TEST_GUARDIAN_PACKAGE)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val oldScreenRequestId = intent.getStringExtra(EXTRA_TEST_SCREEN_REQUEST_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val oldConnectionId = intent.getStringExtra(EXTRA_TEST_SERVICE_CONNECTION_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    sendBroadcast(
                        Intent(INTENT_ACTION_CLOSED)
                            .setPackage(this@GuardianApprovalActivity.packageName)
                            .putExtra(EXTRA_GUARDIAN_PACKAGE, targetPackage)
                            .putExtra(EXTRA_SCREEN_REQUEST_ID, oldScreenRequestId)
                            .putExtra(EXTRA_SERVICE_CONNECTION_ID, oldConnectionId)
                            .putExtra(EXTRA_CLOSE_REASON, REASON_INTERRUPTED)
                    )
                    testLog("test_stale_closed_sent screen=$oldScreenRequestId package=$targetPackage")
                }
                INTENT_ACTION_TEST_SEND_CONFIRMATION_RESULT -> {
                    val oldScreenRequestId = intent.getStringExtra(EXTRA_TEST_SCREEN_REQUEST_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val oldOperationId = intent.getStringExtra(EXTRA_TEST_OPERATION_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val oldCheckId = intent.getStringExtra(EXTRA_TEST_CHECK_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val oldConnectionId = intent.getStringExtra(EXTRA_TEST_SERVICE_CONNECTION_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val status = intent.getStringExtra(EXTRA_TEST_CONFIRMATION_STATUS)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    sendBroadcast(
                        Intent(INTENT_ACTION_CONFIRMATION_RESULT)
                            .setPackage(this@GuardianApprovalActivity.packageName)
                            .putExtra(EXTRA_SCREEN_REQUEST_ID, oldScreenRequestId)
                            .putExtra(EXTRA_SERVICE_CONNECTION_ID, oldConnectionId)
                            .putExtra(EXTRA_OPERATION_ID, oldOperationId)
                            .putExtra(EXTRA_CHECK_ID, oldCheckId)
                            .putExtra(EXTRA_CONFIRMATION_STATUS, status)
                            .putExtra(
                                EXTRA_CONFIRMATION_OFFER_ID,
                                intent.getStringExtra(EXTRA_CONFIRMATION_OFFER_ID)
                            )
                            .putExtra(
                                EXTRA_CONFIRMATION_POLICY_FINGERPRINT,
                                intent.getStringExtra(EXTRA_CONFIRMATION_POLICY_FINGERPRINT)
                            )
                            .putExtra(
                                EXTRA_CONFIRMATION_RUNTIME_REVISION,
                                intent.getLongExtra(EXTRA_CONFIRMATION_RUNTIME_REVISION, -1L)
                            )
                            .putExtra(
                                EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                                intent.getLongExtra(
                                    EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                                    0L
                                )
                            )
                            .putExtra(
                                EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                                intent.getLongExtra(
                                    EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                                    -1L
                                )
                            )
                            .putExtra(
                                EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                                intent.getLongExtra(
                                    EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                                    -1L
                                )
                            )
                            .putExtra(
                                EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                                intent.getStringExtra(EXTRA_CONFIRMATION_EVALUATION_ZONE_ID).orEmpty()
                            )
                            .putExtra(
                                EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                                intent.getLongExtra(
                                    EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                                    -1L
                                )
                            )
                    )
                    testLog(
                        "test_confirmation_result_sent screen=$oldScreenRequestId " +
                            "operation=$oldOperationId check=$oldCheckId status=$status"
                    )
                }
                INTENT_ACTION_TEST_SELECT_APPROVAL_RULE -> {
                    val ruleId = intent.getStringExtra(EXTRA_TEST_GUARDIAN_RULE_ID)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: return
                    val index = denials.indexOfFirst { it.ruleId == ruleId }
                    if (index >= 0 && !isFinishing && this@GuardianApprovalActivity::binding.isInitialized) {
                        (binding.approvalChoices.getChildAt(index) as? RadioButton)?.performClick()
                    }
                    val accepted = index >= 0 && selectedRuleId == ruleId
                    testLog(
                        "test_rule_selection instance=${System.identityHashCode(this@GuardianApprovalActivity)} " +
                            "screen=$screenRequestId rule=$ruleId " +
                            "accepted=$accepted selected=${selectedRuleId.orEmpty()}"
                    )
                }
                AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE,
                AppRuleBlocker.INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE,
                AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED -> {
                    if (!intent.hasExtra(EXTRA_TEST_GATE_ACCEPTED)) return
                    testLog(
                        "service_gate action=$action " +
                            "id=${intent.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID)} " +
                            "accepted=${intent.getBooleanExtra(EXTRA_TEST_GATE_ACCEPTED, false)} " +
                            "operation=${intent.getStringExtra(AppRuleBlocker.EXTRA_TEST_OPERATION_ID)} " +
                            "check=${intent.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID)}"
                    )
                }
            }
        }
    }

    private val guardianStateRequestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != INTENT_ACTION_STATE_REQUEST ||
                guardianClosedBroadcastSent || !canHandleCallbacks() ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) return
            val connectionId = intent.getStringExtra(EXTRA_SERVICE_CONNECTION_ID)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return
            if (screenRequestId.isBlank() || targetPackageName.isBlank() ||
                this@GuardianApprovalActivity.intent
                    .getStringExtra(EXTRA_SCREEN_REQUEST_ID) != screenRequestId
            ) return

            if (connectionId != requestedServiceConnectionId &&
                connectionId != registeredServiceConnectionId
            ) {
                requestedServiceConnectionId = connectionId
                pendingApprovalCheckAction = null
                pendingApprovalCheckId = null
                val current = confirmation
                if (current?.phase == Phase.CHECKING) {
                    val checking = current.checkingAgain(newCheckId())
                    startConfirmationCheck(checking)
                    pendingApprovalCheckAction = INTENT_ACTION_APPROVAL_RECOVER
                    pendingApprovalCheckId = checking.checkId
                    renderConfirmationState()
                    testLogConfirmationRequest(INTENT_ACTION_APPROVAL_RECOVER, checking)
                }
            }
            testLog(
                "service_connection_requested id=$connectionId screen=$screenRequestId " +
                    "checking=${confirmation?.phase == Phase.CHECKING}"
            )
            sendGuardianScreenOpened(connectionId)
        }
    }

    private val guardianScreenRegisteredReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null || !canHandleCallbacks() ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) return
            val requestId = intent.getStringExtra(EXTRA_SCREEN_REQUEST_ID).orEmpty()
            val packageName = intent.getStringExtra(EXTRA_GUARDIAN_PACKAGE).orEmpty()
            val connectionId = intent.getStringExtra(EXTRA_SERVICE_CONNECTION_ID)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return
            if (requestId != screenRequestId || packageName != targetPackageName ||
                (requestedServiceConnectionId != null &&
                    requestedServiceConnectionId != connectionId)
            ) return

            if (intent.action == INTENT_ACTION_AUTO_DISMISS) {
                val validUntilMs = intent.getLongExtra(
                    EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS, 0L
                )
                if (connectionId == registeredServiceConnectionId &&
                    confirmation?.phase != Phase.CHECKING && grantInProgressRequestId == null &&
                    EnforcementClock.nowMs() < validUntilMs
                ) {
                    closeReason = REASON_AUTO_DISMISSED
                    finish()
                }
                return
            }
            if (intent.action != INTENT_ACTION_SCREEN_REGISTERED) return
            requestedServiceConnectionId = connectionId
            registeredServiceConnectionId = connectionId
            testLog(
                "service_connection_registered id=$connectionId screen=$screenRequestId " +
                    "pending_check=${pendingApprovalCheckId.orEmpty()}"
            )
            val action = pendingApprovalCheckAction ?: return
            val checkId = pendingApprovalCheckId ?: return
            val current = confirmation ?: return
            if (!current.isChecking(checkId)) return

            pendingApprovalCheckAction = null
            pendingApprovalCheckId = null
            sendApprovalConfirmationRequest(action, current, connectionId)
        }
    }

    private val guardianConfirmationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != INTENT_ACTION_CONFIRMATION_RESULT) return
            if (BuildConfig.DEBUG) {
                val resultDenials = runCatching {
                    Gson().fromJson<List<AppRuleGuardianDenial?>>(
                        intent.getStringExtra(EXTRA_CONFIRMATION_DENIALS).orEmpty(),
                        object : TypeToken<List<AppRuleGuardianDenial?>>() {}.type
                    ).orEmpty().filterNotNull().joinToString("|") { "${it.ruleId}:${it.ruleName}" }
                }.getOrDefault("")
                testLog(
                    "result test=${approvalTestRunId ?: "-"} " +
                        "status=${intent.getStringExtra(EXTRA_CONFIRMATION_STATUS)} " +
                        "operation=${intent.getStringExtra(EXTRA_OPERATION_ID)} " +
                        "check=${intent.getStringExtra(EXTRA_CHECK_ID)} denials=$resultDenials"
                )
            }
            handleConfirmationResult(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityGuardianApprovalBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateHomeAndFinish()
            }
        })
        val payload = readValidatedPayload(intent)
        if (payload == null) {
            finish()
            return
        }
        denials = payload.denials
        targetPackageName = payload.packageName
        screenRequestId = intent.getStringExtra(EXTRA_SCREEN_REQUEST_ID)
            ?.takeIf(String::isNotBlank)
            ?: savedInstanceState?.getString(STATE_SCREEN_REQUEST_ID)
                ?.takeIf(String::isNotBlank)
            ?: UUID.randomUUID().toString()
        restoreDenialDisplayState(savedInstanceState)
        restoreConfirmationState(savedInstanceState)
        ContextCompat.registerReceiver(
            this,
            guardianStateRequestReceiver,
            IntentFilter(INTENT_ACTION_STATE_REQUEST),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        guardianStateReceiverRegistered = true
        ContextCompat.registerReceiver(
            this,
            guardianScreenRegisteredReceiver,
            IntentFilter(INTENT_ACTION_SCREEN_REGISTERED).apply {
                addAction(INTENT_ACTION_AUTO_DISMISS)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        guardianServiceRegisteredReceiverRegistered = true
        ContextCompat.registerReceiver(
            this,
            guardianConfirmationReceiver,
            IntentFilter(INTENT_ACTION_CONFIRMATION_RESULT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (BuildConfig.DEBUG) {
            ContextCompat.registerReceiver(
                this,
                approvalTestReceiver,
                IntentFilter().apply {
                    addAction(INTENT_ACTION_TEST_ARM_WRITE_FAILURE)
                    addAction(INTENT_ACTION_TEST_CLEAR_WRITE_FAILURE)
                    addAction(INTENT_ACTION_TEST_SEND_STALE_CLOSED)
                    addAction(INTENT_ACTION_TEST_SEND_CONFIRMATION_RESULT)
                    addAction(INTENT_ACTION_TEST_FAIL_POLICY_READ)
                    addAction(INTENT_ACTION_TEST_SELECT_APPROVAL_RULE)
                    addAction(AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE)
                    addAction(AppRuleBlocker.INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE)
                    addAction(AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED)
                },
                ContextCompat.RECEIVER_EXPORTED
            )
            approvalTestReceiverRegistered = true
        }
        selectedRuleId = selectedRuleId?.takeIf { id -> denials.any { it.ruleId == id } }
            ?: denials.first().ruleId
        render()
        testLog(
            "activity_created instance=${System.identityHashCode(this)} screen=$screenRequestId " +
                "restored_state=${savedInstanceState != null} package=$targetPackageName " +
                "denials=${denials.joinToString("|") { it.ruleName }} " +
                "denial_ids=${denials.joinToString("|") { it.ruleId }} " +
                "selected_rule=${selectedRuleId.orEmpty()}"
        )
        confirmation?.takeIf { it.isUnanswered }?.let { restored ->
            renderConfirmationState()
            testLog(
                "confirmation_restored screen=$screenRequestId " +
                    "operation=${restored.operationId} " +
                    "check=${restored.checkId} checking=${restored.phase == Phase.CHECKING} " +
                    "failed=${restored.phase == Phase.FAILED}"
            )
        }
        sendGuardianScreenOpened()
        readPasswordConfigured()
    }

    private fun readPasswordConfigured() {
        passwordConfigured = lifecycleScope.async {
            readSettings()?.guardianAuthConfig?.isConfigured
        }
    }

    private suspend fun readSettings(): Settings? = try {
        dataStore.settings.first()
    } catch (error: IOException) {
        showSettingsUnreadable(error)
        null
    }

    private fun showSettingsUnreadable(error: IOException) {
        if (settingsUnreadable) return
        settingsUnreadable = true
        CrashLogger(applicationContext).logNonFatalError(error)
        renderConfirmationState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SCREEN_REQUEST_ID, screenRequestId)
        outState.putString(STATE_TARGET_PACKAGE, targetPackageName)
        outState.putString(STATE_DENIALS, Gson().toJson(denials))
        outState.putString(STATE_SELECTED_RULE_ID, selectedRuleId)
        if (BuildConfig.DEBUG) {
            outState.putString(STATE_APPROVAL_TEST_RUN_ID, approvalTestRunId)
        }
        outState.putString(
            STATE_REQUESTED_CONNECTION_ID,
            requestedServiceConnectionId ?: registeredServiceConnectionId
        )
        confirmation?.takeIf { it.isUnanswered }?.let { saved ->
            outState.putString(STATE_CONFIRMATION_OPERATION_ID, saved.operationId)
            outState.putString(STATE_CONFIRMATION_CHECK_ID, saved.checkId)
            outState.putBoolean(STATE_CONFIRMATION_CHECKING, saved.phase == Phase.CHECKING)
            outState.putBoolean(STATE_CONFIRMATION_FAILED, saved.phase == Phase.FAILED)
            outState.putString(STATE_CONFIRMATION_CONNECTION_ID, saved.askedConnectionId)
            outState.putString(STATE_PENDING_CHECK_ACTION, pendingApprovalCheckAction)
            outState.putString(STATE_PENDING_CHECK_ID, pendingApprovalCheckId)
            saveConfirmationReceipt(outState, saved.receipt)
        }
        super.onSaveInstanceState(outState)
    }

    private fun restoreDenialDisplayState(state: Bundle?) {
        if (state == null ||
            state.getString(STATE_TARGET_PACKAGE) != targetPackageName ||
            state.getString(STATE_SCREEN_REQUEST_ID) != screenRequestId
        ) return

        val savedDenials = readValidatedDenials(state.getString(STATE_DENIALS)) ?: return
        denials = savedDenials
        selectedRuleId = state.getString(STATE_SELECTED_RULE_ID)
            ?.takeIf { id -> savedDenials.any { it.ruleId == id } }
            ?: savedDenials.first().ruleId
    }

    private fun restoreConfirmationState(state: Bundle?) {
        if (state == null ||
            state.getString(STATE_TARGET_PACKAGE) != targetPackageName ||
            state.getString(STATE_SCREEN_REQUEST_ID) != screenRequestId
        ) return

        if (BuildConfig.DEBUG) {
            approvalTestRunId = state.getString(STATE_APPROVAL_TEST_RUN_ID)
        }

        // Restored as requested only, so the screen still registers again. Without it a replacement
        // denial cannot name itself to a service that still owns the previous request.
        requestedServiceConnectionId = state.getString(STATE_REQUESTED_CONNECTION_ID)

        val operationId = state.getString(STATE_CONFIRMATION_OPERATION_ID)
        val checkId = state.getString(STATE_CONFIRMATION_CHECK_ID)
        val receipt = restoreConfirmationReceipt(state)
        val checking = state.getBoolean(STATE_CONFIRMATION_CHECKING)
        val failed = state.getBoolean(STATE_CONFIRMATION_FAILED)
        if ((!checking && !failed) || operationId.isNullOrBlank() ||
            checkId.isNullOrBlank() || receipt == null
        ) return

        val restored = GuardianScreenConfirmation(
            operationId = operationId,
            receipt = receipt,
            checkId = if (checking) newCheckId() else checkId,
            phase = if (checking) Phase.CHECKING else Phase.FAILED,
            askedConnectionId = state.getString(STATE_CONFIRMATION_CONNECTION_ID)
        )
        if (checking) {
            startConfirmationCheck(restored)
            pendingApprovalCheckAction = INTENT_ACTION_APPROVAL_RECOVER
            pendingApprovalCheckId = restored.checkId
            testLogConfirmationRequest(INTENT_ACTION_APPROVAL_RECOVER, restored)
        } else {
            confirmation = restored
            pendingApprovalCheckAction = state.getString(STATE_PENDING_CHECK_ACTION)
            pendingApprovalCheckId = state.getString(STATE_PENDING_CHECK_ID)
        }
    }

    private fun saveConfirmationReceipt(state: Bundle, receipt: GuardianApprovalWorkReceipt) {
        when (receipt) {
            is GuardianApprovalWorkReceipt.Grant -> {
                state.putString(STATE_RECEIPT_KIND, STATE_RECEIPT_GRANT)
                state.putString(STATE_RECEIPT_RULE_ID, receipt.grant.ruleId)
                state.putString(STATE_RECEIPT_USE_DAY_ID, receipt.grant.useDayId)
                state.putLong(STATE_RECEIPT_GENERATION, receipt.useDayGenerationStartedAtMs)
                state.putLong(STATE_RECEIPT_GRANTED_AT, receipt.grant.grantedAtMs)
                state.putLong(STATE_RECEIPT_GRANTED_MILLIS, receipt.grant.grantedMillis)
                state.putString(STATE_RECEIPT_GRANT_ORIGIN, receipt.origin.name)
            }
            is GuardianApprovalWorkReceipt.RuleSkip -> {
                state.putString(STATE_RECEIPT_KIND, STATE_RECEIPT_SKIP)
                state.putString(STATE_RECEIPT_RULE_ID, receipt.ruleId)
                state.putString(STATE_RECEIPT_USE_DAY_ID, receipt.useDayId)
                state.putLong(STATE_RECEIPT_GENERATION, receipt.useDayGenerationStartedAtMs)
                state.putLong(STATE_RECEIPT_SKIP_FROM, receipt.skipFromMs)
                state.putLong(STATE_RECEIPT_SKIP_UNTIL, receipt.skipUntilMs)
            }
        }
    }

    private fun restoreConfirmationReceipt(state: Bundle): GuardianApprovalWorkReceipt? =
        runCatching {
            val ruleId = state.getString(STATE_RECEIPT_RULE_ID).orEmpty()
            val useDayId = state.getString(STATE_RECEIPT_USE_DAY_ID).orEmpty()
            val generation = state.getLong(STATE_RECEIPT_GENERATION)
            when (state.getString(STATE_RECEIPT_KIND)) {
                STATE_RECEIPT_GRANT -> {
                    val origin = GuardianApprovalGrantOrigin.valueOf(
                        state.getString(STATE_RECEIPT_GRANT_ORIGIN).orEmpty()
                    )
                    GuardianApprovalWorkReceipt.Grant(
                        grant = neth.iecal.curbox.data.models.GuardianApprovalGrantReceipt(
                            ruleId = ruleId,
                            useDayId = useDayId,
                            grantedAtMs = state.getLong(STATE_RECEIPT_GRANTED_AT),
                            grantedMillis = state.getLong(STATE_RECEIPT_GRANTED_MILLIS)
                        ),
                        origin = origin,
                        useDayGenerationStartedAtMs = generation
                    )
                }
                STATE_RECEIPT_SKIP -> GuardianApprovalWorkReceipt.RuleSkip(
                    ruleId = ruleId,
                    useDayId = useDayId,
                    skipFromMs = state.getLong(STATE_RECEIPT_SKIP_FROM),
                    skipUntilMs = state.getLong(STATE_RECEIPT_SKIP_UNTIL),
                    useDayGenerationStartedAtMs = generation
                )
                else -> null
            }
        }.getOrNull()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val payload = readValidatedPayload(intent) ?: return
        if (isFinishing) return
        val previousScreenRequestId = screenRequestId
        grantFormDialog?.dismiss()
        setIntent(intent)
        denials = payload.denials
        targetPackageName = payload.packageName
        screenRequestId = intent.getStringExtra(EXTRA_SCREEN_REQUEST_ID)
            ?.takeIf(String::isNotBlank)
            ?: UUID.randomUUID().toString()
        confirmation = null
        pendingApprovalCheckAction = null
        pendingApprovalCheckId = null
        grantInProgress = false
        grantInProgressRequestId = null
        grantPickerLoading = false
        closeReason = REASON_INTERRUPTED
        guardianClosedBroadcastSent = false
        selectedRuleId = denials.first().ruleId
        settingsUnreadable = false
        render()
        readPasswordConfigured()
        testLog(
            "screen_reused previous=$previousScreenRequestId current=$screenRequestId " +
                "package=$targetPackageName denials=${denials.joinToString("|") { it.ruleName }}"
        )
        sendGuardianScreenOpened(replacedScreenRequestId = previousScreenRequestId)
    }

    override fun onStart() {
        super.onStart()
        // A service reconnect can happen while this Activity is stopped. Repeating the current
        // screen registration lets the service request the new connection token on resume.
        sendGuardianScreenOpened()
    }

    private fun sendGuardianScreenOpened(
        connectionId: String? = requestedServiceConnectionId ?: registeredServiceConnectionId,
        replacedScreenRequestId: String? = null
    ) {
        if (!canHandleCallbacks() || screenRequestId.isBlank() || targetPackageName.isBlank()) return
        val opened = Intent(INTENT_ACTION_OPENED)
            .setPackage(packageName)
            .putExtras(Bundle().apply { putBinder(EXTRA_SCREEN_PROCESS, screenProcess) })
            .putExtra(EXTRA_GUARDIAN_PACKAGE, targetPackageName)
            .putExtra(EXTRA_SCREEN_REQUEST_ID, screenRequestId)
        replacedScreenRequestId?.takeIf(String::isNotBlank)?.let {
            opened.putExtra(EXTRA_PREVIOUS_SCREEN_REQUEST_ID, it)
        }
        connectionId?.let { opened.putExtra(EXTRA_SERVICE_CONNECTION_ID, it) }
        sendBroadcast(opened)
    }

    private fun readValidatedPayload(sourceIntent: Intent): GuardianApprovalPayload? {
        val packageName = runCatching {
            sourceIntent.getStringExtra(EXTRA_PACKAGE)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        }.getOrNull() ?: return null
        val denials = readValidatedDenials(sourceIntent.getStringExtra(EXTRA_DENIALS))
            ?: return null

        return GuardianApprovalPayload(
            packageName = packageName,
            denials = denials
        )
    }

    private fun readValidatedDenials(encodedDenials: String?): List<AppRuleGuardianDenial>? {
        val parsedDenials = runCatching {
            Gson().fromJson<List<AppRuleGuardianDenial?>>(
                encodedDenials.orEmpty(),
                object : TypeToken<List<AppRuleGuardianDenial?>>() {}.type
            )
        }.getOrNull() ?: return null
        if (parsedDenials.isEmpty()) return null

        val validatedDenials = parsedDenials.map { denial ->
            runCatching {
                denial?.takeIf { it.ruleId.isNotBlank() }
            }.getOrNull()
        }
        if (validatedDenials.any { it == null }) return null

        return validatedDenials.filterNotNull()
    }

    private fun render() {
        val choices = binding.approvalChoices
        selectedRuleId = selectedRuleId?.takeIf { id -> denials.any { it.ruleId == id } }
            ?: denials.first().ruleId
        choices.removeAllViews()
        denials.forEachIndexed { index, denial ->
            choices.addView(RadioButton(this).apply {
                id = index + 1
                text = GuardianApprovalTextFormatter.formatDenial(this@GuardianApprovalActivity, denial)
                isChecked = denial.ruleId == selectedRuleId
                setPadding(0, 8, 0, 8)
            })
        }
        choices.setOnCheckedChangeListener { _, checkedId ->
            selectedRuleId = GuardianApprovalSelection
                .selectedDenial(denials, checkedId - 1)
                ?.ruleId
            updateAccumulatedButton(selectedRuleId)
        }
        binding.approvalAddTime.setOnClickListener { requestGrant() }
        binding.approvalUseAccumulatedTime.setOnClickListener { requestAccumulatedGrant() }
        binding.approvalSkipRule.setOnClickListener { requestSkip() }
        binding.approvalCancel.setOnClickListener { navigateHomeAndFinish() }
        binding.approvalConfirmationRetry.setOnClickListener { retryApprovalConfirmation() }
        binding.approvalCancel.visibility = View.GONE
        showContributorApps()
        renderConfirmationState()
        updateGuardianGrantButton()
        updateAccumulatedButton(selectedRuleId)
        startOfferPrefetch()
    }

    /**
     * Replaces the icons with those of the current denial list. The earlier lookup is cancelled
     * because a remaining denial keeps the request id, so its result could not be told apart.
     */
    private fun showContributorApps() {
        contributorAppsLookup?.cancel()
        binding.approvalContributorAppGroups.removeAllViews()
        val shownDenials = denials
        contributorAppsLookup = lifecycleScope.launch {
            val groups = try {
                withContext(Dispatchers.IO) { contributorAppsQuery.groups(shownDenials) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                CrashLogger(applicationContext).logNonFatalError(error)
                return@launch
            }
            // A box only tells groups apart, so a single group has none.
            val boxed = groups.size > 1
            groups.forEachIndexed { index, group ->
                addContributorAppGroup(group.apps, index.takeIf { boxed })
            }
            updateContributorAppsVisibility()
        }
    }

    /** [boxIndex] picks the box colour, and null shows the icons without a box. */
    private fun addContributorAppGroup(apps: List<GuardianContributorApp>, boxIndex: Int?) {
        val icons = ChipGroup(this).apply { setChipSpacing(dp(CONTRIBUTOR_SPACING_DP)) }
        if (boxIndex != null) {
            val padding = dp(CONTRIBUTOR_BOX_PADDING_DP)
            icons.setPadding(padding, padding, padding, padding)
            icons.background = GradientDrawable().apply {
                cornerRadius = dp(CONTRIBUTOR_BOX_CORNER_DP).toFloat()
                setColor(
                    MaterialColors.getColor(
                        icons,
                        CONTRIBUTOR_BOX_COLORS[boxIndex % CONTRIBUTOR_BOX_COLORS.size]
                    )
                )
                // The fill alone can look the same as the card or as the box next to it.
                setStroke(
                    dp(CONTRIBUTOR_BOX_STROKE_DP),
                    MaterialColors.getColor(
                        icons, com.google.android.material.R.attr.colorOutline
                    )
                )
            }
        }
        apps.forEach { addContributorAppIcon(icons, it) }
        binding.approvalContributorAppGroups.addView(icons)
    }

    private fun addContributorAppIcon(group: ChipGroup, app: GuardianContributorApp) {
        val size = dp(CONTRIBUTOR_ICON_DP)
        val icon = ImageView(this).apply {
            setImageDrawable(app.icon)
            contentDescription = app.label
            setOnClickListener { openContributorApp(app) }
        }
        group.addView(icon, ViewGroup.LayoutParams(size, size))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    /** The screen closes by itself once the opened app is in front. */
    private fun openContributorApp(app: GuardianContributorApp) {
        if (!canHandleCallbacks() || isConfirmationUiBlocking() || grantInProgress) return
        try {
            startActivity(app.launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (error: Exception) {
            CrashLogger(applicationContext).logNonFatalError(error)
            binding.approvalContributorAppGroups.removeAllViews()
            updateContributorAppsVisibility()
        }
    }

    private fun updateContributorAppsVisibility() {
        val empty = binding.approvalContributorAppGroups.childCount == 0
        binding.approvalContributorApps.visibility = if (empty || isConfirmationUiBlocking()) {
            View.GONE
        } else {
            View.VISIBLE
        }
    }

    private fun startOfferPrefetch() {
        val exhausted = denials.filter { it.isAllowanceExhausted }.map { it.ruleId }.distinct().sorted()
        val key = screenRequestId + ":" + exhausted.joinToString(",")
        if (offerPrefetchKey == key) return
        offerPrefetch.values.forEach { it.cancel() }
        offerPrefetchKey = key
        offerPrefetch = exhausted.associateWith { ruleId ->
            lifecycleScope.async(Dispatchers.IO) {
                try {
                    val basis = grantQuery.currentBasis(ruleId) ?: return@async null
                    basis to pluginRuntime.offer(basis)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    private suspend fun offerFor(basis: GuardianExtraTimeGrantBasis): PluginTimeAnswer? {
        val prefetch = offerPrefetch[basis.ruleId] ?: return pluginRuntime.offer(basis)
        val wasRunning = !prefetch.isCompleted
        val (prefetchedBasis, answer) = prefetch.await() ?: return pluginRuntime.offer(basis)
        if (prefetchedBasis == basis) {
            if (answer is PluginTimeOffer && pluginRuntime.isCurrent(answer, basis)) return answer
            // A failure that arrived while the parent waited is this lookup's answer. An older one
            // is asked again.
            if (answer !is PluginTimeOffer && wasRunning) return answer
        }
        return pluginRuntime.offer(basis)
    }

    private suspend fun timeAnswerFor(
        basis: GuardianExtraTimeGrantBasis, onChecking: (String) -> Unit
    ): PluginTimeAnswer? {
        val name = pluginRuntime.linkedName(basis.ruleId) ?: return null
        if (denials.none { it.ruleId == basis.ruleId && it.isAllowanceExhausted }) {
            return PluginTimeNotExhausted(name)
        }
        onChecking(name)
        return offerFor(basis)
    }

    private fun updateGuardianGrantButton() {
        binding.approvalAddTime.visibility = View.GONE
        val requestId = screenRequestId
        lifecycleScope.launch {
            val settings = readSettings() ?: return@launch
            val allowed = settings.appRuleSnapshot.appRules.any {
                it.isActive && it.guardianExtraTimeAllowed
            }
            if (!isCurrentScreenRequest(requestId)) return@launch
            binding.approvalAddTime.visibility = if (allowed && !isConfirmationUiBlocking()) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
    }

    private fun updateAccumulatedButton(ruleId: String?) {
        binding.approvalUseAccumulatedTime.visibility = View.GONE
        if (ruleId == null) {
            return
        }
        val requestId = screenRequestId
        lifecycleScope.launch {
            val state = resolveAccumulatedState(ruleId) ?: return@launch
            if (!isCurrentScreenRequest(requestId)) return@launch
            if (selectedRuleId != ruleId) return@launch

            if (state.isVisible && !isConfirmationUiBlocking()) {
                binding.approvalUseAccumulatedTime.visibility = View.VISIBLE
                binding.approvalUseAccumulatedTime.text = getString(
                    R.string.guardian_use_accumulated_time,
                    state.accumulatedMinutes
                )
            } else {
                binding.approvalUseAccumulatedTime.visibility = View.GONE
            }
        }
    }

    private suspend fun resolveAccumulatedState(
        ruleId: String
    ): GuardianApprovalSelection.AccumulatedTimeButtonState? {
        val settings = readSettings() ?: return null
        val now = EnforcementClock.nowMs()
        val calculator = ConfigurableUseDayCalculator(resetTime = settings.useDayResetTime)
        val useDayId = calculator.idAt(now)
        val rule = settings.appRuleSnapshot.appRules.find { it.id == ruleId }
        val pool = settings.appRuleRolloverState.pools[ruleId]
        return GuardianApprovalSelection.resolveAccumulatedButtonState(rule, pool, useDayId)
    }

    private fun requestGrant(
        preferredRuleId: String? = null,
        requestId: String = screenRequestId
    ) {
        if (!canHandleCallbacks() || isConfirmationUiBlocking() || grantInProgress || grantPickerLoading ||
            grantDialogOpen || grantFormDialog?.isShowing == true
        ) return
        if (targetPackageName.isBlank() || requestId.isBlank()) return
        grantPickerLoading = true
        lifecycleScope.launch {
            val options = try {
                grantQuery.candidates()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isCurrentScreenRequest(requestId)) {
                    grantPickerLoading = false
                    toast(R.string.guardian_write_failed)
                }
                return@launch
            }
            if (!isCurrentScreenRequest(requestId)) return@launch
            grantPickerLoading = false
            if (options.isEmpty()) {
                toast(R.string.guardian_no_extra_time_rules)
                return@launch
            }
            val selected = selectedRuleId
            val linked = try {
                dataStore.settings.first().pluginTimes.values.any { it.linkedRuleId == selected }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            if (!isCurrentScreenRequest(requestId)) return@launch
            val initialRuleId = preferredRuleId ?: selected?.takeIf { ruleId ->
                linked && denials.any { it.ruleId == ruleId && it.isAllowanceExhausted }
            }
            val selectedIndex = options.indexOfFirst { it.rule.id == initialRuleId }
                .takeIf { it >= 0 } ?: 0
            grantDialogOpen = true
            showGrantDialog(options, selectedIndex, requestId)
        }
    }

    private fun showGrantDialog(
        options: List<GuardianExtraTimeGrantCandidate>,
        selectedIndex: Int
    ) = showGrantDialog(options, selectedIndex, screenRequestId)

    private fun showGrantDialog(
        options: List<GuardianExtraTimeGrantCandidate>,
        selectedIndex: Int,
        requestId: String
    ) {
        if (!canHandleCallbacks()) {
            grantDialogOpen = false
            return
        }
        val dialog = GuardianExtraTimeGrantFormDialog(
            context = this,
            inflater = layoutInflater,
            scope = lifecycleScope,
            readCurrentBasis = grantQuery::currentBasis,
            readCurrentCandidates = grantQuery::candidates,
            onSubmit = { basis, minutes ->
                if (canHandleCallbacks() && !grantInProgress) {
                    testLog("grant_submit rule=${basis.ruleId} minutes=$minutes")
                    grantInProgress = true
                    grantInProgressRequestId = requestId
                    authenticateThen(
                        ruleId = basis.ruleId,
                        screenRequestId = requestId,
                        onCancelled = { clearGrantInProgress(requestId) },
                        onAuthenticated = { _, password ->
                            writeGrant(basis, password, minutes, requestId)
                        }
                    )
                }
            },
            onDismiss = { dismissedDialog ->
                grantDialogOpen = false
                ownedDialogs.remove(dismissedDialog)
                if (grantFormDialog === dismissedDialog) grantFormDialog = null
            },
            readOffer = ::timeAnswerFor,
            onOfferSubmit = { basis, offer, manual, contributed ->
                if (canHandleCallbacks() && !grantInProgress) {
                    grantInProgress = true
                    grantInProgressRequestId = requestId
                    authenticateThen(
                        ruleId = basis.ruleId,
                        screenRequestId = requestId,
                        onCancelled = { clearGrantInProgress(requestId) },
                        onAuthenticated = { _, password ->
                            writeGrant(basis, password, manual + contributed, requestId, offer, contributed)
                        }
                    )
                }
            }
        ).show(options, selectedIndex)
        grantFormDialog = dialog
        if (dialog != null) {
            ownedDialogs += dialog
        } else {
            grantDialogOpen = false
        }
    }

    private fun requestAccumulatedGrant(requestId: String = screenRequestId) {
        if (!canHandleCallbacks() || isConfirmationUiBlocking() || grantInProgress) return
        if (requestId.isBlank()) return
        val ruleId = selectedRuleId ?: return
        lifecycleScope.launch {
            val state = resolveAccumulatedState(ruleId) ?: return@launch
            if (!isCurrentScreenRequest(requestId)) return@launch

            if (!state.isVisible || state.accumulatedMinutes <= 0L) {
                updateAccumulatedButton(selectedRuleId)
                return@launch
            }

            if (selectedRuleId != ruleId) {
                requestAccumulatedGrant(requestId)
                return@launch
            }
            showAccumulatedGrantDialog(ruleId, state.accumulatedMinutes, requestId)
        }
    }

    private fun showAccumulatedGrantDialog(
        ruleId: String,
        totalAccumulatedMinutes: Long,
        requestId: String = screenRequestId
    ) {
        if (!canHandleCallbacks()) return
        val dialogBinding = DialogGuardianAccumulatedTimeBinding.inflate(layoutInflater)
        dialogBinding.accumulatedTotalDesc.text = getString(
            R.string.guardian_accumulated_available_desc,
            totalAccumulatedMinutes
        )
        val formState = GuardianAccumulatedTimeFormState.initial(totalAccumulatedMinutes)
        dialogBinding.accumulatedMinutesInput.setText(formState.accumulatedMinutesText)
        dialogBinding.accumulatedMinutesInput.setSelectAllOnFocus(true)
        var currentFormState = formState

        dialogBinding.accumulatedMinutesInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(editable: Editable?) {
                currentFormState = currentFormState.editMinutes(editable?.toString().orEmpty())
                dialogBinding.accumulatedMinutesLayout.error = null
            }
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.guardian_use_accumulated_time_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.guardian_apply, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialogBinding.accumulatedMinutesInput.requestFocus()
            dialogBinding.accumulatedMinutesInput.selectAll()

            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                if (grantInProgress) return@setOnClickListener
                when (val submission = currentFormState.submit()) {
                    is GuardianAccumulatedTimeSubmission.Invalid -> {
                        dialogBinding.accumulatedMinutesLayout.error = getString(
                            when (submission.error) {
                                GuardianAccumulatedTimeValidationError.INVALID_MINUTES ->
                                    R.string.guardian_invalid_minutes
                                GuardianAccumulatedTimeValidationError.EXCEEDS_ACCUMULATED ->
                                    R.string.guardian_exceeds_accumulated_minutes
                            }
                        )
                    }

                    is GuardianAccumulatedTimeSubmission.Valid -> {
                        grantInProgress = true
                        grantInProgressRequestId = requestId
                        dialog.getButton(
                            android.content.DialogInterface.BUTTON_POSITIVE
                        ).isEnabled = false
                        dialog.dismiss()
                        authenticateThen(
                            ruleId = ruleId,
                            screenRequestId = requestId,
                            onCancelled = { clearGrantInProgress(requestId) },
                            onAuthenticated = { capturedRuleId, password ->
                                writeAccumulatedGrant(
                                    ruleId = capturedRuleId,
                                    password = password,
                                    minutes = submission.approvedMinutes,
                                    requestId = requestId
                                )
                            }
                        )
                    }
                }
            }
        }
        showOwnedDialog(dialog)
    }

    private fun requestSkip() {
        if (!canHandleCallbacks() || isConfirmationUiBlocking() || grantInProgress) return
        val ruleId = selectedRuleId ?: return
        val requestId = screenRequestId
        val labels = arrayOf(
            getString(R.string.guardian_skip_15_minutes),
            getString(R.string.guardian_skip_30_minutes),
            getString(R.string.guardian_skip_until_reset)
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.guardian_skip_rule)
            .setSingleChoiceItems(labels, 0) { dialog, which ->
                if (!canHandleCallbacks() || grantInProgress) return@setSingleChoiceItems
                grantInProgress = true
                grantInProgressRequestId = requestId
                dialog.dismiss()
                authenticateThen(
                    ruleId = ruleId,
                    screenRequestId = requestId,
                    onCancelled = { clearGrantInProgress(requestId) }
                ) { capturedRuleId, password -> writeSkip(capturedRuleId, password, which, requestId) }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        showOwnedDialog(dialog)
    }

    private fun authenticateThen(
        ruleId: String,
        screenRequestId: String,
        onCancelled: () -> Unit = {},
        onAuthenticated: (ruleId: String, password: String) -> Unit
    ) {
        if (!canHandleCallbacks()) return
        var completed = false
        fun cancelAuthentication() {
            if (completed) return
            completed = true
            onCancelled()
        }
        fun completeAuthentication(password: String) {
            if (completed || !canHandleCallbacks()) return
            completed = true
            onAuthenticated(ruleId, password)
        }

        // A finished read resumes at once on Main.immediate, so a normal tap is not delayed.
        lifecycleScope.launch {
            val hasPassword = passwordConfigured.await()
            if (completed || !canHandleCallbacks()) return@launch
            if (hasPassword == null) {
                cancelAuthentication()
                return@launch
            }
            if (!hasPassword) {
                completeAuthentication("")
                return@launch
            }
            val input = EditText(this@GuardianApprovalActivity).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                hint = getString(R.string.guardian_password_hint)
            }
            val dialog = MaterialAlertDialogBuilder(this@GuardianApprovalActivity)
                .setTitle(R.string.guardian_enter_password)
                .setView(input)
                .setPositiveButton(R.string.common_continue) { _, _ ->
                    lifecycleScope.launch {
                        val password = input.text.toString()
                        if (completed || !canHandleCallbacks()) return@launch
                        val isValid = try {
                            dataStore.guardianPasswordIsValid(password)
                        } catch (error: IOException) {
                            showSettingsUnreadable(error)
                            cancelAuthentication()
                            return@launch
                        }
                        if (completed || !canHandleCallbacks()) return@launch
                        if (isValid) {
                            completeAuthentication(password)
                        } else {
                            cancelAuthentication()
                            if (isCurrentScreenRequest(screenRequestId)) {
                                toast(R.string.guardian_wrong_password)
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.cancel) { _, _ -> cancelAuthentication() }
                .create()
            showOwnedDialog(dialog, onCancel = ::cancelAuthentication)
        }
    }

    private fun writeGrant(
        basis: GuardianExtraTimeGrantBasis,
        password: String,
        minutes: Long,
        requestId: String,
        pluginOffer: PluginTimeOffer? = null,
        contributedMinutes: Long = 0L
    ) {
        val operationId = UUID.randomUUID().toString()
        lifecycleScope.launch(Dispatchers.IO) {
            val result = try {
                if (contributedMinutes > 0 && pluginOffer != null) {
                    pluginRuntime.grant(password, pluginOffer, basis, minutes - contributedMinutes, contributedMinutes)
                } else {
                    dataStore.grantAppRuleTime(password, basis, minutes)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logApprovalWriteFailure(error)
                testLog("grant_write_result status=exception type=${error.javaClass.simpleName}")
                GuardianExtraTimeGrantWrite.Result.Rejected
            }
            testLog(
                "grant_write_result status=" + when (result) {
                    is GuardianExtraTimeGrantWrite.Result.StoredWithReceipt -> "stored_with_receipt"
                    is GuardianExtraTimeGrantWrite.Result.Uncertain -> "uncertain"
                    is GuardianExtraTimeGrantWrite.Result.NeedsReconfirmation -> "needs_reconfirmation"
                    is GuardianExtraTimeGrantWrite.Result.Unavailable -> "unavailable"
                    is GuardianExtraTimeGrantWrite.Result.Rejected -> "rejected"
                    GuardianExtraTimeGrantWrite.Result.Stored -> "stored"
                }
            )
            withContext(Dispatchers.Main) {
                if (!isCurrentScreenRequest(requestId)) return@withContext
                fun confirmDirectGrant(grant: GuardianApprovalGrantReceipt) {
                    clearGrantInProgress(requestId)
                    beginApprovalConfirmation(
                        operationId,
                        GuardianApprovalWorkReceipt.Grant(
                            grant = grant,
                            origin = GuardianApprovalGrantOrigin.DIRECT,
                            useDayGenerationStartedAtMs = basis.useDayGenerationStartedAtMs
                        ),
                        requestId
                    )
                }
                when (result) {
                    is GuardianExtraTimeGrantWrite.Result.StoredWithReceipt ->
                        confirmDirectGrant(result.receipt)
                    is GuardianExtraTimeGrantWrite.Result.Uncertain ->
                        confirmDirectGrant(result.receipt)
                    GuardianExtraTimeGrantWrite.Result.Stored -> {
                        clearGrantInProgress(requestId)
                        toast(R.string.guardian_write_failed)
                    }
                    is GuardianExtraTimeGrantWrite.Result.NeedsReconfirmation -> {
                        clearGrantInProgress(requestId)
                        toast(R.string.guardian_grant_basis_changed)
                        requestGrant(preferredRuleId = basis.ruleId, requestId = requestId)
                    }
                    GuardianExtraTimeGrantWrite.Result.Unavailable -> {
                        clearGrantInProgress(requestId)
                        toast(R.string.guardian_grant_rule_changed)
                        requestGrant(requestId = requestId)
                    }
                    GuardianExtraTimeGrantWrite.Result.Rejected -> {
                        clearGrantInProgress(requestId)
                        toast(R.string.guardian_write_failed)
                    }
                }
            }
        }
    }

    private fun writeAccumulatedGrant(
        ruleId: String,
        password: String,
        minutes: Long,
        requestId: String
    ) {
        val operationId = UUID.randomUUID().toString()
        lifecycleScope.launch(Dispatchers.IO) {
            val receipt = try {
                val settings = dataStore.settings.first()
                val now = EnforcementClock.nowMs()
                val calculator = ConfigurableUseDayCalculator(resetTime = settings.useDayResetTime)
                val useDayId = calculator.idAt(now)
                dataStore.approveAccumulatedTimeWithReceipt(
                    password = password,
                    ruleId = ruleId,
                    useDayId = useDayId,
                    approvedMinutes = minutes,
                    expectedUseDayGenerationStartedAtMs = settings.useDayGenerationStartedAtMs,
                    grantedAtMs = now
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logApprovalWriteFailure(error)
                null
            }
            withContext(Dispatchers.Main) {
                if (!isCurrentScreenRequest(requestId)) return@withContext
                if (receipt != null) {
                    clearGrantInProgress(requestId)
                    beginApprovalConfirmation(operationId, receipt, requestId)
                } else {
                    clearGrantInProgress(requestId)
                    toast(R.string.guardian_write_failed)
                }
            }
        }
    }

    private fun writeSkip(ruleId: String, password: String, option: Int, requestId: String) {
        val operationId = UUID.randomUUID().toString()
        lifecycleScope.launch(Dispatchers.IO) {
            val receipt = try {
                val settings = dataStore.settings.first()
                val now = EnforcementClock.nowMs()
                val calculator = ConfigurableUseDayCalculator(resetTime = settings.useDayResetTime)
                val useDayId = calculator.idAt(now)
                val nextReset = calculator.windowFor(useDayId).last + 1L
                val selected = when (option) {
                    0 -> now + Duration.ofMinutes(15).toMillis()
                    1 -> now + Duration.ofMinutes(30).toMillis()
                    else -> nextReset
                }
                dataStore.skipAppRuleUntilWithReceipt(
                    password = password,
                    ruleId = ruleId,
                    useDayId = useDayId,
                    selectedUntilMs = selected,
                    nextResetAtMs = nextReset,
                    expectedUseDayGenerationStartedAtMs = settings.useDayGenerationStartedAtMs,
                    nowMs = now
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logApprovalWriteFailure(error)
                null
            }
            withContext(Dispatchers.Main) {
                if (!isCurrentScreenRequest(requestId)) return@withContext
                if (receipt != null) {
                    clearGrantInProgress(requestId)
                    beginApprovalConfirmation(operationId, receipt, requestId)
                } else {
                    clearGrantInProgress(requestId)
                    toast(R.string.guardian_write_failed)
                }
            }
        }
    }

    private fun beginApprovalConfirmation(
        operationId: String,
        receipt: GuardianApprovalWorkReceipt,
        requestId: String = screenRequestId
    ) {
        if (!isCurrentScreenRequest(requestId)) return
        val checking = GuardianScreenConfirmation.started(
            confirmation, operationId, receipt, newCheckId()
        )
        startConfirmationCheck(checking)
        renderConfirmationState()
        testLogConfirmationRequest(INTENT_ACTION_APPROVAL_STORED, checking)
        queueOrSendApprovalCheck(INTENT_ACTION_APPROVAL_STORED, checking)
    }

    private fun logApprovalWriteFailure(error: Exception) {
        CrashLogger(applicationContext).logNonFatalError(error)
    }

    private fun retryApprovalConfirmation() {
        if (!canHandleCallbacks()) return
        val current = confirmation?.takeIf { it.phase != Phase.CHECKING } ?: return
        val checking = current.checkingAgain(newCheckId())
        startConfirmationCheck(checking)
        renderConfirmationState()
        val action = if (checking.askedConnectionId != registeredServiceConnectionId) {
            INTENT_ACTION_APPROVAL_RECOVER
        } else {
            INTENT_ACTION_APPROVAL_CHECK_RETRY
        }
        testLogConfirmationRequest(action, checking)
        queueOrSendApprovalCheck(action, checking)
    }

    private fun newCheckId(): String = UUID.randomUUID().toString()

    /** Holds [checking] as the confirmation and starts the answer limit of its check. */
    private fun startConfirmationCheck(checking: GuardianScreenConfirmation) {
        confirmation = checking
        awaitConfirmationAnswer(checking.checkId)
    }

    /**
     * Offers to check again if [checkId] is still being checked after the answer limit. The
     * service counts its own limit, but a service that is off or dead never says so.
     */
    private fun awaitConfirmationAnswer(checkId: String) {
        confirmationAnswerWait?.cancel()
        confirmationAnswerWait = lifecycleScope.launch {
            delay(CONFIRMATION_ANSWER_LIMIT_MS)
            val current = confirmation
            if (!canHandleCallbacks() || current == null || !current.isChecking(checkId)) {
                return@launch
            }
            confirmation = current.failed()
            renderConfirmationState()
            logConfirmationUiState("no_answer")
        }
    }

    private fun queueOrSendApprovalCheck(action: String, checking: GuardianScreenConfirmation) {
        val checkId = checking.checkId
        val current = confirmation
        if (!canHandleCallbacks() || current == null || !current.isChecking(checkId)) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            pendingApprovalCheckAction = action
            pendingApprovalCheckId = checkId
            return
        }
        val connectionId = registeredServiceConnectionId
        if (connectionId == null || connectionId != requestedServiceConnectionId) {
            pendingApprovalCheckAction = action
            pendingApprovalCheckId = checkId
            if (connectionId == null) sendGuardianScreenOpened()
            return
        }
        pendingApprovalCheckAction = null
        pendingApprovalCheckId = null
        confirmation = current.askedOn(connectionId)
        sendApprovalConfirmationRequest(action, checking, connectionId)
    }

    private fun sendApprovalConfirmationRequest(
        action: String,
        checking: GuardianScreenConfirmation,
        connectionId: String
    ) {
        // The service counts its limit from when it gets the request, which can be long after
        // the check started if this screen had to register first.
        awaitConfirmationAnswer(checking.checkId)
        val receipt = checking.receipt
        val request = Intent(action)
            .setPackage(packageName)
            .putExtra(EXTRA_GUARDIAN_PACKAGE, targetPackageName)
            .putExtra(EXTRA_SCREEN_REQUEST_ID, screenRequestId)
            .putExtra(EXTRA_SERVICE_CONNECTION_ID, connectionId)
            .putExtra(EXTRA_OPERATION_ID, checking.operationId)
            .putExtra(EXTRA_CHECK_ID, checking.checkId)
            .putExtra(EXTRA_RECEIPT_USE_DAY_GENERATION, receipt.useDayGenerationStartedAtMs)
        when (receipt) {
            is GuardianApprovalWorkReceipt.Grant -> request
                .putExtra(
                    EXTRA_APPROVAL_KIND,
                    when (receipt.origin) {
                        GuardianApprovalGrantOrigin.DIRECT -> APPROVAL_KIND_DIRECT
                        GuardianApprovalGrantOrigin.ACCUMULATED_POOL -> APPROVAL_KIND_ACCUMULATED
                    }
                )
                .putExtra(EXTRA_RECEIPT_RULE_ID, receipt.grant.ruleId)
                .putExtra(EXTRA_RECEIPT_USE_DAY_ID, receipt.grant.useDayId)
                .putExtra(EXTRA_RECEIPT_GRANTED_AT_MS, receipt.grant.grantedAtMs)
                .putExtra(EXTRA_RECEIPT_GRANTED_MILLIS, receipt.grant.grantedMillis)
            is GuardianApprovalWorkReceipt.RuleSkip -> request
                .putExtra(EXTRA_APPROVAL_KIND, APPROVAL_KIND_SKIP)
                .putExtra(EXTRA_RECEIPT_RULE_ID, receipt.ruleId)
                .putExtra(EXTRA_RECEIPT_USE_DAY_ID, receipt.useDayId)
                .putExtra(EXTRA_SKIP_FROM_MS, receipt.skipFromMs)
                .putExtra(EXTRA_SKIP_UNTIL_MS, receipt.skipUntilMs)
        }
        sendBroadcast(request)
    }

    private fun testLogConfirmationRequest(action: String, checking: GuardianScreenConfirmation) {
        if (!BuildConfig.DEBUG) return
        val details = when (val receipt = checking.receipt) {
            is GuardianApprovalWorkReceipt.Grant ->
                "kind=${if (receipt.origin == GuardianApprovalGrantOrigin.DIRECT) APPROVAL_KIND_DIRECT else APPROVAL_KIND_ACCUMULATED} " +
                    "rule=${receipt.grant.ruleId} use_day=${receipt.grant.useDayId} " +
                    "generation=${receipt.useDayGenerationStartedAtMs} granted_at=${receipt.grant.grantedAtMs} " +
                    "granted_millis=${receipt.grant.grantedMillis}"
            is GuardianApprovalWorkReceipt.RuleSkip ->
                "kind=$APPROVAL_KIND_SKIP rule=${receipt.ruleId} use_day=${receipt.useDayId} " +
                    "generation=${receipt.useDayGenerationStartedAtMs} skip_from=${receipt.skipFromMs} " +
                    "skip_until=${receipt.skipUntilMs}"
        }
        testLog(
            "check_request test=${approvalTestRunId ?: "-"} action=$action " +
                "screen=$screenRequestId connection=${requestedServiceConnectionId ?: registeredServiceConnectionId ?: "-"} " +
                "operation=${checking.operationId} check=${checking.checkId} $details"
        )
    }

    private fun testLog(message: String) {
        if (BuildConfig.DEBUG) AppLog.i(TEST_LOG_TAG, message)
    }

    private fun handleConfirmationResult(result: Intent) {
        val status = result.getStringExtra(EXTRA_CONFIRMATION_STATUS) ?: return
        val operationId = result.getStringExtra(EXTRA_OPERATION_ID).orEmpty()
        val checkId = result.getStringExtra(EXTRA_CHECK_ID).orEmpty()
        val current = confirmation
        if (!canHandleCallbacks() ||
            result.getStringExtra(EXTRA_SCREEN_REQUEST_ID) != screenRequestId ||
            current == null ||
            operationId != current.operationId ||
            checkId != current.checkId ||
            result.getStringExtra(EXTRA_SERVICE_CONNECTION_ID) != registeredServiceConnectionId ||
            requestedServiceConnectionId != registeredServiceConnectionId
        ) {
            if (BuildConfig.DEBUG) {
                testLog(
                    "ui_result_ignored status=$status operation=$operationId check=$checkId " +
                        "current_check=${current?.checkId.orEmpty()} " +
                        "current_denials=${denials.joinToString("|") { it.ruleName }} " +
                        "finishing=$isFinishing"
                )
            }
            return
        }
        when (status) {
            CONFIRMATION_STATUS_FAILED, CONFIRMATION_STATUS_TIMEOUT -> {
                confirmation = current.failed()
                renderConfirmationState()
                logConfirmationUiState(status)
            }
            CONFIRMATION_STATUS_REMAINING -> {
                val latestDenials = runCatching {
                    Gson().fromJson<List<AppRuleGuardianDenial?>>(
                        result.getStringExtra(EXTRA_CONFIRMATION_DENIALS).orEmpty(),
                        object : TypeToken<List<AppRuleGuardianDenial?>>() {}.type
                    )
                }.getOrNull()?.filterNotNull().orEmpty()
                if (latestDenials.isEmpty()) {
                    confirmation = current.failed()
                    renderConfirmationState()
                    logConfirmationUiState(status)
                    return
                }
                confirmation = current.answered()
                denials = latestDenials
                selectedRuleId = latestDenials.first().ruleId
                grantInProgress = false
                render()
                logConfirmationUiState(status)
            }
            CONFIRMATION_STATUS_ALLOWED -> {
                handleAllowedOffer(result)
            }
        }
    }

    private fun handleAllowedOffer(result: Intent) {
        val offer = GuardianApprovalLaunchOffer(
            identity = GuardianApprovalExecutionIdentity(
                screenRequestId = result.getStringExtra(EXTRA_SCREEN_REQUEST_ID).orEmpty(),
                operationId = result.getStringExtra(EXTRA_OPERATION_ID).orEmpty(),
                checkId = result.getStringExtra(EXTRA_CHECK_ID).orEmpty(),
                serviceConnectionId = result.getStringExtra(EXTRA_SERVICE_CONNECTION_ID).orEmpty()
            ),
            offerId = result.getStringExtra(EXTRA_CONFIRMATION_OFFER_ID).orEmpty(),
            policyFingerprint = result.getStringExtra(EXTRA_CONFIRMATION_POLICY_FINGERPRINT).orEmpty(),
            runtimeRevision = result.getLongExtra(EXTRA_CONFIRMATION_RUNTIME_REVISION, -1L),
            deadlineElapsedRealtimeMs = result.getLongExtra(
                EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                0L
            ),
            evaluationZoneId = result.getStringExtra(EXTRA_CONFIRMATION_EVALUATION_ZONE_ID).orEmpty(),
            capturedAtWallClockMs = result.getLongExtra(
                EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                -1L
            ),
            capturedAtElapsedRealtimeMs = result.getLongExtra(
                EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                -1L
            ),
            validUntilWallClockMs = result.getLongExtra(
                EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                -1L
            )
        )
        guardianApprovalOfferLaunchWorkflow.accept(
            GuardianApprovalLaunchRequest(targetPackageName, offer)
        )
    }

    private fun launchConfirmedTargetIfCurrent(
        request: GuardianApprovalLaunchRequest,
        launchIntent: Intent,
        currentPolicyFingerprint: String
    ): GuardianApprovalLaunchEffectResult {
        repeat(2) {
            val snapshot = currentGuardianApprovalLaunchSnapshot()
            if (!isCurrentGuardianLaunchRequest(request, snapshot.requestState)) {
                return GuardianApprovalLaunchEffectResult.Rejected
            }
            if (!GuardianApprovalLaunchAuthorization.canLaunch(
                    offer = request.offer,
                    current = snapshot.requestState.identity,
                    confirmationPending = snapshot.requestState.confirmationPending,
                    activityResumed = snapshot.activityResumed,
                    windowFocused = snapshot.windowFocused,
                    displayUnlocked = snapshot.displayUnlocked,
                    currentZoneId = snapshot.currentZoneId,
                    nowWallClockMs = snapshot.nowWallClockMs,
                    nowElapsedRealtimeMs = snapshot.nowElapsedRealtimeMs,
                    currentPolicyFingerprint = currentPolicyFingerprint
                )
            ) {
                return if (isGuardianEvaluationWindowCurrent(request.offer, snapshot)) {
                    GuardianApprovalLaunchEffectResult.Rejected
                } else {
                    GuardianApprovalLaunchEffectResult.EvaluationWindowInvalid
                }
            }
        }

        startActivity(launchIntent)
        return GuardianApprovalLaunchEffectResult.Started
    }

    private fun currentGuardianApprovalLaunchRequestState(): GuardianApprovalLaunchRequestState =
        GuardianApprovalLaunchRequestState(
            targetPackageName = targetPackageName,
            identity = GuardianApprovalExecutionIdentity(
                screenRequestId = screenRequestId,
                operationId = confirmation?.operationId.orEmpty(),
                checkId = confirmation?.checkId.orEmpty(),
                serviceConnectionId = registeredServiceConnectionId.orEmpty()
            ),
            callbacksAllowed = canHandleCallbacks() &&
                requestedServiceConnectionId == registeredServiceConnectionId,
            confirmationPending = confirmation?.phase == Phase.CHECKING
        )

    private fun currentGuardianApprovalLaunchSnapshot(): GuardianApprovalLaunchSnapshot =
        GuardianApprovalLaunchSnapshot(
            requestState = currentGuardianApprovalLaunchRequestState(),
            activityResumed = lifecycle.currentState == Lifecycle.State.RESUMED,
            windowFocused = hasWindowFocus(),
            displayUnlocked = getSystemService(KeyguardManager::class.java)
                ?.isKeyguardLocked == false,
            currentZoneId = EnforcementClock.zone().id,
            nowWallClockMs = EnforcementClock.nowMs(),
            nowElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )

    private fun isCurrentGuardianLaunchRequest(
        request: GuardianApprovalLaunchRequest,
        state: GuardianApprovalLaunchRequestState = currentGuardianApprovalLaunchRequestState()
    ): Boolean = state.callbacksAllowed && state.confirmationPending &&
        state.targetPackageName == request.targetPackageName &&
        state.identity == request.offer.identity

    private fun isGuardianEvaluationWindowCurrent(
        offer: GuardianApprovalLaunchOffer,
        snapshot: GuardianApprovalLaunchSnapshot
    ): Boolean = GuardianApprovalEvaluationWindow.isCurrent(
        evaluationZoneId = offer.evaluationZoneId,
        currentZoneId = snapshot.currentZoneId,
        capturedAtWallClockMs = offer.capturedAtWallClockMs,
        capturedAtElapsedRealtimeMs = offer.capturedAtElapsedRealtimeMs,
        validUntilWallClockMs = offer.validUntilWallClockMs,
        nowWallClockMs = snapshot.nowWallClockMs,
        nowElapsedRealtimeMs = snapshot.nowElapsedRealtimeMs
    )

    private fun applyGuardianLaunchOutcome(
        request: GuardianApprovalLaunchRequest,
        outcome: GuardianApprovalLaunchOutcome
    ) {
        if (!isCurrentGuardianLaunchRequest(request)) return
        when (outcome) {
            GuardianApprovalLaunchOutcome.LookupFailed -> {
                notifyGuardianLaunchFailed(request.offer.identity)
            }
            GuardianApprovalLaunchOutcome.SettingsReadFailed -> {
                confirmation = confirmation?.failed()
                renderConfirmationState()
                logConfirmationUiState(CONFIRMATION_STATUS_FAILED)
                notifyGuardianLaunchFailed(request.offer.identity)
            }
            GuardianApprovalLaunchOutcome.OfferInvalidated -> {
                notifyGuardianOfferInvalidated(request.offer)
            }
            GuardianApprovalLaunchOutcome.DeadlineExpired -> {
                confirmation = confirmation?.failed()
                renderConfirmationState()
                logConfirmationUiState(CONFIRMATION_STATUS_TIMEOUT)
            }
            GuardianApprovalLaunchOutcome.LaunchStarted -> {
                confirmation = confirmation?.answered()
                closeReason = REASON_CONFIRMED
                testLog(
                    "confirmed_target_launch_started screen=${screenRequestId} " +
                        "operation=${request.offer.identity.operationId} " +
                        "check=${request.offer.identity.checkId}"
                )
                finish()
            }
            GuardianApprovalLaunchOutcome.LaunchFailed -> {
                closeReason = REASON_INTERRUPTED
                notifyGuardianLaunchFailed(request.offer.identity)
            }
        }
    }

    private fun notifyGuardianLaunchFailed(identity: GuardianApprovalExecutionIdentity) {
        sendBroadcast(
            Intent(INTENT_ACTION_APPROVAL_LAUNCH_FAILED)
                .setPackage(packageName)
                .putExtra(EXTRA_GUARDIAN_PACKAGE, targetPackageName)
                .putExtra(EXTRA_SCREEN_REQUEST_ID, identity.screenRequestId)
                .putExtra(EXTRA_SERVICE_CONNECTION_ID, identity.serviceConnectionId)
                .putExtra(EXTRA_OPERATION_ID, identity.operationId)
                .putExtra(EXTRA_CHECK_ID, identity.checkId)
        )
    }

    private fun notifyGuardianOfferInvalidated(offer: GuardianApprovalLaunchOffer) {
        sendBroadcast(
            Intent(INTENT_ACTION_APPROVAL_OFFER_INVALIDATED)
                .setPackage(packageName)
                .putExtra(EXTRA_GUARDIAN_PACKAGE, targetPackageName)
                .putExtra(EXTRA_SCREEN_REQUEST_ID, offer.identity.screenRequestId)
                .putExtra(EXTRA_SERVICE_CONNECTION_ID, offer.identity.serviceConnectionId)
                .putExtra(EXTRA_OPERATION_ID, offer.identity.operationId)
                .putExtra(EXTRA_CHECK_ID, offer.identity.checkId)
                .putExtra(EXTRA_CONFIRMATION_OFFER_ID, offer.offerId)
        )
    }

    private fun logConfirmationUiState(status: String) {
        if (!BuildConfig.DEBUG || !this::binding.isInitialized) return
        val retry = binding.approvalConfirmationRetry
        testLog(
            "ui_state status=$status operation=${confirmation?.operationId.orEmpty()} " +
                "check=${confirmation?.checkId.orEmpty()} retry_visible=${retry.visibility == View.VISIBLE} " +
                "failed=${confirmation?.phase == Phase.FAILED} finishing=$isFinishing " +
                "denials=${denials.joinToString("|") { it.ruleName }}"
        )
        retry.post {
            val location = IntArray(2)
            retry.getLocationOnScreen(location)
            testLog(
                "ui_geometry operation=${confirmation?.operationId.orEmpty()} " +
                    "check=${confirmation?.checkId.orEmpty()} retry_left=${location[0]} " +
                    "retry_top=${location[1]} retry_width=${retry.width} " +
                    "retry_height=${retry.height} visible=${retry.visibility == View.VISIBLE}"
            )
        }
    }

    private fun renderConfirmationState() {
        val blocked = isConfirmationUiBlocking()
        val phase = confirmation?.phase
        binding.approvalConfirmationProgress.visibility = if (phase == Phase.CHECKING && !settingsUnreadable) {
            View.VISIBLE
        } else {
            View.GONE
        }
        binding.approvalConfirmationMessage.visibility = if (blocked) View.VISIBLE else View.GONE
        binding.approvalConfirmationMessage.setText(
            when {
                settingsUnreadable -> R.string.settings_unreadable_title
                phase == Phase.CHECKING -> R.string.guardian_confirmation_checking
                else -> R.string.guardian_confirmation_failed
            }
        )
        binding.approvalConfirmationRetry.visibility = if (phase == Phase.FAILED && !settingsUnreadable) {
            View.VISIBLE
        } else {
            View.GONE
        }
        binding.approvalChoices.visibility = if (blocked) View.GONE else View.VISIBLE
        updateContributorAppsVisibility()
        if (blocked) {
            binding.approvalAddTime.visibility = View.GONE
            binding.approvalUseAccumulatedTime.visibility = View.GONE
            binding.approvalSkipRule.visibility = View.GONE
        } else {
            binding.approvalSkipRule.visibility = if (grantInProgress) View.GONE else View.VISIBLE
        }
        binding.approvalCancel.visibility = View.GONE
    }

    private fun isConfirmationUiBlocking(): Boolean =
        settingsUnreadable || confirmation?.isUnanswered == true

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            notifyGuardianClosed()
            finish()
        }
    }

    override fun onDestroy() {
        isDestroying = true
        (ownedDialogs + listOfNotNull(grantFormDialog)).toList().forEach { dialog ->
            runCatching { dialog.dismiss() }
        }
        ownedDialogs.clear()
        grantFormDialog = null
        grantDialogOpen = false
        if (guardianStateReceiverRegistered) {
            runCatching { unregisterReceiver(guardianStateRequestReceiver) }
            guardianStateReceiverRegistered = false
        }
        if (guardianServiceRegisteredReceiverRegistered) {
            runCatching { unregisterReceiver(guardianScreenRegisteredReceiver) }
            guardianServiceRegisteredReceiverRegistered = false
        }
        runCatching { unregisterReceiver(guardianConfirmationReceiver) }
        if (approvalTestReceiverRegistered) {
            DataStoreManager.guardianApprovalWriteCommitObserverForTest = null
            runCatching { unregisterReceiver(approvalTestReceiver) }
            approvalTestReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun showOwnedDialog(
        dialog: AlertDialog,
        onCancel: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null
    ) {
        ownedDialogs += dialog
        GuardianOwnedDialog.show(dialog, onCancel = onCancel) {
            ownedDialogs.remove(dialog)
            onDismiss?.invoke()
        }
    }

    private fun canHandleCallbacks(): Boolean =
        !isDestroying && !isFinishing && !isDestroyed

    private fun isCurrentScreenRequest(requestId: String): Boolean =
        canHandleCallbacks() && requestId.isNotBlank() && screenRequestId == requestId &&
            intent.getStringExtra(EXTRA_SCREEN_REQUEST_ID) == requestId

    private fun clearGrantInProgress(requestId: String) {
        if (!isCurrentScreenRequest(requestId) || grantInProgressRequestId != requestId) return
        grantInProgress = false
        grantInProgressRequestId = null
    }

    private fun notifyGuardianClosed() {
        if (guardianClosedBroadcastSent) return
        val packageName = intent.getStringExtra(EXTRA_PACKAGE)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        guardianClosedBroadcastSent = true
        sendBroadcast(
            Intent(INTENT_ACTION_CLOSED)
                .setPackage(this.packageName)
                .putExtra(EXTRA_GUARDIAN_PACKAGE, packageName)
                .putExtra(EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                .apply {
                    (requestedServiceConnectionId ?: registeredServiceConnectionId)?.let {
                        putExtra(EXTRA_SERVICE_CONNECTION_ID, it)
                    }
                }
                .putExtra(EXTRA_CLOSE_REASON, closeReason)
        )
    }

    private fun navigateHomeAndFinish() {
        closeReason = REASON_CANCELLED
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
        finishAffinity()
    }

    private fun toast(message: Int) {
        if (canHandleCallbacks()) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        @Volatile internal var launchIntentLookupForTest: ((String) -> Intent?)? = null

        /** Replaces the installed app lookup for contributor app icons. Debug builds only. */
        @Volatile internal var contributorAppLookupForTest:
            ((String) -> GuardianContributorApp?)? = null

        // The 264dp width in the layout follows from these three sizes.
        private const val CONTRIBUTOR_ICON_DP = 48
        private const val CONTRIBUTOR_SPACING_DP = 8
        private const val CONTRIBUTOR_BOX_PADDING_DP = 4
        private const val CONTRIBUTOR_BOX_CORNER_DP = 16
        private const val CONTRIBUTOR_BOX_STROKE_DP = 1
        private val CONTRIBUTOR_BOX_COLORS = intArrayOf(
            com.google.android.material.R.attr.colorPrimaryContainer,
            com.google.android.material.R.attr.colorSecondaryContainer,
            com.google.android.material.R.attr.colorTertiaryContainer
        )

        /** One token for each process, so a recreated screen sends the same one. */
        private val screenProcess = Binder()

        /**
         * How long the screen waits for the service to answer a check before it offers to check
         * again. It is longer than the service's own limit so that the service's timeout answer
         * normally arrives first.
         */
        internal const val CONFIRMATION_ANSWER_LIMIT_MS =
            GuardianApprovalCoordinator.CONFIRMATION_TIMEOUT_MS + 2_000L

        private const val TEST_LOG_TAG = "GuardianApprovalE2E"
        private const val STATE_SCREEN_REQUEST_ID = "guardian_state_screen_request_id"
        private const val STATE_TARGET_PACKAGE = "guardian_state_target_package"
        private const val STATE_DENIALS = "guardian_state_denials"
        private const val STATE_SELECTED_RULE_ID = "guardian_state_selected_rule_id"
        private const val STATE_APPROVAL_TEST_RUN_ID = "guardian_state_approval_test_run_id"
        private const val STATE_CONFIRMATION_OPERATION_ID = "guardian_state_confirmation_operation_id"
        private const val STATE_CONFIRMATION_CHECK_ID = "guardian_state_confirmation_check_id"
        private const val STATE_CONFIRMATION_CHECKING = "guardian_state_confirmation_checking"
        private const val STATE_CONFIRMATION_FAILED = "guardian_state_confirmation_failed"
        private const val STATE_REQUESTED_CONNECTION_ID = "guardian_state_requested_connection_id"
        private const val STATE_CONFIRMATION_CONNECTION_ID = "guardian_state_confirmation_connection_id"
        private const val STATE_PENDING_CHECK_ACTION = "guardian_state_pending_check_action"
        private const val STATE_PENDING_CHECK_ID = "guardian_state_pending_check_id"
        private const val STATE_RECEIPT_KIND = "guardian_state_receipt_kind"
        private const val STATE_RECEIPT_GRANT = "grant"
        private const val STATE_RECEIPT_SKIP = "skip"
        private const val STATE_RECEIPT_RULE_ID = "guardian_state_receipt_rule_id"
        private const val STATE_RECEIPT_USE_DAY_ID = "guardian_state_receipt_use_day_id"
        private const val STATE_RECEIPT_GENERATION = "guardian_state_receipt_generation"
        private const val STATE_RECEIPT_GRANTED_AT = "guardian_state_receipt_granted_at"
        private const val STATE_RECEIPT_GRANTED_MILLIS = "guardian_state_receipt_granted_millis"
        private const val STATE_RECEIPT_GRANT_ORIGIN = "guardian_state_receipt_grant_origin"
        private const val STATE_RECEIPT_SKIP_FROM = "guardian_state_receipt_skip_from"
        private const val STATE_RECEIPT_SKIP_UNTIL = "guardian_state_receipt_skip_until"
        internal const val INTENT_ACTION_TEST_ARM_WRITE_FAILURE =
            "neth.iecal.curbox.guardian.TEST_ARM_WRITE_FAILURE"
        internal const val INTENT_ACTION_TEST_CLEAR_WRITE_FAILURE =
            "neth.iecal.curbox.guardian.TEST_CLEAR_WRITE_FAILURE"
        internal const val INTENT_ACTION_TEST_SEND_STALE_CLOSED =
            "neth.iecal.curbox.guardian.TEST_SEND_STALE_CLOSED"
        internal const val INTENT_ACTION_TEST_SEND_CONFIRMATION_RESULT =
            "neth.iecal.curbox.guardian.TEST_SEND_CONFIRMATION_RESULT"
        internal const val INTENT_ACTION_TEST_FAIL_POLICY_READ =
            "neth.iecal.curbox.guardian.TEST_FAIL_POLICY_READ"
        internal const val INTENT_ACTION_TEST_POLICY_READ_FAILURE_ARMED =
            "neth.iecal.curbox.guardian.TEST_POLICY_READ_FAILURE_ARMED"
        internal const val INTENT_ACTION_TEST_SELECT_APPROVAL_RULE =
            "neth.iecal.curbox.guardian.TEST_SELECT_APPROVAL_RULE"
        internal const val EXTRA_TEST_GATE_ID = "guardian_test_gate_id"
        internal const val EXTRA_TEST_GUARDIAN_PACKAGE = "guardian_test_package"
        internal const val EXTRA_TEST_GUARDIAN_RULE_ID = "guardian_test_rule_id"
        internal const val EXTRA_TEST_SCREEN_REQUEST_ID = "guardian_test_screen_request_id"
        internal const val EXTRA_TEST_SERVICE_CONNECTION_ID = "guardian_test_service_connection_id"
        internal const val EXTRA_TEST_OPERATION_ID = "guardian_test_operation_id"
        internal const val EXTRA_TEST_CHECK_ID = "guardian_test_check_id"
        internal const val EXTRA_TEST_CONFIRMATION_STATUS = "guardian_test_confirmation_status"
        private const val EXTRA_TEST_GATE_ACCEPTED = "guardian_test_gate_accepted"

        const val EXTRA_DENIALS = "app_rule_denials_json"
        const val EXTRA_PACKAGE = "launch_package"
        /** A Binder that lives as long as the guardian screen's process. The service watches it die. */
        const val EXTRA_SCREEN_PROCESS = "guardian_screen_process"
        const val EXTRA_SCREEN_REQUEST_ID = "guardian_screen_request_id"
        const val EXTRA_PREVIOUS_SCREEN_REQUEST_ID = "guardian_previous_screen_request_id"
        const val EXTRA_SERVICE_CONNECTION_ID = "guardian_service_connection_id"
        const val INTENT_ACTION_CLOSED = "neth.iecal.curbox.guardian.approval.closed"
        const val INTENT_ACTION_OPENED = "neth.iecal.curbox.guardian.approval.opened"
        const val INTENT_ACTION_STATE_REQUEST = "neth.iecal.curbox.guardian.approval.state_request"
        const val INTENT_ACTION_AUTO_DISMISS = "neth.iecal.curbox.guardian.approval.dismiss"
        const val INTENT_ACTION_SCREEN_REGISTERED =
            "neth.iecal.curbox.guardian.approval.screen_registered"
        const val INTENT_ACTION_APPROVAL_STORED =
            "neth.iecal.curbox.guardian.approval.stored"
        const val INTENT_ACTION_APPROVAL_CHECK_RETRY =
            "neth.iecal.curbox.guardian.approval.check_retry"
        const val INTENT_ACTION_APPROVAL_RECOVER =
            "neth.iecal.curbox.guardian.approval.recover"
        const val INTENT_ACTION_APPROVAL_OFFER_INVALIDATED =
            "neth.iecal.curbox.guardian.approval.offer_invalidated"
        const val INTENT_ACTION_APPROVAL_LAUNCH_FAILED =
            "neth.iecal.curbox.guardian.approval.launch_failed"
        const val INTENT_ACTION_CONFIRMATION_RESULT =
            "neth.iecal.curbox.guardian.approval.confirmation_result"
        const val EXTRA_GUARDIAN_PACKAGE = "guardian_package"
        const val EXTRA_CLOSE_REASON = "guardian_close_reason"
        const val EXTRA_OPERATION_ID = "guardian_operation_id"
        const val EXTRA_CHECK_ID = "guardian_check_id"
        const val EXTRA_RECEIPT_RULE_ID = "guardian_receipt_rule_id"
        const val EXTRA_RECEIPT_USE_DAY_ID = "guardian_receipt_use_day_id"
        const val EXTRA_RECEIPT_GRANTED_AT_MS = "guardian_receipt_granted_at_ms"
        const val EXTRA_RECEIPT_GRANTED_MILLIS = "guardian_receipt_granted_millis"
        const val EXTRA_RECEIPT_USE_DAY_GENERATION = "guardian_receipt_use_day_generation"
        const val EXTRA_APPROVAL_KIND = "guardian_approval_kind"
        const val EXTRA_SKIP_FROM_MS = "guardian_skip_from_ms"
        const val EXTRA_SKIP_UNTIL_MS = "guardian_skip_until_ms"
        const val EXTRA_CONFIRMATION_STATUS = "guardian_confirmation_status"
        const val EXTRA_CONFIRMATION_DENIALS = "guardian_confirmation_denials"
        const val EXTRA_CONFIRMATION_STATE = "guardian_confirmation_state"
        const val EXTRA_CONFIRMATION_OFFER_ID = "guardian_confirmation_offer_id"
        const val EXTRA_CONFIRMATION_POLICY_FINGERPRINT =
            "guardian_confirmation_policy_fingerprint"
        const val EXTRA_CONFIRMATION_RUNTIME_REVISION =
            "guardian_confirmation_runtime_revision"
        const val EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS =
            "guardian_confirmation_deadline_elapsed_realtime_ms"
        const val EXTRA_CONFIRMATION_EVALUATION_ZONE_ID =
            "guardian_confirmation_evaluation_zone_id"
        const val EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS =
            "guardian_confirmation_captured_at_wall_clock_ms"
        const val EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS =
            "guardian_confirmation_captured_at_elapsed_realtime_ms"
        const val EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS =
            "guardian_confirmation_valid_until_wall_clock_ms"
        const val CONFIRMATION_STATUS_ALLOWED = "allowed"
        const val CONFIRMATION_STATUS_REMAINING = "remaining"
        const val CONFIRMATION_STATUS_FAILED = "failed"
        const val CONFIRMATION_STATUS_TIMEOUT = "timeout"
        const val APPROVAL_KIND_DIRECT = "direct_grant"
        const val APPROVAL_KIND_ACCUMULATED = "accumulated_grant"
        const val APPROVAL_KIND_SKIP = "rule_skip"
        const val REASON_CANCELLED = "cancelled"
        const val REASON_INTERRUPTED = "interrupted"
        const val REASON_CONFIRMED = "confirmed"
        const val REASON_AUTO_DISMISSED = "auto_dismissed"
    }
}
