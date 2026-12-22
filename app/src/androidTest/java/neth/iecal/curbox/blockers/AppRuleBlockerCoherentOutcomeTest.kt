package neth.iecal.curbox.blockers

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleScope
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class AppRuleBlockerCoherentOutcomeTest {
    /**
     * The name a person reads on the guardian screen comes from the snapshot the worker
     * evaluated. A newer snapshot becomes visible before the worker publishes, and its name must
     * not reach the screen. Setup is real, so the cover opens the guardian screen the way
     * production does after Home.
     */
    @Test
    fun enforcementOutcomeUsesRuleDetailsFromTheEvaluatedSnapshot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = RecordingService().also {
            it.attach(context)
            it.lastBackPressTimeStamp = 0L
        }
        val nowMs = System.currentTimeMillis()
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
        val windows = RecordingBlockOverlayWindows()
        val guardianScreens = CopyOnWriteArrayList<Intent>()
        val effects = object : AppRuleEffects {
            override fun pressHome() = Unit

            override fun startActivity(intent: Intent) {
                guardianScreens += intent
            }
        }
        val blocker = AppRuleBlocker(
            depsFactory = { host, depsContext ->
                DefaultAppRuleDepsFactory.create(host, depsContext).copy(
                    settingsInput = StoredSettingsInput(
                        Settings(appRuleSnapshot = snapshotWithRuleName(EVALUATED_RULE_NAME))
                    ),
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
        ).apply {
            wallClockMsProvider = { nowMs }
            elapsedRealtimeMsProvider = { SystemClock.elapsedRealtime() }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }

        try {
            onMain { blocker.setup(service) }
            awaitReady(blocker)
            // Only the coordinator is reached by reflection: it is the "newer UI snapshot" input.
            val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
            blocker.evaluationResultObserver = {
                // A newer UI snapshot becomes visible before the worker publishes the result for
                // the immutable snapshot it already evaluated.
                assertTrue(coordinator.accept(snapshotWithRuleName(LATER_RULE_NAME)))
            }

            val event = AccessibilityFrameworkTestObjects.createEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            )
            try {
                event.packageName = TARGET_PACKAGE
                onMain { blocker.doAppRuleCheck(event) }
            } finally {
                AccessibilityFrameworkTestObjects.releaseEvent(event)
            }

            assertTrue("the denied app must be covered", awaitCondition { windows.isCovered(TARGET_PACKAGE) })
            assertTrue("the guardian screen must open after the cover", awaitCondition {
                guardianScreens.isNotEmpty()
            })
            val screen = guardianScreens.first()
            assertEquals(GuardianApprovalActivity::class.java.name, screen.component?.className)
            val denials = Gson().fromJson(
                screen.getStringExtra(GuardianApprovalActivity.EXTRA_DENIALS),
                Array<AppRuleGuardianDenial>::class.java
            ).toList()
            assertEquals(listOf(RULE_ID), denials.map { it.ruleId })
            assertEquals(listOf(EVALUATED_RULE_NAME), denials.map { it.ruleName })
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

    // The guardian screen opens after a fixed delay, so the wait must outlast it.
    private fun awaitCondition(condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(10L)
        }
        return condition()
    }

    private companion object {
        const val TARGET_PACKAGE = "com.example.coherent"
        const val RULE_ID = "denial"
        const val EVALUATED_RULE_NAME = "Enforced rule name"
        const val LATER_RULE_NAME = "Later rule name"
    }
}
