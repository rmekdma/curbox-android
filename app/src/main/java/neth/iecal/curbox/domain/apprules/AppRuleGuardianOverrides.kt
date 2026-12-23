package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleGuardianSkip
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.Settings

/** Pure operations for rule-scoped guardian approvals. */
object AppRuleGuardianOverrides {
    /**
     * Returns only structurally valid records of the requested use day, or none if the state
     * belongs to another reset generation. Expired skip intervals intentionally stay in the
     * state: they are the durable ledger that subtracts foreground time that happened while the
     * rule was skipped.
     */
    @Suppress("UNUSED_PARAMETER")
    fun normalize(
        state: AppRuleOverrideState,
        useDayId: String,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long = 0L
    ): AppRuleOverrideState =
        state.validRecords(useDayId, useDayGenerationStartedAtMs) { _, day -> day == useDayId }

    /**
     * The stored state to write an approval into [useDayId] on top of. Besides that day's records
     * it keeps those of a rollover rule's last settled day, which settlement has yet to read.
     * Overlapping and adjacent skip intervals of one rule and day merge without losing their
     * exclusion history.
     */
    fun compact(settings: Settings, useDayId: String): AppRuleOverrideState {
        val unsettled = settings.appRuleSnapshot.appRules
            // The same rules AppRuleRolloverCoordinator reads records for, paused ones included.
            .filter { it.guardianExtraTimeAllowed && it.rolloverEnabled }
            .mapNotNull { rule ->
                settings.appRuleRolloverState.pools[rule.id]
                    ?.let { rule.id to it.lastSettledUseDayId }
            }
            .toSet()
        val kept = settings.appRuleOverrideState.validRecords(
            useDayId,
            settings.useDayGenerationStartedAtMs
        ) { ruleId, day -> day == useDayId || (ruleId to day) in unsettled }
        val merged = kept.skips
            .groupBy { it.ruleId to it.useDayId }
            .values
            .flatMap { intervals ->
                intervals.sortedWith(compareBy<AppRuleGuardianSkip> { it.skipFromMs }
                    .thenBy { it.skipUntilMs })
                    .fold(mutableListOf<AppRuleGuardianSkip>()) { result, interval ->
                        val previous = result.lastOrNull()
                        if (previous != null && interval.skipFromMs <= previous.skipUntilMs) {
                            result[result.lastIndex] = previous.copy(
                                skipUntilMs = maxOf(previous.skipUntilMs, interval.skipUntilMs)
                            )
                        } else {
                            result += interval
                        }
                        result
                    }
            }
            .sortedWith(compareBy<AppRuleGuardianSkip> { it.ruleId }.thenBy { it.skipFromMs })
        return kept.copy(skips = merged)
    }

    private fun AppRuleOverrideState.validRecords(
        useDayId: String,
        generationStartedAtMs: Long,
        keep: (ruleId: String, useDayId: String) -> Boolean
    ): AppRuleOverrideState {
        if (useDayGenerationStartedAtMs != generationStartedAtMs) {
            return AppRuleOverrideState(
                useDayId = useDayId,
                useDayGenerationStartedAtMs = generationStartedAtMs
            )
        }
        return copy(
            useDayId = useDayId,
            grants = grants.filter {
                it.ruleId.isNotBlank() &&
                    keep(it.ruleId, it.useDayId) &&
                    it.grantedMillis > 0L &&
                    it.grantedAtMs >= 0L
            },
            skips = skips.filter {
                it.ruleId.isNotBlank() &&
                    keep(it.ruleId, it.useDayId) &&
                    it.skipFromMs >= 0L &&
                    it.skipUntilMs > it.skipFromMs
            }
        )
    }

    /** Repeated grants accumulate without replacing an earlier grant. */
    fun grant(
        state: AppRuleOverrideState,
        ruleId: String,
        useDayId: String,
        grantedMillis: Long,
        grantedAtMs: Long,
        useDayGenerationStartedAtMs: Long = 0L,
        isFromAccumulatedPool: Boolean = false
    ): AppRuleOverrideState {
        require(ruleId.isNotBlank()) { "rule id must not be blank" }
        require(useDayId.isNotBlank()) { "use day id must not be blank" }
        require(grantedMillis > 0L) { "grant must be positive" }
        val current = state.forUseDay(useDayId, useDayGenerationStartedAtMs)
        return current.copy(
            grants = current.grants + AppRuleGuardianGrant(
                ruleId = ruleId,
                useDayId = useDayId,
                grantedAtMs = grantedAtMs.coerceAtLeast(0L),
                grantedMillis = grantedMillis,
                isFromAccumulatedPool = isFromAccumulatedPool
            )
        )
    }

    /** A skip is never allowed to cross the current use-day reset. */
    fun skipUntil(
        state: AppRuleOverrideState,
        ruleId: String,
        useDayId: String,
        selectedUntilMs: Long,
        nextResetAtMs: Long,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long = 0L
    ): AppRuleOverrideState {
        require(ruleId.isNotBlank()) { "rule id must not be blank" }
        require(useDayId.isNotBlank()) { "use day id must not be blank" }
        require(nextResetAtMs > nowMs) { "next reset must be in the future" }
        val current = state.forUseDay(useDayId, useDayGenerationStartedAtMs)
        val capped = selectedUntilMs.coerceIn(nowMs, nextResetAtMs)
        if (capped <= nowMs) return current
        return current.copy(
            skips = current.skips + AppRuleGuardianSkip(
                ruleId = ruleId,
                useDayId = useDayId,
                skipUntilMs = capped,
                skipFromMs = nowMs
            )
        )
    }

    fun grantMillisForRule(
        state: AppRuleOverrideState,
        ruleId: String,
        useDayId: String,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long = 0L,
        includeAccumulatedGrants: Boolean = true
    ): Long = grantsForRule(state, ruleId, useDayId, nowMs, useDayGenerationStartedAtMs, includeAccumulatedGrants)
        .fold(0L) { total, grant ->
            if (Long.MAX_VALUE - total < grant.grantedMillis) Long.MAX_VALUE
            else total + grant.grantedMillis
        }

    fun grantsForRule(
        state: AppRuleOverrideState,
        ruleId: String,
        useDayId: String,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long = 0L,
        includeAccumulatedGrants: Boolean = true
    ): List<AppRuleGuardianGrant> = normalize(
        state,
        useDayId,
        nowMs,
        useDayGenerationStartedAtMs
    ).grants.filter {
        it.ruleId == ruleId &&
            it.grantedAtMs <= nowMs &&
            (includeAccumulatedGrants || !it.isFromAccumulatedPool)
    }

    fun skipsForRule(
        state: AppRuleOverrideState,
        ruleId: String,
        useDayId: String,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long = 0L
    ): List<AppRuleGuardianSkip> = normalize(
        state,
        useDayId,
        nowMs,
        useDayGenerationStartedAtMs
    ).skips.filter { it.ruleId == ruleId }

    fun isSkipped(
        state: AppRuleOverrideState,
        ruleId: String,
        useDayId: String,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long = 0L
    ): Boolean = skipsForRule(state, ruleId, useDayId, nowMs, useDayGenerationStartedAtMs)
        .any { it.skipFromMs <= nowMs && it.skipUntilMs > nowMs }

    /** Earliest start or end boundary that should wake the service even with zero quota left. */
    fun nextSkipBoundaryMs(
        state: AppRuleOverrideState,
        useDayId: String,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long = 0L,
        ruleIds: Set<String>? = null
    ): Long? = normalize(state, useDayId, nowMs, useDayGenerationStartedAtMs).skips
        .asSequence()
        .filter { ruleIds == null || it.ruleId in ruleIds }
        .flatMap { skip -> sequenceOf(skip.skipFromMs, skip.skipUntilMs) }
        .filter { it > nowMs }
        .minOrNull()
}
