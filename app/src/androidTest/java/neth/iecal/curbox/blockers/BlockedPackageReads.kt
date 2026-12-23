package neth.iecal.curbox.blockers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    val reader: () -> Set<String> = {
        val value = current
        if (blockNext.compareAndSet(true, false)) {
            blocked.countDown()
            // Longer than every wait in the tests, so the read cannot free itself first.
            released.await(HOLD_MS, TimeUnit.MILLISECONDS)
            afterRelease()
        }
        value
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
