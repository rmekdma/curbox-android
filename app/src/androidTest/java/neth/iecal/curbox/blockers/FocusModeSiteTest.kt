package neth.iecal.curbox.blockers

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.FocusBlockMode
import neth.iecal.curbox.data.models.ManualFocusGroup
import neth.iecal.curbox.services.AppBlockerService
import neth.iecal.curbox.testing.FakeBrowserWindow
import neth.iecal.curbox.testing.FakeBrowserWindow.Companion.BRAVE
import neth.iecal.curbox.testing.FakeBrowserWindow.Companion.CHROME
import neth.iecal.curbox.trackers.WebsiteUsageTracker
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Focus mode must close a blocked site also when the browser is beside the app in use, and must not
 * press Back there, because Back goes to the app in use.
 *
 * The test adds a focus group of its own that blocks one made up site and no app, makes it the running
 * one, and puts those two settings back. No browser is opened, and Back and Home are only recorded.
 */
@RunWith(AndroidJUnit4::class)
class FocusModeSiteTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())

    @Test
    fun aBlockedSiteInTheFocusedBrowserIsLeftWithBack() =
        assertEquals(listOf("back"), pressesFor(focusedPackage = BROWSER, "$BLOCKED_SITE/page"))

    @Test
    fun aBlockedSiteBesideTheFocusedAppIsClosedWithHome() =
        assertEquals(listOf("home"), pressesFor(focusedPackage = OTHER_APP, "$BLOCKED_SITE/page"))

    /** The blocked site after it shows that the session was on, so one press means the allowed site got none. */
    @Test
    fun anAllowedSiteBesideTheFocusedAppStaysOpen() = assertEquals(
        listOf("allowed.invalid/page: ", "$BLOCKED_SITE/page: home"),
        pressesAfterEach(focusedPackage = OTHER_APP, "allowed.invalid/page", "$BLOCKED_SITE/page")
    )

    /** Neither Back nor Home closes picture in picture, so the window itself must be closed. */
    @Test
    fun startingFocusModeClosesABlockedSiteInPictureInPictureOnly() {
        pressesAfterEach(
            focusedPackage = OTHER_APP,
            sitesInPictureInPicture = mapOf(7 to "$BLOCKED_SITE/page", 8 to "allowed.invalid/page")
        ) { service, _ ->
            assertEquals("closed windows", setOf(7), service.closedWindows.flatten().toSet())
            assertEquals("presses", emptyList<String>(), service.presses.toList())
        }
    }

    /** Back would reach the focused browser, so only Home closes the page beside it. */
    @Test
    fun aBlockedSiteBesideAnotherBrowserIsClosedWithHome() = assertEquals(
        listOf("home"),
        pressesForChangeBeside(
            focused = FakeBrowserWindow(1, CHROME, "allowed.invalid/page"),
            beside = FakeBrowserWindow(2, BRAVE, "$BLOCKED_SITE/page")
        )
    )

    @Test
    fun aBlockedSiteInTheOtherWindowOfTheFocusedBrowserIsClosedWithHome() = assertEquals(
        listOf("home"),
        pressesForChangeBeside(
            focused = FakeBrowserWindow(1, CHROME, "allowed.invalid/page"),
            beside = FakeBrowserWindow(2, CHROME, "$BLOCKED_SITE/page")
        )
    )

    /** A page that stays still sends no event, so starting the session must read it. */
    @Test
    fun startingFocusModeClosesABlockedSiteBesideAnotherBrowser() {
        val windows = listOf(
            FakeBrowserWindow(1, CHROME, "allowed.invalid/page"),
            FakeBrowserWindow(2, BRAVE, "$BLOCKED_SITE/page")
        )
        pressesAfterEach(CHROME, windows = windows) { service, _ ->
            assertEquals("presses", listOf("home"), service.presses.distinct())
        }
    }

    /** What focus mode presses when the page in [beside] changes in a split screen. */
    private fun pressesForChangeBeside(focused: FakeBrowserWindow, beside: FakeBrowserWindow): List<String> {
        lateinit var presses: List<String>
        // The session started with the page still allowed, so only the change can close it.
        val before = listOf(focused, FakeBrowserWindow(beside.id, beside.packageName, "allowed.invalid"))
        pressesAfterEach(focused.packageName, windows = before) { service, _ ->
            service.browserWindows = listOf(focused, beside)
            beside.sendChange(service.tracker)
            instrumentation.waitForIdleSync()
            presses = service.presses.toList()
        }
        return presses
    }

    private fun pressesFor(focusedPackage: String, site: String): List<String> =
        pressesAfterEach(focusedPackage, site).map { it.substringAfter(": ") }

    /** For each of [sites], shown one after the other, the site and what focus mode pressed for it. */
    private fun pressesAfterEach(
        focusedPackage: String,
        vararg sites: String,
        sitesInPictureInPicture: Map<Int, String> = emptyMap(),
        windows: List<FakeBrowserWindow> = emptyList(),
        afterStart: (RecordingService, FocusModeBlocker) -> Unit = { _, _ -> }
    ): List<String> {
        val before = runBlocking { store.data.first() }
        val group = ManualFocusGroup(
            groupId = UUID.randomUUID().toString(),
            groupName = "focus site test",
            blockMode = FocusBlockMode.BLOCK_SELECTED,
            keywords = hashSetOf(BLOCKED_SITE)
        )
        lateinit var service: RecordingService
        lateinit var blocker: FocusModeBlocker
        try {
            runBlocking {
                store.updateData {
                    it.copy(
                        manualFocusGroups = it.manualFocusGroups + group,
                        activeManualFocusGroupId = group.groupId to System.currentTimeMillis() + FOCUS_MS
                    )
                }
            }
            instrumentation.runOnMainSync {
                service = RecordingService(focusedPackage, windows).apply { attach(context) }
                blocker = FocusModeBlocker()
                service.tracker.setup(service, onWebsiteSeen = { _, site, hasFocus -> blocker.onWebsiteSeen(site, hasFocus) })
                blocker.setupFocusMode(service, service.tracker::rereadWebsiteOnScreen) { sitesInPictureInPicture }
                blocker.setupReceivers()
            }
            try {
                SystemClock.sleep(SETTINGS_READ_MS)
                afterStart(service, blocker)
                return sites.map { site ->
                    service.presses.clear()
                    blocker.onWebsiteSeen(site, hasFocus = focusedPackage == BROWSER)
                    instrumentation.waitForIdleSync()
                    "$site: ${service.presses.joinToString()}"
                }
            } finally {
                instrumentation.runOnMainSync {
                    blocker.removeReceivers()
                    service.tracker.onDestroy()
                }
            }
        } finally {
            runBlocking {
                store.updateData {
                    it.copy(
                        manualFocusGroups = it.manualFocusGroups.filterNot { other -> other.groupId == group.groupId },
                        activeManualFocusGroupId = before.activeManualFocusGroupId
                    )
                }
            }
        }
    }

    /** A service that is not connected, with [focusedPackage] in front, in the first of [browserWindows] if any. */
    private class RecordingService(
        private val focusedPackage: String,
        @Volatile var browserWindows: List<FakeBrowserWindow>
    ) : AppBlockerService() {
        val tracker = WebsiteUsageTracker()
        val presses = CopyOnWriteArrayList<String>()
        val closedWindows = CopyOnWriteArrayList<Set<Int>>()

        fun attach(context: Context) = attachBaseContext(context)

        override fun closePictureInPictureWindows(windowIds: Set<Int>) {
            closedWindows += windowIds
        }

        override fun pressBack() {
            presses += "back"
        }

        override fun pressHome() {
            presses += "home"
        }

        override fun syncDndState() = Unit

        override fun getWindows() = mutableListOf<AccessibilityWindowInfo>()

        override fun readAppsOnScreen(visit: (packageName: String, root: AccessibilityNodeInfo) -> Unit) =
            FakeBrowserWindow.read(browserWindows, visit)

        @Suppress("DEPRECATION")
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? =
            browserWindows.firstOrNull()?.root() ?: AccessibilityNodeInfo.obtain().apply { packageName = focusedPackage }
    }

    private companion object {
        const val BROWSER = "neth.iecal.curbox.focussite.browser"
        const val OTHER_APP = "neth.iecal.curbox.focussite.calculator"
        const val BLOCKED_SITE = "blocked.invalid"
        const val FOCUS_MS = 60_000L
        const val SETTINGS_READ_MS = 2_000L
    }
}
