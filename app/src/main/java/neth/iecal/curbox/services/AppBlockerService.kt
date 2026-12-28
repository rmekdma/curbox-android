package neth.iecal.curbox.services

import android.annotation.SuppressLint
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.R
import neth.iecal.curbox.anti_stimulants.AutoDnd
import neth.iecal.curbox.anti_stimulants.GrayScaleFilter
import neth.iecal.curbox.anti_stimulants.MindfulMessage
import neth.iecal.curbox.blockers.AntiUninstallBlocker
import neth.iecal.curbox.blockers.AppRuleBlocker
import neth.iecal.curbox.blockers.FocusModeBlocker
import neth.iecal.curbox.blockers.KeywordBlocker
import neth.iecal.curbox.blockers.ReelBlocker
import neth.iecal.curbox.blockers.ReelScriptRunner
import neth.iecal.curbox.blockers.uihider.NodePicker
import neth.iecal.curbox.blockers.uihider.UiHider
import neth.iecal.curbox.trackers.AppUsageTracker
import neth.iecal.curbox.trackers.ReelsCountTracker
import neth.iecal.curbox.trackers.ReelUsageTracker
import neth.iecal.curbox.trackers.WebsiteObservation
import neth.iecal.curbox.trackers.WebsiteUsageTracker
import neth.iecal.curbox.ui.overlay.ReelsOverlayManager

@Suppress("DEPRECATION")
open class AppBlockerService : BaseBlockingService() {

    private val focusModeBlocker = FocusModeBlocker()
    private val autoDnd = AutoDnd()
    private val reelBlocker = ReelBlocker()
    private val reelScriptRunner = ReelScriptRunner()
    private var keywordBlocker = KeywordBlocker()
    private val uiHider = UiHider()
    private val nodePicker = NodePicker()
    private val antiUninstallBlocker = AntiUninstallBlocker()

    private val frontApp = FrontApp(this)
    private var grayScaleFilter = GrayScaleFilter()

    // Usage tracking, which used to live in its own accessibility service, now
    // runs here so the user only has to grant one service.
    private val reelsOverlayManager by lazy { ReelsOverlayManager(this) }
    private val reelsCountTracker = ReelsCountTracker()
    private val reelUsageTracker = ReelUsageTracker()
    private val mindfulMessage = MindfulMessage()
    private val websiteUsageTracker = WebsiteUsageTracker()
    private val appUsageTracker = AppUsageTracker()
    private val appRuleBlocker = AppRuleBlocker()
    private var appUsageTrackerReady = false
    // Whether setup began. The blocker may still be waiting for its first settings, and its
    // cleanup must run then too.
    private var appRuleBlockerSetupStarted = false

    // Features whose setup or receiver registration failed. Their event handlers are skipped.
    @Volatile
    private var failedFeatures: Set<String> = emptySet()

    private var pluginHost: neth.iecal.curbox.plugins.PluginServiceHost? = null
    private var pluginJob: kotlinx.coroutines.Job? = null

    private val serviceScope = featureScope(Dispatchers.Default)

    private val eventChannel = Channel<AccessibilityEvent>(Channel.CONFLATED) { droppedEvent ->
        droppedEvent.recycle()
    }
    private val websiteObservationChannel = Channel<WebsiteObservation?>(Channel.CONFLATED)

    /** Apart from [websiteObservationChannel], where a site beside would replace the one being timed. */
    private val websiteBesideChannel =
        Channel<Pair<String, String>>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private lateinit var crashLogger: CrashLogger

    // Two features can sync at once. The one that read last must also be the one that applies last.
    @Synchronized
    open fun syncDndState() {
        val autoDndActive = autoDnd.isDndRequested()
        val manualFocusDndActive = focusModeBlocker.isDndRequested()
        neth.iecal.curbox.utils.DndHelper.applyDndState(this, autoDndActive || manualFocusDndActive)
    }

    override fun onCreate() {
        super.onCreate()
        crashLogger = CrashLogger(this)
        FeatureFailures.install(crashLogger::logNonFatalError)
        try {
            rikka.shizuku.ShizukuProvider.requestBinderForNonProviderProcess(this)
        } catch (e: Exception) {
            Log.e("Shizuku", "Failed to bind Shizuku in non-provider process", e)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        super.onAccessibilityEvent(event)
        try { pluginHost?.event(event.eventType) } catch (t: Throwable) { crashLogger.logNonFatalError(Exception(t)) }

        try {
            if (BuildConfig.SUPPORTS_ANTI_UNINSTALL && isReady(Feature.ANTI_UNINSTALL)) {
                antiUninstallBlocker.doAntiUninstallCheck(event)
            }
        } catch (t: Throwable) {
            Log.e("Anti uninstall error", t.toString())
            crashLogger.logNonFatalError(Exception(t))
        }

        try {
            frontApp.onSignal(event)
        } catch (t: Throwable) {
            Log.e("Front app error", t.toString())
            crashLogger.logNonFatalError(Exception(t))
        }

        try {
            if (isReady(Feature.FOCUS_MODE)) focusModeBlocker.doFocusModeCheck(event)
        } catch (t: Throwable) {
            Log.e("Focus mode error", t.toString())
            crashLogger.logNonFatalError(Exception(t))
        }

        try {
            // The app-rule worker owns the serialized session flush and decision path. Keep the
            // legacy tracker fallback only when that worker could not be started.
            if (appUsageTrackerReady && !appRuleBlocker.isReady) appUsageTracker.onEvent(event)
        } catch (t: Throwable) {
            Log.e("Usage Tracking error", t.toString())
            crashLogger.logNonFatalError(Exception(t))
        }

        // This must remain after the usage flush above. Contributor earning and target
        // consumption both use the current-use-day raw session ledger. The worker itself still
        // rethrows cancellation, but this callback is a synchronous service boundary: a worker
        // cancellation must not skip the remaining accessibility event handling.
        runAppRuleCheckAtSynchronousServiceBoundary(
            action = { if (appRuleBlocker.isReady) appRuleBlocker.doAppRuleCheck(event) },
            onCancellation = { cancellation ->
                Log.w(
                    "App rule check",
                    "App rule worker cancellation was contained at the service boundary",
                    cancellation
                )
            },
            onNonFatal = { t ->
                Log.e("App rule check error", t.toString())
                crashLogger.logNonFatalError(Exception(t))
            }
        )

        val eventCopy = AccessibilityEvent.obtain(event)
        val result = eventChannel.trySend(eventCopy)

        // If the channel is closed or rejected it, recycle immediately
        if (result.isFailure) {
            eventCopy.recycle()
        }
    }

    override fun onInterrupt() {
    }

    private fun startBackgroundWorker() {
        serviceScope.launch {
            for (event in eventChannel) {
                try {
                    if (isReady(Feature.WEBSITE_USAGE)) websiteUsageTracker.onEvent(event)
                    // Without the script runner, features still work with a null comparator.
                    val reelComparator =
                        if (isReady(Feature.REEL_SCRIPT)) reelScriptRunner.detect(event) else null
                    if (isReady(Feature.REEL_USAGE)) reelUsageTracker.onEvent(event, reelComparator)
                    if (isReady(Feature.REELS_COUNT)) reelsCountTracker.onEvent(event, reelComparator)
                    if (isReady(Feature.REEL_BLOCKER)) reelBlocker.doViewBlockerCheck(event, reelComparator)
                    if (isReady(Feature.KEYWORD_BLOCKER)) keywordBlocker.checkIfUnsupportedBrowser(event)
                    if (BuildConfig.SUPPORTS_UI_HIDER && isReady(Feature.UI_HIDER)) {
                        uiHider.doUiHiderCheck(event)
                    }
                } catch (t: Throwable) {
                    // Don't log normal coroutine cancellations as crashes
                    if (t is CancellationException) throw t

                    crashLogger.logNonFatalError(Exception(t))
                    Log.e("Blocker", "Background worker error", t)
                } finally {
                    event.recycle()
                }
            }
        }
        serviceScope.launch(Dispatchers.IO) {
            for (observation in websiteObservationChannel) {
                try {
                    if (isReady(Feature.KEYWORD_BLOCKER)) keywordBlocker.onWebsiteObserved(observation)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t

                    crashLogger.logNonFatalError(Exception(t))
                    Log.e("KeywordBlocker", "Website observation check failed", t)
                }
            }
        }
        serviceScope.launch(Dispatchers.IO) {
            for ((packageName, urlIdentifier) in websiteBesideChannel) {
                containFeatureStep {
                    if (isReady(Feature.KEYWORD_BLOCKER)) keywordBlocker.onWebsiteBeside(packageName, urlIdentifier)
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onServiceConnected() {
        super.onServiceConnected()
        cleanupPlugins()
        try {
            val host = neth.iecal.curbox.plugins.PluginServiceHost(this, serviceScope)
            pluginHost = host
            host.start()
            pluginJob = serviceScope.launch {
                try { neth.iecal.curbox.plugins.PluginRuntime(applicationContext).run(host) }
                catch (e: CancellationException) { throw e }
                catch (t: Throwable) { crashLogger.logNonFatalError(Exception(t)) }
            }
        } catch (t: Throwable) { cleanupPlugins(); crashLogger.logNonFatalError(Exception(t)) }
        failedFeatures = runContainedSteps(
            steps = buildList {
                add(Feature.FOCUS_MODE to {
                    focusModeBlocker.setupFocusMode(
                        this@AppBlockerService,
                        websiteUsageTracker::rereadWebsiteOnScreen,
                        websiteUsageTracker::sitesInPictureInPicture
                    )
                })
                add(Feature.AUTO_DND to { autoDnd.setup(this@AppBlockerService) })
                add(Feature.REEL_BLOCKER to { reelBlocker.setupBlocker(this@AppBlockerService) })
                add(Feature.REEL_SCRIPT to { reelScriptRunner.setup(this@AppBlockerService) })
                add(Feature.KEYWORD_BLOCKER to {
                    keywordBlocker.setupBlocker(
                        this@AppBlockerService,
                        websiteUsageTracker::recheckAt,
                        websiteUsageTracker::sitesInPictureInPicture
                    )
                })
                add(Feature.GRAYSCALE to { grayScaleFilter.setup(this@AppBlockerService, frontApp) })
                if (BuildConfig.SUPPORTS_UI_HIDER) {
                    add(Feature.UI_HIDER to { uiHider.setupBlocker(this@AppBlockerService) })
                    add(Feature.NODE_PICKER to { nodePicker.setupBlocker(this@AppBlockerService) })
                }
                if (BuildConfig.SUPPORTS_ANTI_UNINSTALL) {
                    add(Feature.ANTI_UNINSTALL to { antiUninstallBlocker.setupBlocker(this@AppBlockerService) })
                }
                add(Feature.REEL_USAGE to {
                    reelUsageTracker.setup(this@AppBlockerService) { packageName ->
                        if (isReady(Feature.REEL_BLOCKER)) reelBlocker.onReelOpen(packageName)
                    }
                })
                add(Feature.REELS_COUNT to {
                    reelsCountTracker.setup(
                        this@AppBlockerService,
                        reelsOverlayManager,
                        reelUsageTracker::onReelCounted
                    )
                })
                add(Feature.MINDFUL_MESSAGE to { mindfulMessage.setup(this@AppBlockerService, frontApp) })
                add(Feature.WEBSITE_USAGE to {
                    websiteUsageTracker.setup(
                        this@AppBlockerService,
                        onWebsiteSeen = { packageName, urlIdentifier, hasFocus ->
                            // A focus mode failure must not stop the tracker or the other features.
                            containFeatureStep {
                                if (isReady(Feature.FOCUS_MODE)) focusModeBlocker.onWebsiteSeen(urlIdentifier, hasFocus)
                            }
                            if (!hasFocus) websiteBesideChannel.trySend(packageName to urlIdentifier)
                        },
                        limitGroupsOf = { urlIdentifier ->
                            if (isReady(Feature.KEYWORD_BLOCKER)) keywordBlocker.limitGroupsOf(urlIdentifier) else emptySet()
                        }
                    ) { observation ->
                        websiteObservationChannel.trySend(observation)
                    }
                })
            },
            onFailure = ::logFeatureSetupFailure
        )
        try {
            appUsageTracker.setup(this)
            appUsageTrackerReady = true
        } catch (t: Throwable) {
            crashLogger.logNonFatalError(Exception(t))
            Log.e("AppUsageTracker", "Setup failed", t)
        }
        try {
            appRuleBlockerSetupStarted = true
            appRuleBlocker.setup(this, onReady = ::onAppRuleBlockerReady)
        } catch (t: Throwable) {
            crashLogger.logNonFatalError(Exception(t))
            Log.e("AppRuleBlocker", "Setup failed", t)
            // setup may have started its settings collector before a later initialization step
            // failed. Stop that partial instance even though it did not become ready.
            runCatching { appRuleBlocker.onDestroy() }
            appRuleBlockerSetupStarted = false
        }
        failedFeatures = failedFeatures + runContainedSteps(
            steps = buildList {
                add(Feature.USAGE_STATS_CLEANER to {
                    neth.iecal.curbox.utils.UsageStatsCleaner.watch(this@AppBlockerService)
                })
                add(Feature.FOCUS_MODE to { focusModeBlocker.setupReceivers() })
                add(Feature.REEL_BLOCKER to { reelBlocker.setupReceivers() })
                add(Feature.KEYWORD_BLOCKER to { keywordBlocker.setupReceivers() })
                add(Feature.GRAYSCALE to { grayScaleFilter.setupReceivers() })
                if (BuildConfig.SUPPORTS_UI_HIDER) {
                    add(Feature.UI_HIDER to { uiHider.setupReceivers() })
                    add(Feature.NODE_PICKER to { nodePicker.setupReceivers() })
                }
            },
            onFailure = ::logFeatureSetupFailure
        )

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                getString(R.string.please_provide_draw_over_other_apps),
                Toast.LENGTH_LONG
            ).show()

            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                "package:$packageName".toUri()
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }

            startActivity(intent)
        }

        startBackgroundWorker()
    }

    /**
     * Work that needs a ready app rule blocker. The blocker calls it on the main looper in the
     * task that makes it ready, which may be after onServiceConnected has returned.
     * A failed handoff leaves usage time with the legacy tracker, so the blocker is stopped.
     */
    private fun onAppRuleBlockerReady() {
        if (appUsageTrackerReady) {
            try {
                appUsageTracker.handoffForegroundOwnershipToDecisionWorker(
                    onUsageReset = appRuleBlocker::submitUsageReset
                )
            } catch (t: Throwable) {
                crashLogger.logNonFatalError(Exception(t))
                Log.e("AppRuleBlocker", "Usage handoff failed", t)
                runCatching { appRuleBlocker.onDestroy() }
                appRuleBlockerSetupStarted = false
                return
            }
        }
        try {
            appRuleBlocker.setupReceivers()
        } catch (t: Throwable) {
            crashLogger.logNonFatalError(Exception(t))
            Log.e("AppRuleBlocker", "Receiver setup failed", t)
        }
        try {
            appRuleBlocker.triggerSettlementCatchup()
        } catch (t: Throwable) {
            crashLogger.logNonFatalError(Exception(t))
            Log.e("AppRuleBlocker", "Settlement catchup failed", t)
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        cleanupPlugins()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupPlugins()
        super.onDestroy()
        // Each feature owns independent receiver and worker state. Keep one faulty cleanup from
        // skipping the app-rule scheduler, channels, or the remaining service components.
        cleanupFeature("AppRuleBlocker") {
            if (appRuleBlockerSetupStarted) appRuleBlocker.onDestroy()
        }
        cleanupFeature("FocusModeBlocker") { focusModeBlocker.removeReceivers() }
        cleanupFeature("AutoDnd") { autoDnd.stop() }
        cleanupFeature("ReelBlocker") { reelBlocker.removeReceivers() }
        cleanupFeature("KeywordBlocker") { keywordBlocker.removeReceivers() }
        cleanupFeature("FrontApp") { frontApp.stop() }
        cleanupFeature("GrayScaleFilter") { grayScaleFilter.unregisterReceivers() }
        if (BuildConfig.SUPPORTS_UI_HIDER) {
            cleanupFeature("UiHider") { uiHider.removeReceivers() }
            cleanupFeature("NodePicker") { nodePicker.removeReceivers() }
        }
        if (BuildConfig.SUPPORTS_ANTI_UNINSTALL) {
            cleanupFeature("AntiUninstallBlocker") { antiUninstallBlocker.onDestroy() }
        }
        cleanupFeature("MindfulMessage") { mindfulMessage.onDestroy() }
        cleanupFeature("ReelsCountTracker") { reelsCountTracker.onDestroy() }
        cleanupFeature("ReelUsageTracker") { reelUsageTracker.onDestroy() }
        cleanupFeature("WebsiteUsageTracker") { websiteUsageTracker.onDestroy() }
        if (appUsageTrackerReady) {
            cleanupFeature("AppUsageTracker") { appUsageTracker.onDestroy() }
        }
        cleanupFeature("EventChannel") { eventChannel.close() }
        cleanupFeature("WebsiteObservationChannel") { websiteObservationChannel.close() }
        cleanupFeature("WebsiteBesideChannel") { websiteBesideChannel.close() }
        cleanupFeature("ServiceScope") { serviceScope.cancel() }
    }

    private fun cleanupPlugins() {
        cleanupFeature("Plugin host") { pluginHost?.stop() }
        cleanupFeature("Plugin job") { pluginJob?.cancel() }
        pluginHost = null
        pluginJob = null
    }

    private fun logFeatureSetupFailure(name: String, error: Throwable) {
        crashLogger.logNonFatalError(if (error is Exception) error else Exception(error))
        Log.e("AppBlockerService", "$name setup failed", error)
    }

    private fun isReady(feature: String) = feature !in failedFeatures

    private fun cleanupFeature(name: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Throwable) {
            runCatching {
                if (::crashLogger.isInitialized) {
                    crashLogger.logNonFatalError(
                        if (error is Exception) error else Exception(error)
                    )
                }
            }
            Log.e("AppBlockerService", "$name cleanup failed", error)
        }
    }
}

/** Feature names used to track which features failed setup. */
private object Feature {
    const val FOCUS_MODE = "FocusMode"
    const val AUTO_DND = "AutoDnd"
    const val REEL_BLOCKER = "ReelBlocker"
    const val REEL_SCRIPT = "ReelScript"
    const val KEYWORD_BLOCKER = "KeywordBlocker"
    const val GRAYSCALE = "GrayScaleFilter"
    const val UI_HIDER = "UiHider"
    const val NODE_PICKER = "NodePicker"
    const val ANTI_UNINSTALL = "AntiUninstallBlocker"
    const val REEL_USAGE = "ReelUsageTracker"
    const val REELS_COUNT = "ReelsCountTracker"
    const val MINDFUL_MESSAGE = "MindfulMessage"
    const val WEBSITE_USAGE = "WebsiteUsageTracker"
    const val USAGE_STATS_CLEANER = "UsageStatsCleaner"
}

/**
 * Runs every step in order, containing each failure so later steps still run.
 *
 * A failing step is reported once through [onFailure] and swallowed. That includes a
 * CancellationException: the steps are synchronous, so there is no coroutine to cancel, and a
 * rethrow would end the service process. Returns the names of steps that failed.
 */
internal fun runContainedSteps(
    steps: List<Pair<String, () -> Unit>>,
    onFailure: (name: String, error: Throwable) -> Unit
): Set<String> {
    val failed = mutableSetOf<String>()
    for ((name, step) in steps) {
        try {
            step()
        } catch (error: Throwable) {
            failed += name
            // A broken reporter must not stop the remaining steps.
            runCatching { onFailure(name, error) }
        }
    }
    return failed
}

internal fun runAppRuleCheckAtSynchronousServiceBoundary(
    action: () -> Unit,
    onCancellation: (CancellationException) -> Unit,
    onNonFatal: (Throwable) -> Unit
) {
    try {
        action()
    } catch (error: CancellationException) {
        runCatching { onCancellation(error) }
    } catch (error: Throwable) {
        runCatching { onNonFatal(error) }
    }
}
