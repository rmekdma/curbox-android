package neth.iecal.curbox.services

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBlockerServiceTest {
    @Test
    fun appRuleCancellationIsContainedWithoutBecomingCrashReport() {
        val cancellations = CopyOnWriteArrayList<Throwable>()
        val nonFatalReports = CopyOnWriteArrayList<Throwable>()

        runAppRuleCheckAtSynchronousServiceBoundary(
            action = { throw CancellationException("injected app-rule cancellation") },
            onCancellation = { cancellations += it },
            onNonFatal = { nonFatalReports += it }
        )

        assertEquals(1, cancellations.size)
        assertTrue(nonFatalReports.isEmpty())
    }

    @Test
    fun laterStepsStillRunWhenEarlierStepThrows() {
        val ran = mutableListOf<String>()
        val reports = mutableListOf<Pair<String, Throwable>>()
        val boom = IllegalStateException("setup failed")

        runContainedSteps(
            steps = listOf(
                "first" to { ran += "first" },
                "broken" to { throw boom },
                "last" to { ran += "last" }
            ),
            onFailure = { name, error -> reports += name to error }
        )

        assertEquals(listOf("first", "last"), ran)
        assertEquals(listOf<Pair<String, Throwable>>("broken" to boom), reports)
    }

    @Test
    fun failedStepNamesAreReturnedSoTheServiceCanSkipThem() {
        val failed = runContainedSteps(
            steps = listOf(
                "ok" to { },
                "broken" to { throw IllegalStateException() },
                "alsoBroken" to { throw Error("fatal") }
            ),
            onFailure = { _, _ -> }
        )

        assertEquals(setOf("broken", "alsoBroken"), failed)
    }

    @Test
    fun cancelledStepIsAFailedStepAndLaterStepsStillRun() {
        val ran = mutableListOf<String>()
        val reports = mutableListOf<Pair<String, Throwable>>()
        val cancelled = CancellationException("cancelled")

        val failed = runContainedSteps(
            steps = listOf(
                "cancelled" to { throw cancelled },
                "later" to { ran += "later" }
            ),
            onFailure = { name, error -> reports += name to error }
        )

        assertEquals(listOf("later"), ran)
        assertEquals(setOf("cancelled"), failed)
        assertEquals(listOf<Pair<String, Throwable>>("cancelled" to cancelled), reports)
    }
}
