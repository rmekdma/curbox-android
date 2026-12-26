package neth.iecal.curbox.blockers

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianSkip
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleWakeScheduler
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
import neth.iecal.curbox.testing.ArrivalChooser
import neth.iecal.curbox.testing.exploreArrivalOrders
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Enforcement seen only through its ports. Facts come in through the observation source and
 * settings through the real DataStore. What goes out is a cover on the windows port and Home on
 * the effects port. Nothing here reaches into the blocker.
 * The screen race also reads the wake port and the waits the owner port holds.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleEnforcementThroughPortsTest {
    @Test
    fun deniedAppComingToTheFrontIsCoveredAndSentHomeOnce() {
        Fixture().use { fixture ->
            fixture.bringToFront(DENIED)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    /** Home leaves a video playing in picture in picture, where its cover would keep the keyboard focus. */
    @Test
    fun onlyTheDeniedAppLosesItsPictureInPicture() {
        Fixture().use { fixture ->
            fixture.bringToFront(ALLOWED)
            awaitQuiescent(fixture.blocker)
            assertEquals(emptySet<String>(), fixture.effects.closedPictureInPicture.toSet())

            fixture.bringToFront(DENIED)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)
            assertEquals(setOf(DENIED), fixture.effects.closedPictureInPicture.toSet())
        }
    }

    @Test
    fun allowedAppComingToTheFrontIsNeitherCoveredNorSentHome() {
        Fixture().use { fixture ->
            fixture.bringToFront(ALLOWED)
            awaitQuiescent(fixture.blocker)

            assertTrue("the source was never asked about $ALLOWED", ALLOWED in fixture.askedAbout)
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun settingsChangeThatDeniesTheFrontAppCoversItAndSendsHomeOnce() {
        val input = ChangingSettings(Settings())
        Fixture(input).use { fixture ->
            fixture.bringToFront(DENIED)
            awaitQuiescent(fixture.blocker)
            assertTrue("no rule yet, so nothing is covered", fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())

            input.change(Settings(appRuleSnapshot = deniedAppRule()))
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    /**
     * The temporary allow is the only thing that changes. The rule, the usage, and the front app
     * stay the same, so the cover must follow the allow and nothing else.
     */
    @Test
    fun settingsChangeThatTakesBackTheTemporaryAllowCoversTheFrontAppAndSendsHomeOnce() {
        val input = ChangingSettings(
            Settings(appRuleSnapshot = deniedAppRule(), appRuleOverrideState = temporaryAllow())
        )
        Fixture(input, fixedNowMs = FIXED_NOW_MS).use { fixture ->
            fixture.bringToFront(DENIED)
            awaitQuiescent(fixture.blocker)
            assertTrue("the source was never asked about $DENIED", DENIED in fixture.askedAbout)
            assertTrue("the temporary allow did not keep the app open", fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())

            input.change(Settings(appRuleSnapshot = deniedAppRule()))
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    /**
     * The settings change that takes the temporary allow away races two more messages: the result
     * of an evaluation that was still in flight before the change, and the user opening another
     * app. Each message is delivered by hand, so the test visits every order they can reach main
     * in. Messages from one thread keep their post order, which is why the order is not free:
     * - the worker posts the old result, then whatever the change and the other app make it post;
     * - the settings flow posts the change; the accessibility service delivers the other app.
     * A worker result is one message here: all the posts of one step, run together. A post the
     * blocker makes to itself runs right after the message that made it.
     * Orders where another message lands inside such a step, or between a message and the post it
     * caused, are possible on a device and are not visited here.
     *
     * Two things must hold in every order, seen only through the cover and Home:
     * - a denial that reaches main while the denied app is still the newest app seen covers it,
     *   once, and sends Home once;
     * - a denial that reaches main after the user left for the other app does nothing.
     * A result of the old settings, which allows the app, may arrive at any point before the new
     * result, because it was posted first. It can never be the last word, so no cover can be lost
     * to it in this direction. A stale result shows in the opposite change, which is
     * [grantingTheTemporaryAllowIsRightInEveryOrderTheRaceCanArriveIn].
     */
    @Test
    fun takingBackTheTemporaryAllowIsRightInEveryOrderTheRaceCanArriveIn() {
        // Derived by hand: with the settings change S, the other app E, and the old result A,
        // S before E gives 5 orders (the result of S waits behind A) and E before S gives 5
        // (the result of E is posted first, so it comes before the result of S). 10 in all.
        exploreArrivalOrders(expectedOrders = 10, ::settingsChangeRacesInFlightResultAndOtherApp)
    }

    private fun settingsChangeRacesInFlightResultAndOtherApp(chooser: ArrivalChooser) {
        raceSettingsChangeWithResultInFlight(
            chooser,
            before = Settings(appRuleSnapshot = deniedAppRule(), appRuleOverrideState = temporaryAllow()),
            after = Settings(appRuleSnapshot = deniedAppRule())
        ) { fixture, ran, shownWhenOtherAppSeen ->
            val deniedResultSeenInTime = ran.indexOf("result-of-$CHANGE").let {
                assertTrue("the change produced no result", it >= 0)
                it < ran.indexOf(OTHER_APP)
            }
            val shown = fixture.windows.shown.toList()
            val homeCount = fixture.effects.homeCount.get()
            assertEquals(
                "a denial reached the cover after the user had left $DENIED",
                shownWhenOtherAppSeen,
                shown.size
            )
            if (deniedResultSeenInTime) {
                assertEquals("the denial was lost", listOf(DENIED), shown)
                assertTrue("the cover is gone", fixture.windows.isCovered(DENIED))
                assertEquals("Home was not sent exactly once", 1, homeCount)
            } else {
                assertTrue("covered after the user left: $shown", shown.isEmpty())
                assertEquals("Home was sent for an app the user had left", 0, homeCount)
            }
        }
    }

    /**
     * The other direction: the temporary allow is granted while the denial of the front app is
     * still in flight. The messages, their sources, and the orders not visited are those of
     * [takingBackTheTemporaryAllowIsRightInEveryOrderTheRaceCanArriveIn], so there are 10 orders
     * again: the grant before the other app gives 5, the other app before the grant gives 5.
     *
     * The old result now denies the app, so it must count only while nothing newer reached main:
     * - before the grant and before the other app, it covers once and sends Home once;
     * - after either of them, it shows no cover and sends no Home.
     * A grant that reaches main while the user is still on the app also leaves it uncovered. When
     * the user left first, the cover waits for the lift grace, a timer that never runs here.
     */
    @Test
    fun grantingTheTemporaryAllowIsRightInEveryOrderTheRaceCanArriveIn() {
        exploreArrivalOrders(expectedOrders = 10, ::grantRacesInFlightDenialAndOtherApp)
    }

    private fun grantRacesInFlightDenialAndOtherApp(chooser: ArrivalChooser) {
        raceSettingsChangeWithResultInFlight(
            chooser,
            before = Settings(appRuleSnapshot = deniedAppRule()),
            after = Settings(appRuleSnapshot = deniedAppRule(), appRuleOverrideState = temporaryAllow())
        ) { fixture, ran, _ ->
            val oldResultAt = ran.indexOf(OLD_RESULT)
            val shown = fixture.windows.shown.toList()
            val homeCount = fixture.effects.homeCount.get()
            if (oldResultAt < ran.indexOf(CHANGE) && oldResultAt < ran.indexOf(OTHER_APP)) {
                assertEquals("the denial was lost", listOf(DENIED), shown)
                assertEquals("Home was not sent exactly once", 1, homeCount)
            } else {
                assertTrue("covered by a denial that was out of date: $shown", shown.isEmpty())
                assertEquals("Home was sent by a denial that was out of date", 0, homeCount)
            }
            if (ran.indexOf(CHANGE) < ran.indexOf(OTHER_APP)) {
                assertFalse("the allowed app stayed covered", fixture.windows.isCovered(DENIED))
            }
        }
    }

    /**
     * The denied app comes to the front under [before]. While its result is still in flight, the
     * settings become [after] and the user opens another app. [verify] runs after every message
     * was delivered, with the messages in the order they ran.
     */
    private fun raceSettingsChangeWithResultInFlight(
        chooser: ArrivalChooser,
        before: Settings,
        after: Settings,
        verify: (fixture: Fixture, ran: List<String>, shownWhenOtherAppSeen: Int) -> Unit
    ) {
        val port = HoldingOwnerPost()
        val input = ChangingSettings(before)
        Fixture(input, fixedNowMs = FIXED_NOW_MS, owner = port).use { fixture ->
            val blocker = fixture.blocker
            val worker = HeldWorker(port, blocker)

            fixture.bringToFront(DENIED)
            worker.collect(OLD_RESULT)
            assertTrue("the evaluation in flight posted nothing", worker.next != null)
            assertTrue("covered before any result reached main", fixture.windows.shown.isEmpty())

            var changePending = true
            var otherAppPending = true
            var shownWhenOtherAppSeen = -1
            val ran = ArrayList<String>()
            while (true) {
                val options = buildList {
                    worker.next?.let(::add)
                    if (changePending) add(CHANGE)
                    if (otherAppPending) add(OTHER_APP)
                }
                if (options.isEmpty()) break
                val pick = chooser.choose(options)
                ran += pick
                when (pick) {
                    CHANGE -> {
                        changePending = false
                        val published = CountDownLatch(1)
                        blocker.runtimePublicationBeforeWorkerHandoff = { published.countDown() }
                        input.change(after)
                        assertTrue("the change never reached main", published.await(10, TimeUnit.SECONDS))
                        worker.collect("result-of-$pick")
                    }
                    OTHER_APP -> {
                        otherAppPending = false
                        fixture.bringToFront(ALLOWED)
                        worker.collect("result-of-$pick")
                        shownWhenOtherAppSeen = fixture.windows.shown.size
                    }
                    else -> worker.deliverNext()
                }
            }
            awaitQuiescent(blocker)
            verify(fixture, ran, shownWhenOtherAppSeen)
        }
    }

    /**
     * The screen turns off and on again while a denial is still in flight. The messages:
     * - the worker posts the old denial, then the result of the screen going off, then the result
     *   of the look after the wake;
     * - the system sends screen off, then screen on;
     * - screen on asks for a look after 300 ms, and that timer running out is a message too.
     * So there are two chains, worker (denial, off result, wake result) and screen (off, on,
     * look), with off before the off result and the look before the wake result: 9 orders.
     * Not visited: a message inside a worker step or between a message and the post it caused,
     * USER_PRESENT and a locked keyguard, a second screen off, and any timer but that look and
     * the wait for the guardian screen.
     *
     * The old denial can reach a dark screen. It is applied there, as the late denial rule in
     * section 5 of docs/architecture/app-rule-enforcement.md says: a denial is dropped only when
     * the app is proven gone from an unlocked screen. So Home is not counted for the old denial.
     * What must hold in every order:
     * - screen off lifts the cover at once, and no cover is left after its result;
     * - a guardian screen still waiting to open never opens;
     * - no wake is armed while the screen is dark;
     * - after the wake the app is denied again: covered and sent Home.
     */
    @Test
    fun screenOffAndOnAroundADenialIsRightInEveryOrderTheRaceCanArriveIn() {
        exploreArrivalOrders(expectedOrders = 9, ::screenTurnsOffAndOnAroundInFlightDenial)
    }

    private fun screenTurnsOffAndOnAroundInFlightDenial(chooser: ArrivalChooser) {
        val port = HoldingOwnerPost()
        val input = ChangingSettings(Settings(appRuleSnapshot = deniedAppRule()))
        Fixture(input, fixedNowMs = FIXED_NOW_MS, owner = port).use { fixture ->
            val worker = HeldWorker(port, fixture.blocker)

            fixture.bringToFront(DENIED)
            worker.collect(OLD_RESULT)
            assertTrue("the evaluation in flight posted nothing", worker.next != null)

            val screen = ArrayDeque(listOf(SCREEN_OFF, SCREEN_ON, WAKE_LOOK))
            var screenDark = false
            var wakeLook: Runnable? = null
            val ran = ArrayList<String>()
            while (true) {
                val options = listOfNotNull(worker.next, screen.firstOrNull())
                if (options.isEmpty()) break
                val pick = chooser.choose(options)
                ran += pick
                if (pick == screen.firstOrNull()) screen.removeFirst()
                when (pick) {
                    SCREEN_OFF -> {
                        fixture.turnScreenOff()
                        screenDark = true
                        worker.collect("result-of-$pick")
                        assertFalse("screen off left the cover", fixture.windows.isCovered(DENIED))
                    }
                    SCREEN_ON -> {
                        val earlier = port.frozenPosts().toSet()
                        fixture.turnScreenOn()
                        screenDark = false
                        wakeLook = port.frozenPosts().single { it !in earlier }
                        worker.collect("result-of-$pick")
                    }
                    WAKE_LOOK -> {
                        onMain { checkNotNull(wakeLook).run() }
                        worker.collect("result-of-$pick")
                    }
                    OLD_RESULT -> {
                        val waiting = port.frozenPosts().size
                        worker.deliverNext()
                        assertTrue(
                            "the denial left no guardian screen wait to cancel",
                            port.frozenPosts().size > waiting
                        )
                        if (SCREEN_OFF !in ran) {
                            assertTrue(
                                "the denial armed no wake, so the dark screen check proves nothing",
                                fixture.wakes.hasScheduled(DENIED)
                            )
                        }
                    }
                    "result-of-$SCREEN_OFF" -> {
                        worker.deliverNext()
                        assertFalse("a cover outlived the screen off result", fixture.windows.isCovered(DENIED))
                        // Whatever still waits runs out now, apart from the look that is a message.
                        onMain { port.frozenPosts().filter { it !== wakeLook }.forEach(Runnable::run) }
                        assertTrue("the guardian screen opened after screen off", fixture.effects.started.isEmpty())
                    }
                    "result-of-$WAKE_LOOK" -> {
                        val homeBefore = fixture.effects.homeCount.get()
                        worker.deliverNext()
                        assertEquals(
                            "the denial after the wake did not send Home",
                            homeBefore + 1,
                            fixture.effects.homeCount.get()
                        )
                    }
                    else -> error("no such message: $pick")
                }
                if (screenDark) {
                    assertFalse("a wake is armed on a dark screen", fixture.wakes.hasScheduled(DENIED))
                }
            }
            awaitQuiescent(fixture.blocker)

            assertTrue("the wake produced no result", "result-of-$WAKE_LOOK" in ran)
            assertTrue("not covered again after the wake", fixture.windows.isCovered(DENIED))
        }
    }

    /**
     * From here the worker's posts to main wait until the test delivers them, and no delayed post
     * runs by itself, so only the test moves time. All the posts of one worker step are one
     * message.
     */
    private class HeldWorker(private val port: HoldingOwnerPost, private val blocker: AppRuleBlocker) {
        // The worker is one thread, so what it posted first is delivered first.
        private val waiting = ArrayDeque<Pair<String, List<Runnable>>>()

        /** The message that arrives next from the worker, if any. */
        val next: String? get() = waiting.firstOrNull()?.first

        init {
            port.freezeDelayedPosts = true
            blocker.decisionOutcomeSinkObserver = { port.holdNextPostOf(Thread.currentThread()) }
        }

        /** Waits for the worker to finish, then names what it posted [label]. */
        fun collect(label: String) {
            awaitQuiescent(blocker)
            port.drainHeld().takeIf { it.isNotEmpty() }?.let { waiting += label to it }
        }

        fun deliverNext() {
            val (label, posts) = waiting.removeFirst()
            onMain { posts.forEach(Runnable::run) }
            collect("result-of-$label")
        }
    }

    /**
     * Every wait of the blocker is a post on the owner port. With a port that holds delayed posts,
     * the test moves time itself: a wait is not over one millisecond early and is over on time.
     */
    @Test
    fun coverLiftOpenAndRecheckRunOnlyWhenTheirDelayHasPassed() {
        val clock = VirtualTimeOwnerPost()
        Fixture(clock = clock).use { fixture ->
            // The look at the screen after ready is a post of its own. Its read has an unknown
            // window slot, so it asks for one more look 250 ms later.
            assertFalse("a look ran before its post", ObservationKind.RECONNECT in fixture.kinds)
            clock.advance(0L)
            awaitQuiescent(fixture.blocker)
            assertTrue("the look never ran", ObservationKind.RECONNECT in fixture.kinds)
            clock.awaitPending(250L)
            val rechecksBefore = fixture.kinds.count { it == ObservationKind.SYNTHETIC_RECHECK }
            clock.advance(249L)
            awaitQuiescent(fixture.blocker)
            assertEquals(
                "the recheck ran 1 ms early",
                rechecksBefore,
                fixture.kinds.count { it == ObservationKind.SYNTHETIC_RECHECK }
            )
            clock.advance(1L)
            awaitQuiescent(fixture.blocker)
            assertTrue(
                "the recheck never ran",
                fixture.kinds.count { it == ObservationKind.SYNTHETIC_RECHECK } > rechecksBefore
            )

            // Home goes at once. The guardian screen starts only after the open delay.
            fixture.bringToFront(DENIED)
            fixture.awaitHome()
            clock.awaitPending(300L)
            assertTrue(fixture.effects.started.isEmpty())
            clock.advance(299L)
            assertTrue("the screen started 1 ms early", fixture.effects.started.isEmpty())
            clock.advance(1L)
            assertEquals(1, fixture.effects.started.size)

            // The cover lifts only after the app has been missing for the whole grace.
            assertTrue(fixture.windows.isCovered(DENIED))
            fixture.bringToFront(ALLOWED)
            awaitQuiescent(fixture.blocker)
            clock.awaitPending(500L)
            clock.advance(499L)
            assertTrue("the cover lifted 1 ms early", fixture.windows.isCovered(DENIED))
            clock.advance(1L)
            assertFalse(fixture.windows.isCovered(DENIED))
        }
    }

    /** Seen on a tablet: the last read still listed the app, and the cover stayed over Home for 13 s. */
    @Test
    fun theCoverLiftsWhenTheDeniedAppLeavesWithoutAnotherSignal() {
        val clock = VirtualTimeOwnerPost()
        Fixture(clock = clock).use { fixture ->
            // The first look asks for one more look, which must not be the read that finds the app gone.
            clock.advance(0L)
            awaitQuiescent(fixture.blocker)
            clock.awaitPending(250L)
            clock.advance(250L)
            awaitQuiescent(fixture.blocker)

            fixture.bringToFront(DENIED)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)
            assertTrue("the app was never covered", fixture.windows.isCovered(DENIED))

            fixture.leaveSilentlyTo(ALLOWED)
            repeat(4) {
                clock.advance(500L)
                awaitQuiescent(fixture.blocker)
            }

            assertFalse("the cover stayed over the app now in front", fixture.windows.isCovered(DENIED))
        }
    }

    @Test
    fun screenOffLiftsTheCoverAtOnce() {
        assertScreenOffLiftsTheCoverWithNoTimePassing(sessionWritesFail = false)
    }

    /** A cover left behind would still be there when the screen wakes into the keyguard. */
    @Test
    fun screenOffLiftsTheCoverEvenWhenUsageCannotBeSaved() {
        assertScreenOffLiftsTheCoverWithNoTimePassing(sessionWritesFail = true)
    }

    /** A failure here does not end the process, so nothing else would take the cover away. */
    @Test
    fun screenOffLiftsTheCoverEvenWhenWakesCannotBeCancelled() {
        val clock = VirtualTimeOwnerPost()
        Fixture(clock = clock).use { fixture ->
            clock.advance(0L)
            fixture.bringToFront(DENIED)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)
            assertTrue("the app was never covered", fixture.windows.isCovered(DENIED))

            val oldSettlement = fixture.wakes.getScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY)
            fixture.wakeCancelAllFails = true
            try {
                fixture.turnScreenOff()
                awaitQuiescent(fixture.blocker)
            } finally {
                // onDestroy cancels the wakes too.
                fixture.wakeCancelAllFails = false
            }

            assertFalse("the cover outlived the screen", fixture.windows.isCovered(DENIED))
            assertTrue("the test must reach the failing cancel", fixture.failedCancelAlls.get() > 0)
            // The blocker already forgot the old wake, so only a new token can settle the day.
            assertNotEquals(
                "the day end wake was not set again",
                oldSettlement?.token,
                fixture.wakes.getScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY)?.token
            )
        }
    }

    private fun assertScreenOffLiftsTheCoverWithNoTimePassing(sessionWritesFail: Boolean) {
        val clock = VirtualTimeOwnerPost()
        Fixture(clock = clock).use { fixture ->
            clock.advance(0L)
            fixture.bringToFront(DENIED)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)
            assertTrue("the app was never covered", fixture.windows.isCovered(DENIED))

            fixture.sessions.writesFail = sessionWritesFail
            fixture.turnScreenOff()
            awaitQuiescent(fixture.blocker)

            assertFalse("the cover outlived the screen", fixture.windows.isCovered(DENIED))
            assertEquals(
                "the test must reach the failing write it is about",
                sessionWritesFail,
                fixture.sessions.failedWrites.get() > 0
            )
        }
    }

    /**
     * Owner port with a virtual clock. Plain posts go to the main looper as in production.
     * Delayed posts wait until [advance] reaches them, then run on the main looper in due order.
     */
    private class VirtualTimeOwnerPost : OwnerPost {
        private class Held(val dueMs: Long, val order: Long, val task: Runnable)

        private val main = MainHandlerOwnerPost()
        private val held = ArrayList<Held>()
        private var order = 0L

        @Volatile
        var nowMs = 0L
            private set

        override fun post(task: Runnable) = main.post(task)

        override fun postDelayed(task: Runnable, delayMs: Long): Boolean = synchronized(held) {
            held += Held(nowMs + delayMs, order++, task)
            true
        }

        override fun remove(task: Runnable) {
            synchronized(held) { held.removeAll { it.task === task } }
            main.remove(task)
        }

        override fun isOwnerThread(): Boolean = main.isOwnerThread()

        override fun removeAll() {
            synchronized(held) { held.clear() }
            main.removeAll()
        }

        fun advance(ms: Long) {
            val target = nowMs + ms
            while (true) {
                val next = synchronized(held) {
                    held.filter { it.dueMs <= target }
                        .minWithOrNull(compareBy<Held>({ it.dueMs }, { it.order }))
                        ?.also { held.remove(it) }
                } ?: break
                nowMs = maxOf(nowMs, next.dueMs)
                InstrumentationRegistry.getInstrumentation().runOnMainSync(next.task)
            }
            nowMs = target
        }

        /** Waits until a post is held that is [delayMs] from now, because the owner posts it asynchronously. */
        fun awaitPending(delayMs: Long) {
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                if (synchronized(held) { held.any { it.dueMs - nowMs == delayMs } }) return
                SystemClock.sleep(10L)
            }
            error("no post was held for $delayMs ms: ${synchronized(held) { held.map { it.dueMs - nowMs } }}")
        }
    }

    /** Settings the test drives. Nothing here touches the DataStore. */
    private class ChangingSettings(initial: Settings) : AppRuleSettingsInput {
        private val current = MutableStateFlow(initial)


        override suspend fun readCurrent(): Settings = current.value

        override val updates: Flow<Settings> get() = current

        fun change(settings: Settings) {
            current.value = settings
        }
    }

    private class RecordingEffects : AppRuleEffects {
        val homeCount = AtomicInteger()
        val started = CopyOnWriteArrayList<Intent>()
        val closedPictureInPicture = CopyOnWriteArrayList<String>()

        override fun pressHome() {
            homeCount.incrementAndGet()
        }

        override fun closePictureInPicture(packageNames: Set<String>) {
            closedPictureInPicture += packageNames
        }

        override fun startActivity(intent: Intent) {
            started += intent
        }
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

        @Volatile var writesFail = false
        val failedWrites = AtomicInteger()

        private fun write() {
            if (writesFail) {
                failedWrites.incrementAndGet()
                throw IOException("the session store is full")
            }
        }

        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long) = 2L
        override suspend fun finishSession(id: Long, endedAtMs: Long) = write()
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = write()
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

    /** With [fakeSettings] the blocker reads no DataStore and the rule is not written to it. */
    private class Fixture(
        private val fakeSettings: AppRuleSettingsInput? = null,
        clock: VirtualTimeOwnerPost? = null,
        /** Fixes the blocker's wall clock and the session times, which the 04:00 use day boundary would move. */
        private val fixedNowMs: Long? = null,
        /** Where the blocker posts. Ignored when [clock] is given. */
        owner: OwnerPost? = null
    ) : AutoCloseable {
        /** With a clock, the first look at the screen reads one unknown window slot, so it is rechecked. */
        private val firstLookIsUnsure = clock != null

        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val service = RecordingService().also {
            it.attach(instrumentation.targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        private val originalSnapshot = runBlocking {
            service.dataStoreManager.settings.first().appRuleSnapshot
        }

        @Volatile private var screenOn = true
        @Volatile private var front: String? = if (clock != null) ALLOWED else null
        val askedAbout = CopyOnWriteArrayList<String>()
        val kinds = CopyOnWriteArrayList<ObservationKind>()
        val windows = RecordingBlockOverlayWindows()
        val effects = RecordingEffects()
        val wakes = FakeWakeScheduler()
        @Volatile var wakeCancelAllFails = false
        val failedCancelAlls = AtomicInteger()
        private val failableWakes = object : AppRuleWakeScheduler by wakes {
            override fun cancelAll() {
                if (wakeCancelAllFails) {
                    failedCancelAlls.incrementAndGet()
                    throw IllegalStateException("the alarm cannot be cancelled")
                }
                wakes.cancelAll()
            }
        }
        val sessions: SpentSessions
        val blocker: AppRuleBlocker

        init {
            if (fakeSettings == null) {
                runBlocking {
                    check(service.dataStoreManager.updateAppRuleSnapshot(deniedAppRule())) {
                        "could not store the rule"
                    }
                }
            }
            sessions = SpentSessions(fixedNowMs ?: System.currentTimeMillis())
            val source = DeterministicForegroundObservationSource { trigger ->
                trigger.eventPackage?.let(askedAbout::add)
                kinds += trigger.kind
                facts(
                    trigger.requestedAtWallMs,
                    trigger.requestedAtElapsedMs,
                    trigger.kind,
                    front,
                    unknownSlots = if (firstLookIsUnsure && trigger.kind == ObservationKind.RECONNECT) 1 else 0,
                    displayState = if (screenOn) DisplayState.UNLOCKED else DisplayState.SCREEN_OFF
                )
            }
            blocker = AppRuleBlocker(
                ownerPost = clock ?: owner ?: MainHandlerOwnerPost(),
                depsFactory = { host, context ->
                    DefaultAppRuleDepsFactory.create(host, context).copy(
                        settingsInput = fakeSettings ?: DataStoreAppRuleSettingsInput(host.dataStoreManager),
                        sessionRepository = sessions,
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(DENIED, ALLOWED) },
                            essentialReader = { emptySet() }
                        ),
                        foregroundObservationSource = source,
                        effects = effects,
                        newWakeScheduler = { failableWakes },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                }
            )
            fixedNowMs?.let { blocker.wallClockMsProvider = { it } }
            if (clock != null) {
                // The cover lifts by elapsed time, so that clock moves with the virtual one.
                blocker.elapsedRealtimeMsProvider = { SystemClock.elapsedRealtime() + clock.nowMs }
            }
            blocker.screenInteractiveProvider = { screenOn }
            blocker.keyguardLockedProvider = { false }
            instrumentation.runOnMainSync { blocker.setup(service) }
            awaitReady(blocker)
        }

        fun bringToFront(packageName: String) {
            front = packageName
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

        /** The screen changes, but the service is told nothing. */
        fun leaveSilentlyTo(packageName: String) {
            front = packageName
        }

        private val screenReceiver by lazy {
            instrumentation.runOnMainSync { blocker.setupReceivers() }
            service.registeredReceivers
                .first { (_, filter) -> filter.hasAction(Intent.ACTION_SCREEN_OFF) }
                .first
        }

        fun turnScreenOff() = sendScreenBroadcast(Intent.ACTION_SCREEN_OFF, on = false)

        fun turnScreenOn() = sendScreenBroadcast(Intent.ACTION_SCREEN_ON, on = true)

        /** The system's screen broadcast is protected, so this calls the receiver the blocker registered. */
        private fun sendScreenBroadcast(action: String, on: Boolean) {
            val receiver = screenReceiver
            screenOn = on
            instrumentation.runOnMainSync { receiver.onReceive(service, Intent(action)) }
        }

        fun awaitHome() {
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (effects.homeCount.get() == 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(10L)
            }
            assertTrue("Home was never sent", effects.homeCount.get() > 0)
        }

        override fun close() {
            try {
                instrumentation.runOnMainSync { blocker.onDestroy() }
            } finally {
                if (fakeSettings == null) {
                    runCatching {
                        runBlocking { service.dataStoreManager.updateAppRuleSnapshot(originalSnapshot) }
                    }
                }
            }
        }
    }

    private companion object {
        const val DENIED = "com.example.denied"
        const val ALLOWED = "com.example.allowed"
        const val GROUP = "denied-group"
        const val RULE = "denied-rule"
        const val CHANGE = "settings-change"
        const val OTHER_APP = "other-app-seen"
        const val OLD_RESULT = "old-result"
        const val SCREEN_OFF = "screen-off"
        const val SCREEN_ON = "screen-on"
        const val WAKE_LOOK = "wake-look"

        /** 12:07:30 UTC. That is 7.5 minutes or more from a 04:00 reset in any time zone. */
        const val FIXED_NOW_MS = 1_756_642_050_000L

        /** Skips [RULE] for the use day of [FIXED_NOW_MS], which is the one the blocker computes. */
        fun temporaryAllow(): AppRuleOverrideState {
            val useDayId = ConfigurableUseDayCalculator().idAt(FIXED_NOW_MS)
            return AppRuleOverrideState(
                useDayId = useDayId,
                skips = listOf(
                    AppRuleGuardianSkip(
                        ruleId = RULE,
                        useDayId = useDayId,
                        skipUntilMs = FIXED_NOW_MS + 60 * 60_000L,
                        skipFromMs = FIXED_NOW_MS - 5 * 60_000L
                    )
                )
            )
        }

        fun deniedAppRule() = AppRuleSnapshot(
            appGroups = listOf(AppRuleAppGroup(id = GROUP, name = "Denied", selectedPackages = listOf(DENIED))),
            appRules = listOf(
                AppRule(
                    id = RULE,
                    name = "Denied rule",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(GROUP),
                    allowedMinutes = 1L
                )
            )
        )

        fun facts(
            wallMs: Long,
            elapsedMs: Long,
            kind: ObservationKind,
            front: String?,
            unknownSlots: Int = 0,
            displayState: DisplayState = DisplayState.UNLOCKED
        ): ForegroundFacts {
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
                    unknownSlotCount = unknownSlots,
                    readState = readState
                ),
                displayState = displayState
            )
        }
    }
}
