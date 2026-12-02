package neth.iecal.curbox.blockers

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import neth.iecal.curbox.domain.apprules.SerializedDecisionWorker
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Holds the tasks the blocker posts to its main looper owner so a test can decide when they run.
 * The test thread keeps control and the main looper stays free, unlike a test observer that
 * blocks inside a posted task.
 */
internal class OwnerPostHold(blocker: AppRuleBlocker) {
    private val held = CopyOnWriteArrayList<Runnable>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var holding = false

    init {
        blocker.ownerPostForTesting = { task -> if (holding) held += task else main.post(task) }
    }

    fun hold() {
        holding = true
    }

    fun heldCount(): Int = held.size

    /** New tasks go to main again. Tasks already held stay held. */
    fun stopHolding() {
        holding = false
    }

    /** Posts the held tasks to main in arrival order and stops holding. */
    fun release() {
        stopHolding()
        deliverHeld()
    }

    fun deliverHeld() {
        val tasks = held.toList()
        held.clear()
        tasks.forEach { main.post(it) }
    }
}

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
