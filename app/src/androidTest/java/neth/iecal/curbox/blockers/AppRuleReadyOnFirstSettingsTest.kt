package neth.iecal.curbox.blockers

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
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
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The blocker becomes ready when its first settings are applied, not when setup returns. The
 * settings input is injected, so each test decides when the first settings arrive. The first read
 * waits on a plain latch: a suspending fake would be cancelled by the blocker's own cleanup and
 * could not show a read that finishes late.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleReadyOnFirstSettingsTest {
    @Test
    fun deniedAppOnScreenWhenFirstSettingsArriveIsCovered() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()

            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertTrue(ObservationKind.RECONNECT in fixture.kinds)
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun allowedAppOnScreenWhenFirstSettingsArriveIsNotCovered() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = ALLOWED
            fixture.setup()

            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            awaitQuiescent(fixture.blocker)

            assertTrue("the screen was never looked at", ObservationKind.RECONNECT in fixture.kinds)
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun inputBeforeFirstSettingsIsDropped() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()

            fixture.sendWindowEvent(DENIED)
            awaitQuiescent(fixture.blocker)

            assertFalse(fixture.blocker.isReady)
            assertTrue("the event reached the source: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun readyWorkRunsExactlyOnceAtTheReadyMoment() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.setup()
            fixture.inputs[0].awaitSubscribed()
            awaitQuiescent(fixture.blocker)
            assertEquals("ran before the first settings", 0, fixture.readyCount.get())

            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            assertEquals(1, fixture.readyCount.get())

            // Later settings are ordinary changes. They are not another ready moment.
            check(fixture.inputs[0].changes.tryEmit(deniedSettings())) { "the change was not accepted" }
            awaitQuiescent(fixture.blocker)
            assertEquals(1, fixture.readyCount.get())
        }
    }

    @Test
    fun changeDuringTheWaitBeatsTheOlderInitialRead() {
        // The read returns settings without the rule. The change flow delivers the rule while
        // the read is still waiting. The older read must not overwrite it, or the denied app is
        // let through until the next change.
        Fixture(listOf(GatedInput(Settings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.inputs[0].awaitSubscribed()

            fixture.inputs[0].changes.tryEmit(deniedSettings())
            awaitReady(fixture.blocker)
            fixture.awaitHome()
            fixture.inputs[0].release()
            awaitQuiescent(fixture.blocker)

            assertEquals(1, fixture.readyCount.get())
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun collectorRecoversFromAReadFailureAndBecomesReady() {
        // The initial read fails too, so readiness can only come from the retried collector.
        val input = GatedInput(deniedSettings(), collectFailures = 1)
        Fixture(listOf(input)).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.awaitCollected(2)
            input.awaitSubscribed()
            assertFalse("ready without any settings", fixture.blocker.isReady)

            input.changes.tryEmit(deniedSettings())
            awaitReady(fixture.blocker)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(1, fixture.readyCount.get())
            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
        }
    }

    @Test
    fun destroyWhileRetryingStopsTheRetry() {
        val input = GatedInput(deniedSettings(), collectFailures = Int.MAX_VALUE)
        Fixture(listOf(input)).use { fixture ->
            fixture.setup()
            input.awaitCollected(2) // the retry loop is live before destroy

            fixture.destroy()
            val attempts = input.collectCount()
            Thread.sleep(SECOND_RETRY_WAIT_MS) // longer than the next backoff delay

            assertEquals("the collector kept retrying after destroy", attempts, input.collectCount())
            assertFalse(fixture.blocker.isReady)
        }
    }

    @Test
    fun firstSettingsAfterDestroyDoNothing() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.destroy()

            fixture.inputs[0].release()
            fixture.inputs[0].awaitReturned()
            awaitQuiescent(fixture.blocker)
            Thread.sleep(LATE_POST_MS) // the read posts to main right after it returns

            awaitQuiescent(fixture.blocker)
            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
            assertTrue("a stale read looked at the screen: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
        }
    }

    // The blocker is single-use. A rejected setup is an assertion that production never fires.
    // AppBlockerService builds one blocker per service object and calls setup only from
    // onServiceConnected, which relies on the framework connecting a service object once (read in
    // the Android 13 AccessibilityServiceConnection source, seen across device toggles). These
    // tests pin that a rejected setup leaves no trace, so a failed reliance cannot revive a dead
    // connection.

    @Test
    fun setupAfterDestroyIsRejected() {
        Fixture(listOf(GatedInput(deniedSettings()), GatedInput(Settings()))).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.destroy()

            fixture.setup()
            fixture.inputs.forEach { it.release() }
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertEquals("the rejected setup reached the deps factory", 1, fixture.factoryCalls)
            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
            assertTrue("the rejected setup looked at the screen: ${fixture.kinds}", fixture.kinds.isEmpty())
            assertTrue(fixture.windows.shown.isEmpty())
        }
    }

    @Test
    fun setupOnABlockerThatWasOnlyDestroyedIsRejected() {
        Fixture(listOf(GatedInput(Settings()))).use { fixture ->
            fixture.destroy()

            fixture.setup()
            fixture.inputs[0].release()
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertEquals("the rejected setup reached the deps factory", 0, fixture.factoryCalls)
            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
            assertTrue(fixture.windows.shown.isEmpty())
        }
    }

    @Test
    fun secondSetupIsRejectedAndTheFirstConnectionKeepsWorking() {
        val essential = AtomicReference(setOf(DENIED))
        val inputs = listOf(GatedInput(deniedSettings()), GatedInput(Settings()))
        Fixture(inputs, essential).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an essential app was covered", fixture.windows.shown.isEmpty())

            fixture.setup()
            fixture.inputs[1].release()
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertEquals("the rejected setup reached the deps factory", 1, fixture.factoryCalls)
            assertEquals("the rejected setup ran the ready work again", 1, fixture.readyCount.get())
            assertTrue("the first connection stopped being ready", fixture.blocker.isReady)
            val scheduler = fixture.schedulers.single()
            assertTrue(
                "the rejected setup replaced the wake scheduler",
                fixture.blocker.wakeScheduler === scheduler
            )
            assertTrue("the first connection lost its wake callback", scheduler.onWake != null)

            // The first connection still enforces: its receiver is alive, and the rule it holds
            // covers the app once the package scope stops treating it as essential.
            essential.set(emptySet())
            fixture.sendRefreshBroadcast()
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun destroyWhileWaitingStopsTheSettingsCollection() {
        Fixture(listOf(GatedInput(deniedSettings()))).use { fixture ->
            fixture.setup()
            fixture.inputs[0].awaitSubscribed()

            fixture.destroy()

            assertTrue(
                "the change flow is still being collected",
                fixture.inputs[0].awaitUnsubscribed()
            )
            // A change that arrives now has no collector, so the connection stays down.
            fixture.inputs[0].changes.tryEmit(deniedSettings())
            awaitQuiescent(fixture.blocker)
            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
        }
    }

    @Test
    fun failedFirstReadLeavesTheBlockerNotReady() {
        val input = GatedInput(deniedSettings(), failure = IllegalStateException("store unreadable"))
        Fixture(listOf(input)).use { fixture ->
            fixture.setup()

            input.release()
            input.awaitReturned()
            Thread.sleep(LATE_POST_MS)
            awaitQuiescent(fixture.blocker)

            assertFalse(fixture.blocker.isReady)
            assertEquals(0, fixture.readyCount.get())
        }
    }

    @Test
    fun refreshBroadcastAppliesAnEssentialSetThatNoLongerHoldsTheApp() {
        // The app starts as essential, so its rule is ignored. Once the package reader stops
        // listing it, a refresh broadcast must bring the rule back on the app still on screen.
        val essential = AtomicReference(setOf(DENIED))
        Fixture(listOf(GatedInput(deniedSettings())), essential).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            fixture.inputs[0].release()
            awaitReady(fixture.blocker)
            // The service registers receivers in a separate step once setup is ready.
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an essential app was covered", fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())

            essential.set(emptySet())
            fixture.sendRefreshBroadcast()
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun refreshBroadcastKeepsTheAppliedSettingsAndReadsOnlyThePackageScope() {
        // The store now reads as settings without the rule, as a stale or different read would.
        // The refresh broadcast must not apply that read. Only the collector gives values, so
        // the rule from the first settings still covers the app once the package scope allows it.
        val essential = AtomicReference(setOf(DENIED))
        val input = GatedInput(deniedSettings(), current = Settings())
        Fixture(listOf(input), essential).use { fixture ->
            fixture.front = DENIED
            fixture.setup()
            input.release()
            awaitReady(fixture.blocker)
            fixture.setupReceivers()
            awaitQuiescent(fixture.blocker)
            assertTrue("an essential app was covered", fixture.windows.shown.isEmpty())

            essential.set(emptySet())
            fixture.sendRefreshBroadcast()
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    /**
     * The first read waits for [release]. [changes] is the change flow the test drives. With
     * [collectFailures] above zero the initial read fails at once, and the first [collectFailures]
     * collections of [changes] fail with an IOException before they subscribe.
     */
    private class GatedInput(
        private val settings: Settings,
        private val failure: Exception? = null,
        private val collectFailures: Int = 0,
        private val current: Settings? = null
    ) : AppRuleSettingsInput {
        private val released = CountDownLatch(1)
        private val returned = CountDownLatch(1)
        private val collects = AtomicInteger()
        val changes = MutableSharedFlow<Settings>(extraBufferCapacity = 8)

        override val updates: Flow<Settings> =
            if (collectFailures == 0) {
                changes
            } else {
                flow {
                    if (collects.incrementAndGet() <= collectFailures) throw IOException("store unreadable")
                    emitAll(changes)
                }
            }

        override suspend fun readInitial(): Settings {
            if (collectFailures > 0) throw IOException("store unreadable")
            try {
                check(released.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the read was never released" }
                failure?.let { throw it }
                return settings
            } finally {
                returned.countDown()
            }
        }

        override suspend fun readCurrent(): Settings = current ?: settings

        fun release() = released.countDown()

        fun collectCount(): Int = collects.get()

        fun awaitCollected(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (collectCount() < count) {
                check(System.nanoTime() < deadline) { "the flow was never collected" }
                Thread.sleep(5L)
            }
        }

        fun awaitReturned() =
            check(returned.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the read did not return" }

        fun awaitSubscribed() = awaitSubscriberCount { it > 0 }

        fun awaitUnsubscribed(): Boolean = runCatching { awaitSubscriberCount { it == 0 } }.isSuccess

        private fun awaitSubscriberCount(accept: (Int) -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (!accept(changes.subscriptionCount.value)) {
                check(System.nanoTime() < deadline) { "the change flow subscriber count never settled" }
                Thread.sleep(5L)
            }
        }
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

    /** Each call of setup that reaches the deps factory takes the next input. */
    private class Fixture(
        val inputs: List<GatedInput>,
        private val essential: AtomicReference<Set<String>> = AtomicReference(emptySet())
    ) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val service = RecordingService().also {
            it.attach(instrumentation.targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        private val setups = AtomicInteger()
        val factoryCalls: Int get() = setups.get()

        @Volatile var front: String? = null
        val kinds = CopyOnWriteArrayList<ObservationKind>()
        val windows = RecordingBlockOverlayWindows()
        val effects = RecordingEffects()
        val readyCount = AtomicInteger()
        val schedulers = CopyOnWriteArrayList<FakeWakeScheduler>()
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
                        settingsInput = inputs[setups.getAndIncrement()],
                        sessionRepository = SpentSessions(now),
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(DENIED, ALLOWED) },
                            essentialReader = { essential.get() }
                        ),
                        foregroundObservationSource = source,
                        effects = effects,
                        newWakeScheduler = { FakeWakeScheduler().also { schedulers += it } },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                }
            )
        }

        /** Like the service: on main, and without waiting for the first settings. */
        fun setup() {
            instrumentation.runOnMainSync {
                blocker.setup(service, onReady = { readyCount.incrementAndGet() })
            }
        }

        fun setupReceivers() = instrumentation.runOnMainSync { blocker.setupReceivers() }

        fun sendRefreshBroadcast() {
            val context = instrumentation.targetContext
            context.sendBroadcast(
                android.content.Intent(AppRuleBlocker.INTENT_ACTION_REFRESH_APP_RULES)
                    .setPackage(context.packageName)
            )
        }

        fun destroy() = instrumentation.runOnMainSync { blocker.onDestroy() }

        fun sendWindowEvent(packageName: String) {
            instrumentation.runOnMainSync {
                val event = AccessibilityFrameworkTestObjects.createEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                )
                try {
                    event.packageName = packageName
                    blocker.doAppRuleCheck(event)
                } finally {
                    AccessibilityFrameworkTestObjects.releaseEvent(event)
                }
            }
        }

        fun awaitHome() {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (effects.homeCount.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10L)
            assertTrue("Home was never sent", effects.homeCount.get() > 0)
        }

        override fun close() {
            inputs.forEach { it.release() }
            instrumentation.runOnMainSync { blocker.onDestroy() }
        }
    }

    private companion object {
        const val DENIED = "com.example.denied"
        const val ALLOWED = "com.example.allowed"
        const val GROUP = "denied-group"
        const val WAIT_MS = 10_000L
        const val LATE_POST_MS = 300L
        const val SECOND_RETRY_WAIT_MS = 2_500L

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
