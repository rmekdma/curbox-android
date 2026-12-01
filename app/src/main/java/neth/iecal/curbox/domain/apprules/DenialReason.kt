package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRuleConditionProgress
import neth.iecal.curbox.data.models.AppRuleGuardianDenial

/**
 * Why one app rule denied an app, and which numbers explain it. Shared by the guardian screen
 * and the block overlay so both always tell the same story for the same denial snapshot.
 * Turning it into text is left to the UI layer.
 */
sealed class DenialReason {
    abstract val ruleName: String

    /** The rule's available time is used up. */
    data class TimeExhausted(
        override val ruleName: String,
        val usedMinutes: Long,
        val allowedMinutes: Long
    ) : DenialReason()

    /** Usage conditions fall short. [conditions] holds only the unmet ones. */
    data class ConditionsNotMet(
        override val ruleName: String,
        val conditions: List<AppRuleConditionProgress>
    ) : DenialReason()

    /** No numbers apply, so the rule's own status text is all there is. */
    data class Other(
        override val ruleName: String,
        val status: String
    ) : DenialReason()

    companion object {
        fun of(denial: AppRuleGuardianDenial): DenialReason {
            val unmet = denial.conditionProgresses.filter { it.isUnmetWithShortfall }
            return when {
                AppRuleConditionProgress.shouldShowConditionProgress(
                    unmetConditions = unmet,
                    isAllowanceExhausted = denial.isAllowanceExhausted,
                    earnedAllowanceEnabled = denial.earnedAllowanceEnabled
                ) -> ConditionsNotMet(denial.ruleName, unmet)
                denial.isAllowanceExhausted -> TimeExhausted(
                    denial.ruleName,
                    denial.usedMinutes,
                    denial.totalAllowedMinutes
                )
                else -> Other(denial.ruleName, denial.reason)
            }
        }
    }
}
