package neth.iecal.curbox.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeout
import neth.iecal.curbox.data.models.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * 기능 하나의 coroutine 예외가 service process를 끝내지 않고, 그 기능이 다음 값과 차례에 계속 일하는지
 * 관측 결과로 본다(SC3). 기록은 report 람다로 받는다.
 */
class FeatureScopeTest {
    private val reported = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    private val applied = java.util.concurrent.CopyOnWriteArrayList<Int>()
    private val runs = java.util.concurrent.CopyOnWriteArrayList<Int>()

    /** 변이로 loop가 끝나지 않아도 test가 매달리지 않고 실패하게 한다. */
    private fun runTest(block: suspend CoroutineScope.() -> Unit) =
        runBlocking { withTimeout(10_000) { block() } }

    private fun settings(hour: Int) = Settings(useDayResetHour = hour)

    private fun valuesThenEnd(vararg hours: Int): Flow<Settings> = flow { hours.forEach { emit(settings(it)) } }

    // ---- 설정 collector: collect ----

    @Test
    fun aBodyThatThrowsOnOneValueSkipsOnlyThatValue() = runTest {
        collectFeatureSettings(valuesThenEnd(1, 2), report = { reported += it }) { s ->
            runs += s.useDayResetHour
            if (s.useDayResetHour == 1) throw IllegalStateException("bad value")
            applied += s.useDayResetHour
        }

        assertEquals(listOf(1, 2), runs)
        assertEquals(listOf(2), applied)
        assertEquals(1, reported.size)
    }

    @Test
    fun anIoFailureInsideTheBodyIsNotTreatedAsAReadFailure() = runTest {
        val pauses = mutableListOf<Long>()
        collectFeatureSettings(
            valuesThenEnd(1, 2),
            report = { reported += it },
            pause = { pauses += it; yield() }
        ) { s ->
            runs += s.useDayResetHour
            if (s.useDayResetHour == 1) throw IOException("disk full")
        }

        assertEquals("값 1은 다시 돌면 안 된다", listOf(1, 2), runs)
        assertEquals(1, reported.size)
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun aReadFailureIsRetriedAndTheNextValueIsApplied() = runTest {
        var attempt = 0
        val flaky = flow {
            if (attempt++ == 0) throw IOException("unreadable")
            emit(settings(7))
        }
        collectFeatureSettings(flaky, report = { reported += it }, pause = {}) { applied += it.useDayResetHour }

        assertEquals(listOf(7), applied)
        assertEquals(1, reported.size)
    }

    // ---- 설정 collector: collectLatest ----

    @Test
    fun latestRetriesAReadFailureAndAppliesTheNextValue() = runTest {
        var attempt = 0
        val flaky = flow {
            if (attempt++ == 0) throw IOException("unreadable")
            emit(settings(7))
        }
        collectLatestFeatureSettings(flaky, report = { reported += it }, pause = {}) { applied += it.useDayResetHour }

        assertEquals(listOf(7), applied)
        assertEquals(1, reported.size)
    }

    @Test
    fun latestSkipsAThrowingValueAndAppliesTheNext() = runTest {
        collectLatestFeatureSettings(valuesThenEnd(1, 2), report = { reported += it }) { s ->
            runs += s.useDayResetHour
            if (s.useDayResetHour == 1) throw IllegalStateException("bad value")
            applied += s.useDayResetHour
        }

        assertEquals(listOf(1, 2), runs)
        assertEquals(listOf(2), applied)
        assertEquals(1, reported.size)
    }

    @Test
    fun latestCancellationOfASlowBodyIsNotReported() = runTest {
        val started = CompletableDeferred<Unit>()
        val source = flow {
            emit(settings(1))
            started.await()
            emit(settings(2))
        }
        collectLatestFeatureSettings(source, report = { reported += it }) { s ->
            if (s.useDayResetHour == 1) {
                started.complete(Unit)
                awaitCancellation()
            }
            applied += s.useDayResetHour
        }

        assertEquals(listOf(2), applied)
        assertTrue(reported.isEmpty())
    }

    // ---- 한 차례 격리 ----

    @Test
    fun aTickerLosesOnlyTheFailedRound() = runTest {
        for (round in 1..3) {
            containFeatureStep(report = { reported += it }) {
                if (round == 2) throw IllegalStateException("round 2")
                runs += round
            }
        }

        assertEquals(listOf(1, 3), runs)
        assertEquals(1, reported.size)
    }

    @Test
    fun aCancelledStepIsRethrownAndNotReported() {
        val thrown = runCatching {
            containFeatureStep(report = { reported += it }) { throw CancellationException("stop") }
        }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertTrue(reported.isEmpty())
    }

    // ---- 기록 ----

    @Test
    fun aFailureThatRepeatsEveryRoundIsRecordedOnceAndADifferentOneIsStillRecorded() {
        FeatureFailures.install { reported += it }
        try {
            repeat(3) { FeatureFailures.report(IllegalStateException("same")) }
            FeatureFailures.report(IllegalStateException("other"))

            assertEquals(listOf("same", "other"), reported.map { it.message })
        } finally {
            FeatureFailures.install { }
        }
    }

    // ---- scope와 handler ----

    @Test
    fun aFailingCoroutineIsReportedAndTheScopeKeepsWorking() = runTest {
        val scope = featureScope(Dispatchers.Default) { reported += it }
        val done = CompletableDeferred<Unit>()

        val reachedProcess = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> reachedProcess += t }
        try {
            scope.launch { throw IllegalStateException("feature bug") }.join()
            scope.launch { done.complete(Unit) }
            withTimeout(5_000) { done.await() }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }

        assertEquals(1, reported.size)
        assertTrue("Exception이 process의 uncaught handler(CrashLogger)에 닿았다", reachedProcess.isEmpty())
        assertTrue(scope.isActive)
        scope.cancel()
    }

    @Test
    fun oneFeatureScopeFailingDoesNotCancelAnother() = runTest {
        val failing = featureScope(Dispatchers.Default) { reported += it }
        val other = featureScope(Dispatchers.Default) { reported += it }
        val alive = other.launch { awaitCancellation() }

        failing.launch { throw IllegalStateException("feature bug") }.join()

        assertTrue(alive.isActive)
        assertTrue(other.isActive)
        failing.cancel()
        assertTrue("한 기능의 cancel이 다른 기능을 끝냈다", alive.isActive)
        other.cancel()
    }

    @Test
    fun cancellingTheScopeIsNotReported() = runTest {
        val scope = featureScope(Dispatchers.Default) { reported += it }
        val job = scope.launch { awaitCancellation() }
        scope.cancel()
        job.join()

        assertTrue(reported.isEmpty())
    }

    @Test
    fun anErrorIsLeftToTheDefaultUncaughtHandler() = runTest {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val seen = CompletableDeferred<Throwable>()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> seen.complete(t) }
        try {
            val scope = featureScope(Dispatchers.Default) { reported += it }
            val error = OutOfMemoryError("not an Exception")
            scope.launch { throw error }
            val delivered = withTimeout(5_000) { seen.await() }

            assertSame(error, delivered)
            assertTrue(reported.isEmpty())
            scope.cancel()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun aDelayedCoroutineKeepsRunningAfterASiblingFails() = runTest {
        val scope = featureScope(Dispatchers.Default) { reported += it }
        val ticked = CompletableDeferred<Unit>()
        scope.launch { delay(50); ticked.complete(Unit) }
        scope.launch { throw IllegalStateException("sibling") }.join()

        withTimeout(5_000) { ticked.await() }
        assertFalse(reported.isEmpty())
        scope.cancel()
    }
}
