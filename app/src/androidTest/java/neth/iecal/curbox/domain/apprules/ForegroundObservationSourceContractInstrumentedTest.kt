package neth.iecal.curbox.domain.apprules

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class ForegroundObservationSourceContractInstrumentedTest {
    @Test
    fun defaultErrorReporterPersistsProviderFailuresThroughCrashLogger() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = "ticket08-default-reporter-${UUID.randomUUID()}"
        val service = AttachedThrowingAccessibilityService(marker).apply {
            attachTo(targetContext)
        }
        val logFile = File(targetContext.filesDir, "crash_log.txt")
        val logExistedBefore = logFile.exists()
        val logBytesBefore = if (logExistedBefore) logFile.readBytes() else null
        val logTextBefore = logBytesBefore?.toString(Charsets.UTF_8).orEmpty()
        assertTrue("the per-test marker must be absent before capture", !logTextBefore.contains(marker))

        try {
            AndroidForegroundObservationSource(
                service = service,
                wallClockMs = { 1_000L },
                elapsedRealtimeMs = { 10_000L },
                displayStateProvider = { DisplayState.UNLOCKED }
            ).capture(trigger("com.example.reader", eventElapsedMs = 9_000L))

            val logAfter = logFile.takeIf(File::exists)?.readText().orEmpty()
            assertTrue("the default reporter must persist the per-test marker", logAfter.contains(marker))
        } finally {
            if (logExistedBefore) {
                logFile.writeBytes(checkNotNull(logBytesBefore))
            } else if (logFile.exists()) {
                logFile.delete()
            }
        }
    }

    @Test
    fun captureUsesTheEventTimeFromTheTrigger() {
        val targetPackage = "com.example.reader"
        val source = AndroidForegroundObservationSource(
            service = FakeAccessibilityService(rootPackage = null),
            wallClockMs = { 1_000L },
            elapsedRealtimeMs = { 10_000L },
            displayStateProvider = { DisplayState.UNLOCKED }
        )

        val captured = source.capture(trigger(targetPackage, eventElapsedMs = 9_000L))

        assertEquals(targetPackage, captured.signal.eventPackage)
        assertEquals(9_000L, captured.signal.eventElapsedMs)
    }

    @Test
    fun captureReportsProviderFailuresAndReturnsFailedFacts() {
        val targetPackage = "com.example.reader"
        val reported = mutableListOf<Throwable>()
        val source = AndroidForegroundObservationSource(
            service = ThrowingAccessibilityService(),
            wallClockMs = { 1_000L },
            elapsedRealtimeMs = { 10_000L },
            displayStateProvider = { throw IllegalStateException("display provider failed") },
            onNonFatalError = { reported += it }
        )

        val captured = source.capture(trigger(targetPackage, eventElapsedMs = 9_000L))

        assertEquals(ForegroundReadState.FAILED, captured.activeRoot.readState)
        assertEquals(ForegroundReadState.FAILED, captured.applicationWindows.readState)
        assertEquals(DisplayState.UNKNOWN, captured.displayState)
        assertEquals(targetPackage, captured.signal.eventPackage)
        assertEquals(9_000L, captured.signal.eventElapsedMs)
        assertEquals(3, reported.size)
    }

    @Test
    fun captureContainsReporterCallbackFailures() {
        val source = AndroidForegroundObservationSource(
            service = ThrowingAccessibilityService(),
            wallClockMs = { throw IllegalStateException("wall clock failed") },
            elapsedRealtimeMs = { throw IllegalStateException("elapsed clock failed") },
            displayStateProvider = { throw IllegalStateException("display provider failed") },
            onNonFatalError = { throw AssertionError("reporter failed") }
        )

        val captured = source.capture(trigger("com.example.reader", eventElapsedMs = 9_000L))

        assertEquals(1_000L, captured.capturedAtWallMs)
        assertEquals(10_000L, captured.capturedAtElapsedMs)
        assertEquals(ForegroundReadState.FAILED, captured.activeRoot.readState)
        assertEquals(ForegroundReadState.FAILED, captured.applicationWindows.readState)
    }

    @Test
    fun captureWithoutAnEventTimeUsesTheCaptureClock() {
        val targetPackage = "com.example.reader"
        val source = AndroidForegroundObservationSource(
            service = FakeAccessibilityService(rootPackage = null),
            wallClockMs = { 1_000L },
            elapsedRealtimeMs = { 10_000L },
            displayStateProvider = { DisplayState.UNLOCKED }
        )

        val captured = source.capture(trigger(targetPackage))

        assertEquals(targetPackage, captured.signal.eventPackage)
        assertEquals(10_000L, captured.signal.eventElapsedMs)
        assertEquals(ForegroundReadState.EMPTY, captured.activeRoot.readState)
    }

    @Test
    fun recentEventWithoutReliableRootIsPreservedByBothAdapters() {
        val targetPackage = "com.example.reader"
        val facts = facts(
            signal = SignalFact(
                kind = ObservationKind.REAL_EVENT,
                eventPackage = targetPackage,
                eventWallMs = 900L,
                eventElapsedMs = 9_000L
            )
        )

        sourcePair(facts, rootPackage = null).forEach { source ->
            val result = ForegroundEvidenceModule().classify(
                source.capture(trigger(targetPackage)),
                ForegroundEvidencePolicySnapshot()
            )

            assertEquals(
                listOf(
                    ForegroundEvidenceOutcome.Visible(
                        packageName = targetPackage,
                        evidenceBasis = EvidenceBasis.RECENT_REAL_EVENT,
                        sessionEffect = SessionEvidenceEffect.PRESERVE,
                        decisionPermission = DecisionPermission.EVALUATE,
                        evidenceValidity = EvidenceValidity.NotRenewed,
                        followUp = FollowUpKind.RETRY_FOR_RELIABLE_EVIDENCE
                    )
                ),
                result.outcomes
            )
        }
    }

    @Test
    fun obviousTargetRootIsRenewedByBothAdapters() {
        val targetPackage = "com.example.reader"
        val facts = facts(
            signal = SignalFact(
                kind = ObservationKind.REAL_EVENT,
                eventPackage = targetPackage,
                eventWallMs = 900L,
                eventElapsedMs = 9_000L
            ),
            rootPackage = targetPackage
        )

        sourcePair(facts, rootPackage = targetPackage).forEach { source ->
            val visible = ForegroundEvidenceModule()
                .classify(source.capture(trigger(targetPackage)), ForegroundEvidencePolicySnapshot())
                .outcomes
                .single() as ForegroundEvidenceOutcome.Visible

            assertEquals(targetPackage, visible.packageName)
            assertEquals(EvidenceBasis.REAL_EVENT_AND_ACTIVE_ROOT, visible.evidenceBasis)
            assertEquals(SessionEvidenceEffect.RENEW, visible.sessionEffect)
            assertEquals(DecisionPermission.EVALUATE, visible.decisionPermission)
            assertEquals(EvidenceValidity.RenewedUntil(15_000L), visible.evidenceValidity)
            assertEquals(FollowUpKind.NONE, visible.followUp)
        }
    }

    @Test
    fun definiteDifferentActiveRootEndsPreviousCandidateInBothAdapters() {
        val previousPackage = "com.example.reader"
        val activePackage = "com.example.calendar"
        val facts = facts(
            signal = SignalFact(
                kind = ObservationKind.REAL_EVENT,
                eventPackage = previousPackage,
                eventWallMs = 100L,
                eventElapsedMs = 1_000L
            ),
            rootPackage = activePackage
        )

        sourcePair(facts, rootPackage = activePackage).forEach { source ->
            val result = ForegroundEvidenceModule().classify(
                source.capture(trigger(previousPackage)),
                ForegroundEvidencePolicySnapshot()
            )

            assertEquals(
                listOf(
                    ForegroundEvidenceOutcome.NotVisible(
                        packageName = previousPackage,
                        evidenceBasis = EvidenceBasis.DIFFERENT_ACTIVE_ROOT,
                        sessionEffect = SessionEvidenceEffect.END_WITHOUT_RENEWAL,
                        decisionPermission = DecisionPermission.DO_NOT_EVALUATE,
                        evidenceValidity = EvidenceValidity.NotRenewed,
                        followUp = FollowUpKind.NONE
                    ),
                    ForegroundEvidenceOutcome.Visible(
                        packageName = activePackage,
                        evidenceBasis = EvidenceBasis.ACTIVE_ROOT,
                        sessionEffect = SessionEvidenceEffect.RENEW,
                        decisionPermission = DecisionPermission.EVALUATE,
                        evidenceValidity = EvidenceValidity.RenewedUntil(15_000L),
                        followUp = FollowUpKind.NONE
                    )
                ),
                result.outcomes
            )
        }
    }

    private fun sourcePair(
        facts: ForegroundFacts,
        rootPackage: String?
    ): List<ForegroundObservationSource> {
        val service = FakeAccessibilityService(rootPackage)
        val production = AndroidForegroundObservationSource(
            service = service,
            wallClockMs = { facts.capturedAtWallMs },
            elapsedRealtimeMs = { facts.capturedAtElapsedMs },
            displayStateProvider = { facts.displayState }
        )
        return listOf(DeterministicForegroundObservationSource(facts), production)
    }

    @Test
    fun aReadFinishingLateOnARetiredSourceLeavesTheReplacementSourceFresh() {
        val targetPackage = "com.example.reader"
        val readEntered = CountDownLatch(1)
        val readRelease = CountDownLatch(1)
        val retiredIsBlocking = AtomicBoolean(true)
        fun windowFacts(trigger: ObservationTrigger, packages: Set<String>) = ForegroundFacts(
            capturedAtWallMs = trigger.requestedAtWallMs,
            capturedAtElapsedMs = trigger.requestedAtElapsedMs,
            signal = SignalFact(kind = trigger.kind),
            applicationWindows = ApplicationWindowsFact(
                packages = packages,
                readState = if (packages.isEmpty()) {
                    ForegroundReadState.EMPTY
                } else {
                    ForegroundReadState.AVAILABLE
                }
            ),
            displayState = DisplayState.UNLOCKED
        )
        // A connection gets its own source. The retired one is still reading when the next
        // connection starts.
        val retired = AndroidForegroundObservationSource(
            factProvider = { trigger ->
                if (retiredIsBlocking.get()) {
                    readEntered.countDown()
                    readRelease.await(5, TimeUnit.SECONDS)
                    windowFacts(trigger, setOf(targetPackage))
                } else {
                    windowFacts(trigger, emptySet())
                }
            },
            errorReporter = { throw AssertionError(it) }
        )
        val replacement = AndroidForegroundObservationSource(
            factProvider = { trigger -> windowFacts(trigger, emptySet()) },
            errorReporter = { throw AssertionError(it) }
        )
        fun emptyProbe(source: AndroidForegroundObservationSource): ForegroundFacts = source.capture(
            ObservationTrigger(
                sourceOrderIdentity = SourceOrderIdentity(20L),
                kind = ObservationKind.SYNTHETIC_RECHECK,
                requestedAtWallMs = 2_000L,
                requestedAtElapsedMs = 20_000L
            )
        )

        val lateRead = Thread { retired.capture(trigger(targetPackage)) }
        lateRead.start()
        try {
            assertTrue("the retired source did not start its read", readEntered.await(5, TimeUnit.SECONDS))
            readRelease.countDown()
            lateRead.join(5_000L)
            assertTrue("the retired read did not finish", !lateRead.isAlive)
            retiredIsBlocking.set(false)

            // Control: the late read really did record its window on the retired source.
            val retiredAfter = emptyProbe(retired).applicationWindows
            assertTrue(
                "the late read left no provenance on its own source: $retiredAfter",
                targetPackage in retiredAfter.stalePackages
            )
            val replacementAfter = emptyProbe(replacement).applicationWindows
            assertEquals(ApplicationWindowsFreshness.FRESH, replacementAfter.freshness)
            assertTrue(
                "the late read leaked into the replacement source: $replacementAfter",
                replacementAfter.stalePackages.isEmpty()
            )
        } finally {
            readRelease.countDown()
            lateRead.join(5_000L)
        }
    }

    private fun facts(
        signal: SignalFact,
        rootPackage: String? = null
    ): ForegroundFacts = ForegroundFacts(
        capturedAtWallMs = 1_000L,
        capturedAtElapsedMs = 10_000L,
        signal = signal,
        activeRoot = ActiveRootFact(
            packageName = rootPackage,
            readState = if (rootPackage == null) {
                ForegroundReadState.EMPTY
            } else {
                ForegroundReadState.AVAILABLE
            }
        ),
        applicationWindows = ApplicationWindowsFact(readState = ForegroundReadState.EMPTY),
        displayState = DisplayState.UNLOCKED
    )

    private fun trigger(eventPackage: String, eventElapsedMs: Long? = null): ObservationTrigger =
        ObservationTrigger(
            sourceOrderIdentity = SourceOrderIdentity(10L),
            kind = ObservationKind.REAL_EVENT,
            eventPackage = eventPackage,
            requestedAtWallMs = 1_000L,
            requestedAtElapsedMs = 10_000L,
            eventElapsedMs = eventElapsedMs
        )

    private class FakeAccessibilityService(
        private val rootPackage: String?
    ) : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit

        override fun onInterrupt() = Unit

        override fun getRootInActiveWindow(): AccessibilityNodeInfo? = rootPackage?.let {
            AccessibilityFrameworkTestObjects.createNodeInfo().apply { packageName = it }
        }

        override fun getWindows(): MutableList<AccessibilityWindowInfo> = mutableListOf()
    }

    private class ThrowingAccessibilityService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit

        override fun onInterrupt() = Unit

        override fun getRootInActiveWindow(): AccessibilityNodeInfo? =
            throw IllegalStateException("root provider failed")

        override fun getWindows(): MutableList<AccessibilityWindowInfo> =
            throw IllegalStateException("windows provider failed")
    }

    private class AttachedThrowingAccessibilityService(
        private val marker: String
    ) : AccessibilityService() {
        fun attachTo(context: Context) {
            attachBaseContext(context)
        }

        override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit

        override fun onInterrupt() = Unit

        override fun getRootInActiveWindow(): AccessibilityNodeInfo? =
            throw IllegalStateException("root provider failed: $marker")

        override fun getWindows(): MutableList<AccessibilityWindowInfo> =
            throw IllegalStateException("windows provider failed: $marker")
    }
}
