package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleConditionProgress
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleGuardianSkip
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.UseDay
import neth.iecal.curbox.utils.UseDayCalculator
import neth.iecal.curbox.utils.UseDayResetTime
import java.time.ZoneId

data class AppRuleEvaluation(
    val ruleId: String,
    val isApplicable: Boolean,
    val isActive: Boolean,
    val usedMillis: Long,
    val allowanceMillis: Long,
    val remainingMillis: Long,
    val isAllowed: Boolean,
    val validationErrors: List<String> = emptyList(),
    val contributorUsageMillis: Long = 0L,
    val conditionRequiredMillis: Long = 0L,
    val conditionEnabled: Boolean = false,
    val isConditionMet: Boolean = true,
    val directAllowanceMillis: Long = 0L,
    val earnedAllowanceMillis: Long = 0L,
    val guardianAllowanceMillis: Long = 0L,
    val guardianUsedMillis: Long = 0L,
    val guardianRemainingMillis: Long = 0L,
    val isSkipped: Boolean = false,
    val conditionProgresses: List<AppRuleConditionProgress> = emptyList(),
    val isAllowanceExhausted: Boolean = false,
    val earnedAllowanceEnabled: Boolean = false,
    val skippedUsageMillis: Long = 0L
) {
    val effectiveAllowanceMillis: Long
        get() = if (isConditionMet) allowanceMillis else AppRuleEvaluator.safeAdd(directAllowanceMillis, guardianAllowanceMillis)
}

data class AppRulesEvaluation(
    val isAllowed: Boolean,
    val denyingRules: List<AppRuleEvaluation>,
    val evaluations: List<AppRuleEvaluation>
)

/** Pure rule decision boundary used by both the service and JVM unit tests. */
object AppRuleEvaluator {

    private data class SessionInterval(val packageName: String, val start: Long, val end: Long)

    private data class AllowanceAllocation(
        val baseRemainingMillis: Long,
        val guardianUsedMillis: Long,
        val guardianRemainingMillis: Long
    )

    private data class UseDayAccounting(
        val contributorUsageMillis: Long,
        val conditionRequiredMillis: Long,
        val conditionProgresses: List<AppRuleConditionProgress>,
        val isConditionMet: Boolean,
        val directAllowanceMillis: Long,
        val earnedAllowanceMillis: Long,
        val baseAllowanceMillis: Long,
        val guardianAllowanceMillis: Long,
        val usageIntervals: List<SessionInterval>,
        val effectiveUsageIntervals: List<SessionInterval>,
        val allocation: AllowanceAllocation
    )

    private data class ContributorResolution(
        val packages: Set<String>,
        val packagesByGroupId: Map<String, Set<String>> = emptyMap(),
        val groupNamesById: Map<String, String> = emptyMap(),
        val missingGroupIds: Set<String>
    )

    fun evaluate(
        snapshot: AppRuleSnapshot,
        packageName: String,
        useDayId: String,
        sessions: Iterable<ForegroundSession>,
        nowMs: Long,
        zone: ZoneId = EnforcementClock.zone(),
        useDayCalculator: UseDayCalculator = ConfigurableUseDayCalculator(zone),
        useDayGenerationStartedAtMs: Long = 0L,
        essentialExcludedPackages: Set<String> = emptySet(),
        overrides: AppRuleOverrideState = AppRuleOverrideState()
    ): AppRulesEvaluation {
        val validationErrors = snapshot.validate()
        if (validationErrors.isNotEmpty()) {
            return AppRulesEvaluation(
                isAllowed = false,
                denyingRules = snapshot.appRules.filter { it.isActive }.map { rule ->
                    AppRuleEvaluation(
                        ruleId = rule.id,
                        isApplicable = true,
                        isActive = false,
                        usedMillis = 0L,
                        allowanceMillis = 0L,
                        remainingMillis = 0L,
                        isAllowed = false,
                        validationErrors = validationErrors
                    )
                },
                evaluations = emptyList()
            )
        }

        val sessionList = sessions.toList()
        val membershipResolver = AppRuleMembershipResolver(snapshot)
        // The evaluated package is the only package an all-apps scope needs here. It is passed as
        // the foreground fallback, which does not expand explicit group scopes.
        val evaluations = snapshot.appRules
            .filter { it.isActive }
            .mapNotNull { rule ->
                val packages = membershipResolver.targetPackagesAt(
                    rule = rule,
                    atMs = nowMs,
                    essentialExcludedPackages = essentialExcludedPackages,
                    foregroundPackageFallback = packageName
                )
                if (packageName !in packages) return@mapNotNull null
                val contributorResolution = resolveContributors(snapshot, rule)
                evaluateRule(
                    rule = rule,
                    targetPackages = packages,
                    useDayId = useDayId,
                    sessions = sessionList,
                    nowMs = nowMs,
                    zone = zone,
                    useDayCalculator = useDayCalculator,
                    useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
                    contributorPackages = contributorResolution.packages,
                    contributorPackagesByGroupId = contributorResolution.packagesByGroupId,
                    contributorGroupNamesById = contributorResolution.groupNamesById,
                    missingContributorGroupIds = contributorResolution.missingGroupIds,
                    overrides = overrides,
                    membershipResolver = membershipResolver,
                    membershipEssentialExcludedPackages = essentialExcludedPackages
                )
            }
        return AppRulesEvaluation(
            isAllowed = evaluations.all { it.isAllowed },
            denyingRules = evaluations.filterNot { it.isAllowed },
            evaluations = evaluations
        )
    }

    /** Evaluates one persisted rule for display or other callers that need its full breakdown. */
    fun evaluateRuleForSnapshot(
        snapshot: AppRuleSnapshot,
        rule: AppRule,
        useDayId: String,
        sessions: Iterable<ForegroundSession>,
        nowMs: Long,
        zone: ZoneId = EnforcementClock.zone(),
        useDayCalculator: UseDayCalculator = ConfigurableUseDayCalculator(zone),
        useDayGenerationStartedAtMs: Long = 0L,
        availablePackages: Set<String> = emptySet(),
        essentialExcludedPackages: Set<String> = emptySet(),
        overrides: AppRuleOverrideState = AppRuleOverrideState()
    ): AppRuleEvaluation {
        val sessionList = sessions.toList()
        val membershipResolver = AppRuleMembershipResolver(snapshot)
        val targetPackages = membershipResolver.targetPackagesAt(
            rule = rule,
            atMs = nowMs,
            launchablePackages = availablePackages,
            essentialExcludedPackages = essentialExcludedPackages
        )
        val contributorResolution = resolveContributors(snapshot, rule)
        return evaluateRule(
            rule = rule,
            targetPackages = targetPackages,
            useDayId = useDayId,
            sessions = sessionList,
            nowMs = nowMs,
            zone = zone,
            useDayCalculator = useDayCalculator,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            contributorPackages = contributorResolution.packages,
            contributorPackagesByGroupId = contributorResolution.packagesByGroupId,
            contributorGroupNamesById = contributorResolution.groupNamesById,
            missingContributorGroupIds = contributorResolution.missingGroupIds,
            overrides = overrides,
            membershipResolver = membershipResolver,
            membershipEssentialExcludedPackages = essentialExcludedPackages
        )
    }

    fun evaluateRule(
        rule: AppRule,
        targetPackages: Set<String>,
        useDayId: String,
        sessions: Iterable<ForegroundSession>,
        nowMs: Long,
        zone: ZoneId = EnforcementClock.zone(),
        useDayCalculator: UseDayCalculator = ConfigurableUseDayCalculator(zone),
        useDayGenerationStartedAtMs: Long = 0L,
        contributorPackages: Set<String> = emptySet(),
        contributorPackagesByGroupId: Map<String, Set<String>> = emptyMap(),
        contributorGroupNamesById: Map<String, String> = emptyMap(),
        missingContributorGroupIds: Set<String> = emptySet(),
        overrides: AppRuleOverrideState = AppRuleOverrideState(),
        membershipResolver: AppRuleMembershipResolver? = null,
        membershipEssentialExcludedPackages: Set<String> = emptySet()
    ): AppRuleEvaluation {
        val activeWindow = AppRuleSchedule.activeWindow(rule, nowMs, zone)
        val accounting = accountForUseDay(
            rule = rule,
            targetPackages = targetPackages,
            useDayId = useDayId,
            sessions = sessions.toList(),
            nowMs = nowMs,
            zone = zone,
            useDayCalculator = useDayCalculator,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            contributorPackages = contributorPackages,
            contributorPackagesByGroupId = contributorPackagesByGroupId,
            contributorGroupNamesById = contributorGroupNamesById,
            missingContributorGroupIds = missingContributorGroupIds,
            overrides = overrides,
            membershipResolver = membershipResolver,
            membershipEssentialExcludedPackages = membershipEssentialExcludedPackages
        )
        val contributorUsageMillis = accounting.contributorUsageMillis
        val conditionProgresses = accounting.conditionProgresses
        val isConditionMet = accounting.isConditionMet
        val earnedAllowanceMillis = accounting.earnedAllowanceMillis
        val allowanceMillis = accounting.baseAllowanceMillis
        val guardianAllowanceMillis = accounting.guardianAllowanceMillis
        val allocation = accounting.allocation
        val directAllowanceMillis = accounting.directAllowanceMillis
        val conditionRequiredMillis = accounting.conditionRequiredMillis
        val hasMissingContributor = missingContributorGroupIds.isNotEmpty()
        val validationErrors = missingContributorGroupIds.map { groupId ->
            "App rule ${rule.id} references a missing contributor app group $groupId"
        }
        val isSkipped = AppRuleGuardianOverrides.isSkipped(
            overrides,
            rule.id,
            useDayId,
            nowMs,
            useDayGenerationStartedAtMs
        )
        val usedMillis = accounting.effectiveUsageIntervals.sumOf { it.end - it.start }
        val skippedUsageMillis = accounting.usageIntervals.sumOf { it.end - it.start } - usedMillis
        if (activeWindow == null) {
            return AppRuleEvaluation(
                ruleId = rule.id,
                isApplicable = true,
                isActive = false,
                usedMillis = usedMillis,
                skippedUsageMillis = skippedUsageMillis,
                allowanceMillis = safeAdd(allowanceMillis, guardianAllowanceMillis),
                remainingMillis = safeAdd(allowanceMillis, guardianAllowanceMillis),
                isAllowed = !hasMissingContributor,
                validationErrors = validationErrors,
                contributorUsageMillis = contributorUsageMillis,
                conditionRequiredMillis = conditionRequiredMillis,
                conditionEnabled = rule.usageConditionEnabled,
                isConditionMet = isConditionMet,
                directAllowanceMillis = directAllowanceMillis,
                earnedAllowanceMillis = earnedAllowanceMillis,
                guardianAllowanceMillis = guardianAllowanceMillis,
                guardianRemainingMillis = guardianAllowanceMillis,
                isSkipped = isSkipped,
                conditionProgresses = conditionProgresses,
                isAllowanceExhausted = false,
                earnedAllowanceEnabled = rule.earnedAllowanceEnabled
            )
        }

        val remainingMillis = safeAdd(allocation.baseRemainingMillis, allocation.guardianRemainingMillis)
        val potentialAllowanceMillis = if (hasMissingContributor) {
            0L
        } else {
            safeAdd(safeAdd(directAllowanceMillis, earnedAllowanceMillis), guardianAllowanceMillis)
        }
        val isAllowanceExhausted = !isSkipped && !hasMissingContributor && usedMillis >= potentialAllowanceMillis
        return AppRuleEvaluation(
            ruleId = rule.id,
            isApplicable = true,
            isActive = true,
            usedMillis = usedMillis,
            skippedUsageMillis = skippedUsageMillis,
            allowanceMillis = safeAdd(allowanceMillis, guardianAllowanceMillis),
            remainingMillis = remainingMillis,
            isAllowed = !hasMissingContributor && (isSkipped || remainingMillis > 0L),
            validationErrors = validationErrors,
            contributorUsageMillis = contributorUsageMillis,
            conditionRequiredMillis = conditionRequiredMillis,
            conditionEnabled = rule.usageConditionEnabled,
            isConditionMet = isConditionMet,
            directAllowanceMillis = directAllowanceMillis,
            earnedAllowanceMillis = earnedAllowanceMillis,
            guardianAllowanceMillis = guardianAllowanceMillis,
            guardianUsedMillis = allocation.guardianUsedMillis,
            guardianRemainingMillis = allocation.guardianRemainingMillis,
            isSkipped = isSkipped,
            conditionProgresses = conditionProgresses,
            isAllowanceExhausted = isAllowanceExhausted,
            earnedAllowanceEnabled = rule.earnedAllowanceEnabled
        )
    }

    /**
     * What [rule] has counted on [useDayId] up to [nowMs]: contributor conditions, the allowance
     * they open, the charged use and what is left of each grant. Live decisions and the end of day
     * settlement both read it, so settlement cannot return time the rule already charged.
     */
    private fun accountForUseDay(
        rule: AppRule,
        targetPackages: Set<String>,
        useDayId: String,
        sessions: List<ForegroundSession>,
        nowMs: Long,
        zone: ZoneId,
        useDayCalculator: UseDayCalculator,
        useDayGenerationStartedAtMs: Long,
        contributorPackages: Set<String>,
        contributorPackagesByGroupId: Map<String, Set<String>>,
        contributorGroupNamesById: Map<String, String>,
        missingContributorGroupIds: Set<String>,
        overrides: AppRuleOverrideState,
        membershipResolver: AppRuleMembershipResolver?,
        membershipEssentialExcludedPackages: Set<String>
    ): UseDayAccounting {
        val directAllowanceMillis = rule.allowedMinutes
            .coerceAtLeast(0L)
            .coerceAtMost(Long.MAX_VALUE / MILLIS_PER_MINUTE) * MILLIS_PER_MINUTE
        val conditionRequiredMillis = rule.usageConditionMinutes
            .coerceAtLeast(0L)
            .coerceAtMost(Long.MAX_VALUE / MILLIS_PER_MINUTE) * MILLIS_PER_MINUTE
        val contributorUsageMillis = usageMillisForPackages(
            sessions = sessions,
            packageNames = contributorPackages,
            useDayId = useDayId,
            nowMs = nowMs,
            zone = zone,
            useDayCalculator = useDayCalculator,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            membershipPredicate = membershipResolver?.let { resolver ->
                { packageName: String, atMs: Long ->
                    packageName in resolver.contributorPackagesAt(rule, atMs)
                }
            },
            membershipBoundaries = membershipResolver
                ?.targetAndContributorBoundaries(rule)
                .orEmpty()
        )
        val conditionProgresses = mutableListOf<AppRuleConditionProgress>()
        val totalConditionMet = !rule.usageConditionEnabled || conditionRequiredMillis <= 0L || contributorUsageMillis >= conditionRequiredMillis
        if (rule.usageConditionEnabled && conditionRequiredMillis > 0L) {
            conditionProgresses += AppRuleConditionProgress(
                conditionId = AppRuleConditionProgress.CONDITION_ID_TOTAL,
                conditionName = "",
                currentMillis = contributorUsageMillis,
                requiredMillis = conditionRequiredMillis,
                isMet = totalConditionMet,
                isTotalCondition = true
            )
        }

        val effectiveGroupConditions = rule.effectiveContributorGroupConditionMinutes()
        var groupConditionsMet = true
        rule.effectiveContributorGroupIds().forEach { groupId ->
            val requiredMinutes = effectiveGroupConditions[groupId] ?: 0L
            if (requiredMinutes <= 0L) return@forEach
            val isMissing = groupId in missingContributorGroupIds
            val groupRequiredMillis = requiredMinutes.coerceAtMost(Long.MAX_VALUE / MILLIS_PER_MINUTE) * MILLIS_PER_MINUTE
            val groupUsageMillis = if (isMissing) {
                0L
            } else {
                usageMillisForPackages(
                    sessions = sessions,
                    packageNames = contributorPackagesByGroupId[groupId].orEmpty(),
                    useDayId = useDayId,
                    nowMs = nowMs,
                    zone = zone,
                    useDayCalculator = useDayCalculator,
                    useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
                    membershipPredicate = membershipResolver?.let { resolver ->
                        { packageName: String, atMs: Long ->
                            packageName in resolver.packagesForGroupAt(groupId, atMs)
                        }
                    },
                    membershipBoundaries = membershipResolver?.targetAndContributorBoundaries(rule).orEmpty()
                )
            }
            val isMet = !isMissing && groupUsageMillis >= groupRequiredMillis
            if (!isMet) {
                groupConditionsMet = false
            }
            if (rule.usageConditionEnabled) {
                conditionProgresses += AppRuleConditionProgress(
                    conditionId = groupId,
                    conditionName = contributorGroupNamesById[groupId].orEmpty(),
                    currentMillis = groupUsageMillis,
                    requiredMillis = groupRequiredMillis,
                    isMet = isMet,
                    isTotalCondition = false
                )
            }
        }
        val isConditionMet = !rule.usageConditionEnabled || (totalConditionMet && groupConditionsMet)
        val hasMissingContributor = missingContributorGroupIds.isNotEmpty()
        val earnedAllowanceMillis = if (
            rule.earnedAllowanceEnabled && isConditionMet && !hasMissingContributor
        ) {
            contributorUsageMillis
        } else {
            0L
        }
        val allowanceMillis = if (hasMissingContributor || !isConditionMet) {
            0L
        } else {
            safeAdd(directAllowanceMillis, earnedAllowanceMillis)
        }
        val grants = if (rule.guardianExtraTimeAllowed) {
            AppRuleGuardianOverrides.grantsForRule(
                overrides,
                rule.id,
                useDayId,
                nowMs,
                useDayGenerationStartedAtMs
            )
        } else {
            emptyList()
        }
        val skipIntervals = AppRuleGuardianOverrides.skipsForRule(
            overrides,
            rule.id,
            useDayId,
            nowMs,
            useDayGenerationStartedAtMs
        )
        val guardianAllowanceMillis = grants.fold(0L) { total, grant ->
            safeAdd(total, grant.grantedMillis)
        }
        val usageWindows = AppRuleSchedule.usageWindowsForUseDay(
            rule,
            useDayId,
            zone,
            useDayCalculator.resetTime
        )
        // A package may be represented by more than one persisted row after a process restart or
        // a visibility reconciliation. Merge its intervals first so duplicate rows cannot charge
        // the same visible package twice.
        val intervalsByPackage = sessionIntervals(
            sessions = sessions,
            useDayId = useDayId,
            nowMs = nowMs,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            candidatePackages = targetPackages,
            membershipPredicate = membershipResolver?.let { resolver ->
                { packageName: String, atMs: Long ->
                    packageName in resolver.targetPackagesAt(
                        rule,
                        atMs,
                        // Time already used must stay charged after the app is uninstalled or
                        // before the listing catches up, so today's listing does not filter it.
                        launchablePackages = setOf(packageName),
                        essentialExcludedPackages = membershipEssentialExcludedPackages
                    )
                }
            },
            membershipBoundaries = membershipResolver
                ?.targetAndContributorBoundaries(rule)
                .orEmpty()
        )
        val usageIntervals = intervalsByPackage.values.flatMap { intervals ->
            mergeIntervals(intervals).flatMap { interval ->
                usageWindows.mapNotNull { window ->
                    val start = maxOf(interval.start, window.startMs)
                    val end = minOf(interval.end, window.endMs)
                    if (start < end) SessionInterval(interval.packageName, start, end) else null
                }
            }
        }.sortedBy { it.start }
        val (effectiveUsageIntervals, allocation) = allocateWithSkips(
            usageIntervals = usageIntervals,
            skipIntervals = skipIntervals,
            baseAllowanceMillis = allowanceMillis,
            grants = grants
        )
        return UseDayAccounting(
            contributorUsageMillis = contributorUsageMillis,
            conditionRequiredMillis = conditionRequiredMillis,
            conditionProgresses = conditionProgresses,
            isConditionMet = isConditionMet,
            directAllowanceMillis = directAllowanceMillis,
            earnedAllowanceMillis = earnedAllowanceMillis,
            baseAllowanceMillis = allowanceMillis,
            guardianAllowanceMillis = guardianAllowanceMillis,
            usageIntervals = usageIntervals,
            effectiveUsageIntervals = effectiveUsageIntervals,
            allocation = allocation
        )
    }

    fun evaluateRule(
        rule: AppRule,
        targetPackages: Set<String>,
        useDayId: String,
        sessions: Iterable<ForegroundSession>,
        nowMs: Long,
        resetTime: UseDayResetTime,
        zone: ZoneId = EnforcementClock.zone(),
        useDayGenerationStartedAtMs: Long = 0L,
        contributorPackages: Set<String> = emptySet(),
        contributorPackagesByGroupId: Map<String, Set<String>> = emptyMap(),
        missingContributorGroupIds: Set<String> = emptySet(),
        overrides: AppRuleOverrideState = AppRuleOverrideState()
    ): AppRuleEvaluation = evaluateRule(
        rule = rule,
        targetPackages = targetPackages,
        useDayId = useDayId,
        sessions = sessions,
        nowMs = nowMs,
        zone = zone,
        useDayCalculator = ConfigurableUseDayCalculator(zone, resetTime),
        useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
        contributorPackages = contributorPackages,
        contributorPackagesByGroupId = contributorPackagesByGroupId,
        missingContributorGroupIds = missingContributorGroupIds,
        overrides = overrides
    )

    fun evaluateWithResetTime(
        snapshot: AppRuleSnapshot,
        packageName: String,
        useDayId: String,
        sessions: Iterable<ForegroundSession>,
        nowMs: Long,
        resetTime: UseDayResetTime,
        zone: ZoneId = EnforcementClock.zone(),
        useDayGenerationStartedAtMs: Long = 0L,
        essentialExcludedPackages: Set<String> = emptySet(),
        overrides: AppRuleOverrideState = AppRuleOverrideState()
    ): AppRulesEvaluation = evaluate(
        snapshot = snapshot,
        packageName = packageName,
        useDayId = useDayId,
        sessions = sessions,
        nowMs = nowMs,
        zone = zone,
        useDayCalculator = ConfigurableUseDayCalculator(zone, resetTime),
        useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
        essentialExcludedPackages = essentialExcludedPackages,
        overrides = overrides
    )

    fun evaluate(
        snapshot: AppRuleSnapshot,
        packageName: String,
        useDayId: String,
        sessions: Iterable<ForegroundSession>,
        nowMs: Long,
        resetTime: UseDayResetTime,
        zone: ZoneId = EnforcementClock.zone(),
        useDayGenerationStartedAtMs: Long = 0L,
        essentialExcludedPackages: Set<String> = emptySet(),
        overrides: AppRuleOverrideState = AppRuleOverrideState()
    ): AppRulesEvaluation = evaluateWithResetTime(
        snapshot = snapshot,
        packageName = packageName,
        useDayId = useDayId,
        sessions = sessions,
        nowMs = nowMs,
        resetTime = resetTime,
        zone = zone,
        useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
        essentialExcludedPackages = essentialExcludedPackages,
        overrides = overrides
    )

    private fun overlapMillis(
        leftStart: Long,
        leftEnd: Long,
        rightStart: Long,
        rightEnd: Long
    ): Long {
        if (leftEnd <= leftStart || rightEnd <= rightStart) return 0L
        return (minOf(leftEnd, rightEnd) - maxOf(leftStart, rightStart)).coerceAtLeast(0L)
    }

    private fun resolveContributors(
        snapshot: AppRuleSnapshot,
        rule: AppRule
    ): ContributorResolution {
        val groupsById = snapshot.appGroups.associateBy { it.id.trim() }
        val packages = linkedSetOf<String>()
        val packagesByGroupId = mutableMapOf<String, Set<String>>()
        val groupNamesById = mutableMapOf<String, String>()
        val missing = linkedSetOf<String>()
        rule.effectiveContributorGroupIds().forEach { groupId ->
            val group = groupsById[groupId]
            if (group == null) {
                missing += groupId
            } else {
                groupNamesById[groupId] = group.name
                val groupPackages = group.selectedPackages.map(String::trim)
                    .filter(String::isNotEmpty)
                    .toSet()
                packagesByGroupId[groupId] = groupPackages
                packages.addAll(groupPackages)
            }
        }
        return ContributorResolution(packages, packagesByGroupId, groupNamesById, missing)
    }

    private fun usageMillisForPackages(
        sessions: Iterable<ForegroundSession>,
        packageNames: Set<String>,
        useDayId: String,
        nowMs: Long,
        zone: ZoneId,
        useDayCalculator: UseDayCalculator,
        useDayGenerationStartedAtMs: Long,
        membershipPredicate: ((String, Long) -> Boolean)? = null,
        membershipBoundaries: Set<Long> = emptySet()
    ): Long {
        if (packageNames.isEmpty() && membershipPredicate == null) return 0L
        val useDayWindow = UseDay.windowFor(useDayId, zone, useDayCalculator.resetTime)
        val intervalsByPackage = sessionIntervals(
            sessions = sessions,
            useDayId = useDayId,
            nowMs = nowMs,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            candidatePackages = packageNames,
            membershipPredicate = membershipPredicate,
            membershipBoundaries = membershipBoundaries,
            startFloorMs = useDayWindow.first,
            endCeilingMs = useDayWindow.last + 1L
        )
        return intervalsByPackage.values.sumOf { intervals ->
            mergeIntervals(intervals).sumOf { it.end - it.start }
        }
    }

    /**
     * Splits a persisted session at every membership boundary before deciding whether each piece
     * belongs to a target or contributor. This is what makes NOW and current-use-day-start edits
     * symmetric for additions and removals, including sessions that straddle the edit instant.
     */
    private fun sessionIntervals(
        sessions: Iterable<ForegroundSession>,
        useDayId: String,
        nowMs: Long,
        useDayGenerationStartedAtMs: Long,
        candidatePackages: Set<String>,
        membershipPredicate: ((String, Long) -> Boolean)? = null,
        membershipBoundaries: Set<Long> = emptySet(),
        startFloorMs: Long = Long.MIN_VALUE,
        endCeilingMs: Long = Long.MAX_VALUE
    ): Map<String, List<SessionInterval>> {
        val result = linkedMapOf<String, MutableList<SessionInterval>>()
        sessions.forEach { session ->
            if (session.useDayId != useDayId ||
                (useDayGenerationStartedAtMs > 0L &&
                    session.useDayGenerationStartedAtMs < useDayGenerationStartedAtMs)
            ) return@forEach
            val start = maxOf(session.startedAtMs, startFloorMs)
            val end = minOf(session.endedAtMs ?: nowMs, nowMs, endCeilingMs)
            if (end <= start) return@forEach
            if (membershipPredicate == null && session.packageName !in candidatePackages) {
                return@forEach
            }
            val points = buildList {
                add(start)
                membershipBoundaries
                    .filter { it > start && it < end }
                    .forEach(::add)
                add(end)
            }.distinct().sorted()
            points.zipWithNext().forEach pieceLoop@{ (pieceStart, pieceEnd) ->
                if (pieceEnd <= pieceStart) return@pieceLoop
                val belongs = if (membershipPredicate == null) {
                    session.packageName in candidatePackages
                } else {
                    membershipPredicate(session.packageName, pieceStart)
                }
                if (belongs) {
                    result.getOrPut(session.packageName) { mutableListOf() }
                        .add(SessionInterval(session.packageName, pieceStart, pieceEnd))
                }
            }
        }
        return result
    }

    private fun mergeIntervals(intervals: List<SessionInterval>): List<SessionInterval> =
        intervals.sortedBy { it.start }.fold(mutableListOf()) { result, interval ->
            val previous = result.lastOrNull()
            if (previous != null && interval.start <= previous.end) {
                result[result.lastIndex] = SessionInterval(
                    previous.packageName,
                    previous.start,
                    maxOf(previous.end, interval.end)
                )
            } else {
                result += interval
            }
            result
        }

    private fun subtractIntervals(
        interval: SessionInterval,
        exclusions: List<SessionInterval>
    ): List<SessionInterval> {
        var remaining = listOf(interval)
        exclusions.sortedBy { it.start }.forEach { exclusion ->
            remaining = remaining.flatMap { candidate ->
                if (exclusion.end <= candidate.start || exclusion.start >= candidate.end) {
                    listOf(candidate)
                } else {
                    buildList {
                        if (candidate.start < exclusion.start) {
                            add(candidate.copy(end = exclusion.start.coerceAtMost(candidate.end)))
                        }
                        if (exclusion.end < candidate.end) {
                            add(candidate.copy(start = exclusion.end.coerceAtLeast(candidate.start)))
                        }
                    }.filter { it.start < it.end }
                }
            }
        }
        return remaining
    }

    /**
     * Allocates visible foreground time in chronological order. Direct and earned allowance is
     * consumed first; only time after a grant was issued can consume that grant. This is what
     * makes a grant issued during an inactive rule window usable in the next window, while old
     * usage cannot retroactively spend it.
     */
    private fun allocateAllowance(
        usageIntervals: List<SessionInterval>,
        baseAllowanceMillis: Long,
        grants: List<AppRuleGuardianGrant>
    ): AllowanceAllocation {
        var baseRemaining = baseAllowanceMillis
        val grantRemaining = grants
            .sortedBy { it.grantedAtMs }
            .map { it to it.grantedMillis.coerceAtLeast(0L) }
            .toMutableList()
        var guardianUsed = 0L

        usageIntervals.forEach { interval ->
            val cutPoints = buildList {
                add(interval.start)
                grants.forEach { grant ->
                    if (grant.grantedAtMs > interval.start && grant.grantedAtMs < interval.end) {
                        add(grant.grantedAtMs)
                    }
                }
                add(interval.end)
            }.distinct().sorted()
            cutPoints.zipWithNext().forEach segment@{ (start, end) ->
                var remaining = end - start
                if (remaining <= 0L) return@segment
                if (baseRemaining > 0L) {
                    val consumed = minOf(baseRemaining, remaining)
                    baseRemaining -= consumed
                    remaining -= consumed
                }
                if (remaining <= 0L) return@segment
                grantRemaining.indices.forEach grant@{ index ->
                    if (remaining <= 0L) return@grant
                    val (grant, available) = grantRemaining[index]
                    if (grant.grantedAtMs > start || available <= 0L) return@grant
                    val consumed = minOf(available, remaining)
                    grantRemaining[index] = grant to (available - consumed)
                    guardianUsed = safeAdd(guardianUsed, consumed)
                    remaining -= consumed
                }
            }
        }
        val guardianRemaining = grantRemaining.fold(0L) { total, (_, remaining) ->
            safeAdd(total, remaining)
        }
        return AllowanceAllocation(baseRemaining, guardianUsed, guardianRemaining)
    }

    /** Whole minutes of [rule]'s grants on [useDayId] that its use that day did not spend. */
    fun computeUnusedGuardianMinutes(
        rule: AppRule,
        snapshot: AppRuleSnapshot,
        useDayId: String,
        sessions: Iterable<ForegroundSession>,
        overrides: AppRuleOverrideState,
        zone: ZoneId = EnforcementClock.zone(),
        resetTime: UseDayResetTime = UseDayResetTime(),
        useDayGenerationStartedAtMs: Long = 0L,
        essentialExcludedPackages: Set<String> = emptySet()
    ): Long {
        if (!rule.guardianExtraTimeAllowed || !rule.rolloverEnabled) return 0L
        val contributorResolution = resolveContributors(snapshot, rule)
        if (contributorResolution.missingGroupIds.isNotEmpty()) return 0L

        val accounting = accountForUseDay(
            rule = rule,
            // Target membership comes from the resolver at each moment of use.
            targetPackages = emptySet(),
            useDayId = useDayId,
            sessions = sessions.toList(),
            nowMs = Long.MAX_VALUE,
            zone = zone,
            useDayCalculator = ConfigurableUseDayCalculator(zone, resetTime),
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            contributorPackages = contributorResolution.packages,
            contributorPackagesByGroupId = contributorResolution.packagesByGroupId,
            contributorGroupNamesById = contributorResolution.groupNamesById,
            missingContributorGroupIds = contributorResolution.missingGroupIds,
            overrides = overrides,
            membershipResolver = AppRuleMembershipResolver(snapshot),
            membershipEssentialExcludedPackages = essentialExcludedPackages
        )
        return accounting.allocation.guardianRemainingMillis / MILLIS_PER_MINUTE
    }

    private fun allocateWithSkips(
        usageIntervals: List<SessionInterval>,
        skipIntervals: List<AppRuleGuardianSkip>,
        baseAllowanceMillis: Long,
        grants: List<AppRuleGuardianGrant>
    ): Pair<List<SessionInterval>, AllowanceAllocation> {
        val effectiveUsageIntervals = usageIntervals.flatMap { interval ->
            subtractIntervals(interval, skipIntervals.map { skip ->
                SessionInterval("guardian-skip", skip.skipFromMs, skip.skipUntilMs)
            })
        }
        val allocation = allocateAllowance(
            usageIntervals = effectiveUsageIntervals,
            baseAllowanceMillis = baseAllowanceMillis,
            grants = grants
        )
        return effectiveUsageIntervals to allocation
    }

    internal fun safeAdd(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private const val MILLIS_PER_MINUTE = 60_000L
}

