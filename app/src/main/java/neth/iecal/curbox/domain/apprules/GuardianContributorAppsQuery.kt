package neth.iecal.curbox.domain.apprules

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.Settings

/** One contributor app group the guardian screen shows, with the apps of it that can be opened. */
data class GuardianContributorAppGroup<A>(val id: String, val apps: List<A>)

/**
 * Decides which contributor app groups and apps help with the guardian screen's denial list.
 * [appLookup] turns a package name into what the screen needs to show and open the app, or null
 * when the app cannot be shown. The query never looks inside that value.
 */
class GuardianContributorAppsQuery<A : Any>(
    private val effectiveSettings: Flow<Settings>,
    private val appLookup: (String) -> A?
) {
    /**
     * The groups to show, in the order of the denials and then of each rule's contributor groups,
     * each group once. Empty when using contributor apps cannot be shown to help with every denial.
     * Settings read failures and lookup failures are thrown to the caller.
     */
    suspend fun groups(denials: List<AppRuleGuardianDenial>): List<GuardianContributorAppGroup<A>> {
        val snapshot = effectiveSettings.first().appRuleSnapshot
        // Every denying rule has to be lifted, so their tasks are decided together.
        val tasks = denials.flatMap { tasksFor(it, snapshot) }
        val opened = mutableMapOf<String, GuardianContributorAppGroup<A>>()
        tasks.forEach { task ->
            val openable = task.mapNotNull { openableGroup(it, snapshot) }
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

    private fun openableGroup(
        groupId: String,
        snapshot: AppRuleSnapshot
    ): GuardianContributorAppGroup<A>? {
        val group = snapshot.appGroups.find { it.id == groupId } ?: return null
        val apps = group.selectedPackages.mapNotNull(appLookup)
        return apps.takeIf { it.isNotEmpty() }?.let { GuardianContributorAppGroup(groupId, it) }
    }
}
