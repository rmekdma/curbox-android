package neth.iecal.curbox.blockers

import neth.iecal.curbox.domain.apprules.sinceGeneration
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.RoomUsageResetRepository
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.domain.apprules.AppRuleEnforcement
import neth.iecal.curbox.domain.apprules.AppRuleScope
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class AppRuleBlockerCoherentOutcomeTest {
    @Test
    fun enforcementOutcomeUsesRuleDetailsFromTheEvaluatedSnapshot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = RecordingService().also {
            it.attach(context)
            it.lastBackPressTimeStamp = 0L
        }
        val nowMs = System.currentTimeMillis()
        val blocker = AppRuleBlocker().apply {
            wallClockMsProvider = { nowMs }
            elapsedRealtimeMsProvider = { SystemClock.elapsedRealtime() }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        val observation = SnapshotForegroundObservation(
            activeWindow = { AppRuleBlocker.ActiveWindowSnapshot(packageName = TARGET_PACKAGE) },
            applicationWindows = {
                AppRuleBlocker.ApplicationWindowSnapshot(
                    packages = setOf(TARGET_PACKAGE),
                    hasApplicationWindow = true,
                    hasUnknownApplicationWindow = false
                )
            },
            displayState = { DisplayState.UNLOCKED }
        )
        setField(blocker, "foregroundObservationSource", observation.source)
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(TARGET_PACKAGE))

        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        assertTrue(coordinator.accept(snapshotWithRuleName("Enforced rule name")))
        val enforcementOutcomes = CopyOnWriteArrayList<DecisionOutcome.EnforcementOutcome>()
        blocker.evaluationResultObserver = {
            // Simulate a newer UI snapshot becoming visible before the worker publishes the
            // enforcement result for the immutable snapshot it already evaluated.
            assertTrue(coordinator.accept(snapshotWithRuleName("Later rule name")))
        }
        blocker.decisionOutcomeSinkObserver = { outcome ->
            if (outcome is DecisionOutcome.EnforcementOutcome &&
                outcome.packageDecisions.any { it.packageName == TARGET_PACKAGE }
            ) {
                enforcementOutcomes += outcome
            }
        }

        try {
            val event = AccessibilityFrameworkTestObjects.createEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            )
            try {
                event.packageName = TARGET_PACKAGE
                onMain { blocker.doAppRuleCheck(event) }
            } finally {
                AccessibilityFrameworkTestObjects.releaseEvent(event)
            }

            assertTrue("the worker must publish the enforcement result", awaitCondition {
                enforcementOutcomes.isNotEmpty()
            })
            val packageDecision = enforcementOutcomes.single().packageDecisions.single()
            assertEquals(listOf(RULE_ID), packageDecision.denyingRuleIds)
            val evaluatedDenial = packageDecision.evaluation.denyingRules.single()
            assertEquals("Enforced rule name", packageDecision.denyingRuleNames[RULE_ID])
            assertEquals(RULE_ID, evaluatedDenial.ruleId)

            assertTrue("the denied app must be covered", awaitCondition { overlay.isCovered(TARGET_PACKAGE) })
            awaitQuiescent(blocker)
            assertTrue("a denial must not launch the guardian screen", service.startedActivities.isEmpty())
        } finally {
            onMain { blocker.onDestroy() }
        }
    }

    private fun snapshotWithRuleName(ruleName: String) = AppRuleSnapshot(
        appRules = listOf(
            AppRule(
                id = RULE_ID,
                name = ruleName,
                weekdays = (0..6).toSet(),
                startMinute = 0,
                endMinute = 0,
                scope = AppRuleScope(includeAllApps = true),
                allowedMinutes = 0
            )
        )
    )

    private class RecordingService : BaseBlockingService() {
        val startedActivities = CopyOnWriteArrayList<Intent>()

        fun attach(context: Context) {
            attachBaseContext(context)
        }

        override fun startActivity(intent: Intent) {
            startedActivities += intent
        }
    }

    private class EmptySessionRepository : CurrentUseDaySessionRepository {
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

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply {
            isAccessible = true
            set(target, value)
        }
        if (target is AppRuleBlocker && name == "sessionRepository") {
            val service = target.javaClass.getDeclaredField("service").apply {
                isAccessible = true
            }.get(target) as BaseBlockingService
            target.javaClass.getDeclaredField("usageResetRepository").apply {
                isAccessible = true
                set(target, RoomUsageResetRepository(AppDatabase.getInstance(service)))
            }
        }
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(10L)
        }
        return condition()
    }

    private companion object {
        const val TARGET_PACKAGE = "com.example.coherent"
        const val RULE_ID = "denial"
    }
}
