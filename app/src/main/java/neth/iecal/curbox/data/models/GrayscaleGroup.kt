package neth.iecal.curbox.data.models

import java.util.UUID

data class GrayscaleGroup(
val groupId: String = UUID.randomUUID().toString(),
val groupName: String = "",
val packages: HashSet<String> = hashSetOf(),
var timeConfig: AppTimeConfig = AppTimeConfig(),
var isActive: Boolean = true
) {
    override fun toString(): String {
        return "$groupName (${packages.size} apps)"
    }
}

/*
 * The blocker and the settings change delay both read a group's hours through this, so they cannot
 * disagree. Days count from 0 = Monday, unlike keywords and reels.
 */

/**
 * Whether the hours of this group gray its apps at this moment. A group with no hours at all is
 * gray all day. When some days have hours, a day without them is not gray.
 * [GrayscaleGroup.isActive] and [GrayscaleGroup.packages] are the caller's to check.
 */
fun GrayscaleGroup.graysAt(dayOfWeek: Int, minuteOfDay: Int): Boolean {
    val byDay = if (timeConfig.isEveryday) mapOf(dayOfWeek to timeConfig.everydayIntervals) else timeConfig.dailyIntervals
    return byDay.values.all { it.isEmpty() } || byDay[dayOfWeek].orEmpty().any { it.contains(minuteOfDay) }
}
