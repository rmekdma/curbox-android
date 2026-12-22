package neth.iecal.curbox.domain.apprules

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/** One observation reads the screen once and returns what that one read saw. */
class AndroidForegroundObservationSourceReadTest {
    @Test
    fun oneCaptureReadsTheRootAndTheWindowsOnce() {
        val service = ChangingAccessibilityService()

        val facts = AndroidForegroundObservationSource(
            service = service,
            wallClockMs = { 1_000L },
            elapsedRealtimeMs = { 10_000L },
            displayStateProvider = { DisplayState.UNLOCKED }
        ).capture(trigger())

        assertEquals("com.example.first", facts.activeRoot.packageName)
        assertEquals("root reads", 1, service.rootReads)
        assertEquals("window list reads", 1, service.windowReads)
    }

    @Test
    fun oneCaptureReturnsEveryPackageOfItsRead() {
        // A real window cannot be built on the JVM, so the read is scripted at the provider.
        var reads = 0
        val source = AndroidForegroundObservationSource(
            factProvider = {
                reads++
                ForegroundFacts(
                    capturedAtWallMs = 1_000L,
                    capturedAtElapsedMs = 10_000L,
                    applicationWindows = ApplicationWindowsFact(
                        packages = if (reads == 1) {
                            setOf("com.example.reader", "com.example.other")
                        } else {
                            emptySet()
                        },
                        readState = ForegroundReadState.AVAILABLE
                    )
                )
            },
            errorReporter = { throw AssertionError(it) }
        )

        val facts = source.capture(trigger())

        assertEquals(
            setOf("com.example.reader", "com.example.other"),
            facts.applicationWindows.packages
        )
        assertEquals(1, reads)
    }

    private fun trigger() = ObservationTrigger(
        sourceOrderIdentity = SourceOrderIdentity(1L),
        kind = ObservationKind.SYNTHETIC_RECHECK,
        requestedAtWallMs = 1_000L,
        requestedAtElapsedMs = 10_000L
    )

    /** Each later root read names another app, as a screen that changes between reads would. */
    private class ChangingAccessibilityService : AccessibilityService() {
        var rootReads = 0
        var windowReads = 0

        override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit

        override fun onInterrupt() = Unit

        override fun getRootInActiveWindow(): AccessibilityNodeInfo {
            rootReads++
            return Node(if (rootReads == 1) "com.example.first" else "com.example.later")
        }

        override fun getWindows(): MutableList<AccessibilityWindowInfo> {
            windowReads++
            return mutableListOf()
        }
    }

    @Suppress("DEPRECATION")
    private class Node(private val name: String) : AccessibilityNodeInfo() {
        override fun getPackageName(): CharSequence = name

        override fun recycle() = Unit
    }
}
