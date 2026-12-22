package neth.iecal.curbox.services

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import neth.iecal.curbox.blockers.AppRuleSettingsInput
import neth.iecal.curbox.blockers.collectSettingsWithRetry
import neth.iecal.curbox.data.models.Settings

/**
 * What the service's features share so one feature's failure cannot end the accessibility
 * service process.
 *
 * - [featureScope] is how a feature gets a scope. It is the last defense: its handler runs after
 *   the failing coroutine has already ended. `AppRuleBlocker` and `SerializedDecisionWorker`
 *   build their own scopes and contain their own failures.
 * - [collectFeatureSettings] and [collectLatestFeatureSettings] keep a settings collector alive.
 *   A read failure is retried. A body that throws loses only that value.
 * - [containFeatureStep] keeps a ticker or other loop alive across one failed round, and keeps a
 *   failed `onReceive` from ending the process.
 *
 * A `Throwable` that is not an `Exception` is never recorded here. It goes to the thread's
 * uncaught handler, which is the process wide `CrashLogger`.
 */
object FeatureFailures {
    @Volatile
    private var sink: (Exception) -> Unit = { Log.e("FeatureFailure", "Feature failed", it) }

    /** The service installs its `CrashLogger` here in onCreate, before any feature starts. */
    fun install(sink: (Exception) -> Unit) {
        this.sink = sink
    }

    @Volatile
    private var lastReported: Pair<Class<*>, String?>? = null

    /**
     * Records [error] unless it repeats the previous one. The crash log is small, and a ticker
     * that fails every second would push every other entry out. Recording must never be the thing
     * that fails, so it swallows its own errors.
     */
    fun report(error: Exception) {
        val kind = error.javaClass to error.message
        if (kind == lastReported) return
        lastReported = kind
        try {
            sink(error)
        } catch (_: Throwable) {
        }
    }
}

/**
 * A scope for one feature. Each call returns a scope with its own [SupervisorJob], so a failure
 * or a cancel in one feature never reaches another feature or a sibling coroutine.
 * A plain `Job()` scope would stay dead after its first failure.
 */
fun featureScope(
    dispatcher: CoroutineDispatcher,
    report: (Exception) -> Unit = FeatureFailures::report
): CoroutineScope = CoroutineScope(
    SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, error ->
        when (error) {
            is CancellationException -> Unit
            is Exception -> report(error)
            else -> {
                // Not thrown from here: coroutines would wrap it and change the crash log.
                val thread = Thread.currentThread()
                (thread.uncaughtExceptionHandler ?: Thread.getDefaultUncaughtExceptionHandler())
                    ?.uncaughtException(thread, error)
            }
        }
    }
)

/**
 * Runs one round of a loop or one broadcast. A failure is recorded and the caller goes on. Cancellation is rethrown
 * and not recorded. Non `Exception` throwables pass through.
 */
inline fun containFeatureStep(
    report: (Exception) -> Unit = FeatureFailures::report,
    step: () -> Unit
) {
    try {
        step()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        report(error)
    }
}

private const val SETTINGS_RETRY_BASE_DELAY_MS = 1_000L
private const val SETTINGS_RETRY_CEILING_DELAY_MS = 30_000L

/** [collectSettingsWithRetry] over a settings flow, with no prepare step. */
private class FeatureSettingsInput(private val flow: Flow<Settings>) : AppRuleSettingsInput {
    override suspend fun readCurrent(): Settings = flow.first()
    override val updates: Flow<Settings> get() = flow
}

/**
 * Collects [settings] like `collect`. A read failure ([java.io.IOException]) is retried by
 * [collectSettingsWithRetry]. A [body] failure is recorded here and skips only that value, so the
 * same value does not run again and the next value is applied. The catch lives in the body wrapper
 * because an exception that reached the retry loop would be mistaken for a read failure.
 */
suspend fun collectFeatureSettings(
    settings: Flow<Settings>,
    report: (Exception) -> Unit = FeatureFailures::report,
    baseDelayMs: Long = SETTINGS_RETRY_BASE_DELAY_MS,
    ceilingDelayMs: Long = SETTINGS_RETRY_CEILING_DELAY_MS,
    pause: suspend (Long) -> Unit = { delay(it) },
    body: suspend (Settings) -> Unit
) {
    collectSettingsWithRetry(
        input = FeatureSettingsInput(settings),
        baseDelayMs = baseDelayMs,
        ceilingDelayMs = ceilingDelayMs,
        onFailure = { if (it is Exception) report(it) else throw it },
        pause = pause
    ) { value -> containedBody(value, report, body) }
}

/** Same as [collectFeatureSettings], but a new value cancels the [body] still running, like `collectLatest`. */
suspend fun collectLatestFeatureSettings(
    settings: Flow<Settings>,
    report: (Exception) -> Unit = FeatureFailures::report,
    baseDelayMs: Long = SETTINGS_RETRY_BASE_DELAY_MS,
    ceilingDelayMs: Long = SETTINGS_RETRY_CEILING_DELAY_MS,
    pause: suspend (Long) -> Unit = { delay(it) },
    body: suspend (Settings) -> Unit
) {
    flow {
        collectSettingsWithRetry(
            input = FeatureSettingsInput(settings),
            baseDelayMs = baseDelayMs,
            ceilingDelayMs = ceilingDelayMs,
            onFailure = { if (it is Exception) report(it) else throw it },
            pause = pause
        ) { value -> emit(value) }
    }.collectLatest { value -> containedBody(value, report, body) }
}

private suspend fun containedBody(
    value: Settings,
    report: (Exception) -> Unit,
    body: suspend (Settings) -> Unit
) {
    try {
        body(value)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        report(error)
    }
}
