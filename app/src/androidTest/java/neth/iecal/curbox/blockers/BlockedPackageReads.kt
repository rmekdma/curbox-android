package neth.iecal.curbox.blockers

import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A package reader a test can hold on the refresh lane. After [blockNext], the next read of the
 * refresh lane takes the value of [current] first, then waits for [release], then returns that
 * value. A held read is therefore older than anything set after it started, like a slow
 * PackageManager call.
 *
 * Reads of the main looper and of the notification task pass through and leave the hold armed.
 */
internal class BlockedPackageReads(initial: Set<String>) {
    @Volatile var current: Set<String> = initial

    /** Runs on the held call after [release], before it returns its value. */
    @Volatile var afterRelease: () -> Unit = {}

    /** How many reads the refresh lane made. */
    val laneReads = AtomicInteger()

    private val blockNext = AtomicBoolean(false)
    private val blocked = CountDownLatch(1)
    private val released = CountDownLatch(1)

    val reader: () -> Set<String> = {
        val value = current
        if (isRefreshLaneRead() && blockNext.compareAndSet(true, false)) {
            blocked.countDown()
            // Longer than every wait in the tests, so the read cannot free itself first.
            released.await(HOLD_MS, TimeUnit.MILLISECONDS)
            afterRelease()
        }
        value
    }

    /**
     * The stack is the only mark of a lane read: the lane has no thread of its own. If the
     * function is renamed, [awaitBlocked] fails instead of passing without a hold.
     */
    private fun isRefreshLaneRead(): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val lane = Thread.currentThread().stackTrace.any { it.methodName == "refreshPackageScope" }
        if (lane) laneReads.incrementAndGet()
        return lane
    }

    fun blockNext() = blockNext.set(true)

    fun awaitBlocked() = check(blocked.await(AWAIT_MS, TimeUnit.MILLISECONDS)) {
        "the read never started"
    }

    fun release() = released.countDown()

    private companion object {
        const val AWAIT_MS = 10_000L
        const val HOLD_MS = 30_000L
    }
}
