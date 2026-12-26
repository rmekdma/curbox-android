package neth.iecal.curbox.data.models

import java.util.UUID

data class AutoDndGroup(
    val groupId: String = UUID.randomUUID().toString(),
    val groupName: String = "",
    val autoTurnOnDnd: Boolean = true,
    var timeConfig: AppTimeConfig = AppTimeConfig()
) {
    override fun toString(): String {
        return groupName
    }
}

/**
 * Whether the hours of this group ask for Do Not Disturb at this moment. A day with no hours never
 * does, unlike a grayscale group with no hours at all. Days count from 0 = Monday, unlike keywords and reels.
 * [AutoDndGroup.autoTurnOnDnd] is the caller's to check.
 */
fun AutoDndGroup.silencesAt(dayOfWeek: Int, minuteOfDay: Int): Boolean {
    val intervals =
        if (timeConfig.isEveryday) timeConfig.everydayIntervals else timeConfig.dailyIntervals[dayOfWeek]
    return intervals != null && intervals.any { it.contains(minuteOfDay) }
}
