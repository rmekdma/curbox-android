package neth.iecal.curbox.blockers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

class AppRuleBlockerPostToOwnerTest {
    private class Fixture {
        val queue = CopyOnWriteArrayList<Runnable>()
        val nonFatal = CopyOnWriteArrayList<Throwable>()
        val blocker = AppRuleBlocker().apply {
            ownerPostForTesting = { queue += it }
            nonFatalObserverForTesting = { nonFatal += it }
        }

        /** Runs the queued tasks the way the main looper would, one after another. */
        fun runQueued() {
            queue.toList().forEach { it.run() }
            queue.clear()
        }
    }

    @Test
    fun failedTaskIsLoggedAndLaterTaskStillRuns() {
        val fixture = Fixture()
        var laterTaskRan = false

        fixture.blocker.postToOwner("failing") { throw IllegalStateException("boom") }
        fixture.blocker.postToOwner("later") { laterTaskRan = true }
        fixture.runQueued()

        assertTrue(laterTaskRan)
        assertEquals(1, fixture.nonFatal.size)
        assertEquals("boom", fixture.nonFatal.single().cause?.message)
    }

    @Test
    fun cancelledTaskIsDroppedWithoutRecordAndLaterTaskStillRuns() {
        val fixture = Fixture()
        var laterTaskRan = false

        fixture.blocker.postToOwner("cancelled") { throw CancellationException("stop") }
        fixture.blocker.postToOwner("later") { laterTaskRan = true }
        fixture.runQueued()

        assertTrue(laterTaskRan)
        assertTrue(fixture.nonFatal.isEmpty())
    }
}
