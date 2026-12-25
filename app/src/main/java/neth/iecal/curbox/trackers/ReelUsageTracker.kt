package neth.iecal.curbox.trackers

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.services.featureScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.ReelUsageStatsDao
import neth.iecal.curbox.hardcoded.ReelAppConfig.Companion.reelData
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.TimeTools

/** Records time spent on detected reel screens and confirmed reel transitions per app. */
class ReelUsageTracker {

    private val scope = featureScope(Dispatchers.IO)
    private val stateMutex = Mutex()

    private lateinit var dao: ReelUsageStatsDao
    private lateinit var crashLogger: CrashLogger
    private lateinit var powerManager: PowerManager
    private lateinit var service: BaseBlockingService
    private var heartbeatJob: Job? = null
    private var activePackage: String? = null
    private var lastTickElapsedMs = 0L

    fun setup(service: BaseBlockingService) {
        this.service = service
        dao = AppDatabase.getInstance(service).reelUsageStatsDao()
        crashLogger = CrashLogger(service)
        powerManager = service.getSystemService(Context.POWER_SERVICE) as PowerManager
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (true) {
                delay(HEARTBEAT_MS)
                containFeatureStep {
                    stateMutex.withLock {
                        flushActiveTime()
                        if (!powerManager.isInteractive || anotherAppIsInFront()) activePackage = null
                    }
                }
            }
        }
    }

    suspend fun onEvent(event: AccessibilityEvent, dynamicComparator: String?) {
        val packageName = event.packageName?.toString()
        val isReelScreen = packageName != null && packageName in reelData && dynamicComparator != null
        stateMutex.withLock {
            if (isReelScreen) {
                if (activePackage != packageName) {
                    flushActiveTime()
                    activePackage = packageName
                    lastTickElapsedMs = SystemClock.elapsedRealtime()
                }
            } else if (activePackage != null && (packageName == activePackage || anotherAppIsInFront())) {
                flushActiveTime()
                activePackage = null
            }
        }
    }

    /**
     * A video that repeats sends no events, while the clock, a notification or Curbox's own counter do.
     * So an event from another package alone does not mean the video was left.
     */
    private fun anotherAppIsInFront(): Boolean {
        val frontPackage = service.rootInActiveWindow?.packageName?.toString()
        return frontPackage != null && frontPackage != activePackage
    }

    fun onReelCounted(packageName: String) {
        scope.launch {
            try {
                dao.incrementCount(
                    TimeTools.getCurrentDate(),
                    packageName,
                    System.currentTimeMillis()
                )
            } catch (error: Exception) {
                crashLogger.logNonFatalError(error)
            }
        }
    }

    fun onDestroy() {
        heartbeatJob?.cancel()
        runBlocking(Dispatchers.IO) {
            stateMutex.withLock { flushActiveTime() }
        }
        scope.cancel()
    }

    private suspend fun flushActiveTime() {
        val packageName = activePackage ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        val deltaMs = (nowElapsed - lastTickElapsedMs).coerceIn(0L, MAX_FLUSH_MS)
        lastTickElapsedMs = nowElapsed
        if (deltaMs < MIN_RECORDED_MS) return
        try {
            dao.addTime(
                TimeTools.getCurrentDate(),
                packageName,
                deltaMs,
                System.currentTimeMillis()
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            crashLogger.logNonFatalError(error)
        }
    }

    private companion object {
        const val HEARTBEAT_MS = 5_000L
        const val MAX_FLUSH_MS = 10_000L
        const val MIN_RECORDED_MS = 250L
    }
}
