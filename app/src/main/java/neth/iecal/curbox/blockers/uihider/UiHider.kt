package neth.iecal.curbox.blockers.uihider

import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.utils.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.collectLatestFeatureSettings
import neth.iecal.curbox.services.featureScope
import neth.iecal.curbox.blockers.BaseBlocker
import neth.iecal.curbox.blockers.uihider.script.Budget
import neth.iecal.curbox.blockers.uihider.script.Interpreter
import neth.iecal.curbox.blockers.uihider.script.Parser
import neth.iecal.curbox.blockers.uihider.script.ScriptError
import neth.iecal.curbox.blockers.uihider.script.Stmt
import neth.iecal.curbox.data.models.UiHiderConfig
import neth.iecal.curbox.hardcoded.allScripts
import neth.iecal.curbox.services.BaseBlockingService

/**
 * Advanced, scriptable view hider. Each user script is bound to a package and runs — inside the
 * AppBlockerService background worker — only while that app is on screen. Scripts read the
 * accessibility tree of its window, compute geometry, and draw overlays / press back / press home.
 *
 * Robustness: every run is sandboxed with a [Budget] and wrapped in try/catch so a faulty or
 * runaway script can never crash or hang the accessibility service.
 */
class UiHider : BaseBlocker() {

    companion object {
        const val INTENT_ACTION_REFRESH_UI_HIDER = "neth.iecal.curbox.refresh.uihider"
        private const val MIN_RUN_INTERVAL_MS = 80L
        private const val LOOK_DELAY_MS = 300L
    }

    private lateinit var service: BaseBlockingService
    private lateinit var overlay: UiHiderOverlayManager
    private var store: ScriptStore? = null

    private var config = UiHiderConfig()
    private var settingsJob: Job? = null
    private val scope = featureScope(Dispatchers.IO)

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenMap: Map<String, Any?> = emptyMap()

    @Volatile private var scriptsByPackage: Map<String, List<CompiledScript>> = emptyMap()

    /** The app the overlays on screen belong to. */
    private var drawnPackage: String? = null
    @Volatile private var isLookPending = false
    private var lastRunAt = 0L

    // Last overlay set handed to the manager; lets us skip re-posting an identical frame.
    @Volatile private var lastCommands: List<DrawCommand> = emptyList()

    private class CompiledScript(val id: String, val program: List<Stmt>)

    fun setupBlocker(service: BaseBlockingService) {
        this.service = service
        overlay = UiHiderOverlayManager(service)
        if (store == null) store = ScriptStore(java.io.File(service.filesDir, "uihider_store.json"))
        val metrics = service.resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenMap = mapOf("width" to screenWidth.toDouble(), "height" to screenHeight.toDouble())

        settingsJob?.cancel()
        settingsJob = scope.launch {
            collectLatestFeatureSettings(service.dataStoreManager.settings) { settings ->
                config = settings.uiHiderConfig
                recompile()
            }
        }
    }

    fun setupReceivers() {
        val filter = IntentFilter(INTENT_ACTION_REFRESH_UI_HIDER)
        ContextCompat.registerReceiver(
            service,
            refreshReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun removeReceivers() {
        try { service.unregisterReceiver(refreshReceiver) } catch (_: Exception) {}
        settingsJob?.cancel()
        scriptsByPackage = emptyMap()
        clearOverlaysSoon()
        store?.close()
        store = null
    }

    private fun recompile() {
        val newMap = HashMap<String, MutableList<CompiledScript>>()
        if (config.isActive) {
            for (script in config.allScripts()) {
                if (!script.isEnabled || script.packageName.isBlank() || script.source.isBlank()) continue
                try {
                    val program = Parser.parse(script.source)
                    newMap.getOrPut(script.packageName) { ArrayList() }
                        .add(CompiledScript(script.id.ifEmpty { script.packageName }, program))
                } catch (e: ScriptError) {
                    Log.w("UiHider", "Compile error in '${script.label}': ${e.message}")
                }
            }
        }
        scriptsByPackage = newMap
        if (newMap.isEmpty()) clearOverlays() else lookSoon()
    }

    fun doUiHiderCheck(event: AccessibilityEvent?) {
        if (event == null || scriptsByPackage.isEmpty()) return
        // Any signal can mean that a still app came back or was left, also one of another app or of no app.
        lookSoon()
        val pkg = event.packageName?.toString() ?: return
        if (!scriptsByPackage.containsKey(pkg)) return

        val now = SystemClock.uptimeMillis()
        val isWindowChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (!isWindowChange && now - lastRunAt < MIN_RUN_INTERVAL_MS) return
        lastRunAt = now

        look(event)
    }

    /** Looks once more when the screen settled: the window of a closing app can still be there now. */
    private fun lookSoon() {
        if (isLookPending) return
        isLookPending = true
        scope.launch {
            delay(LOOK_DELAY_MS)
            isLookPending = false
            containFeatureStep { look(event = null) }
        }
    }

    /**
     * Runs the scripts of the focused app, or else of an app beside it, on that app's own window.
     * Removes the overlays once their app left. Reads the windows, so not on the main thread.
     */
    @Synchronized
    private fun look(event: AccessibilityEvent?) {
        val root = service.rootInActiveWindow
        val focusedPackage = root?.packageName?.toString()
        if (root != null && focusedPackage != null && scriptsByPackage.containsKey(focusedPackage)) {
            runScripts(focusedPackage, root, event)
            return
        }
        var hasRun = false
        service.readAppsOnScreen { packageName, windowRoot ->
            if (!hasRun && scriptsByPackage.containsKey(packageName)) {
                hasRun = true
                runScripts(packageName, windowRoot, event)
            }
        }
        val drawn = drawnPackage ?: return
        if (!hasRun && (!scriptsByPackage.containsKey(drawn) || service.hasLeft(drawn))) clearOverlays()
    }

    private fun runScripts(pkg: String, root: AccessibilityNodeInfo, event: AccessibilityEvent?) {
        val scripts = scriptsByPackage[pkg] ?: return
        try {
            val commands = ArrayList<DrawCommand>()
            val globals = buildGlobals(pkg, event)
            for (compiled in scripts) {
                val budget = Budget()
                val runtime = UiHiderRuntime(service, root, budget, globals, compiled.id, store!!)
                try {
                    Interpreter(runtime, budget).run(compiled.program)
                    for (cmd in runtime.drawCommands) {
                        commands.add(cmd.copy(key = "${compiled.id}::${cmd.key}"))
                    }
                } catch (e: ScriptError) {
                    Log.w("UiHider", "Runtime error in script '${compiled.id}': ${e.message}")
                } finally {
                    if (runtime.output.isNotEmpty()) {
                        AppLog.i("UiHider", "[${compiled.id}] ${runtime.output.toString().trimEnd()}")
                    }
                    runtime.finish()
                }
            }
            if (commands != lastCommands) {
                overlay.apply(commands)
                lastCommands = commands
            }
            drawnPackage = pkg
        } catch (t: Throwable) {
            Log.e("UiHider", "Error running scripts for $pkg", t)
        }
    }

    /** For the main thread, which must not wait for a script that reads an app that hangs. */
    private fun clearOverlaysSoon() {
        scope.launch { containFeatureStep { clearOverlays() } }
    }

    /** Remove all overlays and invalidate the dedupe cache so the next run re-applies cleanly. */
    @Synchronized
    private fun clearOverlays() {
        overlay.clearAll()
        lastCommands = emptyList()
        drawnPackage = null
    }

    private fun buildGlobals(pkg: String, event: AccessibilityEvent?): Map<String, Any?> = mapOf(
        "app" to pkg,
        "screen" to screenMap,
        "event" to mapOf(
            "type" to eventTypeName(event?.eventType),
            "package" to pkg,
            "text" to event?.text?.joinToString(" ")?.takeIf { it.isNotEmpty() },
            "class" to event?.className?.toString()
        )
    )

    private fun eventTypeName(type: Int?): String = when (type) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window_state"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "content"
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> "scrolled"
        AccessibilityEvent.TYPE_VIEW_CLICKED -> "clicked"
        AccessibilityEvent.TYPE_VIEW_SELECTED -> "selected"
        else -> "other"
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            containFeatureStep {
                if (intent?.action == INTENT_ACTION_REFRESH_UI_HIDER) {
                    clearOverlaysSoon()
                    lookSoon()
                }
            }
        }
    }
}
