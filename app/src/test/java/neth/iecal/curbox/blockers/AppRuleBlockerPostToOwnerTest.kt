package neth.iecal.curbox.blockers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class AppRuleBlockerPostToOwnerTest {
    private val nonFatal = mutableListOf<Throwable>()

    /** Runs the tasks one after another, the way the main looper does. */
    private fun runInOrder(vararg blocks: () -> Unit) {
        blocks.map { ownerTask(it) { error -> nonFatal += error } }.forEach { it.run() }
    }

    @Test
    fun failedTaskIsReportedAndLaterTaskStillRuns() {
        var laterTaskRan = false

        runInOrder(
            { throw IllegalStateException("boom") },
            { laterTaskRan = true }
        )

        assertTrue(laterTaskRan)
        assertEquals(listOf("boom"), nonFatal.map { it.message })
    }

    @Test
    fun cancelledTaskIsNotReportedAndLaterTaskStillRuns() {
        var laterTaskRan = false

        runInOrder(
            { throw CancellationException("stop") },
            { laterTaskRan = true }
        )

        assertTrue(laterTaskRan)
        assertTrue(nonFatal.isEmpty())
    }

    @Test
    fun failingReporterDoesNotReachTheCaller() {
        var laterTaskRan = false

        ownerTask({ throw IllegalStateException("boom") }) { throw IllegalArgumentException("reporter") }.run()
        ownerTask({ laterTaskRan = true }) { }.run()

        assertTrue(laterTaskRan)
    }
}
