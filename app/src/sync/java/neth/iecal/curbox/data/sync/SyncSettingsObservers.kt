package neth.iecal.curbox.data.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.services.FeatureFailures
import neth.iecal.curbox.services.collectFeatureSettings

private const val CONFIG_PUSH_DEBOUNCE_MS = 1_500L

/**
 * Subscribes sync's two settings observers. [onConfig] gets the settings once writes settle,
 * [onFocus] each time the active focus session changes.
 *
 * A read failure reaches neither callback: it is recorded through [report] and [settings] is
 * collected again after a backoff, so both resume when the file is readable. These run in the
 * main process from app start, where an escaped exception would crash every launch.
 */
@OptIn(FlowPreview::class)
internal fun CoroutineScope.observeSettingsForSync(
    settings: Flow<Settings>,
    report: (Exception) -> Unit = FeatureFailures::report,
    pause: suspend (Long) -> Unit = { delay(it) },
    onConfig: suspend (Settings) -> Unit,
    onFocus: suspend (Settings) -> Unit
) {
    launch {
        collectFeatureSettings(
            settings.debounce(CONFIG_PUSH_DEBOUNCE_MS),
            report = report,
            pause = pause,
            body = onConfig
        )
    }
    launch {
        collectFeatureSettings(
            settings.distinctUntilChangedBy { it.activeManualFocusGroupId },
            report = report,
            pause = pause,
            body = onFocus
        )
    }
}
