package neth.iecal.curbox.blockers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Rect
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.R
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.RoomCurrentUseDaySessionRepository
import neth.iecal.curbox.data.db.RoomUsageResetRepository
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AndroidAppRuleWakeScheduler
import neth.iecal.curbox.domain.apprules.AndroidForegroundObservationSource
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator
import neth.iecal.curbox.domain.apprules.AppRuleWakeScheduler
import neth.iecal.curbox.domain.apprules.BlockOverlayWindows
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.ForegroundObservationSource
import neth.iecal.curbox.domain.apprules.UsageResetRepository
import neth.iecal.curbox.ui.overlay.BlockOverlayWindowManager
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.services.ServiceWatchdogJob
import neth.iecal.curbox.ui.activity.FragmentActivity
import neth.iecal.curbox.utils.DataStoreManager
import java.io.IOException

/** Where [AppRuleBlocker] reads settings from. Production reads the multi process DataStore. */
interface AppRuleSettingsInput {
    /**
     * Work that runs once, before [updates] is first collected. A failure is logged and does
     * not stop the collection. May suspend on IO.
     */
    suspend fun prepare() {}

    /** The latest settings, for a check that must not act on a stale snapshot. May suspend on IO. */
    suspend fun readCurrent(): Settings

    /**
     * The settings now, then every change. The first value makes [AppRuleBlocker] ready. A read
     * failure ends the collection with an exception.
     */
    val updates: Flow<Settings>
}

class DataStoreAppRuleSettingsInput(
    private val dataStoreManager: DataStoreManager
) : AppRuleSettingsInput {
    override suspend fun prepare() {
        dataStoreManager.compactAppRuleOverrides()
    }

    override suspend fun readCurrent(): Settings = dataStoreManager.settings.first()

    override val updates: Flow<Settings> get() = dataStoreManager.settings
}

/**
 * Collects [AppRuleSettingsInput.updates] until cancelled. A read failure ([IOException], which
 * includes the plugin migration failure) is retried after a backoff that doubles from
 * [baseDelayMs] up to [ceilingDelayMs]. A delivered value resets the backoff.
 *
 * [AppRuleSettingsInput.prepare] runs once first, never again on a retry. If it throws,
 * [onFailure] hears of it and the collection starts anyway, so a failed cleanup cannot keep the
 * blocker from becoming ready.
 *
 * [onFailure] gets a read failure only when it differs from the previous one, so a store that
 * stays broken is logged once, not on every retry. Cancellation is rethrown. Any other exception
 * ends the collection and reaches the caller.
 *
 * [onReadFailure] is called along with [onFailure] for a read failure, never for a failed
 * [AppRuleSettingsInput.prepare], which may fail on a write while the settings still read.
 */
internal suspend fun collectSettingsWithRetry(
    input: AppRuleSettingsInput,
    baseDelayMs: Long,
    ceilingDelayMs: Long,
    onFailure: (Throwable) -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
    onReadFailure: () -> Unit = {},
    onSettings: suspend (Settings) -> Unit
) {
    try {
        input.prepare()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        onFailure(error)
    }
    var consecutiveFailures = 0
    var lastLogged: Pair<Class<*>, String?>? = null
    while (true) {
        try {
            input.updates.collect { settings ->
                consecutiveFailures = 0
                lastLogged = null
                onSettings(settings)
            }
            return
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            val kind = error.javaClass to error.message
            if (kind != lastLogged) {
                lastLogged = kind
                onFailure(error)
                onReadFailure()
            }
            val shift = consecutiveFailures.coerceAtMost(MAX_BACKOFF_SHIFT)
            consecutiveFailures++
            pause(minOf(ceilingDelayMs, baseDelayMs shl shift))
        }
    }
}

private const val MAX_BACKOFF_SHIFT = 20

/** What a factory needs from the blocker, which owns the clocks and the error log. */
class AppRuleDepsContext(
    val wallClockMs: () -> Long,
    val elapsedRealtimeMs: () -> Long,
    /** Clock for rollover, which clamps and logs clock failures itself. */
    val rolloverWallClockMs: () -> Long,
    val onNonFatalError: (Throwable) -> Unit
)

/**
 * The ports [AppRuleBlocker.setup] connects to the outside world. One instance belongs to one
 * service connection. setup builds it once, and a new connection gets a new blocker.
 *
 * The blocker keeps [foregroundObservationSource] as given. It never replaces an injected one.
 */
data class AppRuleDeps(
    val crashLogger: CrashLogger,
    val sessionRepository: CurrentUseDaySessionRepository,
    val usageResetRepository: UsageResetRepository,
    val rolloverCoordinator: AppRuleRolloverCoordinator,
    val packageScopeReader: AppRulePackageScopeReader,
    val foregroundObservationSource: ForegroundObservationSource,
    val settingsInput: AppRuleSettingsInput,
    /** What enforcement does to the screen: Home and the guardian screen. */
    val effects: AppRuleEffects,
    /** Called only when the blocker has no injected wake scheduler. */
    val newWakeScheduler: () -> AppRuleWakeScheduler,
    /** Builds the cover windows. The blocker supplies its own bounds and reason lookups. */
    val newBlockOverlayWindows: (
        boundsFor: (String) -> Rect?,
        reasonFor: (String) -> CharSequence?,
        onHidden: (String) -> Unit
    ) -> BlockOverlayWindows
)

/** Production effects. They call the service the blocker was set up with. */
class ServiceAppRuleEffects(private val service: BaseBlockingService) : AppRuleEffects {
    override fun pressHome() = service.pressHome()

    override fun startActivity(intent: Intent) = service.startActivity(intent)

    override fun setRulesOffNotice(shown: Boolean) {
        val notifications = service.getSystemService(NotificationManager::class.java)
        if (!shown) {
            notifications.cancel(RULES_OFF_NOTIFICATION_ID)
            return
        }
        notifications.createNotificationChannel(
            NotificationChannel(
                ServiceWatchdogJob.CHANNEL_ID,
                service.getString(R.string.service_protection_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            )
        )
        // The request code keeps this apart from the watchdog's intent for the same activity.
        val openMainScreen = PendingIntent.getActivity(
            service,
            RULES_OFF_NOTIFICATION_ID,
            Intent(service, FragmentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        notifications.notify(
            RULES_OFF_NOTIFICATION_ID,
            NotificationCompat.Builder(service, ServiceWatchdogJob.CHANNEL_ID)
                .setContentTitle(service.getString(R.string.app_rules_off_title))
                .setContentText(service.getString(R.string.app_rules_off_text))
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(service.getString(R.string.app_rules_off_text))
                )
                .setSmallIcon(R.drawable.icon)
                .setContentIntent(openMainScreen)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
        )
    }
}

private const val RULES_OFF_NOTIFICATION_ID = 7715

fun interface AppRuleDepsFactory {
    fun create(service: BaseBlockingService, context: AppRuleDepsContext): AppRuleDeps
}

/** Builds the production ports. It is the default of [AppRuleBlocker]. */
object DefaultAppRuleDepsFactory : AppRuleDepsFactory {
    override fun create(service: BaseBlockingService, context: AppRuleDepsContext): AppRuleDeps {
        val database = AppDatabase.getInstance(service)
        val sessionRepository = RoomCurrentUseDaySessionRepository(
            database.foregroundSessionDao(),
            database.foregroundLaunchDao(),
            database.appUsageDao(),
            database
        )
        return AppRuleDeps(
            crashLogger = CrashLogger(service),
            sessionRepository = sessionRepository,
            usageResetRepository = RoomUsageResetRepository(database),
            rolloverCoordinator = AppRuleRolloverCoordinator(
                dataStoreManager = service.dataStoreManager,
                sessionRepository = sessionRepository,
                wallClockMs = context.rolloverWallClockMs,
                onNonFatalError = context.onNonFatalError
            ),
            packageScopeReader = AppRulePackageScopeReader.fromContext(service),
            foregroundObservationSource = AndroidForegroundObservationSource(
                service = service,
                wallClockMs = context.wallClockMs,
                elapsedRealtimeMs = context.elapsedRealtimeMs,
                onNonFatalError = context.onNonFatalError
            ),
            settingsInput = DataStoreAppRuleSettingsInput(service.dataStoreManager),
            effects = ServiceAppRuleEffects(service),
            newWakeScheduler = {
                AndroidAppRuleWakeScheduler(
                    context = service,
                    wallClockMs = context.wallClockMs,
                    elapsedRealtimeMs = context.elapsedRealtimeMs,
                    onNonFatalError = context.onNonFatalError
                )
            },
            newBlockOverlayWindows = { boundsFor, reasonFor, onHidden ->
                BlockOverlayWindowManager(service, boundsFor, reasonFor, onHidden)
            }
        )
    }
}
