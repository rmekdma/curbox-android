package neth.iecal.curbox.blockers

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.ObservationTrigger
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** An observation source passed through the deps factory survives setup and serves captures. */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerInjectedDepsTest {
    @Test
    fun injectedObservationSourceSurvivesSetupAndIsUsedForCapture() {
        val service = RecordingService().also {
            it.attach(InstrumentationRegistry.getInstrumentation().targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        val triggers = CopyOnWriteArrayList<ObservationTrigger>()
        val injected = DeterministicForegroundObservationSource { trigger ->
            triggers += trigger
            ForegroundFacts(
                capturedAtWallMs = trigger.requestedAtWallMs,
                capturedAtElapsedMs = trigger.requestedAtElapsedMs,
                signal = SignalFact(kind = trigger.kind, eventPackage = trigger.eventPackage),
                activeRoot = ActiveRootFact(readState = ForegroundReadState.EMPTY),
                applicationWindows = ApplicationWindowsFact(),
                displayState = DisplayState.UNKNOWN
            )
        }
        val blocker = AppRuleBlocker(
            depsFactory = { host, context ->
                DefaultAppRuleDepsFactory.create(host, context)
                    .copy(foregroundObservationSource = injected)
            }
        )
        try {
            // Setup must keep serving captures from the injected source.
            val package_ = "com.example.injected.first"
            onMain { blocker.setup(service) }
            awaitReady(blocker)
            val event = AccessibilityFrameworkTestObjects.createEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            )
            try {
                event.packageName = package_
                onMain { blocker.doAppRuleCheck(event) }
            } finally {
                AccessibilityFrameworkTestObjects.releaseEvent(event)
            }
            assertTrue(
                "the injected source was not asked about $package_ after setup",
                triggers.any { it.eventPackage == package_ }
            )
        } finally {
            onMain { blocker.onDestroy() }
        }
    }
}
