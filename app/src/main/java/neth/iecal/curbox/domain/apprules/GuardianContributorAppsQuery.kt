package neth.iecal.curbox.domain.apprules

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.EnforcementClock
import java.time.Clock
import java.time.ZoneId
import java.time.ZoneOffset

/** One contributor app group the guardian screen shows, with the apps of it that can be opened. */
data class GuardianContributorAppGroup<A>(val id: String, val apps: List<A>)

/**
 * Decides which contributor app groups and apps help with the guardian screen's denial list.
 * [appLookup] turns a package name into what the screen needs to show and open the app, or null
 * when the app cannot be shown. The query never looks inside that value.
 */
class GuardianContributorAppsQuery<A : Any>(
    private val effectiveSettings: Flow<Settings>,
    private val sessionRepository: CurrentUseDaySessionRepository,
    private val packageScopeReader: AppRulePackageScopeReader,
    private val appLookup: (String) -> A?,
    private val clock: Clock = EnforcementJavaClock(ZoneOffset.UTC),
    private val currentZone: () -> ZoneId = { EnforcementClock.zone() }
) {
    /**
     * The groups to show, in the order of the denials and then of each rule's contributor groups,
     * each group once. An app that an app rule denies now is left out, except that rest rules are
     * not judged because only the service knows their progress. Empty when using contributor apps
     * cannot be shown to help with every denial, and when the stored rules are invalid.
     * Read failures and lookup failures are thrown to the caller.
     * The caller must not run it on the main thread, because the package and app lookups block.
     */
    suspend fun groups(denials: List<AppRuleGuardianDenial>): List<GuardianContributorAppGroup<A>> {
        val settings = effectiveSettings.first()
        val snapshot = settings.appRuleSnapshot.normalized()
        // The evaluator denies every app then. Checked before rest rules are removed, which
        // could otherwise remove the error.
        if (!snapshot.isValid) return emptyList()
        val isLocked = lockCheck(settings, snapshot)
        // Every denying rule has to be lifted, so their tasks are decided together.
        val tasks = denials.flatMap { tasksFor(it, snapshot) }
        val opened = mutableMapOf<String, GuardianContributorAppGroup<A>>()
        tasks.forEach { task ->
            val openable = task.mapNotNull { openableGroup(it, snapshot, isLocked) }
            // Doing only some of the tasks would leave the app locked, so show nothing at all.
            if (openable.isEmpty()) return emptyList()
            openable.forEach { opened.putIfAbsent(it.id, it) }
        }
        return opened.values.toList()
    }

    /**
     * What has to be done to lift one denial. Using an app of any group in a task does that task.
     * A task with no groups cannot be done by using apps.
     */
    private fun tasksFor(
        denial: AppRuleGuardianDenial,
        snapshot: AppRuleSnapshot
    ): List<List<String>> {
        val nothingToDo = listOf(emptyList<String>())
        val rule = snapshot.appRules.find { it.id == denial.ruleId } ?: return nothingToDo
        val contributorIds = rule.effectiveContributorGroupIds()
        val groupIds = snapshot.appGroups.mapTo(mutableSetOf()) { it.id }
        // DenialReason calls a missing group an unmet condition, so this has to be checked first.
        if (rule.restConfig != null || !groupIds.containsAll(contributorIds)) return nothingToDo

        val anyContributor = listOf(contributorIds.toList())
        return when (val reason = DenialReason.of(denial)) {
            is DenialReason.ConditionsNotMet -> {
                val unmetIds = reason.conditions.filterNot { it.isTotalCondition }
                    .map { it.conditionId }
                // With only the total condition short, time in any contributor group counts.
                if (unmetIds.isEmpty()) {
                    anyContributor
                } else {
                    contributorIds.filter { it in unmetIds }
                        .map { listOf(it) }
                        .ifEmpty { nothingToDo }
                }
            }
            // Using contributor apps earns more time.
            is DenialReason.TimeExhausted ->
                if (denial.earnedAllowanceEnabled) anyContributor else nothingToDo
            is DenialReason.Other -> nothingToDo
        }
    }

    /** Judges apps as the service does, all of them at one instant and from one session read. */
    private suspend fun lockCheck(
        settings: Settings,
        snapshot: AppRuleSnapshot
    ): (String) -> Boolean {
        val nowMs = clock.millis()
        val zone = currentZone()
        val calculator = ConfigurableUseDayCalculator(zone, settings.useDayResetTime)
        val useDayId = calculator.idAt(nowMs)
        val sessions = sessionRepository.sessionsForUseDay(
            useDayId,
            settings.useDayGenerationStartedAtMs
        )
        val essentialPackages = packageScopeReader.readEssentialPackages()
        // A rest rule has no allowance of its own, so the evaluator would always deny here.
        val judged = snapshot.copy(appRules = snapshot.appRules.filter { it.restConfig == null })
        return { packageName ->
            !AppRuleEvaluator.evaluate(
                snapshot = judged,
                packageName = packageName,
                useDayId = useDayId,
                sessions = sessions,
                nowMs = nowMs,
                zone = zone,
                useDayCalculator = calculator,
                useDayGenerationStartedAtMs = settings.useDayGenerationStartedAtMs,
                essentialExcludedPackages = essentialPackages,
                overrides = settings.appRuleOverrideState
            ).isAllowed
        }
    }

    private fun openableGroup(
        groupId: String,
        snapshot: AppRuleSnapshot,
        isLocked: (String) -> Boolean
    ): GuardianContributorAppGroup<A>? {
        val group = snapshot.appGroups.find { it.id == groupId } ?: return null
        val apps = group.selectedPackages.filterNot(isLocked).mapNotNull(appLookup)
        return apps.takeIf { it.isNotEmpty() }?.let { GuardianContributorAppGroup(groupId, it) }
    }
}
