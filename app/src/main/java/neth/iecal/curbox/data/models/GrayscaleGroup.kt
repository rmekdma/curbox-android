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
 * Whether the hours of this group gray its apps at this moment. A day with no hours is gray all day.
 * [GrayscaleGroup.isActive] and [GrayscaleGroup.packages] are the caller's to check.
 */
fun GrayscaleGroup.graysAt(dayOfWeek: Int, minuteOfDay: Int): Boolean {
    val intervals =
        if (timeConfig.isEveryday) timeConfig.everydayIntervals else timeConfig.dailyIntervals[dayOfWeek]
    return intervals.isNullOrEmpty() || intervals.any { it.contains(minuteOfDay) }
}
