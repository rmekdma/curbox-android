package neth.iecal.curbox.ui.activity

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.domain.apprules.DenialReasonText
import neth.iecal.curbox.domain.apprules.DenialStrings

/** Draws [DenialReasonText] with Android spans. The wording lives in the domain layer. */
object GuardianApprovalTextFormatter {

    fun formatDenial(context: Context, denial: AppRuleGuardianDenial): CharSequence =
        formatDenials(context, listOf(denial))

    /**
     * One block per denial, in the order given. [includeStatus] false drops the guardian oriented
     * status sentence, which the block overlay does not show to the child.
     */
    fun formatDenials(
        context: Context,
        denials: List<AppRuleGuardianDenial>,
        includeStatus: Boolean = true
    ): CharSequence {
        val builder = SpannableStringBuilder()
        DenialReasonText.runs(denials, AndroidDenialStrings(context), includeStatus).forEach { run ->
            val start = builder.length
            builder.append(run.text)
            if (run.bold) {
                builder.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return builder
    }

    private class AndroidDenialStrings(private val context: Context) : DenialStrings {
        override val bullet get() = context.getString(R.string.app_rules_bullet)
        override val conditionNotMetTitle
            get() = context.getString(R.string.app_rules_lock_reason_condition_not_met)
        override val timeExhaustedTitle
            get() = context.getString(R.string.app_rules_lock_reason_time_exhausted)
        override val totalConditionName
            get() = context.getString(R.string.app_rules_condition_total_short_name)
        override val unknownGroupName
            get() = context.getString(R.string.app_rules_unknown_contributor_group)

        override fun usage(current: Long, required: Long) =
            context.getString(R.string.app_rules_time_usage_allowance_format, current, required)

        override fun shortfall(minutes: Long) =
            context.getString(R.string.app_rules_shortfall_minutes, minutes)

        override fun ruleStatus(ruleName: String, status: String) =
            context.getString(R.string.guardian_denial_row, ruleName, status)
    }
}
