package neth.iecal.curbox.blockers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A launchable package reader a test can hold. After [blockNext], the next call takes the value
 * of [current] first, then waits for [release], then returns that value. A held read is
 * therefore older than anything set after it started, like a slow PackageManager call.
 */
internal class BlockedPackageReads(initial: Set<String>) {
    @Volatile var current: Set<String> = initial

    /** Runs on the held call after [release], before it returns its value. */
    @Volatile var afterRelease: () -> Unit = {}

    private val blockNext = AtomicBoolean(false)
    private val blocked = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val returns = AtomicInteger(0)

    val reader: () -> Set<String> = {
        val value = current
        if (blockNext.compareAndSet(true, false)) {
            blocked.countDown()
            // Longer than every wait in the tests, so the read cannot free itself first.
            released.await(HOLD_MS, TimeUnit.MILLISECONDS)
            afterRelease()
        }
        returns.incrementAndGet()
        value
    }

    /** How many reads have returned, held or not. */
    val returnCount: Int get() = returns.get()

    fun blockNext() = blockNext.set(true)

    fun awaitBlocked() = check(blocked.await(AWAIT_MS, TimeUnit.MILLISECONDS)) {
        "the read never started"
    }

    fun release() = released.countDown()

    fun awaitReturns(count: Int) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MS)
        while (returns.get() < count && System.nanoTime() < deadline) Thread.sleep(5L)
        check(returns.get() >= count) { "only ${returns.get()} of $count reads returned" }
    }

    private companion object {
        const val AWAIT_MS = 10_000L
        const val HOLD_MS = 30_000L
    }
}
