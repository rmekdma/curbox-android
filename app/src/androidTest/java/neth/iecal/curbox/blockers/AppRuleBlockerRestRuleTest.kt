package neth.iecal.curbox.blockers

import neth.iecal.curbox.domain.apprules.sinceGeneration
import android.content.BroadcastReceiver
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleRestConfig
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AtomicRestCycleStore
import neth.iecal.curbox.domain.apprules.AppRuleEnforcement
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class AppRuleBlockerRestRuleTest {
    @Test
    fun switchingTargetAppsKeepsOneUsageLimitAndDismissesAfterRest() {
        RestService().use { fixture ->
            fixture.observe(READER)
            fixture.advance(40_000L)
            fixture.observe(GAME)
            fixture.awaitWakeIn(20_000L)
            fixture.advance(19_999L)
            assertNull(fixture.approval.get())

            fixture.advance(1L)
            val request = fixture.awaitApproval(GAME)
            fixture.openApproval(request)
            fixture.observe(fixture.service.packageName)
            fixture.awaitWakeIn(60_000L)

            fixture.advance(59_999L)
            assertNull(fixture.dismissal())
            fixture.advance(1L)
            fixture.awaitDismissal(request)

            fixture.closeApproval(request, GAME)
            fixture.awaitWakeIn(60_000L)
            fixture.advance(60_000L)
            fixture.awaitApproval(GAME)
        }
    }

    @Test
    fun anOpenGuardianIsNotDismissedWhileTheStoredRulesDifferFromTheAppliedOnes() {
        RestService().use { fixture ->
            fixture.observe(READER)
            fixture.advance(40_000L)
            fixture.observe(GAME)
            fixture.awaitWakeIn(20_000L)
            fixture.advance(20_000L)
            val request = fixture.awaitApproval(GAME)
            fixture.openApproval(request)
            fixture.observe(fixture.service.packageName)
            fixture.awaitWakeIn(60_000L)

            // Another rule reached the store, but the collector has not applied it yet. The applied
            // rules say the rest is over, and that verdict is out of date.
            fixture.store.settings = fixture.store.settings.copy(
                appRuleSnapshot = fixture.store.settings.appRuleSnapshot.let { stored ->
                    stored.copy(appRules = stored.appRules + stored.appRules.single().copy(id = "stricter"))
                }
            )
            val readsBefore = fixture.store.reads
            fixture.advance(60_000L)

            fixture.awaitStoreRead(readsBefore)
            SystemClock.sleep(300L)
            assertNull(
                "an evaluation of rules older than the store must not close the guardian screen",
                fixture.dismissal()
            )
        }
    }

    @Test
    fun anOpenGuardianIsDismissedWhenTheStoredRulesEqualTheAppliedOnes() {
        RestService().use { fixture ->
            fixture.observe(READER)
            fixture.advance(40_000L)
            fixture.observe(GAME)
            fixture.awaitWakeIn(20_000L)
            fixture.advance(20_000L)
            val request = fixture.awaitApproval(GAME)
            fixture.openApproval(request)
            fixture.observe(fixture.service.packageName)
            fixture.awaitWakeIn(60_000L)

            fixture.advance(60_000L)

            fixture.awaitDismissal(request)
        }
    }

    @Test
    fun aDismissalIsNotSentWhenTheRulesChangeOnMainAfterTheStoreRead() {
        RestService().use { fixture ->
            fixture.reachOpenGuardianAtTheEndOfRest()
            fixture.holdDismissalPostAfterTheStoreRead()
            fixture.advance(60_000L)
            val held = fixture.awaitHeldDismissalPost()

            // The store read matched the rules the runtime had. Main then applies a stricter rule
            // set, so the verdict that waits in the post is out of date.
            fixture.applyStricterRulesOnMain()
            fixture.runOnMain(held)
            awaitQuiescent(fixture.blocker)

            assertNull(
                "a verdict made before the rules changed on main must not close the guardian screen",
                fixture.dismissal()
            )
        }
    }

    @Test
    fun aDismissalPostPendingAtDestroySendsNothing() {
        RestService().use { fixture ->
            fixture.reachOpenGuardianAtTheEndOfRest()
            fixture.holdDismissalPostAfterTheStoreRead()
            fixture.advance(60_000L)
            val held = fixture.awaitHeldDismissalPost()

            fixture.destroy()
            fixture.runOnMain(held)
            awaitQuiescent(fixture.blocker)

            assertNull("a destroyed blocker closed the guardian screen", fixture.dismissal())
        }
    }

    @Test
    fun aHeldDismissalPostSendsExactlyOneDismissalWhenNothingChanged() {
        RestService().use { fixture ->
            val request = fixture.reachOpenGuardianAtTheEndOfRest()
            fixture.holdDismissalPostAfterTheStoreRead()
            fixture.advance(60_000L)
            val held = fixture.awaitHeldDismissalPost()

            fixture.runOnMain(held)
            fixture.awaitDismissal(request)
            awaitQuiescent(fixture.blocker)

            assertEquals(1, fixture.dismissalCount())
        }
    }

    @Test
    fun reconnectKeepsConfirmedUseWithoutCountingItTwice() {
        RestService().use { fixture ->
            fixture.observe(READER)
            fixture.advance(30_000L)
            fixture.observe(GAME)
            fixture.reconnect()
            fixture.observe(READER)
            fixture.awaitWakeIn(30_000L)
            fixture.advance(29_999L)
            assertNull(fixture.approval.get())
            fixture.advance(1L)
            fixture.awaitApproval(READER)
        }
    }

    @Test
    fun screenOffCountsAsRestEvenWithAStaleTargetWindow() {
        RestService().use { fixture ->
            fixture.observe(READER)
            fixture.awaitWakeIn(60_000L)
            fixture.advance(60_000L)
            val request = fixture.awaitApproval(READER)
            fixture.openApproval(request)

            fixture.screenOff()
            fixture.awaitWakeIn(60_000L)
            fixture.advance(59_999L)
            assertNull(fixture.dismissal())
            fixture.advance(1L)
            fixture.awaitDismissal(request)
        }
    }

    @Test
    fun restBeforeTheBlockAlsoCountsOnTheApprovalScreen() {
        RestService().use { fixture ->
            fixture.observe(READER)
            fixture.advance(20_000L)
            fixture.observe(fixture.service.packageName)
            fixture.advance(40_000L)
            fixture.observe(READER)
            fixture.awaitWakeIn(40_000L)
            fixture.advance(40_000L)
            val request = fixture.awaitApproval(READER)
            fixture.openApproval(request)
            fixture.observe(fixture.service.packageName)
            fixture.awaitWakeIn(20_000L)
            fixture.advance(20_000L)
            fixture.awaitDismissal(request)
        }
    }

    @Test
    fun restAgingOutDuringApprovalDoesNotDismissItEarly() {
        RestService(AppRuleRestConfig(2L, 2L, 1L)).use { fixture ->
            fixture.observe(READER)
            fixture.advance(30_000L)
            fixture.observe(fixture.service.packageName)
            fixture.advance(40_000L)
            fixture.observe(READER)
            fixture.awaitWakeIn(90_000L)
            fixture.advance(90_000L)
            val request = fixture.awaitApproval(READER)
            fixture.openApproval(request)
            fixture.observe(fixture.service.packageName)
            fixture.awaitWakeIn(60_000L)
            fixture.advance(59_999L)
            assertNull(fixture.dismissal())
            fixture.advance(1L)
            fixture.awaitDismissal(request)
        }
    }

    @Test
    fun useCountsAgainAfterTheOpenGuardianScreenProcessDies() {
        RestService().use { fixture ->
            val process = FakeScreenProcess()
            fixture.openApproval(guardianScreenFor(READER), process)
            process.die()

            fixture.observe(READER)
            fixture.awaitWakeIn(60_000L)
            fixture.advance(59_999L)
            assertNull(fixture.approval.get())
            fixture.advance(1L)
            fixture.awaitApproval(READER)
        }
    }

    @Test
    fun useDoesNotCountWhileTheGuardianScreenProcessLives() {
        RestService().use { fixture ->
            fixture.openApproval(guardianScreenFor(READER), FakeScreenProcess())

            fixture.observe(READER)
            fixture.advance(2 * MINUTE)
            fixture.observe(READER)
            assertNull(fixture.approval.get())
        }
    }

    private fun guardianScreenFor(packageName: String): Intent = Intent()
        .putExtra(GuardianApprovalActivity.EXTRA_PACKAGE, packageName)
        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, "open-screen")

    @Test
    fun qualifyingRestFragmentsResetBeforeTheLimitIsReached() {
        RestService(AppRuleRestConfig(60L, 10L, 5L)).use { fixture ->
            fixture.observe(READER)
            fixture.advance(40 * MINUTE)
            repeat(2) {
                fixture.observe(fixture.service.packageName)
                fixture.advance(2 * MINUTE)
                fixture.observe(READER)
                fixture.advance(MINUTE)
            }
            fixture.observe(fixture.service.packageName)
            fixture.awaitWakeIn(MINUTE)
            fixture.advance(MINUTE)
            fixture.observe(READER)
            fixture.awaitWakeIn(60 * MINUTE)
            fixture.advance(60 * MINUTE - 1L)
            assertNull(fixture.approval.get())
            fixture.advance(1L)
            fixture.awaitApproval(READER)
        }
    }

    @Test
    fun excludedGroupUsageCountsAsRestForAllApps() {
        val excluded = AppRuleAppGroup("excluded", "Excluded", listOf(GAME))
        RestService(scope = AppRuleScope(includeAllApps = true, excludedGroupIds = setOf(excluded.id)), groups = listOf(excluded)).use { fixture ->
            fixture.observe(READER)
            fixture.advance(40_000L)
            fixture.observe(GAME)
            fixture.advance(60_000L)
            assertNull(fixture.approval.get())
            fixture.observe(READER)
            fixture.awaitWakeIn(60_000L)
            fixture.advance(60_000L)
            fixture.awaitApproval(READER)
        }
    }

    @Test
    fun includedGroupsShareOneLimitAndOutsideUsageCountsAsRest() {
        val first = AppRuleAppGroup("first", "First", listOf(READER, GAME))
        val second = AppRuleAppGroup("second", "Second", listOf(GAME))
        RestService(scope = AppRuleScope(includedGroupIds = setOf(first.id, second.id)), groups = listOf(first, second)).use { fixture ->
            fixture.observe(READER)
            fixture.advance(40_000L)
            fixture.observe(OUTSIDE)
            fixture.advance(60_000L)
            assertNull(fixture.approval.get())
            fixture.observe(READER)
            fixture.advance(40_000L)
            fixture.observe(GAME)
            fixture.awaitWakeIn(20_000L)
            fixture.advance(20_000L)
            fixture.awaitApproval(GAME)
        }
    }

    private class RestService(
        restConfig: AppRuleRestConfig = AppRuleRestConfig(1L, 2L, 1L),
        scope: AppRuleScope = AppRuleScope.allApps(),
        groups: List<AppRuleAppGroup> = emptyList(),
        private val ownerPost: HoldingOwnerPost = HoldingOwnerPost()
    ) : AutoCloseable {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val approval = AtomicReference<Intent?>()
        private val storageDirectory = java.io.File(service.cacheDir, "rest-rule-test-${System.nanoTime()}").apply { mkdirs() }
        // Noon, because the tests move the clock by up to a few hours. From the real time an advance
        // can cross the 04:00 use day boundary, which wakes a second dismissal check of its own.
        private val clock = FakeWakeScheduler(
            initialWallClockMs = LocalDate.now().atTime(12, 0)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        )
        private val processed = AtomicInteger()
        private val screens = AtomicInteger()
        @Volatile private var rootPackage = READER
        @Volatile private var interactive = true
        // The blocker's own screen provider stays for its non observation reads. Display state is
        // explicit here and follows the same flag, so screenOff() flips both together.
        private val observation = SnapshotForegroundObservation(
            activeWindow = { AppRuleBlocker.ActiveWindowSnapshot(rootPackage) },
            applicationWindows = {
                AppRuleBlocker.ApplicationWindowSnapshot(
                    packages = setOf(rootPackage),
                    hasApplicationWindow = true,
                    hasUnknownApplicationWindow = false
                )
            },
            displayState = {
                SnapshotForegroundObservation.displayStateOf(interactive, keyguardLocked = false)
            }
        )

        // The runtime and the settings store start from this one snapshot, so the store equals what
        // the runtime applied until a test changes it.
        private val appliedSnapshot = AppRuleSnapshot(
            appGroups = groups,
            appRules = listOf(
                AppRule(
                    id = "break",
                    name = "Rest",
                    scope = scope,
                    restConfig = restConfig,
                    guardianExtraTimeAllowed = false
                )
            )
        )
        val store = StoredSettingsInput(Settings(appRuleSnapshot = appliedSnapshot))

        val blocker = AppRuleBlocker(wakeScheduler = clock, ownerPost = ownerPost).apply {
            restCycleStoreProvider = { AtomicRestCycleStore(storageDirectory) }
            wallClockMsProvider = { clock.currentWallClockMs }
            elapsedRealtimeMsProvider = { clock.currentElapsedRealtimeMs }
            screenInteractiveProvider = { interactive }
            keyguardLockedProvider = { false }
            decisionOutcomeSinkObserver = { if (it is DecisionOutcome.EnforcementOutcome) processed.incrementAndGet() }
        }

        private val snapshots = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator

        init {
            val repository = EmptySessions()
            service.lastBackPressTimeStamp = 0L
            setField(blocker, "foregroundObservationSource", observation.source)
            setField(blocker, "service", service)
            // The first denied observation after the screen is gone stands for the guardian screen
            // the Activity would report, so the tests can keep driving its OPENED and CLOSED signals.
            installRecordingBlockOverlay(blocker, onShow = { packageName ->
                approval.compareAndSet(
                    null,
                    Intent()
                        .putExtra(GuardianApprovalActivity.EXTRA_PACKAGE, packageName)
                        .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, "screen-${screens.incrementAndGet()}")
                )
            })
            setField(blocker, "sessionRepository", repository)
            setField(blocker, "enforcement", AppRuleEnforcement(repository))
            setField(blocker, "setupReady", true)
            setField(blocker, "launchablePackages", setOf(READER, GAME))
            setField(blocker, "serviceConnectionId", CONNECTION)
            snapshots.accept(appliedSnapshot)
            installStoredSettingsInput(blocker, store)
            clock.deliverWakesOnMain(blocker)
        }

        /** Takes the guardian screen to the last second of the rest that will dismiss it. */
        fun reachOpenGuardianAtTheEndOfRest(): Intent {
            observe(READER)
            advance(40_000L)
            observe(GAME)
            awaitWakeIn(20_000L)
            advance(20_000L)
            val request = awaitApproval(GAME)
            openApproval(request)
            observe(service.packageName)
            awaitWakeIn(60_000L)
            return request
        }

        /**
         * Holds the "guardian dismissal" post. Its thread is the IO coroutine that reads the store
         * for the dismissal, and that coroutine does not suspend between the read and the post.
         * So the first read after this call arms the hold for that thread, and the next post of
         * the thread is the dismissal post. The first read is the dismissal's, because the
         * dismissal is the only thing here that reads the store after the guardian screen opened.
         */
        fun holdDismissalPostAfterTheStoreRead() {
            val armed = AtomicBoolean(true)
            store.afterRead = {
                if (armed.compareAndSet(true, false)) ownerPost.holdNextPostOf(Thread.currentThread())
            }
        }

        /**
         * The held dismissal post. A dismissal that left before it means the second check and the
         * send run on the reading thread, outside one main task.
         */
        fun awaitHeldDismissalPost(): Runnable {
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                if (dismissal() != null) {
                    fail("the dismissal was sent before its main post ran")
                }
                val held = ownerPost.drainHeld()
                if (held.isNotEmpty()) {
                    assertEquals("one post was held", 1, held.size)
                    return held.single()
                }
                SystemClock.sleep(10L)
            }
            fail("no dismissal post was held")
            error("unreachable")
        }

        fun applyStricterRulesOnMain() {
            val stored = appliedSnapshot
            val stricter = stored.copy(appRules = stored.appRules + stored.appRules.single().copy(id = "stricter"))
            assertTrue("the stricter rules were refused", onMain { snapshots.accept(stricter) })
        }

        fun destroy() = onMain { blocker.onDestroy() }

        fun runOnMain(task: Runnable) = onMain { task.run() }

        fun dismissalCount(): Int = service.sentBroadcasts.count {
            it.action == GuardianApprovalActivity.INTENT_ACTION_AUTO_DISMISS
        }

        fun observe(packageName: String) {
            val before = processed.get()
            rootPackage = packageName
            val event = AccessibilityFrameworkTestObjects.createEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            )
            try {
                event.packageName = packageName
                onMain { blocker.doAppRuleCheck(event) }
            } finally {
                AccessibilityFrameworkTestObjects.releaseEvent(event)
            }
            await("foreground observation for $packageName") { processed.get() > before }
        }

        fun reconnect() {
            onMain { invokePrivate(blocker, "createDecisionWorker", 1L) }
        }

        fun advance(millis: Long) = clock.advanceWhenQuiescent(blocker, millis)

        fun awaitWakeIn(millis: Long) {
            val expectedTime = clock.currentWallClockMs + millis
            await("app rule wake at $expectedTime") {
                clock.scheduledKeys().any { clock.getScheduled(it)?.dueAtWallClockMs == expectedTime }
            }
        }

        fun awaitApproval(packageName: String): Intent {
            await("cover for $packageName") { approval.get() != null }
            return checkNotNull(approval.get()).also {
                assertEquals(packageName, it.getStringExtra(GuardianApprovalActivity.EXTRA_PACKAGE))
            }
        }

        fun openApproval(intent: Intent, screenProcess: IBinder? = null) {
            receiveApprovalLifecycle(GuardianApprovalActivity.INTENT_ACTION_OPENED, intent, screenProcess)
        }

        fun closeApproval(intent: Intent, visiblePackage: String) {
            approval.set(null)
            rootPackage = visiblePackage
            receiveApprovalLifecycle(GuardianApprovalActivity.INTENT_ACTION_CLOSED, intent)
        }

        private fun receiveApprovalLifecycle(
            action: String,
            intent: Intent,
            screenProcess: IBinder? = null
        ) {
            val receiver = getField(blocker, "guardianReceiver") as BroadcastReceiver
            val lifecycle = guardianLifecycleIntent(
                action = action,
                packageName = requireNotNull(intent.getStringExtra(GuardianApprovalActivity.EXTRA_PACKAGE)),
                screenRequestId = requireNotNull(intent.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)),
                connectionId = CONNECTION,
                screenProcess = screenProcess
            ).putExtra(
                GuardianApprovalActivity.EXTRA_CLOSE_REASON,
                GuardianApprovalActivity.REASON_AUTO_DISMISSED
            )
            onMain { receiver.onReceive(service, lifecycle) }
        }

        fun screenOff() {
            val before = processed.get()
            interactive = false
            val receiver = getField(blocker, "screenReceiver") as BroadcastReceiver
            onMain { receiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF)) }
            await("screen off observation") { processed.get() > before }
        }

        fun dismissal(): Intent? = service.sentBroadcasts.firstOrNull {
            it.action == GuardianApprovalActivity.INTENT_ACTION_AUTO_DISMISS
        }

        /** Waits until a check read the store after [readsBefore], or sent a dismissal without one. */
        fun awaitStoreRead(readsBefore: Int) {
            await("check that reads the settings store") {
                store.reads > readsBefore || dismissal() != null
            }
        }

        fun awaitDismissal(request: Intent) {
            await("dismissal for the current guardian") { dismissal() != null }
            assertEquals(
                request.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID),
                dismissal()?.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
            )
        }

        private fun await(description: String, ready: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 3_000L
            while (!ready() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10L)
            assertTrue("No $description", ready())
        }

        override fun close() {
            onMain { blocker.onDestroy() }
            storageDirectory.deleteRecursively()
        }
    }

    private class EmptySessions : CurrentUseDaySessionRepository {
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

    private companion object {
        const val READER = "com.example.reader"
        const val GAME = "com.example.game"
        const val OUTSIDE = "com.example.outside"
        const val CONNECTION = "rest-test-connection"
        const val MINUTE = 60_000L
    }
}
