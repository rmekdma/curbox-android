package neth.iecal.curbox.blockers

import neth.iecal.curbox.BuildConfig
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/** ADR 0004: the owner check fails an off owner access in debug and never blocks a JVM test without a Looper. */
class AppRuleBlockerOwnerCheckTest {

    private class FixedOwner(private val onOwner: Boolean) : OwnerPost {
        override fun post(task: Runnable) = task.run()
        override fun postDelayed(task: Runnable, delayMs: Long): Boolean = false
        override fun remove(task: Runnable) = Unit
        override fun isOwnerThread(): Boolean = onOwner
        override fun removeAll() = Unit
    }

    /** An owner that cannot be asked, as the main looper cannot be in a JVM unit test. */
    private class UnreachableOwner : OwnerPost {
        override fun post(task: Runnable) = task.run()
        override fun postDelayed(task: Runnable, delayMs: Long): Boolean = false
        override fun remove(task: Runnable) = Unit
        override fun isOwnerThread(): Boolean = throw RuntimeException("Looper not mocked")
        override fun removeAll() = Unit
    }

    /** onDestroy reads the clock right after the owner check, and SystemClock is not mocked in JVM tests. */
    private fun blockerWith(ownerPost: OwnerPost) = AppRuleBlocker(ownerPost = ownerPost).apply {
        wallClockMsProvider = { 1_000_000_000L }
        elapsedRealtimeMsProvider = { 10_000L }
    }

    @Test
    fun anAccessOffTheOwnerThreadThrowsInDebugBuilds() {
        assumeTrue(BuildConfig.DEBUG)
        val blocker = blockerWith(FixedOwner(onOwner = false))

        val failure = runCatching { blocker.onDestroy() }.exceptionOrNull()

        assertNotNull("an off owner onDestroy must fail in a debug build", failure)
        assertTrue("$failure", failure is IllegalStateException)
        assertTrue("$failure", failure!!.message!!.startsWith("onDestroy off main thread="))
    }

    @Test
    fun anAccessOnTheOwnerThreadPasses() {
        val blocker = blockerWith(FixedOwner(onOwner = true))

        blocker.onDestroy()
    }

    @Test
    fun anOwnerThatCannotBeAskedPasses() {
        val blocker = blockerWith(UnreachableOwner())

        try {
            blocker.onDestroy()
        } catch (error: Throwable) {
            fail("the check must pass when the owner cannot be asked: $error")
        }
    }
}
