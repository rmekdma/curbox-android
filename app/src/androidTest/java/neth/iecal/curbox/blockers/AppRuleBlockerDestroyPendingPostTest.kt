package neth.iecal.curbox.blockers

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.LiveRuleNotificationModel
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * What a destroy leaves behind when a post to the main looper is still waiting. Each test holds
 * one post in the owner queue, so destroy's own `removeAll` cannot drop it, then destroys, then
 * lets the held post run on main. The post is the late arrival that every other guard must
 * refuse. Each test has a pair that does the same without the destroy and must see the effect, so
 * "no effect" cannot come from a post that never ran or an effect that never happens.
 *
 * It reads only what a user or a caller sees: notifications published, broadcasts sent, screens
 * covered. It does not read permits or counters, so it stays valid
 * when they are deleted.
 *
 * The pending posts covered:
 * - the live notification publish, posted after its IO preparation is done;
 * - the guardian result handler, posted after the store read;
 * - the delayed visible application check, the one post that holds an effect permit while it waits.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerDestroyPendingPostTest {
    @Test
    fun notificationPostPendingAtDestroyPublishesNothing() {
        val ownerPost = HoldingOwnerPost()
        Fixture(ownerPost).use { fixture ->
            val held = fixture.setupWithHeldNotificationPost()
            assertTrue("published before the post ran", fixture.publications.isEmpty())

            fixture.destroy()
            fixture.runOnMain(held)
            awaitQuiescent(fixture.blocker)

            assertTrue("a destroyed blocker published: ${fixture.publications}", fixture.publications.isEmpty())
        }
    }

    @Test
    fun aHeldNotificationPostPublishesWhenNothingDestroysIt() {
        val ownerPost = HoldingOwnerPost()
        Fixture(ownerPost).use { fixture ->
            val held = fixture.setupWithHeldNotificationPost()
            assertTrue("published before the post ran", fixture.publications.isEmpty())

            fixture.runOnMain(held)
            awaitQuiescent(fixture.blocker)

            assertEquals(1, fixture.publications.size)
        }
    }

    @Test
    fun visibleCheckPostPendingAtDestroyCoversNothing() {
        val ownerPost = HoldingOwnerPost()
        Fixture(ownerPost, front = DENIED).use { fixture ->
            val held = fixture.setupWithHeldVisibleCheckPost()
            assertTrue("the screen was looked at before the post ran", fixture.kinds.isEmpty())

            fixture.destroy()
            fixture.runOnMain(held)
            awaitQuiescent(fixture.blocker)

            assertTrue("a destroyed blocker looked at the screen: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun aHeldVisibleCheckPostCoversTheAppWhenNothingDestroysIt() {
        val ownerPost = HoldingOwnerPost()
        Fixture(ownerPost, front = DENIED).use { fixture ->
            val held = fixture.setupWithHeldVisibleCheckPost()
            assertTrue("the screen was looked at before the post ran", fixture.kinds.isEmpty())

            fixture.runOnMain(held)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertTrue(ObservationKind.RECONNECT in fixture.kinds)
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
        }
    }

    @Test
    fun guardianResultPostPendingAtDestroySendsNoResult() {
        val ownerPost = HoldingOwnerPost()
        val outcomeSeen = AtomicBoolean(false)
        createConfirmationHostFixture(
            includeRemainingRule = false,
            wrapSettingsInput = { real -> holdAfterGuardianOutcome(real, outcomeSeen, ownerPost) },
            ownerPost = ownerPost
        ).use { fixture ->
            val held = submitCheckAndAwaitHeldResult(fixture, outcomeSeen, ownerPost)
            assertTrue("a result was sent before the post ran", fixture.confirmationResults().isEmpty())

            onMain { fixture.blocker.onDestroy() }
            onMain { held.run() }
            awaitQuiescent(fixture.blocker)

            assertTrue(
                "a destroyed blocker sent a result: ${fixture.confirmationResults()}",
                fixture.confirmationResults().isEmpty()
            )
        }
    }

    @Test
    fun aHeldGuardianResultPostSendsTheResultWhenNothingDestroysIt() {
        val ownerPost = HoldingOwnerPost()
        val outcomeSeen = AtomicBoolean(false)
        createConfirmationHostFixture(
            includeRemainingRule = false,
            wrapSettingsInput = { real -> holdAfterGuardianOutcome(real, outcomeSeen, ownerPost) },
            ownerPost = ownerPost
        ).use { fixture ->
            val allowed = fixture.service.expectBroadcast {
                it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) == fixture.checkId &&
                    it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                    GuardianApprovalActivity.CONFIRMATION_STATUS_ALLOWED
            }
            val held = submitCheckAndAwaitHeldResult(fixture, outcomeSeen, ownerPost)
            assertTrue("a result was sent before the post ran", fixture.confirmationResults().isEmpty())

            onMain { held.run() }

            allowed.awaitBroadcast("ALLOWED result of the held post")
        }
    }

    /**
     * Wraps the store read that comes right before the "guardian outcome" post. Once the worker's
     * guardian outcome was seen, the end of the next read arms the hold for this thread, so the
     * very next post of this thread is the one held. Other posts go to main as usual.
     */
    private fun holdAfterGuardianOutcome(
        real: AppRuleSettingsInput,
        outcomeSeen: AtomicBoolean,
        ownerPost: HoldingOwnerPost
    ): AppRuleSettingsInput = object : AppRuleSettingsInput by real {
        override suspend fun readCurrent(): Settings {
            val settings = real.readCurrent()
            if (outcomeSeen.compareAndSet(true, false)) ownerPost.holdNextPostOf(Thread.currentThread())
            return settings
        }
    }

    private fun submitCheckAndAwaitHeldResult(
        fixture: ConfirmationHostFixture,
        outcomeSeen: AtomicBoolean,
        ownerPost: HoldingOwnerPost
    ): Runnable {
        val previous = fixture.blocker.decisionOutcomeSinkObserver
        fixture.blocker.decisionOutcomeSinkObserver = { outcome ->
            previous?.invoke(outcome)
            if (outcome is DecisionOutcome.GuardianApprovalEvaluationReady &&
                outcome.request.operationId == fixture.operationId
            ) {
                outcomeSeen.set(true)
            }
        }
        fixture.openScreenAndSubmitCheck()
        return ownerPost.awaitHeld()
    }

    /**
     * The main looper, except that [holdNextPostOf] keeps the next post of one thread. [removeAll]
     * reaches only what main still holds, as in production, so a kept task survives destroy and
     * runs only when the test says. A held delayed post is reported as accepted.
     */
    internal class HoldingOwnerPost : OwnerPost {
        private val main = MainHandlerOwnerPost()
        private val holdThread = AtomicReference<Thread?>(null)
        private val held = LinkedBlockingQueue<Runnable>()

        fun holdNextPostOf(thread: Thread) = holdThread.set(thread)

        fun awaitHeld(): Runnable =
            checkNotNull(held.poll(WAIT_MS, TimeUnit.MILLISECONDS)) { "no task was held" }

        private fun takeHold(): Boolean {
            val thread = Thread.currentThread()
            return holdThread.get() === thread && holdThread.compareAndSet(thread, null)
        }

        override fun post(task: Runnable) {
            if (takeHold()) held.add(task) else main.post(task)
        }

        override fun postDelayed(task: Runnable, delayMs: Long): Boolean {
            if (takeHold()) {
                held.add(task)
                return true
            }
            return main.postDelayed(task, delayMs)
        }

        override fun remove(task: Runnable) = main.remove(task)

        override fun isOwnerThread(): Boolean = main.isOwnerThread()

        override fun removeAll() = main.removeAll()
    }

    private class RecordingEffects : AppRuleEffects {
        val homeCount = AtomicInteger()

        override fun pressHome() {
            homeCount.incrementAndGet()
        }

        override fun startActivity(intent: android.content.Intent) = Unit
    }

    /** One spent session of [DENIED] today, so its one minute allowance is gone. */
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

    /** Delivers [settings] once and then stays subscribed, so no second value ever arrives. */
    private class OneValueInput(private val settings: Settings) : AppRuleSettingsInput {
        override val updates: Flow<Settings> = flow {
            emit(settings)
            awaitCancellation()
        }

        override suspend fun readCurrent(): Settings = settings
    }

    private class Fixture(
        private val ownerPost: HoldingOwnerPost,
        @Volatile var front: String? = null
    ) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val service = RecordingService().also {
            it.attach(instrumentation.targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        val kinds = CopyOnWriteArrayList<ObservationKind>()
        val windows = RecordingBlockOverlayWindows()
        val effects = RecordingEffects()
        val publications = CopyOnWriteArrayList<LiveRuleNotificationModel>()
        val blocker: AppRuleBlocker

        init {
            val now = System.currentTimeMillis()
            val source = DeterministicForegroundObservationSource { trigger ->
                kinds += trigger.kind
                facts(trigger.requestedAtWallMs, trigger.requestedAtElapsedMs, trigger.kind, front)
            }
            blocker = AppRuleBlocker(
                depsFactory = { host, context ->
                    DefaultAppRuleDepsFactory.create(host, context).copy(
                        settingsInput = OneValueInput(deniedSettings()),
                        sessionRepository = SpentSessions(now),
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(DENIED, ALLOWED) },
                            essentialReader = { emptySet() }
                        ),
                        foregroundObservationSource = source,
                        effects = effects,
                        newWakeScheduler = { FakeWakeScheduler() },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                },
                ownerPost = ownerPost
            ).apply {
                notificationPublicationObserver = { publications += it }
            }
        }

        /**
         * Sets up and returns the live notification publish post, held after its IO preparation.
         * Ready means the first settings were applied, which is what starts that preparation.
         */
        fun setupWithHeldNotificationPost(): Runnable {
            val armed = AtomicBoolean(true)
            blocker.notificationBeforeFrameworkCallObserver = { _ ->
                if (armed.compareAndSet(true, false)) ownerPost.holdNextPostOf(Thread.currentThread())
            }
            onMain { blocker.setup(service) }
            val held = ownerPost.awaitHeld()
            awaitReady(blocker)
            return held
        }

        /** Sets up and returns the first delayed visible check post, held after the blocker accepted it. */
        fun setupWithHeldVisibleCheckPost(): Runnable {
            val armed = AtomicBoolean(true)
            blocker.handlerBeforeFrameworkPostObserver = {
                if (armed.compareAndSet(true, false)) ownerPost.holdNextPostOf(Thread.currentThread())
            }
            onMain { blocker.setup(service) }
            val held = ownerPost.awaitHeld()
            awaitReady(blocker)
            return held
        }

        fun destroy() = onMain { blocker.onDestroy() }

        fun runOnMain(task: Runnable) = onMain { task.run() }

        fun awaitHome() {
            val deadline = SystemClock.elapsedRealtime() + WAIT_MS
            while (effects.homeCount.get() == 0 && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Home was never sent", effects.homeCount.get() > 0)
        }

        override fun close() {
            destroy()
        }
    }

    private companion object {
        const val DENIED = "com.example.denied"
        const val ALLOWED = "com.example.allowed"
        const val GROUP = "denied-group"
        const val WAIT_MS = 10_000L

        fun deniedSettings() = Settings(
            appRuleSnapshot = AppRuleSnapshot(
                appGroups = listOf(
                    AppRuleAppGroup(id = GROUP, name = "Denied", selectedPackages = listOf(DENIED))
                ),
                appRules = listOf(
                    AppRule(
                        id = "denied-rule",
                        name = "Denied rule",
                        weekdays = (0..6).toSet(),
                        startMinute = 0,
                        endMinute = 0,
                        scope = AppRuleScope.forGroup(GROUP),
                        allowedMinutes = 1L
                    )
                )
            )
        )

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
