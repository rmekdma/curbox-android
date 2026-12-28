package neth.iecal.curbox.ui.activity

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.R
import neth.iecal.curbox.databinding.ActivitySettingsUnreadableBinding
import neth.iecal.curbox.ui.fragments.installation.AccessibilityGuide
import neth.iecal.curbox.ui.fragments.installation.onboarding.OnboardingFragment
import neth.iecal.curbox.ui.fragments.main.focus.FocusFragment
import neth.iecal.curbox.ui.fragments.main.reducers.ReducersFragment
import neth.iecal.curbox.ui.fragments.main.reducers.analytics.IntentsLogFragment
import neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.grayscale.CreateGrayscaleGroupFragment
import neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.grayscale.GrayscaleFragment
import neth.iecal.curbox.ui.fragments.main.usage.AllAppsUsageFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.appRules.AppRuleGroupsFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.appRules.CreateAppRuleFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.appRules.CreateAppRuleGroupFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.autodnd.AutoDndFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.autodnd.CreateAutoDndGroupFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.reelBlocker.ReelBlockerFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.keywordBlocker.KeywordBlockerFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.keywordBlocker.CreateKeywordGroupFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.uiHider.UiHiderFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.uiHider.UiHiderEditorFragment
import neth.iecal.curbox.ui.fragments.main.reducers.advanced.AntiUninstallFragment
import neth.iecal.curbox.ui.fragments.main.reducers.advanced.ServiceProtectionFragment
import neth.iecal.curbox.ui.fragments.main.reducers.advanced.SettingsChangeDelayFragment
import neth.iecal.curbox.ui.fragments.main.reducers.advanced.GuardianAuthFragment
import androidx.core.view.isVisible
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.RenderEffect
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.widget.TextView
import android.widget.EditText
import android.text.InputType
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.GuardianAuthConfig
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.GuardianActivityGate
import neth.iecal.curbox.utils.GuardianOwnedDialog
import neth.iecal.curbox.utils.GuardianPendingAction
import neth.iecal.curbox.utils.GuardianRoutePolicy
import neth.iecal.curbox.utils.GuardianSessionRegistry
import java.io.IOException

private const val LEGACY_APP_BLOCKER_GROUPS_FRAGMENT_ID = "app_blocker_groups"
private const val LEGACY_CREATE_APP_GROUP_FRAGMENT_ID = "create_app_group"
private const val STATE_SETTINGS_UNREADABLE = "settings_unreadable"

/** Whether the guardian session still covers this screen. Always true without a password. */
fun Fragment.isGuardianSessionValid(): Boolean =
    (activity as? FragmentActivity)?.isGuardianSessionValid() == true

/**
 * Runs [action] for a result from a screen outside Curbox. If the session ended, it waits until the
 * guardian signs in again. It never runs if they do not, or if this fragment has no view by then.
 */
fun Fragment.runInGuardianSession(action: () -> Unit) {
    val host = activity as? FragmentActivity ?: return
    host.runInGuardianSession { if (isAdded && view != null) action() }
}

class FragmentActivity : AppCompatActivity() {
    private var selectedFragmentId: String = AllAppsUsageFragment.FRAGMENT_ID
    private var guardianDialogVisible = false
    private var initialGuardianGate = false
    private var internalNavigationOwner = false
    private var guardianAuthConfig = GuardianAuthConfig()
    private var guardianActivityGate: GuardianActivityGate? = null
    private var settingsUnreadable = false
    private val pendingGuardianAction = GuardianPendingAction()

    /** Whether the guardian session still covers this screen. Always true without a password. */
    fun isGuardianSessionValid(): Boolean =
        GuardianSessionRegistry.session.isAuthenticated(guardianAuthConfig.isConfigured)

    /** Runs [action] now in a valid session, or once after the guardian signs in again. */
    fun runInGuardianSession(action: () -> Unit) {
        // Fragments restored behind the first gate are about to be replaced.
        if (initialGuardianGate) return
        pendingGuardianAction.submit(isGuardianSessionValid(), action)
    }

    /** Attach a one-shot handoff to every explicit Curbox child launch from this host. */
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun startActivityForResult(
        intent: Intent,
        requestCode: Int,
        options: Bundle?
    ) {
        super.startActivityForResult(prepareInternalNavigationIntent(intent), requestCode, options)
    }

    override fun startActivity(intent: Intent) {
        super.startActivity(prepareInternalNavigationIntent(intent))
    }

    override fun startActivity(intent: Intent, options: Bundle?) {
        super.startActivity(prepareInternalNavigationIntent(intent), options)
    }

    private fun prepareInternalNavigationIntent(intent: Intent): Intent {
        val targetPackage = intent.component?.packageName ?: intent.`package`
        return if (targetPackage == packageName) {
            GuardianSessionRegistry.attachInternalNavigationToken(intent)
        } else {
            intent
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val sharedPreferences = getSharedPreferences("AppPreferences", android.content.Context.MODE_PRIVATE)
        val isFirstLaunchComplete = sharedPreferences.getBoolean("isFirstLaunchComplete", false)
        val selectedFragment = intent.getStringExtra("fragment") ?: if (!isFirstLaunchComplete) OnboardingFragment.FRAGMENT_ID else AllAppsUsageFragment.FRAGMENT_ID
        selectedFragmentId = selectedFragment

        if (selectedFragment == OnboardingFragment.FRAGMENT_ID) {
            setTheme(R.style.Theme_Curbox_Onboarding)
        }

        // Read before super.onCreate so fragments are never restored over an unreadable file.
        // State saved by the unreadable screen holds no fragments, so it is dropped as well.
        val config = runBlocking(Dispatchers.IO) { readGuardianConfig() }
        val restoredState = savedInstanceState?.takeUnless {
            config == null || it.getBoolean(STATE_SETTINGS_UNREADABLE)
        }
        super.onCreate(restoredState)
        internalNavigationOwner = GuardianSessionRegistry.onCurboxActivityStarted(
            intent.getStringExtra(GuardianSessionRegistry.EXTRA_INTERNAL_NAVIGATION_TOKEN)
        )

        // Screens for features this flavor does not ship stay unreachable even
        // through shortcuts or external intents.
        val strippedFromFlavor =
            (!neth.iecal.curbox.BuildConfig.SUPPORTS_UI_HIDER &&
                (selectedFragment == UiHiderFragment.FRAGMENT_ID || selectedFragment == UiHiderEditorFragment.FRAGMENT_ID)) ||
            (!neth.iecal.curbox.BuildConfig.SUPPORTS_ANTI_UNINSTALL &&
                selectedFragment == AntiUninstallFragment.FRAGMENT_ID)
        if (strippedFromFlavor) {
            finish()
            return
        }

        if (config == null) {
            showSettingsUnreadable()
            return
        }
        openContent(config, restoredState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SETTINGS_UNREADABLE, settingsUnreadable)
    }

    /** Null when the settings file cannot be read. That must never count as "no guardian". */
    private suspend fun readGuardianConfig(): GuardianAuthConfig? = try {
        DataStoreManager(applicationContext).settings.first().guardianAuthConfig
    } catch (error: IOException) {
        CrashLogger(applicationContext).logNonFatalError(error)
        null
    }

    private fun showSettingsUnreadable() {
        settingsUnreadable = true
        initialGuardianGate = false
        guardianActivityGate = null
        val openFragments = supportFragmentManager.fragments
        if (openFragments.isNotEmpty()) {
            supportFragmentManager.beginTransaction()
                .apply { openFragments.forEach(::remove) }
                .commitNowAllowingStateLoss()
        }
        enableEdgeToEdge()
        val screen = ActivitySettingsUnreadableBinding.inflate(layoutInflater)
        setContentView(screen.root)
        ViewCompat.setOnApplyWindowInsetsListener(screen.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        screen.settingsUnreadableRetry.setOnClickListener { retryReadingSettings() }
    }

    private fun retryReadingSettings() {
        lifecycleScope.launch {
            val config = readGuardianConfig()
            if (!settingsUnreadable) return@launch
            if (config == null) {
                android.widget.Toast.makeText(
                    this@FragmentActivity,
                    R.string.settings_unreadable_title,
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            settingsUnreadable = false
            openContent(config, null)
            // No onResume or focus change follows, so ask for access here.
            requestGuardianAccessIfNeeded()
        }
    }

    private fun openContent(config: GuardianAuthConfig, savedInstanceState: Bundle?) {
        guardianAuthConfig = config
        if (GuardianRoutePolicy.requiresGate(
                guardianConfigured = guardianAuthConfig.isConfigured,
                route = if (selectedFragmentId == OnboardingFragment.FRAGMENT_ID) {
                    GuardianRoutePolicy.Route.ONBOARDING
                } else {
                    GuardianRoutePolicy.Route.MANAGED
                }
            ) &&
            !GuardianSessionRegistry.session.isAuthenticated(hasPassword = true)
        ) {
            initialGuardianGate = true
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            enableEdgeToEdge()
            setContentView(R.layout.activity_guardian_gate)
            requestGuardianAccessIfNeeded()
            return
        }

        initActivityContent(savedInstanceState)
    }

    private fun initActivityContent(savedInstanceState: Bundle?) {
        initialGuardianGate = false
        enableEdgeToEdge()
        setContentView(R.layout.activity_fragment)
        guardianActivityGate = GuardianActivityGate(
            window,
            findViewById(R.id.guardian_content_gate)
        )
        if (selectedFragmentId == OnboardingFragment.FRAGMENT_ID) {
            revealGuardianContent()
        } else if (GuardianSessionRegistry.session.isAuthenticated(hasPassword = true)) {
            revealGuardianContent()
        } else {
            obscureGuardianContent()
        }

        maybeShowTermsConsent()
        maybeShowWhatsNew()

        val bottomNav = findViewById<com.google.android.material.bottomnavigation.BottomNavigationView>(R.id.bottom_nav)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())

            // If bottom navigation is visible, it handles the bottom system bar inset itself.
            // We only apply the bottom padding from system bars if the bottom nav is hidden.
            val bottomPadding = if (bottomNav.isVisible) {
                ime.bottom // Only pad for keyboard if nav is visible
            } else {
                maxOf(systemBars.bottom, ime.bottom)
            }

            v.setPadding(systemBars.left, systemBars.top, systemBars.right, bottomPadding)
            insets
        }

        val pluginDestinations = neth.iecal.curbox.plugins.PluginRuntime(applicationContext).destinations()
        val pluginRoutes = pluginDestinations.map { it.route }.toSet()
        when (selectedFragmentId) {
            in pluginRoutes,
            OnboardingFragment.FRAGMENT_ID,
            AccessibilityGuide.FRAGMENT_ID,
            LEGACY_APP_BLOCKER_GROUPS_FRAGMENT_ID,
            LEGACY_CREATE_APP_GROUP_FRAGMENT_ID,
            AppRuleGroupsFragment.FRAGMENT_ID,
            CreateAppRuleGroupFragment.FRAGMENT_ID,
            CreateAppRuleFragment.FRAGMENT_ID,
            ReelBlockerFragment.FRAGMENT_ID,
            AutoDndFragment.FRAGMENT_ID,
            CreateAutoDndGroupFragment.FRAGMENT_ID,
            neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.reel_counter.ReelCounterFragment.FRAGMENT_ID,
            GrayscaleFragment.FRAGMENT_ID,
            CreateGrayscaleGroupFragment.FRAGMENT_ID,
                UiHiderFragment.FRAGMENT_ID,
                UiHiderEditorFragment.FRAGMENT_ID,
                IntentsLogFragment.FRAGMENT_ID,
            neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.mindful_messages.MindfulMessagesFragment.FRAGMENT_ID,
            KeywordBlockerFragment.FRAGMENT_ID,
            neth.iecal.curbox.ui.fragments.main.reducers.api.ApiFragment.FRAGMENT_ID,
            neth.iecal.curbox.ui.fragments.main.reducers.sync.SyncFragment.FRAGMENT_ID,
            AntiUninstallFragment.FRAGMENT_ID,
            ServiceProtectionFragment.FRAGMENT_ID,
            SettingsChangeDelayFragment.FRAGMENT_ID,
            GuardianAuthFragment.FRAGMENT_ID,
            CreateKeywordGroupFragment.FRAGMENT_ID -> {
                // Hide bottom nav for these standalone fragments
                bottomNav.visibility = android.view.View.GONE

                // This screen waits for the device admin prompt, so its restored copy must stay to
                // get the answer. The editors do not save their whole form, so they start over.
                if (savedInstanceState != null &&
                    supportFragmentManager.findFragmentById(R.id.fragment_holder) is AntiUninstallFragment
                ) return

                val fragment = when (selectedFragmentId) {
                    in pluginRoutes -> pluginDestinations.first { it.route == selectedFragmentId }.fragment()
                    OnboardingFragment.FRAGMENT_ID -> OnboardingFragment()
                    // Keep old deep links resolvable, but never recreate the coupled editor.
                    LEGACY_APP_BLOCKER_GROUPS_FRAGMENT_ID -> AppRuleGroupsFragment()
                    LEGACY_CREATE_APP_GROUP_FRAGMENT_ID -> CreateAppRuleGroupFragment()
                    AppRuleGroupsFragment.FRAGMENT_ID -> AppRuleGroupsFragment()
                    CreateAppRuleGroupFragment.FRAGMENT_ID -> CreateAppRuleGroupFragment()
                    CreateAppRuleFragment.FRAGMENT_ID -> CreateAppRuleFragment()
                    ReelBlockerFragment.FRAGMENT_ID -> ReelBlockerFragment()
                    KeywordBlockerFragment.FRAGMENT_ID -> KeywordBlockerFragment()
                    CreateKeywordGroupFragment.FRAGMENT_ID -> CreateKeywordGroupFragment()
                    UiHiderFragment.FRAGMENT_ID -> UiHiderFragment()
                    UiHiderEditorFragment.FRAGMENT_ID -> UiHiderEditorFragment()
                    AutoDndFragment.FRAGMENT_ID -> AutoDndFragment()
                    CreateAutoDndGroupFragment.FRAGMENT_ID -> CreateAutoDndGroupFragment()
                    neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.reel_counter.ReelCounterFragment.FRAGMENT_ID -> neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.reel_counter.ReelCounterFragment()
                    GrayscaleFragment.FRAGMENT_ID -> GrayscaleFragment()
                    CreateGrayscaleGroupFragment.FRAGMENT_ID -> CreateGrayscaleGroupFragment()
                    neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.mindful_messages.MindfulMessagesFragment.FRAGMENT_ID -> neth.iecal.curbox.ui.fragments.main.reducers.anti_stimulants.mindful_messages.MindfulMessagesFragment()
                    IntentsLogFragment.FRAGMENT_ID -> IntentsLogFragment()
                    neth.iecal.curbox.ui.fragments.main.reducers.api.ApiFragment.FRAGMENT_ID -> neth.iecal.curbox.ui.fragments.main.reducers.api.ApiFragment()
                    neth.iecal.curbox.ui.fragments.main.reducers.sync.SyncFragment.FRAGMENT_ID -> neth.iecal.curbox.ui.fragments.main.reducers.sync.SyncFragment()
                    AntiUninstallFragment.FRAGMENT_ID -> AntiUninstallFragment()
                    ServiceProtectionFragment.FRAGMENT_ID -> ServiceProtectionFragment()
                    SettingsChangeDelayFragment.FRAGMENT_ID -> SettingsChangeDelayFragment()
                    GuardianAuthFragment.FRAGMENT_ID -> GuardianAuthFragment()
                    else -> AccessibilityGuide()
                }
                fragment.arguments = intent.extras

                supportFragmentManager.beginTransaction()
                    .replace(R.id.fragment_holder, fragment)
                    .commit()
            }
            else -> {
                // Show bottom nav for main fragments
                bottomNav.visibility = android.view.View.VISIBLE

                // The last tab is "Info" on F-Droid. The Play Store build also
                // hosts account and sync here, so it reads "Settings" instead.
                if (!neth.iecal.curbox.BuildConfig.FDROID_VARIANT) {
                    bottomNav.menu.findItem(R.id.nav_info)?.apply {
                        title = getString(R.string.settings)
                        setIcon(R.drawable.baseline_settings_24)
                    }
                }

                neth.iecal.curbox.utils.DonationPrompt.maybeShow(this)

                if (savedInstanceState == null) {
                    bottomNav.selectedItemId = R.id.nav_usage
                    showTab(R.id.nav_usage, commitNow = true)
                }

                bottomNav.setOnItemSelectedListener { item ->
                    if (item.itemId == bottomNav.selectedItemId) return@setOnItemSelectedListener false

                    switchTab(item.itemId)
                    true
                }
            }
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        data?.getStringExtra(GuardianSessionRegistry.EXTRA_INTERNAL_RETURN_TOKEN)?.let {
            GuardianSessionRegistry.consumeInternalReturnToken(it)
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isFinishing && !isDestroyed) {
            requestGuardianAccessIfNeeded()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        GuardianSessionRegistry.markExternalSystemScreen()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            GuardianSessionRegistry.onCurboxActivityStopped(
                isInternalActivity = internalNavigationOwner,
                isFinishing = isFinishing
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (settingsUnreadable) return
        if (GuardianSessionRegistry.session.isAuthenticated(hasPassword = true)) {
            revealGuardianContent()
        } else {
            obscureGuardianContent(invalidateAccess = false)
            requestGuardianAccessIfNeeded()
        }
    }

    private fun requestGuardianAccessIfNeeded() {
        if (settingsUnreadable || guardianDialogVisible || isFinishing || isDestroyed) return
        guardianDialogVisible = true
        lifecycleScope.launch {
            val config = readGuardianConfig()
            if (config == null) {
                guardianDialogVisible = false
                showSettingsUnreadable()
                return@launch
            }
            guardianAuthConfig = config
            if (!config.isConfigured) {
                guardianDialogVisible = false
                revealGuardianContent()
                return@launch
            }
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            if (GuardianSessionRegistry.session.isAuthenticated(true)) {
                guardianDialogVisible = false
                if (initialGuardianGate) {
                    initActivityContent(null)
                } else {
                    revealGuardianContent()
                }
                return@launch
            }
            val input = EditText(this@FragmentActivity).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                hint = getString(R.string.guardian_password_hint)
            }
            val dialog = MaterialAlertDialogBuilder(this@FragmentActivity)
                .setTitle(R.string.guardian_auth_title)
                .setMessage(R.string.guardian_auth_message)
                .setView(input)
                .setCancelable(false)
                .setPositiveButton(R.string.common_continue) { _, _ ->
                    lifecycleScope.launch {
                        val valid = GuardianSessionRegistry.session.authenticate(
                            input.text?.toString().orEmpty(),
                            config
                        )
                        guardianDialogVisible = false
                        if (!valid) {
                            obscureGuardianContent(invalidateAccess = true)
                            android.widget.Toast.makeText(
                                this@FragmentActivity,
                                R.string.guardian_wrong_password,
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                            finish()
                        } else if (initialGuardianGate) {
                            initActivityContent(null)
                        } else {
                            revealGuardianContent()
                        }
                    }
                }
                .setNegativeButton(R.string.cancel) { _, _ ->
                    guardianDialogVisible = false
                    obscureGuardianContent(invalidateAccess = true)
                    finish()
                }
                .create()
            GuardianOwnedDialog.show(dialog)
        }
    }

    private fun obscureGuardianContent(invalidateAccess: Boolean = false) {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        guardianActivityGate?.obscure(invalidateAccess)
            ?: findViewById<android.view.View>(R.id.guardian_content_gate)?.apply {
                visibility = android.view.View.VISIBLE
                isEnabled = true
            }
    }

    private fun revealGuardianContent() {
        val config = guardianAuthConfig
        val gate = guardianActivityGate
        if (gate == null) {
            findViewById<android.view.View>(R.id.guardian_content_gate)?.apply {
                visibility = android.view.View.GONE
                isEnabled = false
            }
            return
        }
        val revealed = gate.revealIfAuthorized(
            hasPassword = config.isConfigured,
            sessionAuthenticated = isGuardianSessionValid()
        )
        if (revealed) pendingGuardianAction.onContentRevealed()
    }

    private fun maybeShowTermsConsent() {
        val prefs = getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
        if (prefs.getBoolean("hasAcceptedTerms", false)) return

        val view = layoutInflater.inflate(R.layout.dialog_terms_consent, null)
        view.findViewById<TextView>(R.id.terms_link).setOnClickListener {
            openUrl(getString(R.string.terms_url))
        }
        view.findViewById<TextView>(R.id.privacy_link).setOnClickListener {
            openUrl(getString(R.string.privacy_url))
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(view)
            .setCancelable(false)
            .setPositiveButton(R.string.terms_consent_agree) { _, _ ->
                prefs.edit().putBoolean("hasAcceptedTerms", true).apply()
            }
            .setNegativeButton(R.string.terms_consent_exit) { _, _ ->
                finishAffinity()
            }
            .create()
        GuardianOwnedDialog.show(dialog)
    }

    // The changelog shown here is the same file fastlane ships to the stores,
    // copied into assets/changelogs/<versionCode>.txt at build time.
    private fun maybeShowWhatsNew() {
        val prefs = getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)

        // A user who has not agreed to the terms yet is looking at that dialog.
        // Leave the version unrecorded so the changelog shows on the next launch.
        if (!prefs.getBoolean("hasAcceptedTerms", false)) return

        val currentVersion = neth.iecal.curbox.BuildConfig.VERSION_CODE
        if (prefs.getInt("lastSeenVersionCode", 0) == currentVersion) return
        prefs.edit().putInt("lastSeenVersionCode", currentVersion).apply()

        // Someone still in onboarding just installed the app, so nothing is new to them.
        if (!prefs.getBoolean("isFirstLaunchComplete", false)) return

        val changelog = try {
            assets.open("changelogs/$currentVersion.txt").bufferedReader().use { it.readText() }.trim()
        } catch (e: Exception) {
            return
        }
        if (changelog.isEmpty()) return

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.whats_new_title)
            .setMessage(changelog)
            .setPositiveButton(R.string.whats_new_dismiss, null)
            .create()
        GuardianOwnedDialog.show(dialog)
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // Tags used to keep each bottom nav tab's fragment (and its ViewModel/cached
    // data) alive across switches, instead of recreating it every time. Recreating
    // used to force a full reload (and its loading flash) on every tab revisit.
    private val tabTags = mapOf(
        R.id.nav_usage to "tab_usage",
        R.id.nav_focus to "tab_focus",
        R.id.nav_reducers to "tab_reducers",
        R.id.nav_info to "tab_info",
    )

    private fun createTabFragment(itemId: Int): Fragment = when (itemId) {
        R.id.nav_usage -> AllAppsUsageFragment()
        R.id.nav_focus -> FocusFragment()
        R.id.nav_reducers -> ReducersFragment()
        R.id.nav_info -> neth.iecal.curbox.ui.fragments.main.InfoFragment()
        else -> AllAppsUsageFragment()
    }

    private fun showTab(itemId: Int, commitNow: Boolean = false) {
        val tag = tabTags[itemId] ?: return
        val fm = supportFragmentManager

        fm.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)

        val transaction = fm.beginTransaction()

        for ((id, otherTag) in tabTags) {
            if (id != itemId) {
                fm.findFragmentByTag(otherTag)?.let { transaction.hide(it) }
            }
        }

        val target = fm.findFragmentByTag(tag)
        if (target == null) {
            transaction.add(R.id.fragment_holder, createTabFragment(itemId), tag)
        } else {
            transaction.show(target)
        }

        if (commitNow) transaction.commitNow() else transaction.commit()
    }

    private fun switchTab(itemId: Int) {
        val container = findViewById<android.view.View>(R.id.fragment_holder)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val animator = ValueAnimator.ofFloat(0f, 1f)
            animator.duration = 500 // Slightly longer for a more "premium" feel

            var fragmentSwapped = false

            animator.addUpdateListener { animation ->
                val fraction = animation.animatedFraction

                // Animate blur: 0 -> 40 -> 0
                val blurRadius = if (fraction < 0.5f) fraction * 2 * 40f else (1f - fraction) * 2 * 40f

                // Animate alpha: 1.0 -> 0.0 -> 1.0 (Full dip to 0 to hide the swap)
                val alphaValue = if (fraction < 0.5f) 1f - (fraction * 2f) else (fraction - 0.5f) * 2f

                container.alpha = alphaValue

                if (blurRadius > 0.1f) {
                    container.setRenderEffect(
                        RenderEffect.createBlurEffect(
                            blurRadius, blurRadius, Shader.TileMode.CLAMP
                        )
                    )
                } else {
                    container.setRenderEffect(null)
                }

                if (fraction >= 0.5f && !fragmentSwapped) {
                    fragmentSwapped = true
                    // Remove the built-in fade animation here to avoid conflict with our manual alpha animation
                    showTab(itemId, commitNow = true)
                }
            }
            animator.start()
        } else {
            showTab(itemId)
        }
    }
}


