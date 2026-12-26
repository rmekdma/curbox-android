package neth.iecal.curbox.services

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import neth.iecal.curbox.utils.getCurrentKeyboardPackageName

/**
 * Tells features which app the user is in, Curbox included. The keyboard, the notification shade and
 * other windows that open over an app do not count as one.
 *
 * A signal's package is not the answer: the other half of a split screen and Curbox's own overlays
 * send signals too. A signal only asks to look at the window in front.
 */
class FrontApp(private val service: AccessibilityService) {
    private val scope = featureScope(Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    private val signalLookPending = AtomicBoolean(false)
    private val followers = mutableListOf<(String) -> Unit>()
    private var current: String? = null
    private val overlays by lazy {
        setOf(
            getCurrentKeyboardPackageName(service) ?: "com.google.android.inputmethod.latin",
            "com.android.systemui",
            "com.google.android.apps.wellbeing"
        )
    }

    /**
     * [follower] runs on the main thread, again and again for the same app. It must be cheap and do
     * nothing when nothing changed.
     */
    @MainThread
    fun follow(follower: (String) -> Unit) {
        followers += follower
    }

    @MainThread
    fun onSignal(event: AccessibilityEvent) {
        if ((event.eventType and SIGNALS) == 0) return
        val signalPackage = event.packageName?.toString() ?: return
        if (signalPackage in overlays) return
        if (signalPackage == current) return tellFollowers(signalPackage)
        // The other half of a split screen can send signals all the time. The second look is for a
        // window that is still changing, and for the signals skipped in between.
        if (!signalLookPending.compareAndSet(false, true)) return
        scope.launch {
            readWindow()
            delay(SECOND_LOOK_MS)
            signalLookPending.set(false)
            readWindow()
        }
    }

    /** For a change that sends no signal, such as a new setting or a new minute. */
    fun look() {
        scope.launch { readWindow() }
    }

    fun stop() {
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
    }

    /** Not on the main thread, because reading the window waits up to 5 seconds for an app that hangs. */
    @WorkerThread
    private fun readWindow() = containFeatureStep {
        val packageName = service.rootInActiveWindow?.packageName?.toString() ?: return@containFeatureStep
        if (packageName in overlays) return@containFeatureStep
        handler.post {
            // The service can end while the window is read. Nothing would undo a color set after that.
            if (scope.isActive) {
                current = packageName
                tellFollowers(packageName)
            }
        }
    }

    private fun tellFollowers(packageName: String) =
        followers.forEach { follower -> containFeatureStep { follower(packageName) } }

    private companion object {
        const val SECOND_LOOK_MS = 500L
        const val SIGNALS =
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    }
}
