package neth.iecal.curbox.ui.activity

import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RadioGroup
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.swipeLeft
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.R
import neth.iecal.curbox.blockers.AppRuleBlocker
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleConditionProgress
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.ScreenWidth
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.GuardianContributorApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The contributor app icons of the guardian screen. The app lookup is replaced, so no test depends
 * on which apps the device has. The test answers for the service itself.
 */
@RunWith(AndroidJUnit4::class)
class GuardianApprovalContributorAppsTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val screenWidth = ScreenWidth()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val dataStore = DataStoreManager(context)
    private val ruleId = "contributor-apps-${UUID.randomUUID()}"
    private val confirmationRequests = LinkedBlockingQueue<Intent>()
    private val heldLookups = mutableListOf<CountDownLatch>()
    private lateinit var originalSettings: Settings

    private val fakeService = object : BroadcastReceiver() {
        override fun onReceive(received: Context?, intent: Intent?) {
            if (intent == null) return
            if (intent.action != GuardianApprovalActivity.INTENT_ACTION_OPENED) {
                confirmationRequests.offer(intent)
                return
            }
            context.sendBroadcast(
                Intent(GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED)
                    .setPackage(context.packageName)
                    .putExtra(
                        GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID,
                        intent.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
                    )
                    .putExtra(
                        GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE,
                        intent.getStringExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE)
                    )
                    .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, CONNECTION_ID)
            )
        }
    }

    @Before
    fun seedRuleAndService() {
        originalSettings = runBlocking { dataStore.settings.first() }
        assumeTrue(
            "This UI test requires an unset guardian PIN",
            !originalSettings.guardianAuthConfig.isConfigured
        )
        val delay = originalSettings.settingsChangeDelayConfig2
        assumeTrue(
            "The fixture can only be restored when app rule writes apply at once",
            delay.pendingChanges.isEmpty() && (!delay.isEnabled || delay.delayMinutes == 0) &&
                (!delay.requireTamperProtectionOff || !originalSettings.antiUninstallConfig2.isEnabled)
        )
        val groups = listOf(
            AppRuleAppGroup("$ruleId-math", "Math", MATH_APPS),
            AppRuleAppGroup("$ruleId-english", "English", listOf(ENGLISH_APP))
        )
        val rule = AppRule(
            id = ruleId,
            name = "Games",
            allowedMinutes = Long.MAX_VALUE / 60_000L,
            contributorGroupIds = groups.mapTo(linkedSetOf()) { it.id },
            usageConditionEnabled = true
        )
        val snapshot = originalSettings.appRuleSnapshot
        assertTrue(runBlocking {
            dataStore.updateAppRuleSnapshot(
                snapshot.copy(
                    appGroups = snapshot.appGroups + groups,
                    appRules = snapshot.appRules + rule
                ).normalized()
            )
        })
        ContextCompat.registerReceiver(
            context,
            fakeService,
            IntentFilter(GuardianApprovalActivity.INTENT_ACTION_OPENED).apply {
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY)
                addAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    @After
    fun restore() {
        heldLookups.forEach { it.countDown() }
        GuardianApprovalActivity.contributorAppLookupForTest = null
        if (!::originalSettings.isInitialized || originalSettings.guardianAuthConfig.isConfigured) return
        runCatching { context.unregisterReceiver(fakeService) }
        runBlocking {
            assertTrue(dataStore.writeAppRuleOverrideState("", originalSettings.appRuleOverrideState))
            assertTrue(dataStore.updateAppRuleSnapshot(originalSettings.appRuleSnapshot))
        }
    }

    @Test
    fun tappingAnIconNamedAfterItsAppOpensItAndClosesTheScreen() {
        useApps()
        val monitor = monitorOpenedApp()
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
                awaitIcons(scenario, MATH_APPS)

                tapIcon(scenario, MATH_APPS.first())

                val opened = monitor.waitForActivityWithTimeout(5_000L)
                assertNotNull("The tapped app did not open", opened)
                try {
                    await("the guardian screen to close") { scenario.state == Lifecycle.State.DESTROYED }
                } finally {
                    opened?.finish()
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test
    fun oneGroupShowsItsIconsWithoutABox() = withGroups(2) { scenario, _ ->
        scenario.onActivity { activity ->
            assertNull(boxOf(icons(activity).first()).background)
        }
    }

    @Test
    fun severalGroupsGetOneBoxEachInThreeColoursByTurns() = withGroups(1, 1, 1, 1) { scenario, _ ->
        scenario.onActivity { activity ->
            val boxes = icons(activity).map(::boxOf)
            assertEquals(4, boxes.distinct().size)
            val colours = boxes.map { (it.background as GradientDrawable).color!!.defaultColor }
            assertEquals(3, colours.take(3).distinct().size)
            assertEquals(colours[0], colours[3])
        }
    }

    @Test
    fun fourGroupsOfOneAppShareOneRow() = withGroups(1, 1, 1, 1) { scenario, _ ->
        scenario.onActivity { activity ->
            assertEquals(1, icons(activity).map { boxOf(it).top }.distinct().size)
        }
    }

    @Test
    fun groupsOfThreeAndTwoAppsTakeTwoRows() = withGroups(3, 2) { scenario, _ ->
        scenario.onActivity { activity ->
            val (three, two) = icons(activity).map(::boxOf).distinct()
            assertTrue("The second group is not below the first", two.top >= three.bottom)
            assertEquals(listOf(3), iconsPerRow(three.descendantIcons()))
            assertEquals(listOf(2), iconsPerRow(two.descendantIcons()))
        }
    }

    @Test
    fun aGroupOfSixAppsWrapsIntoFourAndTwoInsideItsBox() = withGroups(1, 6) { scenario, _ ->
        scenario.onActivity { activity ->
            val sixIcons = icons(activity).drop(1)
            val box = sixIcons.map(::boxOf).distinct().single()
            assertEquals(listOf(4, 2), iconsPerRow(sixIcons))
            // Four 48dp icons, three 8dp gaps and 4dp padding on each side.
            assertEquals(224f * activity.resources.displayMetrics.density, box.width.toFloat(), 4f)
        }
    }

    @Test
    fun aNarrowScreenScrollsOnlyTheIconsSidewaysToTheLastOne() {
        val monitor = monitorOpenedApp()
        try {
            withGroups(1, 1, 1, 1, widthDp = NARROW_SCREEN_DP) { scenario, apps ->
                val still = intArrayOf(
                    R.id.approval_message,
                    R.id.approval_choices,
                    R.id.approval_add_time,
                    R.id.approval_skip_rule
                )
                var before = emptyList<Point>()
                scenario.onActivity { activity ->
                    val area = activity.findViewById<View>(R.id.approval_contributor_apps)
                    area.requestRectangleOnScreen(Rect(0, 0, area.width, area.height), true)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    val last = icons(activity).last()
                    val visible = Rect()
                    assertTrue(
                        "The last icon already fits, so scrolling would prove nothing",
                        !last.getLocalVisibleRect(visible) || visible.width() < last.width
                    )
                    before = still.map { screenPosition(activity.findViewById(it)) }
                }

                onView(withId(R.id.approval_contributor_apps)).perform(swipeLeft())
                await("the icons to reach their end") {
                    var atEnd = false
                    scenario.onActivity {
                        atEnd = !it.findViewById<View>(R.id.approval_contributor_apps)
                            .canScrollHorizontally(1)
                    }
                    atEnd
                }

                scenario.onActivity { activity ->
                    assertEquals(before, still.map { screenPosition(activity.findViewById(it)) })
                }
                // Espresso clicks only a view that is on screen, unlike performClick.
                onView(withContentDescription(apps.last())).perform(click())
                val opened = monitor.waitForActivityWithTimeout(5_000L)
                assertNotNull("The last icon did not open its app", opened)
                opened?.finish()
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    /**
     * Opens the guardian screen on a screen [widthDp] wide, with one unmet contributor app group
     * for each entry of [appCounts] holding that many apps. Passes the apps in the shown order.
     */
    private fun withGroups(
        vararg appCounts: Int,
        widthDp: Int = WIDE_SCREEN_DP,
        check: (ActivityScenario<GuardianApprovalActivity>, List<String>) -> Unit
    ) = atScreenWidth(widthDp) {
        val groups = appCounts.mapIndexed { group, count ->
            AppRuleAppGroup("$ruleId-$group", "Group $group", (1..count).map { "group$group.$it" })
        }
        val snapshot = runBlocking { dataStore.settings.first() }.appRuleSnapshot
        assertTrue(runBlocking {
            dataStore.updateAppRuleSnapshot(
                snapshot.copy(
                    appGroups = snapshot.appGroups + groups,
                    appRules = snapshot.appRules.map { rule ->
                        if (rule.id != ruleId) return@map rule
                        rule.copy(contributorGroupIds = groups.mapTo(linkedSetOf()) { it.id })
                    }
                ).normalized()
            )
        })
        useApps()
        val conditions = groups.map { AppRuleConditionProgress(
                conditionId = it.id,
                conditionName = it.name,
                requiredMillis = 600_000L
            ) }
        val intent = AppRuleBlocker.createGuardianApprovalIntent(
            context = context,
            packageName = context.packageName,
            denials = listOf(
                AppRuleGuardianDenial(ruleId, "Games", conditionProgresses = conditions)
            )
        )
        ActivityScenario.launch<GuardianApprovalActivity>(intent).use { scenario ->
            val apps = groups.flatMap { it.selectedPackages }
            awaitLaidOutIcons(scenario, apps)
            scenario.onActivity {
                assertEquals(widthDp, it.resources.configuration.screenWidthDp)
            }
            check(scenario, apps)
        }
    }

    private fun atScreenWidth(widthDp: Int, block: () -> Unit) = screenWidth.during(widthDp, block)

    private fun awaitLaidOutIcons(
        scenario: ActivityScenario<GuardianApprovalActivity>,
        expected: List<String>
    ) {
        awaitIcons(scenario, expected)
        await("the icons to be laid out") {
            var laidOut = false
            scenario.onActivity { activity ->
                laidOut = icons(activity).all { it.isLaidOut && !it.isLayoutRequested }
            }
            laidOut
        }
    }

    /** The box of a group is the view that holds its icons. */
    private fun boxOf(icon: View) = icon.parent as ViewGroup

    /** For icons of one box, whose tops share that box's coordinates. */
    private fun iconsPerRow(icons: List<View>) = icons.groupBy { it.top }.map { it.value.size }

    private fun screenPosition(view: View) =
        IntArray(2).also(view::getLocationOnScreen).let { (x, y) -> Point(x, y) }

    @Test
    fun iconsHideWhileAnApprovalIsUnansweredAndFollowTheRemainingDenials() {
        useApps()
        ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
            awaitIcons(scenario, MATH_APPS)

            val checking = skipRule(scenario)
            assertEquals(emptyList<String>(), shownIcons(scenario))

            answer(checking, GuardianApprovalActivity.CONFIRMATION_STATUS_FAILED)
            await("the retry button") { isShown(scenario, R.id.approval_confirmation_retry) }
            assertEquals(emptyList<String>(), shownIcons(scenario))

            scenario.onActivity { it.findViewById<View>(R.id.approval_confirmation_retry).performClick() }
            answerRemaining(nextRequest(), "english")

            awaitIcons(scenario, listOf(ENGLISH_APP))
        }
    }

    @Test
    fun approvalWorksBeforeIconsAreReadyAndALateResultStaysHiddenWhileChecking() {
        val held = holdLookup()
        val looked = CountDownLatch(MATH_APPS.size)
        useApps(before = { held.await() }, after = { looked.countDown() })
        ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
            assertEquals(emptyList<String>(), shownIcons(scenario))
            val checking = skipRule(scenario)

            held.countDown()
            assertTrue(looked.await(5, TimeUnit.SECONDS))
            await("the hidden icons to be built") { iconCount(scenario) == MATH_APPS.size }
            assertEquals(emptyList<String>(), shownIcons(scenario))

            scenario.recreate()
            await("the recreated icons to be built") { iconCount(scenario) == MATH_APPS.size }
            assertEquals(emptyList<String>(), shownIcons(scenario))
            assertTrue(isShown(scenario, R.id.approval_confirmation_progress))

            // A recreated screen asks again with a new check id.
            var request = nextRequest()
            while (request.checkId() == checking.checkId()) request = nextRequest()
            answerRemaining(request, "english")
            awaitIcons(scenario, listOf(ENGLISH_APP))
        }
    }

    @Test
    fun theEarlierLookupOfAReplacedRequestNeverShows() {
        val held = holdLookup()
        val heldReturned = CountDownLatch(MATH_APPS.size)
        useApps(
            before = { if (it in MATH_APPS) held.await() },
            after = { if (it in MATH_APPS) heldReturned.countDown() }
        )
        ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
            context.startActivity(approvalIntent("english"))
            awaitIcons(scenario, listOf(ENGLISH_APP))

            held.countDown()
            assertTrue(heldReturned.await(5, TimeUnit.SECONDS))

            assertIconsStay(scenario, listOf(ENGLISH_APP))
        }
    }

    @Test
    fun theEarlierLookupOfTheSameRequestNeverShows() {
        val held = holdLookup()
        val heldReturned = CountDownLatch(MATH_APPS.size)
        useApps(
            before = { if (it in MATH_APPS) held.await() },
            after = { if (it in MATH_APPS) heldReturned.countDown() }
        )
        ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
            answerRemaining(skipRule(scenario), "english")
            awaitIcons(scenario, listOf(ENGLISH_APP))

            held.countDown()
            assertTrue(heldReturned.await(5, TimeUnit.SECONDS))

            assertIconsStay(scenario, listOf(ENGLISH_APP))
        }
    }

    @Test
    fun selectingAnotherDenyingRuleLeavesTheIconsAsTheyAre() {
        val otherRuleId = "$ruleId-other"
        val snapshot = runBlocking { dataStore.settings.first() }.appRuleSnapshot
        val otherRule = snapshot.appRules.single { it.id == ruleId }
            .copy(id = otherRuleId, contributorGroupIds = linkedSetOf("$ruleId-english"))
        assertTrue(runBlocking {
            dataStore.updateAppRuleSnapshot(
                snapshot.copy(appRules = snapshot.appRules + otherRule).normalized()
            )
        })
        useApps()
        val intent = AppRuleBlocker.createGuardianApprovalIntent(
            context = context,
            packageName = context.packageName,
            denials = denials("math") + denials("english").map { it.copy(ruleId = otherRuleId) }
        )
        ActivityScenario.launch<GuardianApprovalActivity>(intent).use { scenario ->
            awaitIcons(scenario, MATH_APPS + ENGLISH_APP)

            scenario.onActivity { activity ->
                val choices = activity.findViewById<RadioGroup>(R.id.approval_choices)
                val other = choices.getChildAt(1)
                other.performClick()
                assertEquals(other.id, choices.checkedRadioButtonId)
            }

            assertIconsStay(scenario, MATH_APPS + ENGLISH_APP)
        }
    }

    @Test
    fun tapsAreIgnoredWhileThePasswordIsAskedAndIconsStay() {
        assertTrue(runBlocking { dataStore.setGuardianPassword(PASSWORD) })
        useApps()
        val monitor = monitorOpenedApp()
        try {
            ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
                awaitIcons(scenario, MATH_APPS)
                chooseSkip(scenario)
                onView(withText(R.string.guardian_enter_password)).inRoot(isDialog())
                    .check { _, error -> error?.let { throw it } }

                tapIcon(scenario, MATH_APPS.first())

                assertNull(monitor.waitForActivityWithTimeout(1_000L))
                assertEquals(MATH_APPS, shownIcons(scenario))

                onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
                tapIcon(scenario, MATH_APPS.first())
                val opened = monitor.waitForActivityWithTimeout(5_000L)
                assertNotNull("The icon stayed dead after the password was cancelled", opened)
                opened?.finish()
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            // A password left behind would make every guardian screen test skip itself.
            assertTrue(runBlocking { dataStore.clearGuardianPassword(PASSWORD) })
        }
    }

    @Test
    fun aFailedLookupIsLoggedAndLeavesTheApprovalScreenUsable() {
        val failure = "contributor lookup failed $ruleId"
        GuardianApprovalActivity.contributorAppLookupForTest = { error(failure) }
        ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
            await("the nonfatal log") { failure in crashLog() }

            assertEquals(emptyList<String>(), shownIcons(scenario))
            skipRule(scenario)
        }
    }

    @Test
    fun aFailedLaunchIsLoggedAndLeavesTheApprovalScreenWithoutIcons() {
        val missing = "MissingActivity${UUID.randomUUID().toString().replace("-", "")}"
        useApps(launchIntent = Intent().setComponent(ComponentName(context.packageName, missing)))
        ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
            awaitIcons(scenario, MATH_APPS)

            tapIcon(scenario, MATH_APPS.first())

            await("the nonfatal log") { missing in crashLog() }
            assertEquals(emptyList<String>(), shownIcons(scenario))
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            skipRule(scenario)
        }
    }

    @Test
    fun sixIconsWrapIntoFourAndTwo() = atScreenWidth(WIDE_SCREEN_DP) {
        val sixApps = (1..6).map { "math.$it" }
        val snapshot = runBlocking { dataStore.settings.first() }.appRuleSnapshot
        assertTrue(runBlocking {
            dataStore.updateAppRuleSnapshot(
                snapshot.copy(
                    appGroups = snapshot.appGroups.map {
                        if (it.id == "$ruleId-math") it.copy(selectedPackages = sixApps) else it
                    }
                ).normalized()
            )
        })
        useApps()
        ActivityScenario.launch<GuardianApprovalActivity>(approvalIntent("math")).use { scenario ->
            awaitLaidOutIcons(scenario, sixApps)

            scenario.onActivity { activity ->
                assertEquals(WIDE_SCREEN_DP, activity.resources.configuration.screenWidthDp)
                assertEquals(listOf(4, 2), iconsPerRow(icons(activity)))
            }
        }
    }

    /** Every app gets its package name as its label. [before] and [after] run off the main thread. */
    private fun useApps(
        launchIntent: Intent = Intent(context, SelectAppsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        before: (String) -> Unit = {},
        after: (String) -> Unit = {}
    ) {
        GuardianApprovalActivity.contributorAppLookupForTest = { packageName ->
            before(packageName)
            GuardianContributorApp(launchIntent, packageName, ColorDrawable(Color.RED))
                .also { after(packageName) }
        }
    }

    private fun holdLookup() = CountDownLatch(1).also(heldLookups::add)

    /** Wait on the monitor itself: Instrumentation removes a monitor after its first wait. */
    private fun monitorOpenedApp(): Instrumentation.ActivityMonitor =
        instrumentation.addMonitor(SelectAppsActivity::class.java.name, null, false)

    private fun denials(group: String) = listOf(
        AppRuleGuardianDenial(
            ruleId = ruleId,
            ruleName = "Games",
            conditionProgresses = listOf(
                AppRuleConditionProgress(
                    conditionId = "$ruleId-$group",
                    conditionName = group,
                    requiredMillis = 600_000L
                )
            )
        )
    )

    private fun approvalIntent(group: String) = AppRuleBlocker.createGuardianApprovalIntent(
        context = context,
        packageName = context.packageName,
        denials = denials(group)
    )

    private fun chooseSkip(scenario: ActivityScenario<GuardianApprovalActivity>) {
        await("the skip button") { isShown(scenario, R.id.approval_skip_rule) }
        scenario.onActivity { it.findViewById<View>(R.id.approval_skip_rule).performClick() }
        onView(withText(R.string.guardian_skip_15_minutes)).inRoot(isDialog()).perform(click())
    }

    /** Approves a skip and returns the confirmation check that the screen then asks for. */
    private fun skipRule(scenario: ActivityScenario<GuardianApprovalActivity>): Intent {
        chooseSkip(scenario)
        return nextRequest()
    }

    private fun nextRequest(): Intent = confirmationRequests.poll(5, TimeUnit.SECONDS)
        ?: throw AssertionError("The screen did not ask for a confirmation check")

    private fun Intent.checkId() = getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID)

    private fun answer(request: Intent, status: String, extras: Intent.() -> Unit = {}) {
        context.sendBroadcast(
            Intent(GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT)
                .setPackage(context.packageName)
                .putExtras(request)
                .putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS, status)
                .apply(extras)
        )
    }

    private fun answerRemaining(request: Intent, group: String) =
        answer(request, GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING) {
            putExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_DENIALS, Gson().toJson(denials(group)))
        }

    private fun icons(activity: GuardianApprovalActivity): List<View> =
        activity.findViewById<View>(R.id.approval_contributor_apps).descendantIcons()

    private fun View.descendantIcons(): List<ImageView> = when (this) {
        is ImageView -> listOf(this)
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).descendantIcons() }
        else -> emptyList()
    }

    private fun iconCount(scenario: ActivityScenario<GuardianApprovalActivity>): Int {
        var count = 0
        scenario.onActivity { count = icons(it).size }
        return count
    }

    /** The names a screen reader reads for the icons the user can see. */
    private fun shownIcons(scenario: ActivityScenario<GuardianApprovalActivity>): List<String> {
        var shown = emptyList<String>()
        scenario.onActivity { activity ->
            val area = activity.findViewById<View>(R.id.approval_contributor_apps)
            if (area.visibility == View.VISIBLE) {
                shown = icons(activity).map { it.createAccessibilityNodeInfo().contentDescription.toString() }
            }
        }
        return shown
    }

    private fun awaitIcons(
        scenario: ActivityScenario<GuardianApprovalActivity>,
        expected: List<String>
    ) {
        await("icons $expected") { shownIcons(scenario) == expected }
    }

    /** A cancelled lookup gives no signal, so watch long enough for a late result to be posted. */
    private fun assertIconsStay(
        scenario: ActivityScenario<GuardianApprovalActivity>,
        expected: List<String>
    ) {
        val deadline = SystemClock.elapsedRealtime() + 500L
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            assertEquals(expected, shownIcons(scenario))
        }
    }

    private fun tapIcon(scenario: ActivityScenario<GuardianApprovalActivity>, name: String) {
        scenario.onActivity { activity ->
            assertTrue(icons(activity).single { it.contentDescription == name }.performClick())
        }
    }

    private fun isShown(scenario: ActivityScenario<GuardianApprovalActivity>, viewId: Int): Boolean {
        var shown = false
        scenario.onActivity { shown = it.findViewById<View>(viewId).visibility == View.VISIBLE }
        return shown
    }

    private fun crashLog(): String =
        File(context.filesDir, "crash_log.txt").takeIf(File::exists)?.readText().orEmpty()

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (!condition()) {
            assertTrue("Timed out waiting for $what", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50L)
        }
    }

    private companion object {
        const val WIDE_SCREEN_DP = 411
        const val NARROW_SCREEN_DP = 320
        const val CONNECTION_ID = "contributor-apps-test-connection"
        const val PASSWORD = "contributor-apps-test"
        val MATH_APPS = listOf("math.a", "math.b")
        const val ENGLISH_APP = "english.a"
    }
}
