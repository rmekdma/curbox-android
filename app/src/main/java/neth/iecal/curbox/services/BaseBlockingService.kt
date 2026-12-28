package neth.iecal.curbox.services

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import neth.iecal.curbox.R
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.LiveRuleNotificationModel
import neth.iecal.curbox.domain.apprules.readApplicationWindows
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.ServiceProtectionManager
import kotlin.lazy

/** A closed picture in picture window was gone within 0.2 s on an Android 13 tablet. */
private const val CLOSING_MS = 1_000L

@SuppressLint("AccessibilityPolicy")
open class BaseBlockingService : AccessibilityService() {

    val dataStoreManager by lazy {
        DataStoreManager(this)
    }

    private val protectionScope = featureScope(Dispatchers.IO)

    /**
     * One at a time: the two fields below need it, and an app that hangs in picture in picture then
     * holds one thread, not one per call.
     */
    private val pictureInPictureLane = Dispatchers.IO.limitedParallelism(1)
    private var closedWindowId = -1
    private var closedWindowAtMs = 0L
    private var lastHeartbeatMs = 0L

    var lastBackPressTimeStamp: Long =
        SystemClock.uptimeMillis() // prevents repetitive global actions

    override fun onServiceConnected() {
        super.onServiceConnected()
        startForegroundService()
        protectionScope.launch { setupProtectionOnConnect() }
    }

    private suspend fun setupProtectionOnConnect() {
        try {
            val config = dataStoreManager.settings.first().serviceProtectionConfig
            if (config.isEnabled) {
                ServiceWatchdogJob.schedule(this)
                ServiceProtectionManager.reinforceBackgroundExecution(this)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Lands settings changes whose delay has run out, even when the UI is never opened.
     * Throttled so it runs at most twice a minute.
     */
    private fun maybeHeartbeat() {
        val now = SystemClock.uptimeMillis()
        if (now - lastHeartbeatMs < 30_000L) return
        lastHeartbeatMs = now
        protectionScope.launch { runHeartbeat() }
    }

    private suspend fun runHeartbeat() {
        try {
            dataStoreManager.applyDuePendingChanges()
        } catch (_: Exception) {
        }
    }

    private fun startForegroundService() {
        val channelId = "blocking_service_channel"
        val channelName = getString(R.string.blocking_service_channel_name)

        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        val channel = NotificationChannel(
            channelId,
            channelName,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.blocking_service_channel_description)
        }
        notificationManager.createNotificationChannel(channel)

        val className = this::class.simpleName
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.blocking_service_notification_title, className))
            .setContentText(getString(R.string.blocking_service_notification_text))
            .setSmallIcon(R.drawable.icon)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .build()

        val notificationId = this.javaClass.simpleName.hashCode()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(notificationId, notification)
        }
    }

    /**
     * Posts [model] and returns whether the framework took it. It never throws. The caller must
     * not remember a model as posted when this returns false.
     *
     * A failure is written to the crash log once, when a streak of failures begins. The next
     * success ends the streak. The caller retries on every refresh, so logging each failure would
     * push older entries out of the capped log file for nothing.
     */
    fun updateForegroundNotification(model: LiveRuleNotificationModel): Boolean {
        return try {
            val channelId = "blocking_service_channel"
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
                ?: return recordNotificationFailure(IllegalStateException("NotificationManager is unavailable"))

            val intent = Intent(this, neth.iecal.curbox.ui.activity.FragmentActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val builder = NotificationCompat.Builder(this, channelId)
                .setContentTitle(model.title)
                .setContentText(model.collapsedText)
                .setSmallIcon(R.drawable.icon)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setContentIntent(pendingIntent)

            if (model.expandedLines.size > 1) {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(model.expandedText))
            } else if (model.expandedLines.size == 1) {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(model.collapsedText))
            }

            val notification = builder.build()
            val notificationId = this.javaClass.simpleName.hashCode()
            notificationManager.notify(notificationId, notification)
            notificationFailureLogged = false
            true
        } catch (error: Exception) {
            recordNotificationFailure(error)
        }
    }

    // Only the owner thread posts, so this needs no lock.
    private var notificationFailureLogged = false

    private fun recordNotificationFailure(error: Exception): Boolean {
        if (!notificationFailureLogged) {
            notificationFailureLogged = true
            CrashLogger(this).logNonFatalError(error)
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        maybeHeartbeat()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            protectionScope.cancel()
        } catch (_: Exception) {
        }
    }

    override fun onInterrupt() {
    }


    /**
     * Whether [packageName] is no longer on screen: the screen is off or the app has no window there.
     * An app beside the focused one in a split screen is still on screen, one in picture in picture
     * is not. An unreadable window counts as still there. Reads the windows, so ask only while
     * something is being timed, and not on the main thread.
     */
    fun hasLeft(packageName: String): Boolean = hasLeftApp(
        packageName,
        getSystemService(PowerManager::class.java).isInteractive,
        { readAppsOnScreen() },
        { frontPackage() }
    )

    private fun frontPackage(): String? = rootInActiveWindow?.packageName?.toString()

    /** Whether [packageName] has the focus, so that Back reaches it. */
    fun isInFront(packageName: String): Boolean = frontPackage() == packageName

    /** Whether [packageName] is known to be on screen, focused or not. */
    fun isOnScreen(packageName: String): Boolean =
        isInFront(packageName) || packageName in readAppsOnScreen().packages

    /**
     * The apps with a window on screen, without picture in picture, which Home does not close.
     * [visit] and the wait are those of [readApplicationWindows].
     */
    internal open fun readAppsOnScreen(
        visit: (packageName: String, root: AccessibilityNodeInfo) -> Unit = { _, _ -> }
    ): ApplicationWindowsFact = readApplicationWindows(
        service = this,
        onNonFatalError = { FeatureFailures.report(it as? Exception ?: Exception(it)) },
        includePictureInPicture = false,
        visit = visit
    )

    /**
     * Closes the picture in picture window of each app that [isBlocked] names, which Home leaves
     * playing. Returns at once and ends with the service. An app or device that refuses keeps its window.
     */
    fun closePictureInPicture(isBlocked: (packageName: String) -> Boolean) {
        protectionScope.launch(pictureInPictureLane) {
            containFeatureStep { closePictureInPictureNow { _, packageName -> isBlocked(packageName) } }
        }
    }

    /** As [closePictureInPicture], for the windows [windowIds] only and not the other ones of the same app. */
    open fun closePictureInPictureWindows(windowIds: Set<Int>) {
        if (windowIds.isEmpty()) return
        protectionScope.launch(pictureInPictureLane) {
            containFeatureStep { closePictureInPictureNow { windowId, _ -> windowId in windowIds } }
        }
    }

    /** An app keeps its window id when it goes into picture in picture. Not on the main thread. */
    open fun pictureInPictureWindowIds(): Set<Int> =
        windows.filter { it.isInPictureInPictureMode }.map { it.id }.toSet()

    private fun closePictureInPictureNow(isBlocked: (windowId: Int, packageName: String) -> Boolean) {
        for (window in windows) {
            if (!window.isInPictureInPictureMode) continue
            // Android brings the activity of a window forward before it sends an action there. For a
            // window that is already closing, that opens the app again in full screen.
            if (window.id == closedWindowId && SystemClock.uptimeMillis() - closedWindowAtMs < CLOSING_MS) continue
            val root = window.root ?: continue
            val packageName = root.packageName?.toString() ?: continue
            if (isBlocked(window.id, packageName) && root.performAction(AccessibilityNodeInfo.ACTION_DISMISS)) {
                closedWindowId = window.id
                closedWindowAtMs = SystemClock.uptimeMillis()
            }
        }
    }

    /** What [read] makes of the root of the window of [packageName] on screen, null without one. */
    internal fun <T> readWindowOf(packageName: String, read: (AccessibilityNodeInfo) -> T?): T? {
        var result: T? = null
        readAppsOnScreen { found, root -> if (found == packageName && result == null) result = read(root) }
        return result
    }

    fun isDelayOver( delay: Int): Boolean {
        val currentTime = SystemClock.uptimeMillis().toFloat()
        return currentTime - lastBackPressTimeStamp > delay
    }

    open fun pressHome() {
        performGlobalAction(GLOBAL_ACTION_HOME)
        lastBackPressTimeStamp = SystemClock.uptimeMillis()
    }

    open fun pressBack() {
            performGlobalAction(GLOBAL_ACTION_BACK)
            lastBackPressTimeStamp = SystemClock.uptimeMillis()

    }
}

/** The decision of [BaseBlockingService.hasLeft]. [frontPackage] decides only without any app window. */
internal fun hasLeftApp(
    packageName: String,
    screenOn: Boolean,
    appsOnScreen: () -> ApplicationWindowsFact,
    frontPackage: () -> String?
): Boolean {
    if (!screenOn) return true
    val onScreen = appsOnScreen()
    if (packageName in onScreen.packages || onScreen.unknownSlotCount > 0) return false
    // No app window at all, as on the lock screen.
    if (onScreen.packages.isEmpty()) return frontPackage().let { it != null && it != packageName }
    return true
}
