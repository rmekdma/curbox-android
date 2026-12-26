package neth.iecal.curbox.ui.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.NoMatchingRootException
import androidx.test.espresso.NoMatchingViewException
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.content.ContextCompat
import neth.iecal.curbox.R
import neth.iecal.curbox.blockers.AppRuleBlocker
import neth.iecal.curbox.blockers.DefaultAppRuleDepsFactory
import neth.iecal.curbox.blockers.SnapshotForegroundObservation
import neth.iecal.curbox.blockers.awaitQuiescent
import neth.iecal.curbox.blockers.awaitReady
import neth.iecal.curbox.blockers.onMain
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantBasis
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantCandidate
import neth.iecal.curbox.domain.apprules.GuardianApprovalConfirmationState
import neth.iecal.curbox.domain.apprules.GuardianApprovalPolicyFingerprint
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.plugins.PluginTimeAnswer
import neth.iecal.curbox.plugins.PluginTimeNotExhausted
import neth.iecal.curbox.plugins.PluginTimeUnavailable
import neth.iecal.plugin.AdditionalTimeUnavailableReason
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.tapWhenTouchable
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.GuardianOwnedDialog
import neth.iecal.curbox.utils.GuardianSessionRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.hamcrest.Matcher
import org.hamcrest.Matchers.containsString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import neth.iecal.curbox.testing.AwakeScreenRule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class GuardianApprovalActivityLifecycleTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val fakeServiceConnectionId = AtomicReference("test-service-connection-1")
    private lateinit var fakeServiceContext: Context
    private lateinit var fakeServiceReceiver: BroadcastReceiver
    private val openedBroadcasts = LinkedBlockingQueue<Intent>()
    /** False stands for a service that is off or never ready: it answers nothing. */
    private val fakeServiceAnswers = AtomicBoolean(true)

    @Before
    fun registerCurrentScreenServiceAdapter() {
        fakeServiceContext = InstrumentationRegistry.getInstrumentation().targetContext
        fakeServiceConnectionId.set("test-service-connection-1")
        openedBroadcasts.clear()
        fakeServiceAnswers.set(true)
        fakeServiceReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != GuardianApprovalActivity.INTENT_ACTION_OPENED) return
                openedBroadcasts.offer(intent)
                if (!fakeServiceAnswers.get()) return
                val connectionId = fakeServiceConnectionId.get()
                val requestConnectionId = intent.getStringExtra(
                    GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID
                )
                if (requestConnectionId != null && requestConnectionId != connectionId) return
                fakeServiceContext.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED)
                        .setPackage(fakeServiceContext.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            intent.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE,
                            intent.getStringExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, connectionId)
                )
            }
        }
        ContextCompat.registerReceiver(
            fakeServiceContext,
            fakeServiceReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_OPENED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    @After
    fun unregisterCurrentScreenServiceAdapter() {
        fakeServiceContext.unregisterReceiver(fakeServiceReceiver)
    }

    @Test
    fun automaticDismissalRequiresTheCurrentScreenAndServiceConnection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val request = approvalIntent(reason = "Scheduled denial")
        fun dismiss(screen: String?, connection: String) {
            context.sendBroadcast(
                Intent(GuardianApprovalActivity.INTENT_ACTION_AUTO_DISMISS)
                    .setPackage(context.packageName)
                    .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screen)
                    .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, connection)
                    .putExtra(
                        GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE,
                        request.getStringExtra(GuardianApprovalActivity.EXTRA_PACKAGE)
                    )
                    .putExtra(
                        GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                        Long.MAX_VALUE
                    )
            )
        }
        ActivityScenario.launch<GuardianApprovalActivity>(request).use { scenario ->
            val screen = request.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
            dismiss("replaced-screen", fakeServiceConnectionId.get())
            dismiss(screen, "previous-connection")
            // Both broadcasts go through system_server, so the RESUMED check below would pass
            // vacuously if they were still undelivered.
            awaitEarlierBroadcastsHandled(context)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            dismiss(screen, fakeServiceConnectionId.get())
            val deadline = SystemClock.elapsedRealtime() + 3_000L
            while (scenario.state != Lifecycle.State.DESTROYED &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                SystemClock.sleep(20L)
            }
            assertEquals(Lifecycle.State.DESTROYED, scenario.state)
        }
    }

    @Test
    fun repeatedDenialReusesTheVisibleApprovalScreen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val firstIntent = approvalIntent(reason = "Initial denial")
        assertEquals(0, firstIntent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertTrue(firstIntent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        ActivityScenario.launch<GuardianApprovalActivity>(firstIntent).use { scenario ->
            lateinit var original: GuardianApprovalActivity
            scenario.onActivity { approval ->
                original = approval
                assertTrue(
                    (approval.findViewById<RadioGroup>(R.id.approval_choices)
                        .getChildAt(0) as RadioButton).text.contains("Initial denial")
                )
            }

            instrumentation.targetContext.startActivity(approvalIntent(reason = "Updated denial"))
            awaitDenialReason(scenario, "Updated denial")

            scenario.onActivity { approval ->
                assertSame(original, approval)
                assertEquals(1, approval.findViewById<RadioGroup>(R.id.approval_choices).childCount)
                assertTrue(
                    (approval.findViewById<RadioGroup>(R.id.approval_choices)
                        .getChildAt(0) as RadioButton).text.contains("Updated denial")
                )
            }
        }
    }

    @Test
    fun reusedScreenRegistersTheNewRequestWithItsPreviousIdentity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val openedRequests = LinkedBlockingQueue<Intent>()
        val firstRequestRegistered = CountDownLatch(1)
        val firstRequestId = "screen-before-${java.util.UUID.randomUUID()}"
        val replacementRequestId = "screen-after-${java.util.UUID.randomUUID()}"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_OPENED) {
                    openedRequests.offer(intent)
                }
            }
        }
        val registrationReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED &&
                    intent.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID) ==
                    firstRequestId
                ) {
                    firstRequestRegistered.countDown()
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_OPENED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            context,
            registrationReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(reason = "Original denial").putExtra(
                    GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                    firstRequestId
                )
            ).use { scenario ->
                lateinit var original: GuardianApprovalActivity
                scenario.onActivity { original = it }
                pollOpenedRequest(openedRequests, firstRequestId)
                assertTrue(
                    "the first screen must register before the same-top replacement arrives",
                    firstRequestRegistered.await(5, TimeUnit.SECONDS)
                )
                instrumentation.waitForIdleSync()

                context.startActivity(
                    approvalIntent(reason = "Current denial after reuse").putExtra(
                        GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                        replacementRequestId
                    )
                )
                instrumentation.waitForIdleSync()

                val replacementOpen = pollOpenedRequest(openedRequests, replacementRequestId)
                assertEquals(
                    firstRequestId,
                    replacementOpen.getStringExtra(
                        GuardianApprovalActivity.EXTRA_PREVIOUS_SCREEN_REQUEST_ID
                    )
                )
                scenario.onActivity { activity ->
                    assertSame(original, activity)
                    assertDenialReason(activity, "Current denial after reuse")
                }
            }
        } finally {
            context.unregisterReceiver(registrationReceiver)
            context.unregisterReceiver(receiver)
        }
    }

    @Test
    fun openedCarriesTheSameLivingProcessTokenAfterARecreate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val request = approvalIntent()
        val requestId = requireNotNull(
            request.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
        )
        fun processToken() = pollOpenedRequest(openedBroadcasts, requestId)
            .extras?.getBinder(GuardianApprovalActivity.EXTRA_SCREEN_PROCESS)
        ActivityScenario.launch<GuardianApprovalActivity>(request).use { scenario ->
            val token = processToken()
            assertTrue("OPENED must carry a living Binder", token?.isBinderAlive == true)
            awaitEarlierBroadcastsHandled(context)
            openedBroadcasts.clear()

            scenario.recreate()

            assertSame(token, processToken())
        }
    }

    @Test
    fun replacementAfterARecreateStillNamesTheConnectionAndThePreviousScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val request = approvalIntent(reason = "Before recreate")
        val firstId = requireNotNull(
            request.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
        )
        val replacement = approvalIntent(reason = "After recreate")
        val replacementId = requireNotNull(
            replacement.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
        )
        ActivityScenario.launch<GuardianApprovalActivity>(request).use { scenario ->
            pollOpenedRequest(openedBroadcasts, firstId)
            awaitEarlierBroadcastsHandled(context)
            // The recreated screen gets the new denial before the service answers it again.
            fakeServiceAnswers.set(false)
            scenario.recreate()
            context.startActivity(replacement)

            val opened = pollOpenedRequest(openedBroadcasts, replacementId)

            assertEquals(
                fakeServiceConnectionId.get(),
                opened.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
            )
            assertEquals(
                firstId,
                opened.getStringExtra(GuardianApprovalActivity.EXTRA_PREVIOUS_SCREEN_REQUEST_ID)
            )
        }
    }

    private fun pollOpenedRequest(
        openedRequests: LinkedBlockingQueue<Intent>,
        screenRequestId: String
    ): Intent {
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val request = openedRequests.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (request.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID) ==
                screenRequestId
            ) return request
        }
        error("No OPENED lifecycle event arrived for screen $screenRequestId")
    }

    @Test
    fun malformedDenialReplacementRetainsTheCurrentApprovalPayload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val receivedPackage = AtomicReference<String?>()
        val closed = CountDownLatch(1)
        val receiver = guardianClosedReceiver(receivedPackage, closed)
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_CLOSED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(reason = "Current denial")
            ).use { scenario ->
                lateinit var original: GuardianApprovalActivity
                scenario.onActivity { approval ->
                    original = approval
                    assertDenialReason(approval, "Current denial")
                }

                instrumentation.targetContext.startActivity(
                    malformedApprovalIntent("[null]")
                )
                instrumentation.waitForIdleSync()

                scenario.onActivity { approval ->
                    assertSame(original, approval)
                    assertDenialReason(approval, "Current denial")
                }

                instrumentation.targetContext.startActivity(
                    malformedApprovalIntent(
                        "[{\"ruleName\":\"Malformed\",\"reason\":\"Bad payload\"}]"
                    )
                )
                instrumentation.waitForIdleSync()

                scenario.onActivity { approval ->
                    assertSame(original, approval)
                    assertDenialReason(approval, "Current denial")
                }
            }

            assertTrue(
                "closing the approval activity must notify the blocker",
                closed.await(2, TimeUnit.SECONDS)
            )
            assertEquals(context.packageName, receivedPackage.get())
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    @Test
    fun missingPackageReplacementRetainsTheCurrentPackageForCleanup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val receivedPackage = AtomicReference<String?>()
        val closed = CountDownLatch(1)
        val receiver = guardianClosedReceiver(receivedPackage, closed)
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_CLOSED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(reason = "Current package")
            ).use { scenario ->
                lateinit var original: GuardianApprovalActivity
                scenario.onActivity { approval ->
                    original = approval
                    assertDenialReason(approval, "Current package")
                }

                instrumentation.targetContext.startActivity(
                    approvalIntentWithoutPackage(reason = "Replacement denial")
                )
                instrumentation.waitForIdleSync()

                scenario.onActivity { approval ->
                    assertSame(original, approval)
                    assertDenialReason(approval, "Current package")
                }
            }

            assertTrue(
                "closing the approval activity must notify the blocker",
                closed.await(2, TimeUnit.SECONDS)
            )
            assertEquals(context.packageName, receivedPackage.get())
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    @Test
    fun malformedInitialPayloadFinishesWithoutCrash() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch<GuardianApprovalActivity>(
            malformedApprovalIntent("[null]")
        ).use { scenario ->
            instrumentation.waitForIdleSync()
            if (scenario.state != Lifecycle.State.DESTROYED) {
                scenario.onActivity { approval ->
                    assertTrue(
                        "a malformed initial payload must finish the activity",
                        approval.isFinishing
                    )
                }
            }
        }
    }

    @Test
    fun completedOldGrantCannotAffectReplacementScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("This UI test requires an unset guardian PIN", !originalSettings.guardianAuthConfig.isConfigured)
        val ruleA = "replacement-grant-a-${java.util.UUID.randomUUID()}"
        val ruleB = "replacement-grant-b-${java.util.UUID.randomUUID()}"
        val ruleName = "Rule ${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedEligibleGrantRule(context, ruleA, ruleName)
        val committed = CountDownLatch(1)
        val releaseWrite = CompletableDeferred<Unit>()
        val writerJob = AtomicReference<Job?>()
        val launchLookups = AtomicInteger(0)
        val requests = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { intent?.let(requests::offer) }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED)
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY)
            addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        GuardianApprovalActivity.launchIntentLookupForTest = { launchLookups.incrementAndGet(); null }
        try {
            seedActiveRuleWithoutRefresh(context, ruleB, "Rule B")
            DataStoreManager.guardianApprovalWriteCommitObserverForTest = { settings ->
                if (settings.appRuleOverrideState.grants.any { it.ruleId == ruleA }) {
                    writerJob.set(coroutineContext[Job])
                    committed.countDown()
                    releaseWrite.await()
                }
            }
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(ruleId = ruleA, ruleName = ruleName, targetPackageName = "com.example.guardian.target")
            ).use { scenario ->
                awaitDisplayed(R.id.approval_add_time)
                onView(withId(R.id.approval_add_time)).perform(click())
                awaitDisplayed(R.id.rule_picker, inDialog = true)
                onView(withId(R.id.rule_picker)).inRoot(isDialog()).tapWhenTouchable()
                onView(withText(ruleName)).inRoot(isPlatformPopup()).perform(click())
                onView(withId(R.id.additional_minutes_input)).inRoot(isDialog()).perform(replaceText("5"))
                onView(withText(R.string.guardian_apply)).inRoot(isDialog()).tapWhenTouchable()
                assertTrue("the original grant must commit before replacement", committed.await(5, TimeUnit.SECONDS))
                val committedState = awaitOverrideState(context) { state -> state.grants.any { it.ruleId == ruleA } }
                assertEquals(1, committedState.grants.count { it.ruleId == ruleA })
                lateinit var originalActivity: GuardianApprovalActivity
                scenario.onActivity { originalActivity = it }
                context.startActivity(approvalIntent(ruleId = ruleB, ruleName = "Rule B", targetPackageName = "com.example.guardian.target"))
                awaitDenialReason(scenario, "Rule B")
                scenario.onActivity { activity ->
                    assertSame(originalActivity, activity)
                    assertDenialReason(activity, "Rule B")
                }
                releaseWrite.complete(Unit)
                val job = checkNotNull(writerJob.get()) { "the committed write did not expose its coroutine" }
                runBlocking { withTimeout(5_000L) { job.join() } }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertFalse("the old completion must not finish the replacement screen", activity.isFinishing)
                    assertDenialReason(activity, "Rule B")
                    assertFalse(activity.findViewById<android.view.View>(R.id.approval_confirmation_progress).isShown)
                }
                val state = runBlocking { dataStore.settings.first().appRuleOverrideState }
                assertEquals(committedState, state)
                assertTrue(state.grants.none { it.ruleId == ruleB })
                assertTrue(state.skips.none { it.ruleId == ruleB })
                assertTrue("the old completion must not start confirmation for B", requests.poll(500, TimeUnit.MILLISECONDS) == null)
                assertEquals("the old completion must not attempt to launch an app", 0, launchLookups.get())
            }
        } finally {
            releaseWrite.complete(Unit)
            DataStoreManager.guardianApprovalWriteCommitObserverForTest = null
            GuardianApprovalActivity.launchIntentLookupForTest = null
            try {
                assertTrue(runBlocking { dataStore.writeAppRuleOverrideState("", originalSettings.appRuleOverrideState) })
            } finally {
                try { writeAppRuleSnapshotDirectlyForTest(context, originalSnapshot) }
                finally { context.unregisterReceiver(receiver) }
            }
        }
    }

    @Test
    fun ownedDialogLeftOpenIsReleasedWhenItsActivityIsDestroyed() {
        val scenario = ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent())
        scenario.onActivity { activity ->
            // A dialog the Activity does not track, like the terms dialog of the main screen.
            GuardianOwnedDialog.show(
                androidx.appcompat.app.AlertDialog.Builder(activity).setMessage("Owned").create()
            )
        }
        assertTrue(GuardianSessionRegistry.isOwnedDialogActive())
        scenario.close()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertFalse(
            "a dialog still open when its Activity is destroyed must release the guardian session",
            GuardianSessionRegistry.isOwnedDialogActive()
        )
    }

    @Test
    fun dismissingAddTimeFormAllowsItToBeOpenedAgain() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val grantRuleId = "dialog-reopen-${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedEligibleGrantRule(context, grantRuleId, "Dialog test rule")
        try {
            val scenario = ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(ruleId = grantRuleId, ruleName = "Dialog test rule")
            )
            try {
                awaitDisplayed(R.id.approval_add_time)
                onView(withId(R.id.approval_add_time)).perform(click())
                awaitDisplayed(R.id.rule_picker, inDialog = true)
                onView(withText(R.string.cancel))
                    .inRoot(isDialog())
                    .tapWhenTouchable()
                awaitDialogViewDismissed(R.id.rule_picker)

                awaitDisplayed(R.id.approval_add_time)
                onView(withId(R.id.approval_add_time)).perform(click())
                awaitDisplayed(R.id.rule_picker, inDialog = true)
            } finally {
                // The form is still open here, so the activity is destroyed with a dialog showing.
                scenario.close()
            }
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(ruleId = grantRuleId, ruleName = "Dialog test rule")
            ).use {
                awaitDisplayed(R.id.approval_add_time)
                onView(withId(R.id.approval_add_time)).perform(click())
                awaitDisplayed(R.id.rule_picker, inDialog = true)
            }
        } finally {
            restoreAppRuleSnapshot(context, originalSnapshot)
        }
    }

    @Test
    fun addTimeFormSaysWhyPluginTimeIsNotOfferedAndKeepsManualEntry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val grantRuleId = "offer-sentence-${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedEligibleGrantRule(context, grantRuleId, "Offer sentence rule")
        try {
            val settings = runBlocking { DataStoreManager(context).settings.first() }
            val rule = settings.appRuleSnapshot.appRules.first { it.id == grantRuleId }
            val basis = GuardianExtraTimeGrantBasis.capture(
                settings = settings,
                ruleId = grantRuleId,
                nowMs = System.currentTimeMillis()
            ) ?: error("The seeded guardian grant rule must produce a grant basis")
            val candidates = listOf(GuardianExtraTimeGrantCandidate(rule, basis))
            fun unavailable(reason: AdditionalTimeUnavailableReason) = PluginTimeUnavailable("Todo", reason)
            val cases = listOf(
                unavailable(AdditionalTimeUnavailableReason.NONE_LEFT) to R.string.guardian_offer_none_left,
                unavailable(AdditionalTimeUnavailableReason.SIGN_IN_NEEDED) to R.string.guardian_offer_sign_in,
                unavailable(AdditionalTimeUnavailableReason.LOOKUP_FAILED) to R.string.guardian_offer_lookup_failed,
                PluginTimeNotExhausted("Todo") to R.string.guardian_offer_not_exhausted
            )
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(ruleId = grantRuleId, ruleName = "Offer sentence rule")
            ).use { scenario ->
                for ((answer, sentence) in cases) {
                    val pending = CompletableDeferred<PluginTimeAnswer?>()
                    val submitted = LinkedBlockingQueue<Long>()
                    val lookups = AtomicInteger()
                    var form: androidx.appcompat.app.AlertDialog? = null
                    scenario.onActivity { activity ->
                        form = GuardianExtraTimeGrantFormDialog(
                            context = activity,
                            inflater = activity.layoutInflater,
                            scope = activity.lifecycleScope,
                            readCurrentBasis = { basis },
                            readCurrentCandidates = { candidates },
                            onSubmit = { _, minutes -> submitted.offer(minutes) },
                            readOffer = { _, onChecking ->
                                lookups.incrementAndGet()
                                onChecking("Todo")
                                pending.await()
                            }
                        ).show(candidates)
                    }
                    awaitDisplayed(R.id.offer_status, inDialog = true)
                    onView(withId(R.id.offer_status)).inRoot(isDialog())
                        .check(matches(withText(context.getString(R.string.guardian_offer_checking, "Todo"))))
                    onView(withId(R.id.additional_minutes_input)).inRoot(isDialog())
                        .perform(replaceText("7"))

                    pending.complete(answer)
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()

                    onView(withId(R.id.offer_status)).inRoot(isDialog())
                        .check(matches(withText(context.getString(sentence, "Todo"))))
                    onView(withId(R.id.additional_minutes_input)).inRoot(isDialog())
                        .check(matches(withText("7")))
                    scenario.onActivity {
                        requireNotNull(form?.findViewById<android.widget.AutoCompleteTextView>(R.id.rule_picker))
                            .onItemClickListener.onItemClick(null, null, 0, 0)
                    }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    assertEquals("picking the same rule asks again", 2, lookups.get())
                    onView(withText(R.string.guardian_apply)).inRoot(isDialog()).tapWhenTouchable()
                    assertEquals(7L, submitted.poll(5, TimeUnit.SECONDS))
                    awaitDialogViewDismissed(R.id.rule_picker)
                }
            }
        } finally {
            restoreAppRuleSnapshot(context, originalSnapshot)
        }
    }

    @Test
    fun completedGrantPickerCannotShowDialogAfterActivityIsDestroyed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val grantRuleId = "dialog-destroyed-${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedEligibleGrantRule(context, grantRuleId, "Dialog test rule")
        try {
            val settings = runBlocking { DataStoreManager(context).settings.first() }
            val rule = settings.appRuleSnapshot.appRules.first { it.id == grantRuleId }
            val basis = GuardianExtraTimeGrantBasis.capture(
                settings = settings,
                ruleId = grantRuleId,
                nowMs = System.currentTimeMillis()
            ) ?: error("The seeded guardian grant rule must produce a grant basis")
            val completion = GuardianApprovalActivity::class.java.getDeclaredMethod(
                "showGrantDialog",
                List::class.java,
                Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            fun completePicker(activity: GuardianApprovalActivity): Throwable? {
                var failure: Throwable? = null
                instrumentation.runOnMainSync {
                    failure = runCatching {
                        completion.invoke(
                            activity,
                            listOf(GuardianExtraTimeGrantCandidate(rule, basis)),
                            0
                        )
                    }.exceptionOrNull()
                }
                return failure
            }
            val request = approvalIntent(ruleId = grantRuleId, ruleName = "Dialog test rule")

            // Pair: the same completion on a live activity does show the grant form.
            ActivityScenario.launch<GuardianApprovalActivity>(request).use { live ->
                lateinit var liveActivity: GuardianApprovalActivity
                live.onActivity { liveActivity = it }
                assertEquals(null, completePicker(liveActivity))
                awaitDisplayed(R.id.rule_picker, inDialog = true)
            }

            lateinit var destroyedActivity: GuardianApprovalActivity
            ActivityScenario.launch<GuardianApprovalActivity>(request).use { doomed ->
                doomed.onActivity { destroyedActivity = it }
            }
            // Espresso needs a resumed activity to list windows, so keep a live host while checking.
            ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent(reason = "Host")).use {
                awaitDisplayed(R.id.approval_choices)
                val failure = completePicker(destroyedActivity)
                instrumentation.waitForIdleSync()
                assertEquals("a completed picker must end without an exception", null, failure)
                val lookup = runCatching {
                    onView(withId(R.id.rule_picker)).inRoot(isDialog()).check(matches(isDisplayed()))
                }.exceptionOrNull()
                assertTrue(
                    "a completed picker must not show a grant form for a destroyed activity: $lookup",
                    lookup is NoMatchingRootException || lookup is NoMatchingViewException
                )
            }
        } finally {
            restoreAppRuleSnapshot(context, originalSnapshot)
        }
    }

    @Test
    fun completedOldSkipCannotAffectReplacementScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("This UI test requires an unset guardian PIN", !originalSettings.guardianAuthConfig.isConfigured)
        val ruleA = "replacement-skip-a-${java.util.UUID.randomUUID()}"
        val ruleB = "replacement-skip-b-${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedActiveRuleWithoutRefresh(context, ruleA, "Rule A")
        val committed = CountDownLatch(1)
        val releaseWrite = CompletableDeferred<Unit>()
        val writerJob = AtomicReference<Job?>()
        val launchLookups = AtomicInteger(0)
        val requests = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { intent?.let(requests::offer) }
        }
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter().apply {
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        GuardianApprovalActivity.launchIntentLookupForTest = { launchLookups.incrementAndGet(); null }
        try {
            seedActiveRuleWithoutRefresh(context, ruleB, "Rule B")
            DataStoreManager.guardianApprovalWriteCommitObserverForTest = { settings ->
                if (settings.appRuleOverrideState.skips.any { it.ruleId == ruleA }) {
                    writerJob.set(coroutineContext[Job])
                    committed.countDown()
                    releaseWrite.await()
                }
            }
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(ruleId = ruleA, ruleName = "Rule A", targetPackageName = "com.example.guardian.target")
            ).use { scenario ->
                awaitDisplayed(R.id.approval_skip_rule)
                onView(withId(R.id.approval_skip_rule)).perform(click())
                onView(withText(R.string.guardian_skip_15_minutes)).inRoot(isDialog()).tapWhenTouchable()
                assertTrue("the original skip must commit before replacement", committed.await(5, TimeUnit.SECONDS))
                val committedState = awaitOverrideState(context) { state -> state.skips.any { it.ruleId == ruleA } }
                assertEquals(1, committedState.skips.count { it.ruleId == ruleA })
                lateinit var originalActivity: GuardianApprovalActivity
                scenario.onActivity { originalActivity = it }
                context.startActivity(
                    approvalIntent(ruleId = ruleB, ruleName = "Rule B", targetPackageName = "com.example.guardian.target")
                )
                awaitDenialReason(scenario, "Rule B")
                scenario.onActivity { activity ->
                    assertSame(originalActivity, activity)
                    assertDenialReason(activity, "Rule B")
                }
                releaseWrite.complete(Unit)
                val job = checkNotNull(writerJob.get()) { "the committed write did not expose its coroutine" }
                runBlocking { withTimeout(5_000L) { job.join() } }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertFalse("the old completion must not finish the replacement screen", activity.isFinishing)
                    assertDenialReason(activity, "Rule B")
                    assertFalse(activity.findViewById<android.view.View>(R.id.approval_confirmation_progress).isShown)
                }
                val state = runBlocking { dataStore.settings.first().appRuleOverrideState }
                assertEquals(committedState, state)
                assertTrue(state.skips.none { it.ruleId == ruleB })
                assertTrue(state.grants.none { it.ruleId == ruleB })
                assertTrue("the old completion must not start a confirmation for B", requests.poll(500, TimeUnit.MILLISECONDS) == null)
                assertEquals("the old completion must not attempt to launch an app", 0, launchLookups.get())
            }
        } finally {
            releaseWrite.complete(Unit)
            DataStoreManager.guardianApprovalWriteCommitObserverForTest = null
            GuardianApprovalActivity.launchIntentLookupForTest = null
            try {
                assertTrue(runBlocking { dataStore.writeAppRuleOverrideState("", originalSettings.appRuleOverrideState) })
            } finally {
                try { writeAppRuleSnapshotDirectlyForTest(context, originalSnapshot) }
                finally { context.unregisterReceiver(receiver) }
            }
        }
    }

    @Test
    fun skipUsesSharedConfirmationAndRetryDoesNotWriteAnotherSkip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("This UI test requires an unset guardian PIN", !originalSettings.guardianAuthConfig.isConfigured)
        val ruleId = "approval-skip-${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedActiveRuleWithoutRefresh(context, ruleId, "Skip test rule")
        val requests = LinkedBlockingQueue<Intent>()
        val requestReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let(requests::offer)
            }
        }
        ContextCompat.registerReceiver(
            context,
            requestReceiver,
            IntentFilter().apply {
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(
                    ruleId = ruleId,
                    ruleName = "Usage",
                    targetPackageName = "com.example.guardian.target"
                )
            ).use { scenario ->
                scenario.onActivity { activity -> chooseSkipDuration(activity, 0) }

                val persisted = awaitOverrideState(context) {
                    it.skips.any { skip -> skip.ruleId == ruleId }
                }
                val stored = requests.poll(5, TimeUnit.SECONDS)
                    ?: error("The skip operation did not start the shared confirmation check")
                assertEquals(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED, stored.action)
                assertEquals(
                    GuardianApprovalActivity.APPROVAL_KIND_SKIP,
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_APPROVAL_KIND)
                )
                assertEquals(ruleId, stored.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID))
                assertEquals(1, persisted.skips.count { it.ruleId == ruleId })
                assertFalse(persisted.grants.any { it.ruleId == ruleId })
                val operationId = stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                val screenRequestId = stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                val firstCheckId = stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                assertTrue(stored.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_UNTIL_MS, 0L) >
                    stored.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_FROM_MS, Long.MAX_VALUE))
                scenario.onActivity { activity ->
                    assertViewVisibility(activity, R.id.approval_confirmation_progress, android.view.View.VISIBLE)
                }

                val reconnectedId = "test-service-connection-2"
                fakeServiceConnectionId.set(reconnectedId)
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_STATE_REQUEST)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, reconnectedId)
                )
                val recovered = requests.poll(5, TimeUnit.SECONDS)
                    ?: error("The live screen did not rebind its approval receipt after service reconnect")
                assertEquals(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER, recovered.action)
                assertEquals(operationId, recovered.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID))
                assertEquals(screenRequestId, recovered.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID))
                assertTrue(firstCheckId != recovered.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID))
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID),
                    recovered.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID)
                )
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID),
                    recovered.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID)
                )
                assertEquals(
                    stored.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_FROM_MS, -1L),
                    recovered.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_FROM_MS, -2L)
                )
                assertEquals(
                    stored.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_UNTIL_MS, -1L),
                    recovered.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_UNTIL_MS, -2L)
                )
                assertEquals(reconnectedId, recovered.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID))

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
                        .putExtra(GuardianApprovalActivity.EXTRA_CHECK_ID, firstCheckId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                )
                scenario.onActivity { activity ->
                    assertViewVisibility(activity, R.id.approval_confirmation_progress, android.view.View.VISIBLE)
                }
                scenario.onActivity { activity -> assertDenialReason(activity, "Daily limit reached") }
                assertEquals(
                    "reconnecting must not write another skip",
                    persisted,
                    awaitOverrideState(context) { it.skips.any { skip -> skip.ruleId == ruleId } }
                )

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                        .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, reconnectedId)
                        .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            recovered.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED
                        )
                )
                awaitDisplayed(R.id.approval_confirmation_retry)
                onView(withId(R.id.approval_confirmation_retry)).perform(click())

                val retry = requests.poll(5, TimeUnit.SECONDS)
                    ?: error("The skip check retry or recovery was not sent")
                assertEquals(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER, retry.action)
                assertEquals(operationId, retry.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID))
                assertEquals(screenRequestId, retry.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID))
                assertEquals(reconnectedId, retry.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID))
                assertNotEquals(
                    recovered.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID),
                    retry.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                )
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID),
                    retry.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID)
                )
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID),
                    retry.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID)
                )
                assertEquals(
                    stored.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_FROM_MS, -1L),
                    retry.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_FROM_MS, -2L)
                )
                assertEquals(
                    stored.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_UNTIL_MS, -1L),
                    retry.getLongExtra(GuardianApprovalActivity.EXTRA_SKIP_UNTIL_MS, -2L)
                )
                assertEquals(
                    persisted,
                    awaitOverrideState(context) { it.skips.any { skip -> skip.ruleId == ruleId } }
                )

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            retry.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            retry.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS,
                            com.google.gson.Gson().toJson(
                                listOf(
                                    AppRuleGuardianDenial(
                                        ruleId = "night",
                                        ruleName = "Night rule",
                                        reason = "Night restriction"
                                    ),
                                    AppRuleGuardianDenial(
                                        ruleId = "quiet-hours",
                                        ruleName = "Quiet hours rule",
                                        reason = "Quiet hours restriction"
                                    )
                                )
                            )
                        )
                )
                // sendBroadcast is delivered through system_server, so waitForIdleSync cannot
                // tell whether the REMAINING result has reached the activity yet.
                awaitChoiceCount(scenario, expected = 2)
                scenario.onActivity { activity ->
                    val choices = activity.findViewById<RadioGroup>(R.id.approval_choices)
                    assertEquals(2, choices.childCount)
                    assertDenialReasonAt(activity, 0, "Night rule")
                    assertDenialReasonAt(activity, 1, "Quiet hours rule")
                    (choices.getChildAt(1) as RadioButton).performClick()
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    val choices = activity.findViewById<RadioGroup>(R.id.approval_choices)
                    assertEquals(2, choices.childCount)
                    assertDenialReasonAt(activity, 0, "Night rule")
                    assertDenialReasonAt(activity, 1, "Quiet hours rule")
                    assertTrue(
                        "the choice picked before recreate must stay checked",
                        (choices.getChildAt(1) as RadioButton).isChecked
                    )
                    assertFalse(
                        "only the picked choice may be checked",
                        (choices.getChildAt(0) as RadioButton).isChecked
                    )
                }
                scenario.onActivity { activity ->
                    assertViewVisibility(activity, R.id.approval_confirmation_retry, android.view.View.GONE)
                }
                assertTrue("a remaining denial must not submit another approval check", requests.isEmpty())
            }
        } finally {
            try {
                assertTrue(
                    "The preexisting guardian override state must be restored",
                    runBlocking {
                        dataStore.writeAppRuleOverrideState("", originalSettings.appRuleOverrideState)
                    }
                )
            } finally {
                try {
                    writeAppRuleSnapshotDirectlyForTest(context, originalSnapshot)
                } finally {
                    context.unregisterReceiver(requestReceiver)
                }
            }
        }
    }

    @Test
    fun approvalWithNoServiceOffersToCheckAgainAfterTheWaitLimit() =
        assertCheckAgainOfferedWhenNoResultArrives(serviceRegistersTheScreen = false)

    @Test
    fun approvalWhoseServiceStopsAnsweringOffersToCheckAgainAfterTheWaitLimit() =
        assertCheckAgainOfferedWhenNoResultArrives(serviceRegistersTheScreen = true)

    @Test
    fun checkingAgainWithNoAnswerOffersToCheckAgainOnceMore() =
        assertCheckAgainOfferedWhenNoResultArrives(serviceRegistersTheScreen = true) { scenario, sent ->
            val skipsBefore = runBlocking {
                DataStoreManager(InstrumentationRegistry.getInstrumentation().targetContext)
                    .settings.first().appRuleOverrideState.skips
            }
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.approval_confirmation_retry).performClick()
                assertViewVisibility(activity, R.id.approval_confirmation_retry, View.GONE)
                assertViewVisibility(activity, R.id.approval_confirmation_progress, View.VISIBLE)
            }

            awaitDisplayed(
                R.id.approval_confirmation_retry,
                timeoutMs = GuardianApprovalActivity.CONFIRMATION_ANSWER_LIMIT_MS + 3_000L
            )

            val actions = sent.map { it.action }
            assertTrue(
                "The second check must reach the service",
                GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY in actions ||
                    GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER in actions
            )
            assertEquals(
                "Checking again must not store the approval a second time",
                1,
                actions.count { it == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED }
            )
            assertEquals(
                "Checking again must not write another skip",
                skipsBefore,
                runBlocking {
                    DataStoreManager(InstrumentationRegistry.getInstrumentation().targetContext)
                        .settings.first().appRuleOverrideState.skips
                }
            )
        }

    /**
     * An answer that arrives after the screen stopped checking still carries the current check id.
     * A late allowed answer launches nothing, because nothing is pending. A late answer that lists
     * the remaining denials is shown.
     */
    @Test
    fun lateAnswerAfterTheWaitLimitShowsDenialsButNeverLaunches() =
        assertCheckAgainOfferedWhenNoResultArrives(serviceRegistersTheScreen = true) { scenario, sent ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val stored = sent.first {
                it.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED
            }
            fun lateAnswer(status: String) = Intent(
                GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT
            ).setPackage(context.packageName).apply {
                listOf(
                    GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                    GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                    GuardianApprovalActivity.EXTRA_OPERATION_ID,
                    GuardianApprovalActivity.EXTRA_CHECK_ID
                ).forEach { key -> putExtra(key, stored.getStringExtra(key)) }
                putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS, status)
            }

            // The target is not installed, so an accepted offer would report a failed launch.
            context.sendBroadcast(
                lateAnswer(GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED)
                    .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID, "late-offer")
            )
            awaitEarlierBroadcastsHandled(context)
            SystemClock.sleep(500L)
            scenario.onActivity { activity ->
                assertFalse("A late allowed answer must not close the screen", activity.isFinishing)
                assertViewVisibility(activity, R.id.approval_confirmation_retry, View.VISIBLE)
            }
            assertFalse(
                "A late allowed answer must not start a launch attempt",
                sent.any { it.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_LAUNCH_FAILED }
            )

            context.sendBroadcast(
                lateAnswer(GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING)
                    .putExtra(
                        GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS,
                        com.google.gson.Gson().toJson(
                            listOf(
                                AppRuleGuardianDenial(
                                    ruleId = "late-denial",
                                    ruleName = "Late rule",
                                    reason = "Late reason"
                                )
                            )
                        )
                    )
            )
            awaitDisplayed(R.id.approval_choices)
            scenario.onActivity { activity ->
                assertViewVisibility(activity, R.id.approval_confirmation_retry, View.GONE)
                assertDenialReason(activity, "Late reason")
            }
        }

    /**
     * docs/spec/guardian-extra-time.md: when the wait limit passes, the screen stays and lets the
     * guardian check again without a second write.
     *
     * With [serviceRegistersTheScreen] the service takes the check request and then never answers
     * it. Without it the service is off or never ready, so the request is not even sent.
     */
    private fun assertCheckAgainOfferedWhenNoResultArrives(
        serviceRegistersTheScreen: Boolean,
        afterFirstOffer: (
            ActivityScenario<GuardianApprovalActivity>,
            LinkedBlockingQueue<Intent>
        ) -> Unit = { _, _ -> }
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("This UI test requires an unset guardian PIN", !originalSettings.guardianAuthConfig.isConfigured)
        val ruleId = "approval-no-answer-${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedActiveRuleWithoutRefresh(context, ruleId, "No answer rule")
        val sent = LinkedBlockingQueue<Intent>()
        val sentReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let(sent::offer)
            }
        }
        ContextCompat.registerReceiver(
            context,
            sentReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED).apply {
                addAction(GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED)
                addAction(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_LAUNCH_FAILED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        fakeServiceAnswers.set(serviceRegistersTheScreen)
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(
                    ruleId = ruleId,
                    ruleName = "Usage",
                    targetPackageName = "com.example.guardian.target"
                )
            ).use { scenario ->
                var retry = View.GONE
                var progress = View.GONE
                var choices = View.VISIBLE
                fun readViews() = scenario.onActivity { activity ->
                    retry = activity.findViewById<View>(R.id.approval_confirmation_retry).visibility
                    progress = activity.findViewById<View>(R.id.approval_confirmation_progress).visibility
                    choices = activity.findViewById<View>(R.id.approval_choices).visibility
                }

                scenario.onActivity { activity -> chooseSkipDuration(activity, 0) }
                awaitOverrideState(context) { it.skips.any { skip -> skip.ruleId == ruleId } }
                val shownBy = SystemClock.elapsedRealtime() + 5_000L
                do {
                    SystemClock.sleep(50L)
                    readViews()
                } while (progress != View.VISIBLE && SystemClock.elapsedRealtime() < shownBy)
                assertEquals("The screen did not start checking", View.VISIBLE, progress)

                val deadline = SystemClock.elapsedRealtime() +
                    GuardianApprovalActivity.CONFIRMATION_ANSWER_LIMIT_MS + 3_000L
                while (retry != View.VISIBLE && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(200L)
                    readViews()
                }

                val actions = sent.map { it.action }
                assertEquals(
                    "The check request reaches a service only when one registered the screen",
                    serviceRegistersTheScreen,
                    GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED in actions
                )
                assertEquals(
                    "Only the test's own service may register the screen",
                    serviceRegistersTheScreen,
                    GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED in actions
                )
                assertFalse(
                    "A live service answered, so this run does not show a missing answer",
                    GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT in actions
                )
                assertEquals(
                    "The check again button must show after the wait limit. " +
                        "progressVisible=${progress == View.VISIBLE} choicesVisible=${choices == View.VISIBLE}",
                    View.VISIBLE,
                    retry
                )
                afterFirstOffer(scenario, sent)
            }
        } finally {
            try {
                assertTrue(
                    "The preexisting guardian override state must be restored",
                    runBlocking {
                        dataStore.writeAppRuleOverrideState("", originalSettings.appRuleOverrideState)
                    }
                )
            } finally {
                try {
                    writeAppRuleSnapshotDirectlyForTest(context, originalSnapshot)
                } finally {
                    context.unregisterReceiver(sentReceiver)
                }
            }
        }
    }

    @Test
    fun oldConfirmationResultCannotFinishAReusedCurrentScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("This UI test requires an unset guardian PIN", !originalSettings.guardianAuthConfig.isConfigured)
        val ruleId = "approval-reuse-${java.util.UUID.randomUUID()}"
        val originalSnapshot = seedActiveRuleWithoutRefresh(context, ruleId, "Original denial")
        val requests = LinkedBlockingQueue<Intent>()
        val requestReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED) {
                    requests.offer(intent)
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            requestReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            resetGuardianOverrides(context)
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(
                    ruleId = ruleId,
                    ruleName = "Original denial",
                    targetPackageName = "com.example.guardian.target"
                )
            ).use { scenario ->
                scenario.onActivity { activity -> chooseSkipDuration(activity, 0) }
                val originalRequest = requests.poll(5, TimeUnit.SECONDS)
                    ?: error("The original screen did not submit its skip receipt")
                val persistedBeforeReuse = awaitOverrideState(context) {
                    it.skips.any { skip -> skip.ruleId == ruleId }
                }
                assertEquals(1, persistedBeforeReuse.skips.count { it.ruleId == ruleId })

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED
                        )
                )
                awaitDisplayed(R.id.approval_confirmation_retry)
                scenario.onActivity { activity ->
                    assertViewVisibility(activity, R.id.approval_confirmation_retry, android.view.View.VISIBLE)
                }
                lateinit var originalActivity: GuardianApprovalActivity
                scenario.onActivity { originalActivity = it }

                context.startActivity(
                    approvalIntent(ruleId = "replacement", reason = "Current denial after reuse")
                )
                // startActivity reaches onNewIntent through system_server, so wait for the new text.
                awaitDenialReason(scenario, "Current denial after reuse")
                scenario.onActivity { activity ->
                    assertSame(originalActivity, activity)
                    assertDenialReason(activity, "Current denial after reuse")
                }

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                )
                // The denial text is the same whether or not the result was ignored, so first prove
                // the activity has handled the broadcast.
                awaitEarlierBroadcastsHandled(context)
                scenario.onActivity { activity ->
                    assertFalse("the stale ALLOWED result must not finish the reused screen", activity.isFinishing)
                    assertDenialReason(activity, "Current denial after reuse")
                }

                // The stale ALLOWED above is also rejected by the launch workflow, so it cannot show
                // that the activity drops stale results. A stale REMAINING would visibly replace the
                // current denial. Its matching counterpart is in
                // skipUsesSharedConfirmationAndRetryDoesNotWriteAnotherSkip.
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            originalRequest.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS,
                            com.google.gson.Gson().toJson(
                                listOf(
                                    AppRuleGuardianDenial(
                                        ruleId = "stale-rule",
                                        ruleName = "Stale rule",
                                        reason = "Stale denial from the old screen"
                                    )
                                )
                            )
                        )
                )
                awaitEarlierBroadcastsHandled(context)
                scenario.onActivity { activity ->
                    assertDenialReason(activity, "Current denial after reuse")
                    assertEquals(1, activity.findViewById<RadioGroup>(R.id.approval_choices).childCount)
                    assertFalse(
                        "a stale REMAINING result must not replace the current denial",
                        (activity.findViewById<RadioGroup>(R.id.approval_choices)
                            .getChildAt(0) as RadioButton).text.contains("Stale denial")
                    )
                }
                assertEquals(
                    "the committed approval remains after the current screen changes",
                    persistedBeforeReuse,
                    awaitOverrideState(context) { it.skips.any { skip -> skip.ruleId == ruleId } }
                )
            }
        } finally {
            try {
                assertTrue(
                    "the preexisting guardian override state must be restored",
                    runBlocking {
                        dataStore.writeAppRuleOverrideState("", originalSettings.appRuleOverrideState)
                    }
                )
            } finally {
                try {
                    writeAppRuleSnapshotDirectlyForTest(context, originalSnapshot)
                } finally {
                    context.unregisterReceiver(requestReceiver)
                }
            }
        }
    }

    @Test
    fun accumulatedGrantUsesSharedConfirmationAndRetryDoesNotDeductThePoolAgain() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val initialSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("This UI test requires an unset guardian PIN", !initialSettings.guardianAuthConfig.isConfigured)
        val delayConfig = initialSettings.settingsChangeDelayConfig2
        val hasPendingAppRuleEdit = delayConfig.pendingChanges.any {
            it.field == GatedSettingsField.APP_RULES.name
        }
        assumeTrue(
            "This UI test requires immediate app-rule writes",
            !hasPendingAppRuleEdit &&
                (!delayConfig.isEnabled || delayConfig.delayMinutes == 0) &&
                (!delayConfig.requireTamperProtectionOff || !initialSettings.antiUninstallConfig2.isEnabled)
        )
        val originalSnapshot = initialSettings.appRuleSnapshot
        val ruleId = "approval-accumulated-${java.util.UUID.randomUUID()}"
        val originalPool = initialSettings.appRuleRolloverState.pools[ruleId]
        val rule = AppRule(
            id = ruleId,
            name = "Accumulated test rule",
            isActive = true,
            weekdays = (0..6).toSet(),
            allowedMinutes = 0L,
            rolloverEnabled = true,
            unlockDays = (0..6).toSet(),
            guardianExtraTimeAllowed = true
        )
        val ambiguousCommitCount = AtomicInteger(0)
        val seededSnapshot = originalSnapshot.copy(
            appRules = originalSnapshot.appRules + rule
        ).normalized()
        val requests = LinkedBlockingQueue<Intent>()
        val requestReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let(requests::offer)
            }
        }
        ContextCompat.registerReceiver(
            context,
            requestReceiver,
            IntentFilter().apply {
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            assertTrue(runBlocking { dataStore.updateAppRuleSnapshot(seededSnapshot) })
            val seededSettings = runBlocking {
                withTimeout(5_000L) {
                    dataStore.settings.first { it.appRuleSnapshot == seededSnapshot }
                }
            }
            assertTrue(
                "The accumulated grant fixture pool must be written",
                runBlocking {
                    dataStore.writeManualAppRuleRolloverPool(
                        ruleId = ruleId,
                        accumulatedMinutes = 20L,
                        basedOn = seededSettings
                    )
                }
            )
            val useDayId = ConfigurableUseDayCalculator(
                resetTime = seededSettings.useDayResetTime
            ).idAt(System.currentTimeMillis())

            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(ruleId = ruleId, ruleName = "Accumulated test rule")
            ).use { scenario ->
                awaitDisplayed(R.id.approval_use_accumulated_time)
                onView(withId(R.id.approval_use_accumulated_time)).perform(click())
                awaitDisplayed(R.id.accumulated_minutes_input, inDialog = true)
                DataStoreManager.guardianApprovalWriteCommitObserverForTest = {
                    ambiguousCommitCount.incrementAndGet()
                    throw java.io.IOException("injected failure after the settings commit")
                }
                onView(withText(R.string.guardian_apply))
                    .inRoot(isDialog())
                    .tapWhenTouchable()

                val storedSettings = runBlocking {
                    withTimeout(5_000L) {
                        dataStore.settings.first { settings ->
                            settings.appRuleRolloverState.pools[ruleId]?.accumulatedMinutes == 0L &&
                                settings.appRuleOverrideState.grants.any {
                                    it.ruleId == ruleId && it.isFromAccumulatedPool
                                }
                        }
                    }
                }
                val stored = requests.poll(5, TimeUnit.SECONDS)
                    ?: error("The accumulated grant did not start the shared confirmation check")
                DataStoreManager.guardianApprovalWriteCommitObserverForTest = null
                assertEquals(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED, stored.action)
                assertEquals(
                    GuardianApprovalActivity.APPROVAL_KIND_ACCUMULATED,
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_APPROVAL_KIND)
                )
                assertEquals(ruleId, stored.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID))
                assertEquals(useDayId, stored.getStringExtra(GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID))
                assertEquals(20L, storedSettings.appRuleOverrideState.grants
                    .single { it.ruleId == ruleId }
                    .grantedMillis / 60_000L)
                assertEquals("the uncertain write committed once", 1, ambiguousCommitCount.get())
                val operationId = stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                val screenRequestId = stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                val firstCheckId = stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                awaitDisplayed(R.id.approval_confirmation_progress)

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
                        .putExtra(GuardianApprovalActivity.EXTRA_CHECK_ID, firstCheckId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATE,
                            GuardianApprovalConfirmationState.UNCONFIRMED.name.lowercase()
                        )
                )
                awaitDisplayed(R.id.approval_confirmation_retry)
                onView(withId(R.id.approval_confirmation_retry)).perform(click())

                val retry = requests.poll(5, TimeUnit.SECONDS)
                    ?: error("The accumulated check retry was not sent")
                assertEquals(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY, retry.action)
                assertEquals(operationId, retry.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID))
                assertTrue(firstCheckId != retry.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID))
                assertEquals(
                    stored.getLongExtra(GuardianApprovalActivity.EXTRA_RECEIPT_GRANTED_AT_MS, -1L),
                    retry.getLongExtra(GuardianApprovalActivity.EXTRA_RECEIPT_GRANTED_AT_MS, -2L)
                )
                val supersedingSnapshot = seededSnapshot.copy(
                    appRules = seededSnapshot.appRules.map {
                        if (it.id == ruleId) it.copy(guardianExtraTimeAllowed = false) else it
                    }
                )
                assertTrue(runBlocking { dataStore.updateAppRuleSnapshot(supersedingSnapshot) })
                val supersedingSettings = runBlocking {
                    withTimeout(5_000L) {
                        dataStore.settings.first {
                            it.appRuleSnapshot == supersedingSnapshot &&
                                it.appRuleOverrideState.grants.none { grant -> grant.ruleId == ruleId }
                        }
                    }
                }
                assertEquals(0L, supersedingSettings.appRuleRolloverState.pools[ruleId]?.accumulatedMinutes)
                assertEquals(1, ambiguousCommitCount.get())

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
                        .putExtra(GuardianApprovalActivity.EXTRA_CHECK_ID, firstCheckId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                )
                awaitEarlierBroadcastsHandled(context)
                scenario.onActivity { activity -> assertDenialReason(activity, "Accumulated test rule") }

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            retry.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            retry.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS,
                            com.google.gson.Gson().toJson(
                                listOf(
                                    AppRuleGuardianDenial(
                                        ruleId = ruleId,
                                        ruleName = "Updated test rule",
                                        reason = "Extra time was turned off"
                                    )
                                )
                            )
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATE,
                            GuardianApprovalConfirmationState.SUPERSEDED.name.lowercase()
                        )
                )
                awaitDisplayed(withText(containsString("Updated test rule")))
                scenario.onActivity { activity -> assertDenialReason(activity, "Updated test rule") }
                onView(withId(R.id.approval_confirmation_retry))
                    .check(matches(withEffectiveVisibility(Visibility.GONE)))
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
                        .putExtra(GuardianApprovalActivity.EXTRA_CHECK_ID, firstCheckId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                )
                awaitEarlierBroadcastsHandled(context)
                scenario.onActivity { activity -> assertDenialReason(activity, "Updated test rule") }
                assertTrue("a superseded receipt must not submit another confirmation check", requests.isEmpty())
                val afterRetry = runBlocking { dataStore.settings.first() }
                assertEquals(supersedingSettings.appRuleRolloverState, afterRetry.appRuleRolloverState)
                assertEquals(supersedingSettings.appRuleOverrideState, afterRetry.appRuleOverrideState)
                assertEquals(1, ambiguousCommitCount.get())
            }
        } finally {
            DataStoreManager.guardianApprovalWriteCommitObserverForTest = null
            val currentSettings = runBlocking { dataStore.settings.first() }
            runBlocking {
                dataStore.writeManualAppRuleRolloverPool(
                    ruleId = ruleId,
                    accumulatedMinutes = 0L,
                    basedOn = currentSettings
                )
                restoreAppRuleSnapshot(context, originalSnapshot)
                dataStore.writeAppRuleOverrideState(
                    password = "",
                    state = initialSettings.appRuleOverrideState
                )
                restoreRolloverPool(context, ruleId, originalPool)
            }
            context.unregisterReceiver(requestReceiver)
        }
    }

    @Test
    fun delayedAllowedOfferCannotLaunchAfterTheSettingsPolicyTightens() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val ruleId = "policy_offer_${System.nanoTime()}"
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("The lifecycle test requires an unset guardian password", !originalSettings.guardianAuthConfig.isConfigured)
        val originalPool = originalSettings.appRuleRolloverState.pools[ruleId]
        val originalSnapshot = seedEligibleGrantRule(context, ruleId, "Policy offer test")
        val storedRequests = LinkedBlockingQueue<Intent>()
        val invalidatedOffers = LinkedBlockingQueue<Intent>()
        val requestReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED) {
                    storedRequests.offer(intent)
                }
            }
        }
        val invalidatedReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_OFFER_INVALIDATED) {
                    invalidatedOffers.offer(intent)
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            requestReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            context,
            invalidatedReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_OFFER_INVALIDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(
                    ruleId = ruleId,
                    ruleName = "Policy offer test",
                    targetPackageName = context.packageName
                )
            ).use { scenario ->
                scenario.onActivity { activity -> chooseSkipDuration(activity, 0) }
                val stored = storedRequests.poll(5, TimeUnit.SECONDS)
                    ?: error("The policy offer test did not store its skip receipt")
                val persistedBeforePolicyChange = awaitOverrideState(context) {
                    it.skips.any { skip -> skip.ruleId == ruleId }
                }
                assertEquals(1, persistedBeforePolicyChange.skips.count { it.ruleId == ruleId })

                val offerPolicyFingerprint = GuardianApprovalPolicyFingerprint.forSettings(
                    runBlocking { dataStore.settings.first() }
                )
                val currentSettings = runBlocking { dataStore.settings.first() }
                val stricterSnapshot = currentSettings.appRuleSnapshot.copy(
                    appRules = currentSettings.appRuleSnapshot.appRules.map { rule ->
                        if (rule.id == ruleId) rule.copy(guardianExtraTimeAllowed = false) else rule
                    }
                ).normalized()
                assertTrue(runBlocking { dataStore.updateAppRuleSnapshot(stricterSnapshot) })
                val policyChangedOverrides = runBlocking {
                    withTimeout(5_000L) {
                        dataStore.settings.first { it.appRuleSnapshot == stricterSnapshot }
                            .appRuleOverrideState
                    }
                }

                val offerId = "delayed-policy-offer"
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID, offerId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT,
                            offerPolicyFingerprint
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION, 1L)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                            SystemClock.elapsedRealtime() + 5_000L
                        )
                )
                val invalidated = invalidatedOffers.poll(5, TimeUnit.SECONDS)
                    ?: error("A stale policy offer must be sent back for read-only reevaluation")
                assertEquals(offerId, invalidated.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID))
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertFalse("a delayed offer must not finish the approval screen", activity.isFinishing)
                    assertDenialReason(activity, "Policy offer test")
                }
                assertEquals(
                    "policy reevaluation must not write another approval",
                    policyChangedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )

                val currentPolicyFingerprint = GuardianApprovalPolicyFingerprint.forSettings(
                    runBlocking { dataStore.settings.first() }
                )
                val expiredCapturedAtWallClockMs = System.currentTimeMillis() - 2_000L
                val expiredCapturedAtElapsedRealtimeMs = SystemClock.elapsedRealtime() - 2_000L
                val expiredOfferId = "expired-boundary-offer"
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID, expiredOfferId)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT,
                            currentPolicyFingerprint
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION, 2L)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                            SystemClock.elapsedRealtime() + 5_000L
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                            expiredCapturedAtWallClockMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                            expiredCapturedAtElapsedRealtimeMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                            expiredCapturedAtWallClockMs + 1_000L
                        )
                )
                val expiredInvalidation = invalidatedOffers.poll(5, TimeUnit.SECONDS)
                    ?: error("A same-settings offer past its rule boundary must be reevaluated")
                assertEquals(
                    expiredOfferId,
                    expiredInvalidation.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID)
                )
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertFalse("an expired offer must not finish the approval screen", activity.isFinishing)
                    assertDenialReason(activity, "Policy offer test")
                }
                assertEquals(
                    "time-boundary reevaluation must not write another approval",
                    policyChangedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )

                val missingZoneCapturedAtWallClockMs = System.currentTimeMillis()
                val missingZoneCapturedAtElapsedRealtimeMs = SystemClock.elapsedRealtime()
                val missingZoneOfferId = "missing-zone-offer"
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID,
                            missingZoneOfferId
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT,
                            currentPolicyFingerprint
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION, 2L)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                            missingZoneCapturedAtElapsedRealtimeMs + 5_000L
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                            missingZoneCapturedAtWallClockMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                            missingZoneCapturedAtElapsedRealtimeMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                            Long.MAX_VALUE
                        )
                )
                val missingZoneInvalidation = invalidatedOffers.poll(5, TimeUnit.SECONDS)
                    ?: error("An allowed offer without its evaluation zone must be reevaluated")
                assertEquals(
                    missingZoneOfferId,
                    missingZoneInvalidation.getStringExtra(
                        GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID
                    )
                )
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertFalse("an offer without a zone must not finish the approval screen", activity.isFinishing)
                    assertDenialReason(activity, "Policy offer test")
                }
                assertEquals(
                    "missing-zone reevaluation must not write another approval",
                    policyChangedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )

                val launchCapturedAtWallClockMs = System.currentTimeMillis()
                val launchCapturedAtElapsedRealtimeMs = SystemClock.elapsedRealtime()
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID, "current-policy-offer")
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT,
                            currentPolicyFingerprint
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION, 2L)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                            SystemClock.elapsedRealtime() + 5_000L
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                            launchCapturedAtWallClockMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                            launchCapturedAtElapsedRealtimeMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                            Long.MAX_VALUE
                        )
                )
                val launchDeadline = SystemClock.uptimeMillis() + 5_000L
                while (scenario.state != Lifecycle.State.DESTROYED &&
                    SystemClock.uptimeMillis() < launchDeadline
                ) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    SystemClock.sleep(50L)
                }
                assertEquals(
                    "a current, foreground approval offer should launch its target",
                    Lifecycle.State.DESTROYED,
                    scenario.state
                )
                assertEquals(
                    "the valid launch path must not write another approval",
                    policyChangedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )
            }
        } finally {
            context.unregisterReceiver(requestReceiver)
            context.unregisterReceiver(invalidatedReceiver)
            restoreAppRuleSnapshot(context, originalSnapshot)
            runBlocking {
                dataStore.writeAppRuleOverrideState(
                    password = "",
                    state = originalSettings.appRuleOverrideState
                )
                restoreRolloverPool(context, ruleId, originalPool)
            }
        }
    }

    @Test
    fun productionInvalidationRefreshesAndReoffersThroughCurrentActivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val ruleId = "service_reoffer_${System.nanoTime()}"
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue(
            "The lifecycle test requires an unset guardian password",
            !originalSettings.guardianAuthConfig.isConfigured
        )
        val originalPool = originalSettings.appRuleRolloverState.pools[ruleId]
        // The target must differ from the app's own package: the blocker never evaluates rules for its
        // own package, so a rule targeting it would be allowed from the start and the screen would
        // auto dismiss before the skip click.
        val targetPackage = "com.example.guardian.test.target"
        val originalSnapshot = seedDeniedRule(context, ruleId, "Service reoffer test", targetPackage)
        val storedRequests = LinkedBlockingQueue<Intent>()
        val invalidatedOffers = LinkedBlockingQueue<Intent>()
        val allowedResults = LinkedBlockingQueue<Intent>()
        val guardianEvaluations = LinkedBlockingQueue<DecisionOutcome.GuardianApprovalEvaluationReady>()
        val activeRootPackage = AtomicReference("com.example.guardian.test.other")
        val lookupCount = AtomicInteger()
        val firstLookupStarted = CountDownLatch(1)
        val releaseFirstLookup = CountDownLatch(1)
        val reissuedLookupStarted = CountDownLatch(1)
        val releaseReissuedLookup = CountDownLatch(1)
        val service = RecordingGuardianService().apply { attach(context) }
        // The attached test service is not a framework-bound AccessibilityService. Use
        // deterministic foreground and display facts for this host.
        val observation = SnapshotForegroundObservation(
            activeWindow = { AppRuleBlocker.ActiveWindowSnapshot(packageName = activeRootPackage.get()) },
            applicationWindows = {
                AppRuleBlocker.ApplicationWindowSnapshot(
                    packages = setOf(activeRootPackage.get()),
                    hasApplicationWindow = true,
                    hasUnknownApplicationWindow = false
                )
            },
            displayState = { SnapshotForegroundObservation.displayStateOf(true, keyguardLocked = false) }
        )
        val blocker = AppRuleBlocker(
            depsFactory = { host, depsContext ->
                DefaultAppRuleDepsFactory.create(host, depsContext)
                    .copy(foregroundObservationSource = observation.source)
            }
        ).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            decisionOutcomeSinkObserver = { outcome ->
                if (outcome is DecisionOutcome.GuardianApprovalEvaluationReady) {
                    guardianEvaluations.offer(outcome)
                }
            }
        }
        var blockerStarted = false
        val requestReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED) {
                    storedRequests.offer(intent)
                }
            }
        }
        val invalidatedReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_OFFER_INVALIDATED) {
                    invalidatedOffers.offer(intent)
                }
            }
        }
        val confirmationReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    intent.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                    GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                ) {
                    allowedResults.offer(intent)
                }
            }
        }
        GuardianApprovalActivity.launchIntentLookupForTest = { packageName ->
            when (lookupCount.getAndIncrement()) {
                0 -> {
                    firstLookupStarted.countDown()
                    check(releaseFirstLookup.await(15, TimeUnit.SECONDS)) {
                        "the initial launch-intent lookup gate was not released"
                    }
                }
                1 -> {
                    reissuedLookupStarted.countDown()
                    check(releaseReissuedLookup.await(15, TimeUnit.SECONDS)) {
                        "the reissued launch-intent lookup gate was not released"
                    }
                }
            }
            // The target is not installed, so resolve the app's own launch intent as the original target did.
            context.packageManager.getLaunchIntentForPackage(context.packageName)
        }
        ContextCompat.registerReceiver(
            context,
            requestReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            context,
            invalidatedReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_OFFER_INVALIDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            context,
            confirmationReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            onMain { blocker.setup(service) }
            blockerStarted = true
            awaitReady(blocker)
            onMain { blocker.setupReceivers() }
            val serviceConnectionId = AppRuleBlocker::class.java
                .getDeclaredField("serviceConnectionId")
                .apply { isAccessible = true }
                .get(blocker) as String
            fakeServiceConnectionId.set(serviceConnectionId)

            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(
                    ruleId = ruleId,
                    ruleName = "Service reoffer test",
                    targetPackageName = targetPackage
                )
            ).use { scenario ->
                scenario.onActivity { activity ->
                    activeRootPackage.set(context.packageName)
                    chooseSkipDuration(activity, 0)
                }
                val stored = storedRequests.poll(10, TimeUnit.SECONDS)
                    ?: error("The production blocker did not receive the stored approval")
                val storedOverrides = awaitOverrideState(context) {
                    it.skips.any { skip -> skip.ruleId == ruleId }
                }
                assertEquals(1, storedOverrides.skips.count { it.ruleId == ruleId })

                val initialOfferReached = firstLookupStarted.await(10, TimeUnit.SECONDS)
                val observedEvaluation = guardianEvaluations.peek()
                val evaluationSummary = observedEvaluation?.let {
                    "status=${it.status}, allowed=${it.evaluation?.isAllowed}, " +
                        "confirmationState=${it.confirmationState}, " +
                        "denialCount=${it.evaluation?.denyingRules?.size}"
                } ?: "no worker evaluation outcome"
                assertTrue(
                    "the production confirmation offer must reach the Activity lookup; " +
                        "observed evaluation: $evaluationSummary",
                    initialOfferReached
                )
                val initialAllowed = allowedResults.poll(5, TimeUnit.SECONDS)
                    ?: error("The production blocker did not send its initial allowed result")
                val initialOfferId = initialAllowed.getStringExtra(
                    GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID
                ).orEmpty()
                assertTrue(initialOfferId.isNotBlank())
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID),
                    initialAllowed.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                )
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID),
                    initialAllowed.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                )
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID),
                    initialAllowed.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                )

                val beforeRefresh = runBlocking { dataStore.settings.first() }
                val renamedSnapshot = beforeRefresh.appRuleSnapshot.copy(
                    appRules = beforeRefresh.appRuleSnapshot.appRules.map { rule ->
                        if (rule.id == ruleId) rule.copy(name = "Service reoffer refreshed") else rule
                    }
                ).normalized()
                assertTrue(runBlocking { dataStore.updateAppRuleSnapshot(renamedSnapshot) })
                runBlocking {
                    withTimeout(5_000L) {
                        dataStore.settings.first { it.appRuleSnapshot == renamedSnapshot }
                    }
                }
                releaseFirstLookup.countDown()

                val invalidated = invalidatedOffers.poll(10, TimeUnit.SECONDS)
                    ?: error("The Activity did not return the stale policy offer to the service")
                assertEquals(
                    initialOfferId,
                    invalidated.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID)
                )
                val reissued = allowedResults.poll(10, TimeUnit.SECONDS)
                    ?: error("The production runtime refresh did not send a fresh allowed offer")
                val reissuedOfferId = reissued.getStringExtra(
                    GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID
                ).orEmpty()
                assertTrue(reissuedOfferId.isNotBlank())
                assertNotEquals(initialOfferId, reissuedOfferId)
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID),
                    reissued.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                )
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID),
                    reissued.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                )
                assertEquals(
                    stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID),
                    reissued.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                )
                assertTrue(
                    "the reissued service offer must reach the actual Activity workflow",
                    reissuedLookupStarted.await(10, TimeUnit.SECONDS)
                )
                assertEquals(
                    "read-only service reevaluation must not write another approval",
                    storedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )

                releaseReissuedLookup.countDown()
                val launchDeadline = SystemClock.uptimeMillis() + 10_000L
                while (scenario.state != Lifecycle.State.DESTROYED &&
                    SystemClock.uptimeMillis() < launchDeadline
                ) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    SystemClock.sleep(50L)
                }
                assertEquals(
                    "the real service reoffer should finish the current approval Activity",
                    Lifecycle.State.DESTROYED,
                    scenario.state
                )
                awaitQuiescent(blocker)
                assertEquals(
                    storedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )
            }
        } finally {
            releaseFirstLookup.countDown()
            releaseReissuedLookup.countDown()
            GuardianApprovalActivity.launchIntentLookupForTest = null
            if (blockerStarted) onMain { blocker.onDestroy() }
            fakeServiceConnectionId.set("test-service-connection-1")
            context.unregisterReceiver(requestReceiver)
            context.unregisterReceiver(invalidatedReceiver)
            context.unregisterReceiver(confirmationReceiver)
            restoreAppRuleSnapshot(context, originalSnapshot)
            runBlocking {
                dataStore.writeAppRuleOverrideState(
                    password = "",
                    state = originalSettings.appRuleOverrideState
                )
                restoreRolloverPool(context, ruleId, originalPool)
            }
        }
    }

    @Test
    fun policyReadFailureKeepsApprovalRetryableWithoutAnotherStoredWrite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val ruleId = "policy_read_failure_${System.nanoTime()}"
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue("The lifecycle test requires an unset guardian password", !originalSettings.guardianAuthConfig.isConfigured)
        val originalPool = originalSettings.appRuleRolloverState.pools[ruleId]
        val originalSnapshot = seedEligibleGrantRule(context, ruleId, "Policy read failure test")
        val storedRequests = LinkedBlockingQueue<Intent>()
        val armedFailures = LinkedBlockingQueue<Intent>()
        val requestReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED) {
                    storedRequests.offer(intent)
                }
            }
        }
        val armedReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_TEST_POLICY_READ_FAILURE_ARMED) {
                    armedFailures.offer(intent)
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            requestReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            context,
            armedReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_TEST_POLICY_READ_FAILURE_ARMED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(
                    ruleId = ruleId,
                    ruleName = "Policy read failure test",
                    targetPackageName = context.packageName
                )
            ).use { scenario ->
                scenario.onActivity { activity -> chooseSkipDuration(activity, 0) }
                val stored = storedRequests.poll(5, TimeUnit.SECONDS)
                    ?: error("The policy read failure test did not store its skip receipt")
                val storedOverrides = awaitOverrideState(context) {
                    it.skips.any { skip -> skip.ruleId == ruleId }
                }
                assertEquals(1, storedOverrides.skips.count { it.ruleId == ruleId })

                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_TEST_FAIL_POLICY_READ)
                        .setPackage(context.packageName)
                )
                assertTrue(
                    "the Activity did not arm its one-shot DataStore read failure",
                    armedFailures.poll(5, TimeUnit.SECONDS) != null
                )

                val nowWallClockMs = System.currentTimeMillis()
                val nowElapsedRealtimeMs = SystemClock.elapsedRealtime()
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID, "policy-read-failure-offer")
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT,
                            GuardianApprovalPolicyFingerprint.forSettings(
                                runBlocking { dataStore.settings.first() }
                            )
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION, 1L)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                            nowElapsedRealtimeMs + 5_000L
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                            nowWallClockMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                            nowElapsedRealtimeMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                            Long.MAX_VALUE
                        )
                )

                awaitDisplayed(R.id.approval_confirmation_retry)
                scenario.onActivity { activity ->
                    assertFalse("a policy read failure must keep the approval screen alive", activity.isFinishing)
                    assertViewVisibility(activity, R.id.approval_confirmation_progress, android.view.View.GONE)
                    assertViewVisibility(activity, R.id.approval_confirmation_retry, android.view.View.VISIBLE)
                }
                assertEquals(
                    "a failed read must not write another approval",
                    storedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )
            }
        } finally {
            context.unregisterReceiver(requestReceiver)
            context.unregisterReceiver(armedReceiver)
            restoreAppRuleSnapshot(context, originalSnapshot)
            runBlocking {
                dataStore.writeAppRuleOverrideState(
                    password = "",
                    state = originalSettings.appRuleOverrideState
                )
                restoreRolloverPool(context, ruleId, originalPool)
            }
        }
    }

    @Test
    fun deadlineOnlyAuthorizationRejectionShowsRetryFailureAndStopsChecking() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dataStore = DataStoreManager(context)
        val ruleId = "deadline_only_${System.nanoTime()}"
        val originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue(
            "The lifecycle test requires an unset guardian password",
            !originalSettings.guardianAuthConfig.isConfigured
        )
        val originalPool = originalSettings.appRuleRolloverState.pools[ruleId]
        val originalSnapshot = seedEligibleGrantRule(context, ruleId, "Deadline only test")
        val storedRequests = LinkedBlockingQueue<Intent>()
        val requestReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED) {
                    storedRequests.offer(intent)
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            requestReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(
                approvalIntent(
                    ruleId = ruleId,
                    ruleName = "Deadline only test",
                    targetPackageName = context.packageName
                )
            ).use { scenario ->
                scenario.onActivity { activity -> chooseSkipDuration(activity, 0) }
                val stored = storedRequests.poll(5, TimeUnit.SECONDS)
                    ?: error("The deadline-only test did not store its approval")
                val storedOverrides = awaitOverrideState(context) {
                    it.skips.any { skip -> skip.ruleId == ruleId }
                }
                assertEquals(1, storedOverrides.skips.count { it.ruleId == ruleId })
                awaitDisplayed(R.id.approval_confirmation_progress)

                val currentSettings = runBlocking { dataStore.settings.first() }
                val nowWallClockMs = System.currentTimeMillis()
                val nowElapsedRealtimeMs = SystemClock.elapsedRealtime()
                context.sendBroadcast(
                    Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                        .setPackage(context.packageName)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_OPERATION_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CHECK_ID,
                            stored.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS,
                            GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_EVALUATION_ZONE_ID,
                            java.time.ZoneId.systemDefault().id
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_OFFER_ID,
                            "deadline-only-authorization-offer"
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_POLICY_FINGERPRINT,
                            GuardianApprovalPolicyFingerprint.forSettings(currentSettings)
                        )
                        .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_RUNTIME_REVISION, 1L)
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_DEADLINE_ELAPSED_REALTIME_MS,
                            nowElapsedRealtimeMs - 1L
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_WALL_CLOCK_MS,
                            nowWallClockMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_CAPTURED_AT_ELAPSED_REALTIME_MS,
                            nowElapsedRealtimeMs
                        )
                        .putExtra(
                            GuardianApprovalActivity.EXTRA_CONFIRMATION_VALID_UNTIL_WALL_CLOCK_MS,
                            Long.MAX_VALUE
                        )
                )

                awaitDisplayed(R.id.approval_confirmation_retry)
                scenario.onActivity { activity ->
                    assertFalse(activity.isFinishing)
                    assertViewVisibility(
                        activity,
                        R.id.approval_confirmation_progress,
                        android.view.View.GONE
                    )
                    assertViewVisibility(
                        activity,
                        R.id.approval_confirmation_retry,
                        android.view.View.VISIBLE
                    )
                }
                assertEquals(
                    "deadline rejection must not write another approval",
                    storedOverrides,
                    runBlocking { dataStore.settings.first().appRuleOverrideState }
                )
            }
        } finally {
            context.unregisterReceiver(requestReceiver)
            restoreAppRuleSnapshot(context, originalSnapshot)
            runBlocking {
                dataStore.writeAppRuleOverrideState(
                    password = "",
                    state = originalSettings.appRuleOverrideState
                )
                restoreRolloverPool(context, ruleId, originalPool)
            }
        }
    }

    @Test
    fun approvalIsFinishedAfterItLeavesTheForeground() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val closed = CountDownLatch(1)
        val closedReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == GuardianApprovalActivity.INTENT_ACTION_CLOSED) {
                    closed.countDown()
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            closedReceiver,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_CLOSED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent()).use { scenario ->
                if (scenario.state != Lifecycle.State.DESTROYED) {
                    try {
                        scenario.moveToState(Lifecycle.State.CREATED)
                    } catch (error: IllegalStateException) {
                        if (scenario.state != Lifecycle.State.DESTROYED) throw error
                    } catch (error: AssertionError) {
                        val destroyedDuringStop = scenario.state == Lifecycle.State.DESTROYED &&
                            error.message?.contains("last lifecycle transition = \"DESTROYED\"") == true
                        if (!destroyedDuringStop) throw error
                    }
                }

                if (scenario.state != Lifecycle.State.DESTROYED) {
                    scenario.onActivity { approval ->
                        assertTrue(
                            "A backgrounded guardian approval can reappear after its restriction has ended",
                            approval.isFinishing
                        )
                    }
                }
                assertTrue("leaving the foreground must close the current approval", closed.await(2, TimeUnit.SECONDS))
            }
        } finally {
            context.unregisterReceiver(closedReceiver)
        }
    }

    @Test
    fun closingApprovalBroadcastsTheGuardianPackageLifecycleEnd() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val receivedPackage = AtomicReference<String?>()
        val closed = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                receivedPackage.set(intent?.getStringExtra("guardian_package"))
                closed.countDown()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter("neth.iecal.curbox.guardian.approval.closed"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent()).use { scenario ->
                scenario.close()
            }
            assertTrue(
                "closing the approval activity must notify the blocker",
                closed.await(2, TimeUnit.SECONDS)
            )
            assertEquals(context.packageName, receivedPackage.get())
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    private fun assertDenialReason(activity: GuardianApprovalActivity, reason: String) {
        assertTrue(
            (activity.findViewById<RadioGroup>(R.id.approval_choices)
                .getChildAt(0) as RadioButton).text.contains(reason)
        )
    }

    private fun assertDenialReasonAt(
        activity: GuardianApprovalActivity,
        index: Int,
        reason: String
    ) {
        assertTrue(
            (activity.findViewById<RadioGroup>(R.id.approval_choices)
                .getChildAt(index) as RadioButton).text.contains(reason)
        )
    }

    private fun guardianClosedReceiver(
        receivedPackage: AtomicReference<String?>,
        closed: CountDownLatch
    ): BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            receivedPackage.set(
                intent?.getStringExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE)
            )
            closed.countDown()
        }
    }

    private fun malformedApprovalIntent(denialsJson: String): Intent {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return Intent(context, GuardianApprovalActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(GuardianApprovalActivity.EXTRA_PACKAGE, context.packageName)
            putExtra(GuardianApprovalActivity.EXTRA_DENIALS, denialsJson)
        }
    }

    private fun approvalIntentWithoutPackage(reason: String): Intent =
        approvalIntent(reason).apply {
            removeExtra(GuardianApprovalActivity.EXTRA_PACKAGE)
        }

    private fun chooseSkipDuration(activity: GuardianApprovalActivity, position: Int) {
        activity.findViewById<android.view.View>(R.id.approval_skip_rule).performClick()
        val dialogsField = GuardianApprovalActivity::class.java.getDeclaredField("ownedDialogs").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val dialogs = dialogsField.get(activity) as Set<androidx.appcompat.app.AlertDialog>
        val dialog = dialogs.lastOrNull()
            ?: error("The skip duration dialog was not shown: ${skipRequestState(activity)}")
        val listView = dialog.listView
        require(position in 0 until listView.adapter.count)
        listView.performItemClick(null, position, listView.adapter.getItemId(position))
    }

    // Reports why requestSkip may have returned without a dialog. The fields are private, so read them by reflection.
    private fun skipRequestState(activity: GuardianApprovalActivity): String {
        fun field(name: String): String = runCatching {
            GuardianApprovalActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
        }.fold({ it.toString() }, { "unreadable(${it.javaClass.simpleName})" })
        val skip = activity.findViewById<android.view.View>(R.id.approval_skip_rule)
        return "isFinishing=${activity.isFinishing}, isDestroyed=${activity.isDestroyed}, " +
            "isDestroying=${field("isDestroying")}, confirmation=${field("confirmation")}, " +
            "grantInProgress=${field("grantInProgress")}, " +
            "selectedRuleId=${field("selectedRuleId")}, skipVisibility=${skip?.visibility}, " +
            "skipHasOnClickListeners=${skip?.hasOnClickListeners()}"
    }

    private fun assertViewVisibility(
        activity: GuardianApprovalActivity,
        viewId: Int,
        expectedVisibility: Int
    ) {
        assertEquals(
            "Unexpected visibility for view id $viewId",
            expectedVisibility,
            activity.findViewById<android.view.View>(viewId).visibility
        )
    }

    private fun resetGuardianOverrides(context: Context) {
        assertTrue(
            "Guardian lifecycle tests require an unset guardian password",
            runBlocking { DataStoreManager(context).clearGuardianPassword() }
        )
        assertTrue(
            runBlocking {
                DataStoreManager(context).writeAppRuleOverrideState(
                    password = "",
                    state = AppRuleOverrideState()
                )
            }
        )
    }

    private fun seedEligibleGrantRule(
        context: Context,
        ruleId: String,
        ruleName: String
    ): AppRuleSnapshot {
        val dataStore = DataStoreManager(context)
        val settings = runBlocking { dataStore.settings.first() }
        val delayConfig = settings.settingsChangeDelayConfig2
        val hasPendingAppRuleEdit = delayConfig.pendingChanges.any {
            it.field == GatedSettingsField.APP_RULES.name
        }
        assumeTrue(
            "Guardian lifecycle UI tests require immediate app-rule writes so their fixture can be restored",
            !hasPendingAppRuleEdit &&
                (!delayConfig.isEnabled || delayConfig.delayMinutes == 0) &&
                (!delayConfig.requireTamperProtectionOff ||
                    !settings.antiUninstallConfig2.isEnabled)
        )

        val originalSnapshot = settings.appRuleSnapshot
        val testRule = AppRule(
            id = ruleId,
            name = ruleName,
            allowedMinutes = Long.MAX_VALUE / 60_000L
        )
        val seededSnapshot = originalSnapshot.copy(
            appRules = originalSnapshot.appRules.filterNot { it.id == ruleId } + testRule
        ).normalized()
        try {
            assertTrue(runBlocking { dataStore.updateAppRuleSnapshot(seededSnapshot) })
            runBlocking {
                withTimeout(5_000L) {
                    dataStore.settings.first { it.appRuleSnapshot == seededSnapshot }
                }
            }
        } catch (error: Throwable) {
            restoreAppRuleSnapshot(context, originalSnapshot)
            throw error
        }
        return originalSnapshot
    }

    /**
     * Seeds a rule that denies [targetPackage] until a guardian skip is stored. Unlike
     * [seedEligibleGrantRule], whose rule matches no package, this keeps the approval screen open
     * under a live blocker, because the blocker auto dismisses the screen once the target is allowed.
     */
    private fun seedDeniedRule(
        context: Context,
        ruleId: String,
        ruleName: String,
        targetPackage: String
    ): AppRuleSnapshot {
        val dataStore = DataStoreManager(context)
        val settings = runBlocking { dataStore.settings.first() }
        val delayConfig = settings.settingsChangeDelayConfig2
        val hasPendingAppRuleEdit = delayConfig.pendingChanges.any {
            it.field == GatedSettingsField.APP_RULES.name
        }
        assumeTrue(
            "Guardian lifecycle UI tests require immediate app-rule writes so their fixture can be restored",
            !hasPendingAppRuleEdit &&
                (!delayConfig.isEnabled || delayConfig.delayMinutes == 0) &&
                (!delayConfig.requireTamperProtectionOff ||
                    !settings.antiUninstallConfig2.isEnabled)
        )

        val originalSnapshot = settings.appRuleSnapshot
        val group = AppRuleAppGroup.create("$ruleName group", listOf(targetPackage))
        val testRule = AppRule(
            id = ruleId,
            name = ruleName,
            allowedMinutes = 0L,
            scope = AppRuleScope.forGroup(group.id)
        )
        val seededSnapshot = originalSnapshot.copy(
            appGroups = originalSnapshot.appGroups + group,
            appRules = originalSnapshot.appRules.filterNot { it.id == ruleId } + testRule
        ).normalized()
        try {
            assertTrue(runBlocking { dataStore.updateAppRuleSnapshot(seededSnapshot) })
            runBlocking {
                withTimeout(5_000L) {
                    dataStore.settings.first { it.appRuleSnapshot == seededSnapshot }
                }
            }
        } catch (error: Throwable) {
            restoreAppRuleSnapshot(context, originalSnapshot)
            throw error
        }
        return originalSnapshot
    }

    private fun seedActiveRuleWithoutRefresh(
        context: Context,
        ruleId: String,
        ruleName: String
    ): AppRuleSnapshot {
        val settings = runBlocking { DataStoreManager(context).settings.first() }
        val originalSnapshot = settings.appRuleSnapshot
        val testRule = AppRule(
            id = ruleId,
            name = ruleName,
            allowedMinutes = Long.MAX_VALUE / 60_000L
        )
        val seededSnapshot = originalSnapshot.copy(
            appRules = originalSnapshot.appRules.filterNot { it.id == ruleId } + testRule
        ).normalized()
        writeAppRuleSnapshotDirectlyForTest(context, seededSnapshot)
        return originalSnapshot
    }

    private fun writeAppRuleSnapshotDirectlyForTest(context: Context, snapshot: AppRuleSnapshot) {
        val storeField = DataStoreManager::class.java.getDeclaredField("settingsDataStore").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val store = storeField.get(DataStoreManager(context)) as androidx.datastore.core.DataStore<Settings>
        runBlocking {
            store.updateData { current -> current.copy(appRuleSnapshot = snapshot.normalized()) }
        }
    }

    private fun restoreAppRuleSnapshot(context: Context, snapshot: AppRuleSnapshot) {
        val normalizedSnapshot = snapshot.normalized()
        val dataStore = DataStoreManager(context)
        assertTrue(runBlocking { dataStore.updateAppRuleSnapshot(normalizedSnapshot) })
        runBlocking {
            withTimeout(5_000L) {
                dataStore.settings.first { it.appRuleSnapshot == normalizedSnapshot }
            }
        }
    }

    private suspend fun restoreRolloverPool(
        context: Context,
        ruleId: String,
        originalPool: RuleRolloverPool?
    ) {
        val manager = DataStoreManager(context)
        val storeField = DataStoreManager::class.java.getDeclaredField("settingsDataStore").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val store = storeField.get(manager) as androidx.datastore.core.DataStore<Settings>
        store.updateData { current ->
            val pools = current.appRuleRolloverState.pools.toMutableMap()
            if (originalPool == null) {
                pools.remove(ruleId)
            } else {
                pools[ruleId] = originalPool
            }
            current.copy(
                appRuleRolloverState = current.appRuleRolloverState.copy(pools = pools)
            )
        }
    }

    private fun awaitDisplayed(
        viewId: Int,
        inDialog: Boolean = false,
        timeoutMs: Long = 5_000L
    ) = awaitDisplayed(withId(viewId), inDialog, timeoutMs)

    private fun awaitDisplayed(
        matcher: Matcher<View>,
        inDialog: Boolean = false,
        timeoutMs: Long = 5_000L
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastFailure: Throwable?
        do {
            instrumentation.waitForIdleSync()
            try {
                val interaction = onView(matcher)
                if (inDialog) interaction.inRoot(isDialog())
                interaction.check(matches(isDisplayed()))
                return
            } catch (error: NoMatchingViewException) {
                lastFailure = error
            } catch (error: NoMatchingRootException) {
                lastFailure = error
            } catch (error: AssertionError) {
                lastFailure = error
            }
            SystemClock.sleep(50L)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $matcher to be displayed", lastFailure)
    }

    private fun awaitChoiceCount(
        scenario: ActivityScenario<GuardianApprovalActivity>,
        expected: Int,
        timeoutMs: Long = 5_000L
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastCount = -1
        do {
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                lastCount = activity.findViewById<RadioGroup>(R.id.approval_choices).childCount
            }
            if (lastCount == expected) return
            SystemClock.sleep(50L)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError(
            "Timed out waiting for approval_choices to have $expected children; last childCount=$lastCount"
        )
    }

    private fun awaitDenialReason(
        scenario: ActivityScenario<GuardianApprovalActivity>,
        reason: String,
        timeoutMs: Long = 5_000L
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastText = ""
        do {
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                lastText = (activity.findViewById<RadioGroup>(R.id.approval_choices)
                    .getChildAt(0) as? RadioButton)?.text?.toString().orEmpty()
            }
            if (lastText.contains(reason)) return
            SystemClock.sleep(50L)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for the first denial to contain \"$reason\"; last text=\"$lastText\"")
    }

    /**
     * Proves the live activity has already run the receivers of broadcasts sent before this call.
     * waitForIdleSync cannot do that: system_server delivers the broadcast later. A state request
     * is answered with an OPENED broadcast, and the activity handles broadcasts in the order sent,
     * so that answer cannot arrive before the earlier ones were handled. A reused screen also
     * sends OPENED with the previous request id, so only an answer without it counts.
     */
    private fun awaitEarlierBroadcastsHandled(context: Context, timeoutMs: Long = 5_000L) {
        val connectionId = fakeServiceConnectionId.get()
        openedBroadcasts.clear()
        context.sendBroadcast(
            Intent(GuardianApprovalActivity.INTENT_ACTION_STATE_REQUEST)
                .setPackage(context.packageName)
                .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, connectionId)
        )
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val opened = openedBroadcasts.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (opened.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID) == connectionId &&
                !opened.hasExtra(GuardianApprovalActivity.EXTRA_PREVIOUS_SCREEN_REQUEST_ID)
            ) return
        }
        throw AssertionError("The activity did not answer the state request, so earlier broadcasts may be undelivered")
    }

    private fun awaitDialogViewDismissed(viewId: Int, timeoutMs: Long = 5_000L) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            instrumentation.waitForIdleSync()
            try {
                onView(withId(viewId))
                    .inRoot(isDialog())
                    .check(matches(isDisplayed()))
            } catch (_: NoMatchingViewException) {
                return
            } catch (_: NoMatchingRootException) {
                return
            } catch (_: AssertionError) {
                return
            }
            SystemClock.sleep(50L)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Dialog view $viewId did not disappear")
    }

    private fun awaitOverrideState(
        context: Context,
        predicate: (AppRuleOverrideState) -> Boolean
    ): AppRuleOverrideState = runBlocking {
        withTimeout(5_000L) {
            DataStoreManager(context).settings
                .first { predicate(it.appRuleOverrideState) }
                .appRuleOverrideState
        }
    }

    private fun approvalIntent(
        ruleId: String = "test_rule",
        ruleName: String = "Test Rule",
        reason: String = "Daily limit reached",
        targetPackageName: String? = null
    ): Intent {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val denials = listOf(
            AppRuleGuardianDenial(
                ruleId = ruleId,
                ruleName = ruleName,
                reason = reason
            )
        )
        return AppRuleBlocker.createGuardianApprovalIntent(
            context = context,
            packageName = targetPackageName ?: context.packageName,
            denials = denials
        )
    }

    private class RecordingGuardianService : BaseBlockingService() {
        fun attach(context: Context) {
            attachBaseContext(context)
        }

        override fun startActivity(intent: Intent) = Unit
    }
}
