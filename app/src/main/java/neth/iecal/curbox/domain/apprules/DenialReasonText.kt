package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRuleGuardianDenial

/** Localized pieces of a denial text. The Android implementation reads strings.xml. */
interface DenialStrings {
    val bullet: String
    val conditionNotMetTitle: String
    val timeExhaustedTitle: String
    val totalConditionName: String
    val unknownGroupName: String
    fun usage(current: Long, required: Long): String
    fun shortfall(minutes: Long): String
    fun ruleStatus(ruleName: String, status: String): String
}

/** A piece of text; [bold] marks rule names and minute figures. */
data class TextRun(val text: String, val bold: Boolean = false)

/**
 * Builds the text that tells why apps are denied, for the guardian screen and the block overlay.
 * Spans are the caller's job, so the wording and layout can be tested without Android.
 */
object DenialReasonText {
    private const val DENIAL_SEPARATOR = "\n\n"

    /**
     * Every denial in the given order, one block each, separated by a blank line.
     * With [includeStatus] false, a denial that has no numbers shows only its rule name: its
     * status text is a guardian oriented sentence, not something a child can act on.
     */
    fun runs(
        denials: List<AppRuleGuardianDenial>,
        strings: DenialStrings,
        includeStatus: Boolean = true
    ): List<TextRun> = denials.flatMapIndexed { index, denial ->
        val separator = if (index > 0) listOf(TextRun(DENIAL_SEPARATOR)) else emptyList()
        separator + blockOf(DenialReason.of(denial), strings, includeStatus)
    }

    fun plain(
        denials: List<AppRuleGuardianDenial>,
        strings: DenialStrings,
        includeStatus: Boolean = true
    ): String = runs(denials, strings, includeStatus).joinToString("") { it.text }

    private fun blockOf(
        reason: DenialReason,
        strings: DenialStrings,
        includeStatus: Boolean
    ): List<TextRun> = when (reason) {
        is DenialReason.ConditionsNotMet -> buildList {
            add(TextRun(reason.ruleName, bold = true))
            add(TextRun("\n"))
            add(TextRun(strings.conditionNotMetTitle, bold = true))
            reason.conditions.forEach { condition ->
                add(TextRun("\n${strings.bullet} "))
                add(
                    TextRun(
                        condition.resolveDisplayName(
                            totalName = strings.totalConditionName,
                            unknownGroupName = strings.unknownGroupName
                        ),
                        bold = true
                    )
                )
                add(TextRun(": ${strings.usage(condition.currentMinutes, condition.requiredMinutes)} ("))
                add(TextRun(strings.shortfall(condition.shortfallMinutes), bold = true))
                add(TextRun(")"))
            }
        }
        is DenialReason.TimeExhausted -> listOf(
            TextRun(reason.ruleName, bold = true),
            TextRun("\n"),
            TextRun(strings.timeExhaustedTitle, bold = true),
            TextRun("\n${strings.bullet} "),
            TextRun(strings.usage(reason.usedMinutes, reason.allowedMinutes), bold = true)
        )
        is DenialReason.Other ->
            if (includeStatus) listOf(TextRun(strings.ruleStatus(reason.ruleName, reason.status)))
            else listOf(TextRun(reason.ruleName, bold = true))
    }
}
