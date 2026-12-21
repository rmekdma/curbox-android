package neth.iecal.curbox.blockers

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.SerializedDecisionWorker
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Waits until nothing the blocker accepted is still pending. The worker finishing is not enough,
 * because a task on main can hand new work back to the worker. So it repeats worker idle, then a
 * marker through main, then worker idle again until a whole pass finds no work. Call it from the
 * test thread before asserting that something did not happen.
 */
internal fun awaitQuiescent(blocker: AppRuleBlocker, timeoutMs: Long = 10_000L) {
    check(Looper.myLooper() != Looper.getMainLooper()) { "awaitQuiescent must run off main" }
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    val main = Handler(Looper.getMainLooper())
    fun workerHasWork(): Boolean {
        val worker = AppRuleBlocker::class.java.getDeclaredField("decisionWorker")
            .apply { isAccessible = true }
            .get(blocker) as SerializedDecisionWorker?
        return worker?.drainSnapshot()?.hasWork == true
    }
    fun passMainMarker() {
        val reachedMain = CountDownLatch(1)
        main.post { reachedMain.countDown() }
        check(reachedMain.await(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)) {
            "main did not reach the marker"
        }
    }
    while (true) {
        while (workerHasWork()) {
            check(SystemClock.elapsedRealtime() < deadline) { "worker did not become idle" }
            Thread.sleep(5L)
        }
        passMainMarker()
        // The worker's last act is a post to main, so finish on a marker that follows an idle
        // check. A task that ran before the marker may have handed work back to the worker.
        if (!workerHasWork()) {
            passMainMarker()
            if (!workerHasWork()) return
        }
        check(SystemClock.elapsedRealtime() < deadline) { "blocker did not become quiescent" }
    }
}

/**
 * Waits until [blocker] has applied its first settings. Setup returns before that, because the
 * first settings come from a collector off the main thread. Call it from the test thread right
 * after setup, before anything that needs a ready blocker. It polls the public flag because the
 * collector is not tracked by [awaitQuiescent].
 */
internal fun awaitReady(blocker: AppRuleBlocker, timeoutMs: Long = 10_000L) {
    check(Looper.myLooper() != Looper.getMainLooper()) { "awaitReady must run off main" }
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    while (!blocker.isReady) {
        check(SystemClock.elapsedRealtime() < deadline) { "blocker did not become ready" }
        Thread.sleep(5L)
    }
    awaitQuiescent(blocker, deadline - SystemClock.elapsedRealtime())
}

/**
 * Runs [block] on the main looper and returns its result, the way the framework calls the
 * blocker. Use it for every blocker entry point a test calls: events, receivers, destroy. Keep
 * waits and asserts outside it, because the test thread must stay free to await the worker.
 * A throwable from [block] is rethrown on the calling thread, not on main where it would end the
 * test process.
 */
internal fun <T> onMain(block: () -> T): T {
    var outcome: Result<T>? = null
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        outcome = runCatching(block)
    }
    return checkNotNull(outcome) { "main did not run the block" }.getOrThrow()
}

/**
 * Makes [FakeWakeScheduler] deliver wakes the way production does: on the main looper. Without it
 * the fake runs [AppRuleBlocker.onWakeFromScheduler] on whichever thread advances the clock.
 */
internal fun FakeWakeScheduler.deliverWakesOnMain(blocker: AppRuleBlocker) {
    val main = Handler(Looper.getMainLooper())
    onWake = { key, token -> main.post { blocker.onWakeFromScheduler(key, token) } }
}

/**
 * Moves the virtual clock only while [blocker] is settled, then keeps firing wakes that are due.
 * A wake the blocker registers while the clock moves is already due, and the fake never fires a
 * registration made after the clock moved. Production fires it at once, so this does too: it
 * repeats settle, then fire what is due, until nothing is due. Call it from the test thread, with
 * [deliverWakesOnMain] installed.
 */
internal fun FakeWakeScheduler.advanceWhenQuiescent(
    blocker: AppRuleBlocker,
    millis: Long,
    timeoutMs: Long = 10_000L
) {
    awaitQuiescent(blocker, timeoutMs)
    advanceTimeBy(millis)
    fireDueWakesWhenQuiescent(blocker, timeoutMs)
}

/** Fires every wake that is already due, once [blocker] settles. See [advanceWhenQuiescent]. */
internal fun FakeWakeScheduler.fireDueWakesWhenQuiescent(
    blocker: AppRuleBlocker,
    timeoutMs: Long = 10_000L
) {
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    while (true) {
        awaitQuiescent(blocker, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
        val hasDueWake = scheduledKeys().any { key ->
            getScheduled(key)?.let { it.effectiveDueElapsedMs <= currentElapsedRealtimeMs } == true
        }
        if (!hasDueWake) return
        check(SystemClock.elapsedRealtime() < deadline) { "due wakes did not settle" }
        advanceTimeBy(0L)
    }
}

/**
 * Sends the runtime a test installed by hand to the decision worker, with the next revision.
 * Production never publishes a runtime without applying settings, so it has no entry for this.
 * Call it with no settings flow running. It runs its whole body on main, the way the owner
 * publishes, so the caller may be the test thread.
 */
internal fun publishInstalledRuntime(blocker: AppRuleBlocker, connectionGeneration: Long) = onMain {
    val sequencer = getField(blocker, "sourceOrderSequencer")
        as neth.iecal.curbox.domain.apprules.ConnectionScopedSourceOrderSequencer
    val revision = (getField(blocker, "latestRuntimeRevision") as Number).toLong() + 1L
    setField(blocker, "latestRuntimeRevision", revision)
    val submit = AppRuleBlocker::class.java.declaredMethods.first {
        it.name.startsWith("submitRuntimePublication") && it.parameterTypes.size == 3
    }
    submit.isAccessible = true
    submit.invoke(blocker, connectionGeneration, sequencer.nextSourceOrderIdentity().value, revision)
    Unit
}

/**
 * The main looper, except that [holdNextPostOf] keeps the next post of one thread. [removeAll]
 * reaches only what main still holds, as in production, so a kept task survives destroy and runs
 * only when the test says. A held delayed post is reported as accepted.
 *
 * It models the one order production can produce between a worker and destroy: the worker's post
 * is already waiting when destroy runs on main. Arm it from a worker side observer, such as
 * `decisionOutcomeSinkObserver`, which runs on the worker thread right before its post.
 */
internal class HoldingOwnerPost : OwnerPost {
    private val main = MainHandlerOwnerPost()
    private val holdThread = AtomicReference<Thread?>(null)
    private val held = LinkedBlockingQueue<Runnable>()
    private val frozen = java.util.concurrent.CopyOnWriteArrayList<Runnable>()

    /**
     * While true, a delayed post (delay above zero) is accepted and never runs, as if the clock
     * stood still. A post with no delay still goes to main. Use it when a real timer would race
     * the asserts of a test that moves no time.
     */
    @Volatile
    var freezeDelayedPosts = false

    fun holdNextPostOf(thread: Thread) = holdThread.set(thread)

    /**
     * The delayed posts frozen and not removed so far, in post order. A test whose message is a
     * timer running out takes the post from here and runs it on main itself.
     */
    fun frozenPosts(): List<Runnable> = ArrayList(frozen)

    fun awaitHeld(): Runnable =
        checkNotNull(held.poll(HOLD_WAIT_MS, TimeUnit.MILLISECONDS)) { "no task was held" }

    /** Every task held so far, in the order the thread posted them. Does not wait. */
    fun drainHeld(): List<Runnable> = ArrayList<Runnable>().also { held.drainTo(it) }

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
        if (freezeDelayedPosts && delayMs > 0L) {
            frozen += task
            return true
        }
        return main.postDelayed(task, delayMs)
    }

    override fun remove(task: Runnable) {
        frozen.remove(task)
        main.remove(task)
    }

    override fun isOwnerThread(): Boolean = main.isOwnerThread()

    override fun removeAll() {
        frozen.clear()
        main.removeAll()
    }

    private companion object {
        const val HOLD_WAIT_MS = 10_000L
    }
}
