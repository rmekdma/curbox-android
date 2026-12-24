package neth.iecal.curbox.utils

import neth.iecal.curbox.data.models.AppGroupEditMode
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.PendingSettingsChange
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import neth.iecal.curbox.domain.apprules.AppGroupMembershipTimeline
import neth.iecal.curbox.plugins.PluginCatalog

/**
 * One gated field's new value. [proposed] is the settings being built with only [field] replaced,
 * and [newValueJson] is the form of that value kept while the change waits.
 */
internal data class GatedChange(
    val field: GatedSettingsField,
    val newValueJson: String,
    val proposed: Settings,
    val appGroupEditModes: Map<String, AppGroupEditMode> = emptyMap()
)

internal sealed interface GateDecision {
    /** What to store. */
    val settings: Settings

    /** The new value is in [settings], and the field has no held change any more. */
    data class Applied(override val settings: Settings) : GateDecision

    /**
     * The new value waits as the field's one pending change. [byUninstallProtection] means it
     * also waits for uninstall protection to be turned off, whatever [appliesAtMs] says.
     */
    data class Held(
        override val settings: Settings,
        val appliesAtMs: Long,
        val byUninstallProtection: Boolean
    ) : GateDecision
}

/**
 * The settings change delay gate. A change that keeps every restriction at least as strong is
 * stored right away, and anything else is held until the countdown ends.
 *
 * [stored] is what is on disk. It alone decides whether a gate is active, how long it waits and
 * what counts as weaker. A caller that saves several fields in one write passes the settings
 * built so far as the base, so an earlier field can never loosen the gate for a later one.
 */
internal class SettingsChangeGate(private val stored: Settings) {
    private val delayConfig = stored.settingsChangeDelayConfig2
    private val timeGateActive = delayConfig.isEnabled && delayConfig.delayMinutes > 0

    /** True while a weakening change would be held. */
    val isActive: Boolean = timeGateActive || stored.uninstallProtectionHoldsChanges

    fun decide(base: Settings, change: GatedChange, nowMs: Long): GateDecision {
        val field = change.field
        // Compare what would be stored: the effective time of a group edit decides which of
        // today's usage still counts.
        val effective = if (field == GatedSettingsField.APP_RULES &&
            change.appGroupEditModes.isNotEmpty()
        ) {
            applyGroupEditEffectiveAt(change.proposed, base, change.appGroupEditModes, nowMs)
        } else {
            change.proposed
        }
        if (!isActive ||
            RestrictionComparator.isSameOrStricter(field, stored, effective, nowMs)
        ) {
            val revoked = if (field == GatedSettingsField.APP_RULES) {
                applyGuardianExtraTimeRevocations(base, effective, nowMs)
            } else {
                effective
            }
            // A held value for this field no longer matches what the user sees.
            val config = revoked.settingsChangeDelayConfig2
            return GateDecision.Applied(
                revoked.copy(
                    settingsChangeDelayConfig2 = config.copy(
                        pendingChanges = config.pendingChanges.filterNot { it.field == field.name }
                    )
                )
            )
        }
        // With no active timer the held value is due the instant uninstall protection turns
        // off; applyDuePendingChanges checks that condition on every sweep.
        val appliesAtMs = if (timeGateActive) {
            val delayMinutes = delayConfig.delayMinutes.coerceIn(
                0,
                SettingsChangeDelayConfig.MAX_DELAY_MINUTES
            )
            nowMs + delayMinutes * 60_000L
        } else {
            nowMs
        }
        val pending = PendingSettingsChange(
            field = field.name,
            newValueJson = change.newValueJson,
            requestedAtMs = nowMs,
            appliesAtMs = appliesAtMs,
            appGroupEditModes = change.appGroupEditModes
        )
        val baseConfig = base.settingsChangeDelayConfig2
        val withPendingChange = base.copy(
            settingsChangeDelayConfig2 = baseConfig.copy(
                pendingChanges = baseConfig.pendingChanges.filterNot { it.field == field.name } +
                    pending
            )
        )
        val held = if (field == GatedSettingsField.APP_RULES) {
            applyImmediateGuardianExtraTimeDisables(
                current = base,
                proposed = change.proposed,
                result = withPendingChange,
                nowMs = nowMs
            )
        } else {
            withPendingChange
        }
        return GateDecision.Held(held, appliesAtMs, stored.uninstallProtectionHoldsChanges)
    }
}

internal fun applyGroupEditEffectiveAt(
    proposed: Settings,
    previous: Settings,
    modesByGroupId: Map<String, AppGroupEditMode>,
    nowMs: Long
): Settings {
    val calculator = ConfigurableUseDayCalculator(resetTime = previous.useDayResetTime)
    val effectiveAtByGroup = modesByGroupId.mapValues { (_, mode) ->
        AppGroupMembershipTimeline.effectiveAt(mode, nowMs, calculator)
    }
    return proposed.copy(
        appRuleSnapshot = AppGroupMembershipTimeline.apply(
            previous = previous.appRuleSnapshot,
            proposed = proposed.appRuleSnapshot,
            effectiveAtByGroup = effectiveAtByGroup
        )
    )
}

internal fun applyGuardianExtraTimeRevocations(
    current: Settings,
    proposed: Settings,
    nowMs: Long
): Settings {
    val disabledRuleIds = proposed.appRuleSnapshot.appRules
        .filterNot { it.guardianExtraTimeAllowed }
        .map { it.id }
        .toSet()
    val rolloverRuleIds = current.appRuleSnapshot.appRules.filter { it.rolloverEnabled }.map { it.id }.toSet()
    val stoppedRolloverIds = proposed.appRuleSnapshot.appRules
        .filter { !it.rolloverEnabled && it.id in rolloverRuleIds }
        .map { it.id }
        .toSet()
    if (disabledRuleIds.isEmpty() && stoppedRolloverIds.isEmpty()) return proposed

    val useDayId = ConfigurableUseDayCalculator(resetTime = current.useDayResetTime).idAt(nowMs)
    val withLocalRuntime = proposed.copy(
        appRuleOverrideState = current.appRuleOverrideState,
        appRuleRolloverState = current.appRuleRolloverState,
        pluginTimes = current.pluginTimes.mapValues { (id, state) ->
            if (state.linkedRuleId !in stoppedRolloverIds) return@mapValues state
            val factory = PluginCatalog.factories.find { it.id == id } ?: return@mapValues state
            val data = factory.onLinkedRolloverDisabled(state.data, useDayId)
            if (data == state.data) state
            else state.copy(data = data, revision = java.util.UUID.randomUUID().toString())
        }
    )
    return withLocalRuntime.clearGuardianExtraTimeForRules(disabledRuleIds, useDayId)
}

/** Applies only requested OFF transitions while unrelated weakening changes remain pending. */
internal fun applyImmediateGuardianExtraTimeDisables(
    current: Settings,
    proposed: Settings,
    result: Settings,
    nowMs: Long
): Settings {
    val proposedRulesById = proposed.appRuleSnapshot.appRules.associateBy { it.id }
    val immediatelyDisabledRules = current.appRuleSnapshot.appRules.map { currentRule ->
        val proposedRule = proposedRulesById[currentRule.id]
        if (currentRule.guardianExtraTimeAllowed &&
            proposedRule?.guardianExtraTimeAllowed == false
        ) {
            currentRule.copy(guardianExtraTimeAllowed = false)
        } else {
            currentRule
        }
    }
    val immediatelyEffective = result.copy(
        appRuleSnapshot = current.appRuleSnapshot.copy(appRules = immediatelyDisabledRules)
    )
    return applyGuardianExtraTimeRevocations(current, immediatelyEffective, nowMs)
}
