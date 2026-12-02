package neth.iecal.curbox.services

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
    fun cancellationPropagatesAndStopsLaterSteps() {
        val ran = mutableListOf<String>()

        try {
            runContainedSteps(
                steps = listOf(
                    "cancelled" to { throw CancellationException("cancelled") },
                    "later" to { ran += "later" }
                ),
                onFailure = { _, _ -> fail("cancellation must not be reported") }
            )
            fail("cancellation must propagate")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }

        assertTrue(ran.isEmpty())
    }
}
