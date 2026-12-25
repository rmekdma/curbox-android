package neth.iecal.curbox.data.models

import com.google.gson.Gson

data class ReelBlocker(
    val warningScreenConfig: AppBlockerWarningScreenConfig = AppBlockerWarningScreenConfig(),
    val config: ReelBlockerConfig? = null,
    @Deprecated("Use config")
    val blockingType: ReelBlockingType = ReelBlockingType.TIMED,
    @Deprecated("Use config")
    val settings: String = "",
    val isActive: Boolean = false,
    val temporarilyDisabledUntilMs: Long = 0L,
    val excludedPackages: List<String> = emptyList()
)

data class ReelBlockerConfig(
    val schedule: ReelTimeConfig = ReelTimeConfig(),
    val usage: ReelUsageConfig = ReelUsageConfig(uniformLimit = 0),
    val reelCount: ReelCountConfig = ReelCountConfig(uniformLimit = 0)
)

@Suppress("DEPRECATION")
fun ReelBlocker.upgradeLegacyConfig(gson: Gson = Gson()): ReelBlocker {
    if (config != null) return this

    val legacyConfig = when (blockingType) {
        ReelBlockingType.TIMED -> ReelBlockerConfig(
            schedule = gson.fromJsonOrNull<ReelTimeConfig>(settings) ?: ReelTimeConfig()
        )
        ReelBlockingType.USAGE -> ReelBlockerConfig(
            schedule = ReelTimeConfig.allDay(),
            usage = gson.fromJsonOrNull<ReelUsageConfig>(settings) ?: ReelUsageConfig(uniformLimit = 0)
        )
        ReelBlockingType.REEL_COUNT -> ReelBlockerConfig(
            schedule = ReelTimeConfig.allDay(),
            reelCount = gson.fromJsonOrNull<ReelCountConfig>(settings) ?: ReelCountConfig(uniformLimit = 0)
        )
    }
    return copy(config = legacyConfig, settings = "")
}

/*
 * What a stored reel config means. The blocker and the settings change delay both read it through
 * these, because two separate readings once disagreed and let a looser edit skip the delay.
 * Days count from 0 = Sunday.
 */

/**
 * Whether reels may be watched at this moment. A missing config allows nothing. The usage and count
 * are only asked for once everything checked before them allows reels, since reading them costs.
 */
fun ReelBlockerConfig?.allowsReels(
    dayOfWeek: Int,
    minuteOfDay: Int,
    usedMillisToday: () -> Long,
    countToday: () -> Int
): Boolean {
    if (this == null || !schedule.allowsAt(dayOfWeek, minuteOfDay)) return false
    val usageLimit = usage.limitMinutesOn(dayOfWeek)
    if (usageLimit != null && usedMillisToday() >= usageLimit * 60_000L) return false
    val count = countToday()
    val countLimit = reelCount.limitOn(dayOfWeek)
    return countLimit == null || count < countLimit
}

/**
 * The schedule lists the hours when reels are allowed, so an empty one allows nothing. An interval
 * that ends before it starts crosses midnight, and both of its halves belong to the day listing it.
 */
fun ReelTimeConfig.allowsAt(dayOfWeek: Int, minuteOfDay: Int): Boolean {
    val intervals = if (isEveryday) everydayIntervals else dailyIntervals[dayOfWeek] ?: emptyList()
    return intervals.any {
        val start = it.startHour * 60 + it.startMinute
        val end = it.endHour * 60 + it.endMinute
        if (start <= end) minuteOfDay in start until end
        else minuteOfDay >= start || minuteOfDay < end
    }
}

/** Null when there is no limit, which is how 0 is stored. */
fun ReelUsageConfig.limitMinutesOn(dayOfWeek: Int): Long? =
    (if (isDailyUniform) uniformLimit else dailyLimits[dayOfWeek]).takeIf { it > 0 }

/** Null when there is no limit, which is how 0 is stored. */
fun ReelCountConfig.limitOn(dayOfWeek: Int): Int? =
    (if (isDailyUniform) uniformLimit else dailyLimits[dayOfWeek]).takeIf { it > 0 }

enum class ReelBlockingType{
    TIMED, USAGE, REEL_COUNT
}

data class ReelTimeConfig(
    var isEveryday: Boolean = true,
    var everydayIntervals: MutableList<TimeInterval> = mutableListOf(),
    var dailyIntervals: MutableMap<Int, MutableList<TimeInterval>> = mutableMapOf()
) {
    companion object {
        fun allDay() = ReelTimeConfig(
            everydayIntervals = mutableListOf(TimeInterval(0, 0, 24, 0))
        )
    }
}


data class ReelUsageConfig(
    var isDailyUniform: Boolean = true,
    var uniformLimit: Long = 0,
    val dailyLimits: LongArray = LongArray(7) { 0 } // 0=Sunday
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ReelUsageConfig

        if (isDailyUniform != other.isDailyUniform) return false
        if (uniformLimit != other.uniformLimit) return false
        if (!dailyLimits.contentEquals(other.dailyLimits)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = isDailyUniform.hashCode()
        result = 31 * result + uniformLimit.hashCode()
        result = 31 * result + dailyLimits.contentHashCode()
        return result
    }
}

data class ReelCountConfig(
    var isDailyUniform: Boolean = true,
    var uniformLimit: Int = 10,
    val dailyLimits: IntArray = IntArray(7) { 0 } // 0=Sunday
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ReelCountConfig

        if (isDailyUniform != other.isDailyUniform) return false
        if (uniformLimit != other.uniformLimit) return false
        if (!dailyLimits.contentEquals(other.dailyLimits)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = isDailyUniform.hashCode()
        result = 31 * result + uniformLimit.hashCode()
        result = 31 * result + dailyLimits.contentHashCode()
        return result
    }
}
