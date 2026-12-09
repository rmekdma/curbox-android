package neth.iecal.curbox.blockers

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.GuardianApprovalCoordinator
import neth.iecal.curbox.domain.apprules.GuardianApprovalEvaluationStatus
import neth.iecal.curbox.domain.apprules.GuardianApprovalPolicyFingerprint
import neth.iecal.curbox.domain.apprules.LifecycleGeneration
import neth.iecal.curbox.domain.apprules.RecoveryOnlyStop
import neth.iecal.curbox.domain.apprules.SerializedDecisionWorker
import neth.iecal.curbox.domain.apprules.StopReason
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.DataStoreManager
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** End-to-end host coverage for the guardian evaluation worker and result handler. */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerGuardianWorkerIntegrationTest {
    @Test
    fun fixtureRestoresSettingsWhenSetupFailsAfterSeeding() {
        val dataStore = DataStoreManager(InstrumentationContext.context)
        val originalSettings = runBlocking { dataStore.settings.first() }
        val injectedFailure = IllegalStateException("Injected guardian fixture setup failure")
        val observedSeededSettings = AtomicBoolean(false)

        val setupFailure = runCatching {
            createConfirmationHostFixture(includeRemainingRule = false) { _ ->
                val currentSettings = runBlocking { dataStore.settings.first() }
                assertEquals(
                    listOf(GUARDIAN_WORKER_TARGET_PACKAGE),
                    currentSettings.appRuleSnapshot.appGroups.single().selectedPackages
                )
                assertEquals(
                    "guardian-target-allowance",
                    currentSettings.appRuleOverrideState.grants.single().ruleId
                )
                observedSeededSettings.set(true)
                throw injectedFailure
            }
        }.exceptionOrNull()

        assertSame(injectedFailure, setupFailure)
        assertTrue(
            "the fixture must seed settings before the injected setup failure",
            observedSeededSettings.get()
        )
        val restoredSettings = runBlocking { dataStore.settings.first() }
        assertEquals(originalSettings.appRuleSnapshot, restoredSettings.appRuleSnapshot)
        assertEquals(originalSettings.appRuleOverrideState, restoredSettings.appRuleOverrideState)
    }

    @Test
    fun actualGuardianWorkerSendsAllowedOfferForAcceptedRequest() {
        val fixture = createConfirmationHostFixture(includeRemainingRule = false)
        fixture.use {
            val gateArmed = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
            }
            val gateReached = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
            }
            val resultSent = fixture.service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                    GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
            }

            fixture.armOutcomeGate()
            val armed = gateArmed.awaitBroadcast("worker outcome gate arm")
            assertTrue(armed.getBooleanExtra("guardian_test_gate_accepted", false))
            val submittedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
            fixture.openScreenAndSubmitCheck()

            val reached = gateReached.awaitBroadcast("worker outcome gate reach")
            val reachedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
            assertTrue(reached.getBooleanExtra("guardian_test_gate_accepted", false))
            assertEquals(
                fixture.operationId,
                reached.getStringExtra(AppRuleBlocker.EXTRA_TEST_OPERATION_ID)
            )
            assertEquals(
                fixture.checkId,
                reached.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID)
            )
            assertTrue(
                "the actual serialized worker did not publish this guardian evaluation",
                fixture.workerOutcomePublished.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            )

            fixture.releaseOutcomeGate()
            val result = resultSent.awaitBroadcast("ALLOWED confirmation result")
            assertEquals(
                fixture.screenRequestId,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
            )
            assertEquals(
                fixture.operationId,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
            )
            assertEquals(fixture.checkId, result.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID))
            assertEquals(
                fixture.serviceConnectionId,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
            )
            assertEquals(fixture.context.packageName, result.`package`)
            assertTrue(
                "the result must carry the runtime revision the evaluation was accepted at",
                result.hasExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION)
            )
            // The fixture pins the wall clock to the instant it granted the allowance.
            val seededWallClockMs = (fixture.receipt as GuardianApprovalWorkReceipt.Grant).grant.grantedAtMs
            assertEquals(
                seededWallClockMs,
                result.getLongExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS, -1L)
            )
            val capturedAtElapsedMs = result.getLongExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                -1L
            )
            assertTrue(
                "the evaluation is captured between the submit and the worker gate " +
                    "($submittedAtElapsedMs <= $capturedAtElapsedMs <= $reachedAtElapsedMs)",
                capturedAtElapsedMs in submittedAtElapsedMs..reachedAtElapsedMs
            )
            assertEquals(
                ZoneId.systemDefault().id,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID)
            )
            assertTrue(
                "the evaluation must stay valid after the instant it was captured",
                result.getLongExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS, -1L) >
                    seededWallClockMs
            )
            assertEquals(
                GuardianApprovalPolicyFingerprint.forSettings(fixture.seededSettings),
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT)
            )
            // The user has ten seconds from the moment Curbox accepted the check. The bounds are
            // the clock reads around the submit and the worker gate, so a missing or doubled
            // timeout falls outside them.
            val deadlineElapsedMs = result.getLongExtra(
                GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                -1L
            )
            assertTrue(
                "the allowed result must expire 10_000 ms after the check was accepted " +
                    "(${submittedAtElapsedMs + 10_000L} <= $deadlineElapsedMs <= ${reachedAtElapsedMs + 10_000L})",
                deadlineElapsedMs in (submittedAtElapsedMs + 10_000L)..(reachedAtElapsedMs + 10_000L)
            )
            assertTrue(
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID)
                    .orEmpty().isNotBlank()
            )
            assertEquals(
                "[]",
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS)
            )
            assertEquals(
                "reflected",
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATE)
            )
            assertEquals(
                "the result is addressed to Curbox while the accepted worker request identifies the target",
                fixture.context.packageName,
                result.`package`
            )
            assertEquals(
                "the result schema does not add a target-package extra",
                null,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE)
            )
        }
    }

    @Test
    fun guardianRefreshRepublishesTheAppliedSettingsNotTheStoreRead() {
        // The gate's own read of the store comes back without the remaining rule, so it never
        // matches what the blocker applied. A refresh broadcast makes the held first result
        // stale. The trigger that starts the check is the guardian refresh under test. If it
        // applied the read value, the results would match and ALLOWED would be sent. It
        // republishes the applied settings only, so the check never matches and ends by timeout,
        // which keeps the target app closed. Only the collector can deliver a change.
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = true,
            wrapSettingsInput = { real ->
                object : AppRuleSettingsInput by real {
                    override suspend fun readCurrent(): Settings {
                        val stored = real.readCurrent()
                        return stored.copy(
                            appRuleSnapshot = stored.appRuleSnapshot.copy(
                                appRules = stored.appRuleSnapshot.appRules
                                    .filter { it.id != "guardian-remaining-denial" }
                            ).normalized()
                        )
                    }
                }
            }
        )
        fixture.use {
            fun result(status: String) = fixture.service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) == status
            }
            val allowed = result(GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED)
            val remaining = result(GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING)
            val timeout = result(GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT)
            val gateReached = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
            }
            val originalObserver = fixture.blocker.decisionOutcomeSinkObserver
            val guardianOutcomes = AtomicInteger(0)
            val secondOutcomePublished = CountDownLatch(1)
            fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
                originalObserver?.invoke(outcome)
                if (outcome is DecisionOutcome.GuardianApprovalEvaluationReady &&
                    outcome.request.operationId == fixture.operationId &&
                    guardianOutcomes.incrementAndGet() == 2
                ) {
                    secondOutcomePublished.countDown()
                }
            }

            assertTrue(fixture.armOutcomeGate())
            fixture.openScreenAndSubmitCheck()
            gateReached.awaitBroadcast("first result held at the handler gate")
            fixture.context.sendBroadcast(
                android.content.Intent(AppRuleBlocker.INTENT_ACTION_REFRESH_APP_RULES)
                    .setPackage(fixture.context.packageName)
            )
            assertTrue(
                "the refresh broadcast must publish a newer revision and a second evaluation",
                secondOutcomePublished.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            )
            fixture.releaseOutcomeGate()
            timeout.awaitBroadcast("TIMEOUT of a check that never matches", timeoutMs = 30_000L)
            awaitQuiescent(fixture.blocker)

            assertFalse("a store read the blocker did not apply must not open the app", allowed.isSatisfied)
            assertFalse("the check never matched, so it has no denial rows", remaining.isSatisfied)
        }
    }

    @Test
    fun settingsMismatchAloneAddsNoPublicationOrEvaluationAfterTheFirstResultUntilTimeout() {
        // A trigger cannot change the applied settings, so answering a mismatch with one loops:
        // each trigger queues an evaluation that finds the same mismatch.
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = true,
            wrapSettingsInput = ::withoutRemainingRuleRead
        )
        fixture.use {
            val timeout = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT)
            val failed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED)
            val allowed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED)
            val observation = GuardianObservation(fixture)
            val firstResultHandled = CountDownLatch(1)
            fixture.blocker.guardianOutcomeHandlerFinishedObserverForTest = { identity ->
                if (identity.checkId == fixture.checkId) firstResultHandled.countDown()
            }

            fixture.openScreenAndSubmitCheck()
            assertTrue(
                "the first evaluation result must be handled",
                firstResultHandled.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            )
            val publicationsAtFirstResult = observation.publications.get()
            val outcomesAtFirstResult = observation.outcomes.get()
            timeout.awaitBroadcast("TIMEOUT of a check that never matches", timeoutMs = 30_000L)

            assertEquals(
                "a settings mismatch must not publish again before the timeout",
                publicationsAtFirstResult,
                observation.publications.get()
            )
            assertEquals(
                "a settings mismatch must not queue another evaluation before the timeout",
                outcomesAtFirstResult,
                observation.outcomes.get()
            )
            assertFalse("a mismatch is not a failure", failed.isSatisfied)
            assertFalse("a mismatch must not open the app", allowed.isSatisfied)
        }
    }

    @Test
    fun staleResultsOnTheSameWorkerAddNoPublicationAndTheCheckEndsByTimeout() {
        // N refresh broadcasts leave N stale results held at the handler. The publication that
        // made each stale already queued its own evaluation, so evaluations stay at N + 1 and
        // releasing the stale results adds no publication.
        val refreshes = 2
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = true,
            wrapSettingsInput = ::withoutRemainingRuleRead
        )
        fixture.use {
            val timeout = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT)
            val failed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED)
            val allowed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED)
            awaitQuiescent(fixture.blocker)
            val observation = GuardianObservation(fixture)

            assertTrue(fixture.armOutcomeGate())
            fixture.openScreenAndSubmitCheck()
            awaitCount("held results", 1) { guardianGateReachedCount(fixture) }
            repeat(refreshes) { index ->
                sendRefresh(fixture)
                awaitCount("evaluation results", index + 2) { observation.outcomes.get() }
                awaitQuiescent(fixture.blocker)
                awaitCount("held results", index + 2) { guardianGateReachedCount(fixture) }
            }
            assertEquals(
                "one publication for the check start and one per refresh",
                refreshes + 1,
                observation.publications.get()
            )
            assertEquals("evaluations stay at N + 1", refreshes + 1, observation.outcomes.get())

            fixture.releaseOutcomeGate()
            timeout.awaitBroadcast("TIMEOUT of a check that never matches", timeoutMs = 30_000L)

            assertEquals(
                "releasing stale results must not publish",
                refreshes + 1,
                observation.publications.get()
            )
            assertEquals(
                "releasing stale results must not queue an evaluation",
                refreshes + 1,
                observation.outcomes.get()
            )
            assertFalse("a stale result is not a failure", failed.isSatisfied)
            assertFalse("a store read the blocker did not apply must not open the app", allowed.isSatisfied)
            awaitQuiescent(fixture.blocker)
        }
    }

    @Test
    fun aSettingsValueFromTheCollectorEndsAMismatchedCheckBeforeTheTimeout() {
        // The first result is held. The collector then applies the value the gate reads, which
        // supersedes it, and the new evaluation matches. The check ends with ALLOWED and no
        // publication beyond the collector's own.
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = true,
            wrapSettingsInput = ::withoutRemainingRuleRead
        )
        fixture.use {
            val allowed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED)
            val timeout = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT)
            val failed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED)
            awaitQuiescent(fixture.blocker)
            val observation = GuardianObservation(fixture)

            assertTrue(fixture.armOutcomeGate())
            fixture.openScreenAndSubmitCheck()
            awaitCount("held results", 1) { guardianGateReachedCount(fixture) }
            updateGuardianHostTestSettings(fixture.context) { current ->
                current.copy(
                    appRuleSnapshot = current.appRuleSnapshot.copy(
                        appRules = current.appRuleSnapshot.appRules
                            .filter { it.id != "guardian-remaining-denial" }
                    ).normalized()
                )
            }
            awaitCount("evaluation results", 2) { observation.outcomes.get() }
            awaitQuiescent(fixture.blocker)
            awaitCount("held results", 2) { guardianGateReachedCount(fixture) }
            val publicationsBeforeRelease = observation.publications.get()

            fixture.releaseOutcomeGate()
            allowed.awaitBroadcast("ALLOWED once the collector value matched the read")
            awaitQuiescent(fixture.blocker)

            assertFalse("the check must end before its timeout", timeout.isSatisfied)
            assertFalse("a superseded result is not a failure", failed.isSatisfied)
            assertEquals(
                "releasing the held results must not publish",
                publicationsBeforeRelease,
                observation.publications.get()
            )
        }
    }

    @Test
    fun aResultFromAReplacedWorkerTriggersExactlyOncePerCheckEvenWhenItsRevisionIsAlsoStale() {
        // A is held. The worker is then stopped and a refresh replaces it (B), and a plain
        // refresh follows (C). A's worker was replaced, so it is the one result that needs a
        // trigger, and its stale revision must not hide that. B is on the live worker with an
        // older revision, so it needs none.
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = true,
            wrapSettingsInput = ::withoutRemainingRuleRead
        )
        fixture.use {
            val timeout = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT)
            val failed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED)
            awaitQuiescent(fixture.blocker)
            val observation = GuardianObservation(fixture)

            assertTrue(fixture.armOutcomeGate())
            fixture.openScreenAndSubmitCheck()
            awaitCount("held results", 1) { guardianGateReachedCount(fixture) }
            stopWorker(fixture.blocker)
            sendRefresh(fixture)
            awaitCount("evaluation results", 2) { observation.outcomes.get() }
            awaitQuiescent(fixture.blocker)
            awaitCount("held results", 2) { guardianGateReachedCount(fixture) }
            sendRefresh(fixture)
            awaitCount("evaluation results", 3) { observation.outcomes.get() }
            awaitQuiescent(fixture.blocker)
            awaitCount("held results", 3) { guardianGateReachedCount(fixture) }
            val publicationsBeforeRelease = observation.publications.get()
            val outcomesBeforeRelease = observation.outcomes.get()

            fixture.releaseOutcomeGate()
            timeout.awaitBroadcast("TIMEOUT of a check that never matches", timeoutMs = 30_000L)

            assertEquals(
                "only the replaced worker's result publishes, once",
                publicationsBeforeRelease + 1,
                observation.publications.get()
            )
            assertEquals(
                "that publication queues exactly one evaluation",
                outcomesBeforeRelease + 1,
                observation.outcomes.get()
            )
            assertFalse("a replaced worker is not a failure", failed.isSatisfied)
            awaitQuiescent(fixture.blocker)
        }
    }

    @Test
    fun aPublicationAfterTheLaunchPermitSupersedesTheCheckWithoutFailingIt() {
        // The first result passes the gates and holds a launch permit. The settings change then
        // arrives while the handler reads the foreground window, after the permit and before the
        // last gate. That gate sees an older revision and ends the handler quietly: the
        // publication that raised the revision already queued a new evaluation. Failing the
        // check there would end a check that the new evaluation can still allow. The new result
        // is held so that a FAILED from the first handler cannot be hidden by an earlier ALLOWED.
        val foregroundRead = AtomicReference<(() -> Unit)?>(null)
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = false,
            onForegroundRead = { foregroundRead.get()?.invoke() }
        )
        fixture.use {
            val allowed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED)
            val failed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED)
            val timeout = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT)
            awaitQuiescent(fixture.blocker)
            val observation = GuardianObservation(fixture)
            val handled = AtomicInteger(0)
            fixture.blocker.guardianOutcomeHandlerFinishedObserverForTest = { identity ->
                if (identity.checkId == fixture.checkId) handled.incrementAndGet()
            }
            val secondGateId = "${fixture.gateId}-second"
            val secondGateReached = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == secondGateId
            }

            assertTrue(fixture.armOutcomeGate())
            fixture.openScreenAndSubmitCheck()
            awaitCount("held results", 1) { guardianGateReachedCount(fixture) }
            val permitsBefore = fixture.externalEffectSnapshot().pendingPermits
            val publicationsBefore = observation.publications.get()
            val fired = AtomicBoolean(false)
            val hookError = AtomicReference<Throwable?>(null)
            foregroundRead.set {
                // Only a read made while the handler holds its permit is the one to use.
                val holdsPermit =
                    (fixture.externalEffectSnapshot().pendingPermits - permitsBefore).isNotEmpty()
                if (holdsPermit && fired.compareAndSet(false, true)) {
                    try {
                        check(fixture.armOutcomeGate(secondGateId)) { "second gate was refused" }
                        updateGuardianHostTestSettings(fixture.context) { current ->
                            current.copy(
                                appRuleSnapshot = current.appRuleSnapshot.copy(
                                    appGroups = current.appRuleSnapshot.appGroups + AppRuleAppGroup(
                                        id = "guardian-unrelated-group",
                                        name = "Unrelated group",
                                        selectedPackages = listOf("com.example.unrelated")
                                    )
                                ).normalized()
                            )
                        }
                        awaitCount("publications", publicationsBefore + 1) {
                            observation.publications.get()
                        }
                    } catch (error: Throwable) {
                        hookError.set(error)
                    }
                }
            }
            fixture.releaseOutcomeGate()
            awaitCount("finished handlers", 1) { handled.get() }

            assertNull("the foreground read hook failed", hookError.get())
            assertTrue("the hook must run while the handler holds its permit", fired.get())
            assertFalse("a superseded result must not fail the check", failed.isSatisfied)
            assertFalse("the first handler must not offer the app", allowed.isSatisfied)
            secondGateReached.awaitBroadcast("the new evaluation held at its gate")
            assertEquals("one result before the change and one after it", 2, observation.outcomes.get())

            fixture.releaseOutcomeGate(secondGateId)
            allowed.awaitBroadcast("ALLOWED from the new evaluation")
            awaitQuiescent(fixture.blocker)

            assertFalse("the check must not time out", timeout.isSatisfied)
            assertFalse("the check must not fail", failed.isSatisfied)
            assertEquals(
                "only the new evaluation offers the app",
                1,
                fixture.confirmationResults().count {
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                        GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                }
            )
        }
    }

    @Test
    fun aWorkerReplacedBeforeTheLaunchPermitGetsExactlyOneTriggerEvaluation() =
        assertWorkerReplacementTriggersOnce(replaceWhileHoldingPermit = false)

    @Test
    fun aWorkerReplacedAfterTheLaunchPermitGetsExactlyOneTriggerEvaluation() =
        assertWorkerReplacementTriggersOnce(replaceWhileHoldingPermit = true)

    private fun assertWorkerReplacementTriggersOnce(replaceWhileHoldingPermit: Boolean) {
        // The first result is held. When the handler then reads the foreground window, before it
        // reserves a permit or while it holds one, the worker is replaced and a refresh queues the
        // replacement's own evaluation, which is held. The reserve gate or the last gate finds a
        // replaced worker. Only a trigger
        // can queue another evaluation, so exactly one more must arrive before the held one is
        // released. Releasing the held one would otherwise offer the app by itself and hide a
        // missing trigger. The test gate holds every later result of the same check until it is
        // released, so the trigger's result is counted at the worker and offered only after the
        // release.
        val foregroundRead = AtomicReference<(() -> Unit)?>(null)
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = false,
            onForegroundRead = { foregroundRead.get()?.invoke() }
        )
        fixture.use {
            val allowed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED)
            val failed = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED)
            val timeout = confirmationResult(fixture, GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT)
            awaitQuiescent(fixture.blocker)
            val observation = GuardianObservation(fixture)
            val replacementGateId = "${fixture.gateId}-replacement"
            fun replacementResultsHeld() = fixture.service.sentBroadcasts.count {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == replacementGateId
            }

            assertTrue(fixture.armOutcomeGate())
            fixture.openScreenAndSubmitCheck()
            awaitCount("held results", 1) { guardianGateReachedCount(fixture) }
            val permitsBefore = fixture.externalEffectSnapshot().pendingPermits
            val publicationsBefore = observation.publications.get()
            val fired = AtomicBoolean(false)
            val hookError = AtomicReference<Throwable?>(null)
            foregroundRead.set {
                // The handler reads once before it reserves a permit and once while it holds it.
                val holdsPermit =
                    (fixture.externalEffectSnapshot().pendingPermits - permitsBefore).isNotEmpty()
                if (holdsPermit == replaceWhileHoldingPermit && fired.compareAndSet(false, true)) {
                    try {
                        check(fixture.armOutcomeGate(replacementGateId)) { "replacement gate was refused" }
                        stopWorker(fixture.blocker)
                        sendRefresh(fixture)
                        awaitCount("held replacement results", 1) { replacementResultsHeld() }
                    } catch (error: Throwable) {
                        hookError.set(error)
                    }
                }
            }
            fixture.releaseOutcomeGate()
            awaitCount("evaluation results", 3) { observation.outcomes.get() }

            assertNull("the foreground read hook failed", hookError.get())
            assertTrue("the hook must run at the chosen foreground read", fired.get())
            assertEquals(
                "the refresh and the trigger publish once each",
                publicationsBefore + 2,
                observation.publications.get()
            )
            fixture.releaseOutcomeGate(replacementGateId)
            allowed.awaitBroadcast("ALLOWED from the trigger's evaluation")
            awaitQuiescent(fixture.blocker)

            assertEquals(
                "only the trigger's evaluation offers the app",
                1,
                fixture.confirmationResults().count {
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                        GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                }
            )
            assertEquals(
                "the held result adds no evaluation",
                3,
                observation.outcomes.get()
            )
            assertFalse("a replaced worker is not a failure", failed.isSatisfied)
            assertFalse("the check must not time out", timeout.isSatisfied)
        }
    }

    /** The gate's read of the store, without the remaining rule the blocker applied. */
    private fun withoutRemainingRuleRead(real: AppRuleSettingsInput): AppRuleSettingsInput =
        object : AppRuleSettingsInput by real {
            override suspend fun readCurrent(): Settings {
                val stored = real.readCurrent()
                return stored.copy(
                    appRuleSnapshot = stored.appRuleSnapshot.copy(
                        appRules = stored.appRuleSnapshot.appRules
                            .filter { it.id != "guardian-remaining-denial" }
                    ).normalized()
                )
            }
        }

    /** Counts runtime publications and guardian evaluation results of the fixture's operation. */
    private class GuardianObservation(fixture: ConfirmationHostFixture) {
        val publications = AtomicInteger(0)
        val outcomes = AtomicInteger(0)

        init {
            val originalObserver = fixture.blocker.decisionOutcomeSinkObserver
            fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
                originalObserver?.invoke(outcome)
                if (outcome is DecisionOutcome.GuardianApprovalEvaluationReady &&
                    outcome.request.operationId == fixture.operationId
                ) {
                    outcomes.incrementAndGet()
                }
            }
            fixture.blocker.runtimePublicationBeforeWorkerHandoff = { publications.incrementAndGet() }
        }
    }

    private fun confirmationResult(fixture: ConfirmationHostFixture, status: String) =
        fixture.service.expectBroadcast {
            it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) == status
        }

    private fun guardianGateReachedCount(fixture: ConfirmationHostFixture): Int =
        fixture.service.sentBroadcasts.count {
            it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
        }

    private fun sendRefresh(fixture: ConfirmationHostFixture) {
        fixture.context.sendBroadcast(
            android.content.Intent(AppRuleBlocker.INTENT_ACTION_REFRESH_APP_RULES)
                .setPackage(fixture.context.packageName)
        )
    }

    private fun awaitCount(description: String, expected: Int, actual: () -> Int) {
        val deadline = android.os.SystemClock.elapsedRealtime() + GUARDIAN_WORKER_TEST_TIMEOUT_MS
        while (actual() < expected && android.os.SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(10L)
        }
        assertEquals("expected $expected $description", expected, actual())
    }

    private fun stopWorker(blocker: AppRuleBlocker) {
        val generation = (getField(blocker, "lifecycleGeneration") as AtomicLong)
            .get()
            .coerceAtLeast(1L)
        (getField(blocker, "decisionWorker") as SerializedDecisionWorker).stop(
            RecoveryOnlyStop(
                requestedAtElapsedMs = android.os.SystemClock.elapsedRealtime(),
                reason = StopReason.REPLACEMENT,
                lifecycleGeneration = LifecycleGeneration(generation)
            )
        )
    }

    @Test
    fun actualGuardianWorkerSendsRemainingRowsFromItsEvaluation() {
        val fixture = createConfirmationHostFixture(includeRemainingRule = true)
        fixture.use {
            val gateArmed = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
            }
            val gateReached = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
            }
            val resultSent = fixture.service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                    GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING
            }

            fixture.armOutcomeGate()
            assertTrue(
                gateArmed.awaitBroadcast("worker outcome gate arm")
                    .getBooleanExtra("guardian_test_gate_accepted", false)
            )
            fixture.openScreenAndSubmitCheck()
            val reached = gateReached.awaitBroadcast("worker outcome gate reach")
            assertTrue(reached.getBooleanExtra("guardian_test_gate_accepted", false))
            assertEquals(
                fixture.operationId,
                reached.getStringExtra(AppRuleBlocker.EXTRA_TEST_OPERATION_ID)
            )
            assertEquals(
                fixture.checkId,
                reached.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID)
            )
            assertTrue(
                "the actual serialized worker did not publish this guardian evaluation",
                fixture.workerOutcomePublished.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            )


            fixture.releaseOutcomeGate()
            val result = resultSent.awaitBroadcast("REMAINING confirmation result")
            assertEquals(
                fixture.screenRequestId,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
            )
            assertEquals(
                fixture.operationId,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
            )
            assertEquals(fixture.checkId, result.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID))
            assertEquals(
                fixture.serviceConnectionId,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
            )
            assertEquals(fixture.context.packageName, result.`package`)
            assertEquals(
                GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING,
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS)
            )
            assertEquals(
                "reflected",
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATE)
            )

            val rows = Gson().fromJson(
                result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS),
                Array<neth.iecal.curbox.data.models.AppRuleGuardianDenial>::class.java
            ).toList()
            // The fixture's only denying rule is "Remaining target rule": a whole-day rule with no
            // allowance and no condition. The grant lifts the other fixture rule.
            val row = rows.single()
            assertEquals("guardian-remaining-denial", row.ruleId)
            assertEquals("Remaining target rule", row.ruleName)
            assertEquals(
                "Condition off. Earned 0 minutes. Direct 0 minutes. Remaining 0 minutes.",
                row.reason
            )
            assertEquals(emptyList<Any>(), row.conditionProgresses)
            assertTrue("a rule with no allowance is exhausted", row.isAllowanceExhausted)
            assertEquals(0L, row.totalAllowedMinutes)
        }
    }

    @Test
    fun expiredDeniedOutcomeIsReevaluatedBeforeCurrentDenialsAreDelivered() {
        val scriptedWallClockMs = AtomicLong()
        val scriptedElapsedRealtimeMs = AtomicLong(android.os.SystemClock.elapsedRealtime())
        val targetId = "guardian-expiring-schedule-denial"
        val dataStore = DataStoreManager(InstrumentationContext.context)
        val zone = ZoneId.systemDefault()
        val originalSettings = runBlocking { dataStore.settings.first() }
        val actualWallClockMs = System.currentTimeMillis()
        val useDayCalculator = ConfigurableUseDayCalculator(
            zone,
            originalSettings.useDayResetTime
        )
        val currentUseDayId = useDayCalculator.idAt(actualWallClockMs)
        // Keep the scripted boundary in the setup-time use day, two hours after its reset.
        val seededWallClockMs = useDayCalculator.windowFor(currentUseDayId).first +
            TimeUnit.HOURS.toMillis(2L)
        val expectedScheduleBoundaryWallMs = AtomicLong()
        val fixture = createConfirmationHostFixture(
            includeRemainingRule = true,
            seededWallClockMs = seededWallClockMs,
            // Exceed any target usage that can accumulate within this use day.
            fixtureGrantMillis = TimeUnit.DAYS.toMillis(2L)
        ) { blocker ->
            val initialWallClockMs = blocker.wallClockMsProvider()
            scriptedWallClockMs.set(initialWallClockMs)
            val localNow = Instant.ofEpochMilli(initialWallClockMs).atZone(zone)
            val startMinute = localNow.hour * 60
            val endMinute = startMinute + 60
            val expiringRule = AppRule(
                id = targetId,
                name = "Expiring target rule",
                weekdays = (0..6).toSet(),
                scope = AppRuleScope.forGroup("guardian-target"),
                timeRanges = listOf(
                    AppRuleTimeRange(
                        startMinute = startMinute,
                        endMinute = endMinute
                    )
                ),
                allowedMinutes = 0
            )
            expectedScheduleBoundaryWallMs.set(
                LocalDateTime.of(localNow.toLocalDate(), LocalTime.MIDNIGHT)
                    .plusMinutes(endMinute.toLong())
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
            )
            blocker.wallClockMsProvider = { scriptedWallClockMs.get() }
            blocker.elapsedRealtimeMsProvider = { scriptedElapsedRealtimeMs.get() }
            updateGuardianHostTestSettings(InstrumentationContext.context) { current ->
                current.copy(
                    appRuleSnapshot = current.appRuleSnapshot.copy(
                        appRules = current.appRuleSnapshot.appRules + expiringRule
                    ).normalized()
                )
            }
        }
        val originalOutcomeObserver = fixture.blocker.decisionOutcomeSinkObserver
        val guardianOutcomeCount = AtomicInteger(0)
        val secondGuardianOutcomePublished = CountDownLatch(1)
        fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
            originalOutcomeObserver?.invoke(outcome)
            if (outcome is DecisionOutcome.GuardianApprovalEvaluationReady &&
                outcome.request.operationId == fixture.operationId &&
                guardianOutcomeCount.incrementAndGet() == 2
            ) {
                secondGuardianOutcomePublished.countDown()
            }
        }
        fixture.use {
            try {
                val gateArmed = fixture.service.expectBroadcast {
                    it.action == AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE &&
                        it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
                }
                val gateReached = fixture.service.expectBroadcast {
                    it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                        it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
                }
                val currentResultSent = fixture.service.expectBroadcast {
                    it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                        it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                        it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                        GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING
                }

                assertTrue("the worker outcome gate must arm", fixture.armOutcomeGate())
                assertTrue(
                    gateArmed.awaitBroadcast("worker outcome gate arm")
                        .getBooleanExtra("guardian_test_gate_accepted", false)
                )
                fixture.openScreenAndSubmitCheck()
                assertTrue(
                    gateReached.awaitBroadcast("completed denial at the production handler gate")
                        .getBooleanExtra("guardian_test_gate_accepted", false)
                )

                // Wait until the first evaluation is held at the gate before the clock jumps past the
                // schedule end. Its content is not asserted: only what Curbox sends is.
                fixture.awaitWorkerOutcome(fixture.checkId)
                val advancedWallClockMs = expectedScheduleBoundaryWallMs.get() + 1L
                val elapsedAdvanceMs = advancedWallClockMs - scriptedWallClockMs.get()
                scriptedWallClockMs.set(advancedWallClockMs)
                scriptedElapsedRealtimeMs.set(scriptedElapsedRealtimeMs.get() + elapsedAdvanceMs)

                fixture.releaseOutcomeGate()
                assertTrue(
                    "the stale denial handler must cause a second real worker evaluation",
                    secondGuardianOutcomePublished.await(
                        GUARDIAN_WORKER_TEST_TIMEOUT_MS,
                        TimeUnit.MILLISECONDS
                    )
                )
                val deliveredResult = currentResultSent.awaitBroadcast("current REMAINING result")
                assertEquals(fixture.operationId, deliveredResult.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID))
                val denialRows = Gson().fromJson(
                    deliveredResult.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS),
                    Array<neth.iecal.curbox.data.models.AppRuleGuardianDenial>::class.java
                ).toList()
                assertEquals(listOf("guardian-remaining-denial"), denialRows.map { it.ruleId })
                assertEquals(listOf("Remaining target rule"), denialRows.map { it.ruleName })
                awaitQuiescent(fixture.blocker)
                assertEquals(
                    "only the reevaluated denial may be broadcast",
                    1,
                    fixture.confirmationResults().size
                )

                val storedSettings = runBlocking { dataStore.settings.first() }
                assertEquals(
                    "reevaluation must reuse the stored grant receipt without applying its effect again",
                    fixture.seededSettings.appRuleOverrideState.grants,
                    storedSettings.appRuleOverrideState.grants
                )
            } finally {
                fixture.blocker.decisionOutcomeSinkObserver = originalOutcomeObserver
            }
        }
    }

    @Test
    fun failedAllowedSendCleansPermitBeforeFailedAndAcceptsNextCheck() {
        val fixture = createConfirmationHostFixture(includeRemainingRule = false)
        fixture.use {
            val gateArmed = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
            }
            val gateReached = fixture.service.expectBroadcast {
                it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                    it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
            }
            val failedResultSent = fixture.service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                    GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED
            }
            val failedCheckCleanupObserved = CountDownLatch(1)
            val failedResultSendReturned = CountDownLatch(1)
            val permitBaseline = AtomicReference<ExternalEffectSnapshot?>()
            val allowedAttempt = AtomicReference<ExternalEffectSnapshot?>()
            val cleanupAtFailure = AtomicReference<ExternalEffectSnapshot?>()
            val retryCheckId = "guardian-host-retry-${java.util.UUID.randomUUID()}"
            val retryAllowedResult = fixture.service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == retryCheckId &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                    GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
            }
            fixture.service.sendBroadcastObserver = { intent ->
                if (intent.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    intent.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId
                ) {
                    when (intent.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS)) {
                        GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED ->
                            allowedAttempt.set(fixture.externalEffectSnapshot())
                        GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED -> {
                            cleanupAtFailure.set(fixture.externalEffectSnapshot())
                            failedCheckCleanupObserved.countDown()
                        }
                    }
                }
            }
            fixture.service.sendBroadcastCompletionObserver = { intent ->
                if (intent.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    intent.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                    intent.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                    GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED
                ) {
                    failedResultSendReturned.countDown()
                }
            }
            fixture.service.failNextConfirmationStatus =
                GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED

            fixture.armOutcomeGate()
            assertTrue(
                gateArmed.awaitBroadcast("worker outcome gate arm")
                    .getBooleanExtra("guardian_test_gate_accepted", false)
            )
            fixture.openScreenAndSubmitCheck()
            val reached = gateReached.awaitBroadcast("worker outcome gate reach")
            assertTrue(reached.getBooleanExtra("guardian_test_gate_accepted", false))
            assertEquals(fixture.operationId, reached.getStringExtra(AppRuleBlocker.EXTRA_TEST_OPERATION_ID))
            assertEquals(fixture.checkId, reached.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID))
            assertTrue(
                "the actual serialized worker did not publish this guardian evaluation",
                fixture.workerOutcomePublished.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            )
            permitBaseline.set(fixture.externalEffectSnapshot())
            val outcome = checkNotNull(fixture.workerOutcome.get())
            assertEquals(fixture.targetPackage, outcome.request.packageName)
            assertEquals(fixture.operationId, outcome.request.operationId)
            assertEquals(fixture.checkId, outcome.request.checkId)
            assertTrue(
                "the current target evaluation must allow the app",
                outcome.evaluation?.isAllowed == true
            )

            fixture.releaseOutcomeGate()
            val failedResult = failedResultSent.awaitBroadcast("FAILED after ALLOWED send failure")
            assertTrue(
                "the cleanup state was not observed at the FAILED send",
                failedCheckCleanupObserved.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            )
            assertTrue(
                "the FAILED broadcast did not return before the retry",
                failedResultSendReturned.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            )
            assertEquals(
                fixture.screenRequestId,
                failedResult.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
            )
            assertEquals(
                fixture.serviceConnectionId,
                failedResult.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
            )
            assertEquals(
                fixture.operationId,
                failedResult.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
            )
            assertEquals(
                fixture.checkId,
                failedResult.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
            )
            assertEquals(fixture.context.packageName, failedResult.`package`)
            assertEquals(
                GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED,
                failedResult.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS)
            )
            assertEquals(null, fixture.service.failNextConfirmationStatus)
            assertEquals(
                listOf(
                    GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED,
                    GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED
                ),
                fixture.service.sentBroadcasts.filter {
                    it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                        it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId
                }.map { it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) }
            )
            val baseline = checkNotNull(permitBaseline.get())
            val allowedSend = checkNotNull(allowedAttempt.get())
            val failureSnapshot = checkNotNull(cleanupAtFailure.get())
            val allowedPermit = allowedSend.pendingPermits - baseline.pendingPermits
            assertEquals("the ALLOWED handler should reserve one fresh permit", 1, allowedPermit.size)
            assertTrue(
                "the failed permit remained pending when FAILED was sent",
                allowedPermit.none { it in failureSnapshot.pendingPermits }
            )
            assertTrue(
                "FAILED must not inherit a permit created by the failed ALLOWED send",
                failureSnapshot.pendingPermits.all { it in baseline.pendingPermits }
            )
            assertTrue(
                "the failed ALLOWED call's in-flight count was not drained before FAILED",
                failureSnapshot.inFlightCallbackCount <= allowedSend.inFlightCallbackCount - 1
            )

            fixture.submitCheck(
                action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY,
                checkId = retryCheckId
            )
            val retryResult = retryAllowedResult.awaitBroadcast("follow-up ALLOWED result")
            assertEquals(
                fixture.screenRequestId,
                retryResult.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
            )
            assertEquals(
                fixture.operationId,
                retryResult.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
            )
            assertEquals(
                retryCheckId,
                retryResult.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
            )
            assertEquals(
                fixture.serviceConnectionId,
                retryResult.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
            )
            assertEquals(
                GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED,
                retryResult.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS)
            )
            assertTrue(
                "the follow-up ALLOWED result must offer the user a fresh confirmation",
                retryResult.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID)
                    .orEmpty().isNotBlank()
            )
        }
    }

    @Test
    fun recoveryAcceptedBeforeTimeoutLockRejectsStaleATimeoutAndKeepsBDeadline() {
        val fixture = createConfirmationHostFixture(includeRemainingRule = false)
        val checkA = fixture.checkId
        val checkB = "guardian-host-recovery-${java.util.UUID.randomUUID()}"
        val timeoutAReachedBeforeLock = CountDownLatch(1)
        // A's timeout waits here, before it asks for the runtime lock. The test never holds a
        // production lock itself, because the calls below need the main looper and main takes
        // that lock while it publishes worker outcomes.
        val releaseTimeoutA = CountDownLatch(1)
        val timeoutBReachedBeforeLock = CountDownLatch(1)
        val handledByCheck = ConcurrentHashMap<String, CountDownLatch>()
        val timeoutObserver: (GuardianApprovalCoordinator.CheckIdentity) -> Unit = { identity ->
            when (identity.checkId) {
                checkA -> {
                    timeoutAReachedBeforeLock.countDown()
                    releaseTimeoutA.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                checkB -> timeoutBReachedBeforeLock.countDown()
            }
        }
        val outcomeHandledObserver: (GuardianApprovalCoordinator.CheckIdentity) -> Unit = { identity ->
            handledByCheck.computeIfAbsent(identity.checkId) { CountDownLatch(1) }.countDown()
        }
        val timeoutBResult = fixture.service.expectBroadcast {
            it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == checkB &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
        }
        val gateAReached = fixture.service.expectBroadcast {
            it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
        }
        val gateBReached = fixture.service.expectBroadcast {
            it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                it.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID) == checkB
        }
        fixture.use {
            try {
                setField(fixture.blocker, "guardianTimeoutPostDelayObserverForTest", timeoutObserver)
                setField(
                    fixture.blocker,
                    "guardianOutcomeHandlerFinishedObserverForTest",
                    outcomeHandledObserver
                )
                val gateAArmed = fixture.service.expectBroadcast {
                    it.action == AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE &&
                        it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
                }
                fixture.armOutcomeGate()
                assertTrue(
                    gateAArmed.awaitBroadcast("A worker gate arm")
                        .getBooleanExtra("guardian_test_gate_accepted", false)
                )
                fixture.openScreenAndSubmitCheck()
                val reachedA = gateAReached.awaitBroadcast("A worker gate reach")
                assertTrue(reachedA.getBooleanExtra("guardian_test_gate_accepted", false))
                assertEquals(checkA, reachedA.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID))
                val outcomeA = fixture.awaitWorkerOutcome(checkA)
                assertTrue("A must remain gated before its timeout", outcomeA.evaluation?.isAllowed == true)

                val gateBId = run {
                    assertTrue(
                        "A's production delay did not reach the pre-lock boundary",
                        timeoutAReachedBeforeLock.await(30_000L, TimeUnit.MILLISECONDS)
                    )
                    assertConfirmation(
                        fixture,
                        checkA,
                        GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
                    )

                    fixture.receiveCheckSynchronously(
                        action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY,
                        checkId = checkB
                    )
                    assertConfirmation(
                        fixture,
                        checkA,
                        GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
                    )

                    fixture.receiveCheckSynchronously(
                        action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER,
                        checkId = checkB
                    )
                    assertConfirmation(
                        fixture,
                        checkB,
                        GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
                    )

                    fixture.releaseOutcomeGate(fixture.gateId)
                    val acceptedGateId = fixture.armOutcomeGateWhenAvailable("guardian-host-gate-b")
                    val replacementTimer = getField(fixture.blocker, "guardianConfirmationTimeoutJob")
                        as kotlinx.coroutines.Job
                    assertTrue("B's replacement timeout job must still be active", replacementTimer.isActive)
                    acceptedGateId
                }
                // B is current and has its own deadline. Now A's late timeout may proceed, and it
                // must find that it no longer owns the confirmation.
                releaseTimeoutA.countDown()

                val reachedB = gateBReached.awaitBroadcast("B worker gate reach")
                assertTrue(reachedB.getBooleanExtra("guardian_test_gate_accepted", false))
                assertEquals(checkB, reachedB.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID))
                assertTrue(
                    "A's stale handler did not finish after its gate was released",
                    handledByCheck.computeIfAbsent(checkA) { CountDownLatch(1) }
                        .await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                )
                val outcomeB = fixture.awaitWorkerOutcome(checkB)
                assertEquals(fixture.targetPackage, outcomeB.request.packageName)
                assertEquals(fixture.operationId, outcomeB.request.operationId)
                assertTrue(outcomeB.evaluation?.isAllowed == true)
                assertConfirmation(
                    fixture,
                    checkB,
                    GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
                )

                val timeoutResult = timeoutBResult.awaitBroadcast(
                    "B timeout at its own deadline",
                    timeoutMs = 25_000L
                )
                assertTimeoutIdentity(fixture, timeoutResult, checkB)
                assertTrue(
                    "B's timeout delay did not reach its pre-lock signal",
                    timeoutBReachedBeforeLock.await(5_000L, TimeUnit.MILLISECONDS)
                )
                fixture.releaseOutcomeGate(gateBId)
                assertTrue(
                    "B's stale handler did not finish after timeout released its gate",
                    handledByCheck.computeIfAbsent(checkB) { CountDownLatch(1) }
                        .await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                )
                assertConfirmation(
                    fixture,
                    checkB,
                    GuardianApprovalCoordinator.ConfirmationPhase.TIMED_OUT
                )
                awaitQuiescent(fixture.blocker)
                assertEquals(
                    listOf(checkB to GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT),
                    fixture.confirmationResults()
                        .map { it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) to
                            it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) }
                )
            } finally {
                releaseTimeoutA.countDown()
                setField(fixture.blocker, "guardianTimeoutPostDelayObserverForTest", null)
                setField(fixture.blocker, "guardianOutcomeHandlerFinishedObserverForTest", null)
            }
        }
    }

    @Test
    fun timedOutASendMayArriveAfterRetryBWithoutChangingItsDeadline() {
        val fixture = createConfirmationHostFixture(includeRemainingRule = false)
        val checkA = fixture.checkId
        val checkB = "guardian-host-retry-after-timeout-${java.util.UUID.randomUUID()}"
        val timeoutSendEntered = CountDownLatch(1)
        val releaseTimeoutSend = CountDownLatch(1)
        val timeoutASendCompleted = CountDownLatch(1)
        val bOutcomeAtSink = CountDownLatch(1)
        val releaseBOutcomeAtSink = CountDownLatch(1)
        val bOutcomeSinkTimedOut = AtomicBoolean(false)
        val handledByCheck = ConcurrentHashMap<String, CountDownLatch>()
        val originalOutcomeSinkObserver = fixture.blocker.decisionOutcomeSinkObserver
        val outcomeHandledObserver: (GuardianApprovalCoordinator.CheckIdentity) -> Unit = { identity ->
            handledByCheck.computeIfAbsent(identity.checkId) { CountDownLatch(1) }.countDown()
        }
        val timeoutAResult = fixture.service.expectBroadcast {
            it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == checkA &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
        }
        val timeoutBResult = fixture.service.expectBroadcast {
            it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == checkB &&
                it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
        }
        val gateAReached = fixture.service.expectBroadcast {
            it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
        }
        val gateBReached = fixture.service.expectBroadcast {
            it.action == AppRuleBlocker.INTENT_ACTION_TEST_GUARDIAN_EVALUATION_GATE_REACHED &&
                it.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID) == checkB
        }
        fixture.service.sendBroadcastObserver = { intent ->
            if (intent.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                intent.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == checkA &&
                intent.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
            ) {
                timeoutSendEntered.countDown()
                releaseTimeoutSend.await(30_000L, TimeUnit.MILLISECONDS)
            }
        }
        fixture.service.sendBroadcastCompletionObserver = { intent ->
            if (intent.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                intent.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == checkA &&
                intent.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
            ) {
                timeoutASendCompleted.countDown()
            }
        }
        fixture.use {
            try {
                setField(
                    fixture.blocker,
                    "guardianOutcomeHandlerFinishedObserverForTest",
                    outcomeHandledObserver
                )
                fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
                    originalOutcomeSinkObserver?.invoke(outcome)
                    if (outcome is DecisionOutcome.GuardianApprovalEvaluationReady &&
                        outcome.request.checkId == checkB
                    ) {
                        bOutcomeAtSink.countDown()
                        if (!releaseBOutcomeAtSink.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                            bOutcomeSinkTimedOut.set(true)
                        }
                    }
                }
                val gateAArmed = fixture.service.expectBroadcast {
                    it.action == AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE &&
                        it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == fixture.gateId
                }
                fixture.armOutcomeGate()
                assertTrue(
                    gateAArmed.awaitBroadcast("A worker gate arm")
                        .getBooleanExtra("guardian_test_gate_accepted", false)
                )
                fixture.openScreenAndSubmitCheck()
                val reachedA = gateAReached.awaitBroadcast("A worker gate reach")
                assertTrue(reachedA.getBooleanExtra("guardian_test_gate_accepted", false))
                assertEquals(checkA, reachedA.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID))
                assertTrue(fixture.awaitWorkerOutcome(checkA).evaluation?.isAllowed == true)

                assertTrue(
                    "A's timeout did not reach the recording service outside the lock",
                    timeoutSendEntered.await(30_000L, TimeUnit.MILLISECONDS)
                )
                assertTimeoutIdentity(
                    fixture,
                    timeoutAResult.awaitBroadcast("A timeout send entered"),
                    checkA
                )
                assertConfirmation(
                    fixture,
                    checkA,
                    GuardianApprovalCoordinator.ConfirmationPhase.TIMED_OUT
                )

                fixture.receiveCheckSynchronously(
                    action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY,
                    checkId = checkB
                )
                assertConfirmation(
                    fixture,
                    checkB,
                    GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
                )
                val replacementTimer = getField(fixture.blocker, "guardianConfirmationTimeoutJob")
                    as kotlinx.coroutines.Job
                assertTrue("B's retry timeout job must be active", replacementTimer.isActive)

                // A and B use the single-slot production gate. Hold B at the real outcome sink after
                // A's gate is released, then install B's gate before allowing handler dispatch.
                fixture.releaseOutcomeGate(fixture.gateId)
                assertTrue(
                    "B's actual worker did not reach the outcome sink before production handling",
                    bOutcomeAtSink.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                )
                assertTrue(
                    "A's stale worker result did not finish after B became current",
                    handledByCheck.computeIfAbsent(checkA) { CountDownLatch(1) }
                        .await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                )
                assertEquals(
                    GuardianApprovalEvaluationStatus.COMPLETED,
                    fixture.awaitWorkerOutcome(checkB).status
                )
                assertTrue(fixture.awaitWorkerOutcome(checkB).evaluation?.isAllowed == true)
                assertConfirmation(
                    fixture,
                    checkB,
                    GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
                )

                val gateBId = fixture.armOutcomeGateWhenAvailable("guardian-host-gate-after-timeout")
                releaseBOutcomeAtSink.countDown()
                assertFalse("B outcome sink synchronization must release promptly", bOutcomeSinkTimedOut.get())

                val reachedB = gateBReached.awaitBroadcast("B worker gate reach")
                assertTrue(reachedB.getBooleanExtra("guardian_test_gate_accepted", false))
                assertEquals(checkB, reachedB.getStringExtra(AppRuleBlocker.EXTRA_TEST_CHECK_ID))

                releaseTimeoutSend.countDown()
                assertTrue(
                    "A's delayed timeout send did not complete after B became current",
                    timeoutASendCompleted.await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                )
                val lateTimeoutA = fixture.confirmationResults().single {
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == checkA &&
                        it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                        GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
                }
                assertTimeoutIdentity(fixture, lateTimeoutA, checkA)
                assertConfirmation(
                    fixture,
                    checkB,
                    GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
                )

                assertEquals(fixture.operationId, fixture.awaitWorkerOutcome(checkB).request.operationId)
                val timeoutResult = timeoutBResult.awaitBroadcast(
                    "B timeout after late A delivery",
                    timeoutMs = 25_000L
                )
                assertTimeoutIdentity(fixture, timeoutResult, checkB)
                fixture.releaseOutcomeGate(gateBId)
                assertTrue(
                    "B's held worker result did not finish behind stale fencing",
                    handledByCheck.computeIfAbsent(checkB) { CountDownLatch(1) }
                        .await(GUARDIAN_WORKER_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                )
                assertConfirmation(
                    fixture,
                    checkB,
                    GuardianApprovalCoordinator.ConfirmationPhase.TIMED_OUT
                )
                awaitQuiescent(fixture.blocker)
                assertEquals(
                    listOf(
                        checkA to GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT,
                        checkB to GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT
                    ),
                    fixture.confirmationResults()
                        .map { it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) to
                            it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) }
                )
            } finally {
                releaseTimeoutSend.countDown()
                releaseBOutcomeAtSink.countDown()
                try {
                    fixture.blocker.decisionOutcomeSinkObserver = originalOutcomeSinkObserver
                    setField(fixture.blocker, "guardianOutcomeHandlerFinishedObserverForTest", null)
                } finally {
                    fixture.service.sendBroadcastObserver = null
                    fixture.service.sendBroadcastCompletionObserver = null
                }
            }
        }
    }
}
