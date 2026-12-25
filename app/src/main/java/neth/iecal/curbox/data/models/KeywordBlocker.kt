package neth.iecal.curbox.data.models

import neth.iecal.curbox.utils.intervalAt

data class KeywordBlocker(
    val isActive: Boolean = false,
    val keywordGroups: List<KeywordGroup> = emptyList(),
    val blockAllExceptSupported: Boolean = false
)

data class KeywordGroup(
    val id: String = "",
    val name: String = "name",
    val selectedKeywords: List<String> = listOf(),
    val config: ScheduledUsageConfig? = null,
    val isActive: Boolean = false,
    val temporarilyDisabledUntilMs: Long = 0L,
    val warningScreenConfig: AppBlockerWarningScreenConfig = AppBlockerWarningScreenConfig(),
    // Kept only so settings written by older versions can be migrated.
    @Deprecated("Use config")
    val blockingType: AppBlockingType = AppBlockingType.Usage,
    @Deprecated("Use config")
    val setting: String = "",
    @Deprecated("Use config")
    val linkedTimeGroupId: String? = null,
)

/*
 * What a stored keyword group config means. The blocker and the settings change delay both read it
 * through these and [intervalAt], because two separate readings once disagreed and let a looser
 * edit skip the delay. Days count from 0 = Sunday.
 */

/** What a keyword group holds against its keywords at one moment. */
data class KeywordRestriction(
    /** Usage counts from here, in minutes from that moment's midnight. Negative for yesterday. */
    val windowStartMinute: Int,
    /** 0 or less blocks at once. */
    val limitMinutes: Long
)

/** Null outside the schedule, where the group blocks nothing. */
fun ScheduledUsageConfig.restrictionAt(dayOfWeek: Int, minuteOfDay: Int): KeywordRestriction? {
    val hit = schedule.intervalAt(dayOfWeek, minuteOfDay) ?: return null
    return KeywordRestriction(hit.windowStartMinute, usage.keywordLimitOn(dayOfWeek))
}

/** The limit of the day being lived, also inside a window that opened the day before. */
fun AppUsageConfig.keywordLimitOn(dayOfWeek: Int): Long =
    if (isDailyUniform) uniformLimit else dailyLimits[dayOfWeek]
