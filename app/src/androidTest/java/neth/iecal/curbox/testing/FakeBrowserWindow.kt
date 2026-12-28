package neth.iecal.curbox.testing

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.hardcoded.URL_BAR_ID_LIST
import neth.iecal.curbox.trackers.WebsiteUsageTracker

/** A window of the supported browser [packageName] that shows [address]. [barFocused] is after a tap on the address bar. */
internal class FakeBrowserWindow(
    val id: Int,
    val packageName: String,
    private val address: String,
    private val barFocused: Boolean = false
) {
    fun root(): AccessibilityNodeInfo = object : AccessibilityNodeInfo() {
        override fun getPackageName(): CharSequence = this@FakeBrowserWindow.packageName
        override fun getWindowId() = id
        override fun findAccessibilityNodeInfosByViewId(viewId: String): List<AccessibilityNodeInfo> =
            if (viewId == URL_BAR_ID_LIST.getValue(this@FakeBrowserWindow.packageName).displayUrlBarId) {
                listOf(
                    AccessibilityNodeInfo().apply {
                        text = address
                        isFocused = barFocused
                    }
                )
            } else {
                emptyList()
            }
    }

    /** Tells [tracker] that the page in this window changed. Not on the main thread, as in the service. */
    fun sendChange(tracker: WebsiteUsageTracker) {
        val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        event.packageName = packageName
        tracker.onEvent(event)
        AccessibilityFrameworkTestObjects.releaseEvent(event)
    }

    companion object {
        const val CHROME = "com.android.chrome"
        const val BRAVE = "com.brave.browser"

        /** What [neth.iecal.curbox.services.BaseBlockingService.readAppsOnScreen] gives for [windows]. */
        fun read(
            windows: List<FakeBrowserWindow>,
            visit: (packageName: String, root: AccessibilityNodeInfo) -> Unit
        ): ApplicationWindowsFact {
            windows.forEach { visit(it.packageName, it.root()) }
            return ApplicationWindowsFact(packages = windows.map { it.packageName }.toSet())
        }
    }
}
