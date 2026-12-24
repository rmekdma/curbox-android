package neth.iecal.curbox.blockers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_ACK_PACKAGE
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_CHECK_ID
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_GATE_ID
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_GUARDIAN_PACKAGE
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_OPERATION_ID
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_REASON
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_RULE_ID
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_RULE_NAME
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.EXTRA_TEST_SCREEN_REQUEST_ID
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.GUARDIAN_APPROVAL_TEST_LOG_TAG
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.INTENT_ACTION_TEST_START_GUARDIAN_APPROVAL
import neth.iecal.curbox.blockers.AppRuleBlocker.Companion.createGuardianApprovalIntent
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.utils.AppLog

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

/**
 * Debug only. Lets a device test hold one guardian approval evaluation until the test releases it,
 * and start a guardian screen. The armed gate is one per process, so overlapping blockers share it.
 * [blocker] only names the blocker in the log. The blocker registers [receiver] for [actions].
 */
internal class GuardianEvaluationTestGate(
    private val blocker: Any,
    private val context: () -> Context,
    private val report: (Throwable) -> Unit
) {
    private val service: Context get() = context()

    val actions = listOf(
        INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE,
        INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE,
        INTENT_ACTION_TEST_START_GUARDIAN_APPROVAL
    )

    val receiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            containFeatureStep(report = ::logNonFatal) {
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
                            "service_gate_armed id=$gateId accepted=$armed pid=${android.os.Process.myPid()} instance=${System.identityHashCode(blocker)}"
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
                            "service_gate_released id=$gateId accepted=true consumed=${gate.consumed} pid=${android.os.Process.myPid()} instance=${System.identityHashCode(blocker)}"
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
    }

    suspend fun await(operationId: String, checkId: String) {
        if (!BuildConfig.DEBUG) return
        val gate = GuardianApprovalEvaluationTestGates.takePending(operationId, checkId)
        if (gate == null) {
            AppLog.i(
                GUARDIAN_APPROVAL_TEST_LOG_TAG,
                "service_outcome_gate id=none operation=${operationId} check=${checkId} pid=${android.os.Process.myPid()} instance=${System.identityHashCode(blocker)}"
            )
            return
        }
        AppLog.i(
            GUARDIAN_APPROVAL_TEST_LOG_TAG,
            "service_gate_waiting id=${gate.id} operation=${operationId} check=${checkId} pid=${android.os.Process.myPid()} instance=${System.identityHashCode(blocker)}"
        )
        sendGuardianEvaluationTestGateAcknowledgement(
            action = INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED,
            gateId = gate.id,
            acknowledgementPackage = gate.acknowledgementPackage,
            accepted = true,
            operationId = operationId,
            checkId = checkId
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

    private fun logNonFatal(error: Throwable) = report(error)
}
