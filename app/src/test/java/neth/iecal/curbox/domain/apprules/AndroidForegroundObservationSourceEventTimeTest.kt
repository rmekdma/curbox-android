package neth.iecal.curbox.domain.apprules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The framework's own event time replaces the capture clock only for a real event that names a
 * package and carries a time above zero. Anything else keeps the facts the read produced.
 */
class AndroidForegroundObservationSourceEventTimeTest {
    private val clockFacts = ForegroundFacts(
        capturedAtWallMs = 1_000L,
        capturedAtElapsedMs = 10_000L,
        signal = SignalFact(
            kind = ObservationKind.REAL_EVENT,
            eventPackage = PACKAGE,
            eventWallMs = 1_000L,
            eventElapsedMs = 10_000L
        )
    )

    @Test
    fun realEventWithPackageAndTimeUsesTheEventTimeOnTheEventElapsedClock() {
        val signal = capture(trigger(eventElapsedMs = 9_000L)).signal

        assertEquals(PACKAGE, signal.eventPackage)
        assertEquals(9_000L, signal.eventElapsedMs)
        assertEquals(1_000L, signal.eventWallMs)
    }

    @Test
    fun eventTimeSurvivesAFailedRead() {
        val source = AndroidForegroundObservationSource(
            factProvider = { throw IllegalStateException("read failed") },
            errorReporter = {}
        )

        val facts = source.capture(trigger(eventElapsedMs = 9_000L))

        assertEquals(ForegroundReadState.FAILED, facts.activeRoot.readState)
        assertEquals(9_000L, facts.signal.eventElapsedMs)
    }

    @Test
    fun zeroOrMissingEventTimeKeepsTheCaptureClock() {
        assertEquals(10_000L, capture(trigger(eventElapsedMs = 0L)).signal.eventElapsedMs)
        assertEquals(10_000L, capture(trigger(eventElapsedMs = null)).signal.eventElapsedMs)
    }

    @Test
    fun eventWithoutPackageKeepsTheCaptureFacts() {
        val facts = capture(trigger(eventPackage = null, eventElapsedMs = 9_000L))

        assertNull(facts.signal.eventPackage)
        assertNull(facts.signal.eventElapsedMs)
    }

    @Test
    fun otherKindsKeepTheCaptureClockEvenWithAnEventTime() {
        val facts = capture(
            trigger(kind = ObservationKind.SYNTHETIC_RECHECK, eventElapsedMs = 9_000L),
            provided = clockFacts.copy(signal = clockFacts.signal.copy(kind = ObservationKind.SYNTHETIC_RECHECK))
        )

        assertEquals(10_000L, facts.signal.eventElapsedMs)
    }

    private fun capture(
        trigger: ObservationTrigger,
        provided: ForegroundFacts = clockFacts.copy(
            signal = if (trigger.eventPackage == null) SignalFact(kind = ObservationKind.REAL_EVENT) else clockFacts.signal
        )
    ): ForegroundFacts = AndroidForegroundObservationSource(
        factProvider = { provided },
        errorReporter = {}
    ).capture(trigger)

    private fun trigger(
        kind: ObservationKind = ObservationKind.REAL_EVENT,
        eventPackage: String? = PACKAGE,
        eventElapsedMs: Long?
    ) = ObservationTrigger(
        sourceOrderIdentity = SourceOrderIdentity(1L),
        kind = kind,
        eventPackage = eventPackage,
        requestedAtWallMs = 1_000L,
        requestedAtElapsedMs = 10_000L,
        eventElapsedMs = eventElapsedMs
    )

    private companion object {
        const val PACKAGE = "com.example.reader"
    }
}
