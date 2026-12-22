package neth.iecal.curbox.blockers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

/** [collectSettingsWithRetry] with the pause injected, so no test waits for a real backoff. */
class SettingsCollectorRetryTest {
    private val delays = mutableListOf<Long>()
    private val logged = mutableListOf<Throwable>()
    private val received = mutableListOf<Settings>()
    private var readFailures = 0

    private suspend fun collect(input: ScriptedInput, pause: suspend (Long) -> Unit = { delays += it }) =
        collectSettingsWithRetry(
            input = input,
            baseDelayMs = BASE,
            ceilingDelayMs = CEILING,
            onFailure = { logged += it },
            onReadFailure = { readFailures++ },
            pause = pause
        ) { received += it }

    @Test
    fun aFailureIsRetriedAndTheNextValueIsDelivered() = runBlocking {
        val input = ScriptedInput(Attempt.Fail(IOException("unreadable")), Attempt.Emit(SETTINGS))

        collect(input)

        assertEquals(listOf(SETTINGS), received)
        assertEquals(listOf(BASE), delays)
        assertEquals(1, logged.size)
    }

    @Test
    fun theSameFailureIsLoggedOnceAndTheDelayStopsAtTheCeiling() = runBlocking {
        val input = ScriptedInput(
            *Array(6) { Attempt.Fail(IOException("unreadable")) },
            Attempt.Emit(SETTINGS)
        )

        collect(input)

        assertEquals(1, logged.size)
        assertEquals(listOf(100L, 200L, 400L, 400L, 400L, 400L), delays)
        assertEquals(listOf(SETTINGS), received)
    }

    @Test
    fun aDifferentFailureIsLoggedAgain() = runBlocking {
        val input = ScriptedInput(
            Attempt.Fail(IOException("unreadable")),
            Attempt.Fail(IOException("unreadable")),
            Attempt.Fail(IOException("corrupt")),
            Attempt.Emit(SETTINGS)
        )

        collect(input)

        assertEquals(listOf("unreadable", "corrupt"), logged.map { it.message })
    }

    /** The notice hangs on this: a failed cleanup write is not "the settings cannot be read". */
    @Test
    fun aFailedPrepareIsNotReportedAsAReadFailure() = runBlocking {
        val input = ScriptedInput(Attempt.Emit(SETTINGS), prepareFailure = IOException("disk full"))

        collect(input)

        assertEquals(1, logged.size)
        assertEquals(0, readFailures)
    }

    @Test
    fun aFailedReadIsReportedOnceWhileItKeepsFailingTheSameWay() = runBlocking {
        val input = ScriptedInput(
            *Array(3) { Attempt.Fail(IOException("unreadable")) },
            Attempt.Emit(SETTINGS)
        )

        collect(input)

        assertEquals(1, readFailures)
    }

    @Test
    fun aDeliveredValueResetsTheBackoffAndTheLogMemory() = runBlocking {
        val input = ScriptedInput(
            Attempt.Fail(IOException("unreadable")),
            Attempt.Fail(IOException("unreadable")),
            // The flow delivers a value, then breaks the same way again.
            Attempt.EmitThenFail(SETTINGS, IOException("unreadable")),
            Attempt.Emit(SETTINGS)
        )

        collect(input)

        assertEquals(listOf(100L, 200L, 100L), delays)
        assertEquals(2, logged.size)
    }

    @Test
    fun cancellingDuringTheBackoffStopsTheRetryAndIsNotLogged() = runBlocking {
        val input = ScriptedInput(Attempt.Fail(IOException("unreadable")))
        val paused = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            collect(input) {
                paused.complete(Unit)
                awaitCancellation()
            }
        }
        paused.await()

        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals("the retry went on after cancel", 1, input.events.count { it == "collect" })
        assertEquals(1, logged.size) // the I/O failure only, not the cancellation
        assertFalse(logged.any { it is CancellationException })
    }

    @Test
    fun aCancellationFromTheFlowIsRethrownNotRetried() {
        val input = ScriptedInput(Attempt.Fail(CancellationException("cancelled")))

        assertThrows(CancellationException::class.java) { runBlocking { collect(input) } }

        assertTrue(logged.isEmpty())
        assertTrue(delays.isEmpty())
    }

    @Test
    fun anExceptionThatIsNotAReadFailureEndsTheCollectionForTheCaller() {
        val input = ScriptedInput(Attempt.Fail(IllegalStateException("bug")), Attempt.Emit(SETTINGS))

        assertThrows(IllegalStateException::class.java) { runBlocking { collect(input) } }

        assertTrue(delays.isEmpty())
        assertTrue(received.isEmpty())
    }

    @Test
    fun prepareRunsOnceBeforeTheFirstCollectionAndNotAgainOnRetry() = runBlocking {
        val input = ScriptedInput(
            Attempt.Fail(IOException("unreadable")),
            Attempt.Fail(IOException("unreadable")),
            Attempt.Emit(SETTINGS)
        )

        collect(input)

        assertEquals(listOf("prepare", "collect", "collect", "collect"), input.events)
    }

    @Test
    fun aFailingPrepareIsReportedAndTheCollectionStartsAnyway() = runBlocking {
        val failure = IllegalStateException("compaction failed")
        val input = ScriptedInput(Attempt.Emit(SETTINGS), prepareFailure = failure)

        collect(input)

        assertEquals(listOf<Throwable>(failure), logged)
        assertEquals(listOf(SETTINGS), received)
        assertEquals(listOf("prepare", "collect"), input.events)
    }

    @Test
    fun aCancellationFromPrepareIsRethrownAndNotLogged() {
        val input = ScriptedInput(
            Attempt.Emit(SETTINGS),
            prepareFailure = CancellationException("cancelled")
        )

        assertThrows(CancellationException::class.java) { runBlocking { collect(input) } }

        assertTrue(logged.isEmpty())
        assertEquals("the collection started after a cancelled prepare", listOf("prepare"), input.events)
    }

    private sealed interface Attempt {
        class Fail(val error: Exception) : Attempt
        class Emit(val settings: Settings) : Attempt
        class EmitThenFail(val settings: Settings, val error: Exception) : Attempt
    }

    /** Each collection plays the next [Attempt]. */
    private class ScriptedInput(
        vararg attempts: Attempt,
        private val prepareFailure: Throwable? = null
    ) : AppRuleSettingsInput {
        private val script = ArrayDeque(attempts.toList())
        val events = mutableListOf<String>()

        override suspend fun prepare() {
            events += "prepare"
            prepareFailure?.let { throw it }
        }

        override suspend fun readCurrent(): Settings = SETTINGS

        override val updates: Flow<Settings> = flow {
            events += "collect"
            when (val attempt = script.removeFirst()) {
                is Attempt.Fail -> throw attempt.error
                is Attempt.Emit -> emit(attempt.settings)
                is Attempt.EmitThenFail -> {
                    emit(attempt.settings)
                    throw attempt.error
                }
            }
        }
    }

    private companion object {
        const val BASE = 100L
        const val CEILING = 400L
        val SETTINGS = Settings()
    }
}
