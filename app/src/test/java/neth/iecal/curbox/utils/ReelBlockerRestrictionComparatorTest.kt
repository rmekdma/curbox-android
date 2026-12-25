package neth.iecal.curbox.utils

import com.google.gson.Gson
import kotlin.random.Random
import neth.iecal.curbox.data.models.ReelBlocker
import neth.iecal.curbox.data.models.ReelBlockingType
import neth.iecal.curbox.data.models.ReelUsageConfig
import neth.iecal.curbox.data.models.ReelBlockerConfig
import neth.iecal.curbox.data.models.ReelCountConfig
import neth.iecal.curbox.data.models.ReelTimeConfig
import neth.iecal.curbox.data.models.TimeInterval
import neth.iecal.curbox.data.models.allowsReels
import neth.iecal.curbox.data.models.limitMinutesOn
import neth.iecal.curbox.data.models.limitOn
import neth.iecal.curbox.data.models.upgradeLegacyConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelBlockerRestrictionComparatorTest {

    private fun hours(vararg intervals: TimeInterval) =
        ReelTimeConfig(everydayIntervals = intervals.toMutableList())

    /** Reels are allowed during [allowed]. A limit of 0 is no limit. */
    private fun reels(
        allowed: ReelTimeConfig = ReelTimeConfig.allDay(),
        usageLimit: Long = 0,
        countLimit: Int = 0
    ) = ReelBlocker(
        isActive = true,
        config = ReelBlockerConfig(
            schedule = allowed,
            usage = ReelUsageConfig(uniformLimit = usageLimit),
            reelCount = ReelCountConfig(uniformLimit = countLimit)
        )
    )

    @Test
    fun oldStoredConfigGetsEmptyExcludedPackages() {
        val config = Gson().fromJson("""{"isActive":true}""", ReelBlocker::class.java)

        assertTrue(config.excludedPackages.isEmpty())
    }

    @Test
    fun addingExcludedPackageIsWeaker() {
        val old = ReelBlocker(isActive = true)
        val new = old.copy(excludedPackages = listOf("com.instagram.android"))

        assertFalse(RestrictionComparator.reelBlocker(old, new))
    }

    @Test
    fun legacyUsageConfigKeepsItsUsageLimitAndAllowsAllHours() {
        val legacy = ReelBlocker(
            blockingType = ReelBlockingType.USAGE,
            settings = Gson().toJson(ReelUsageConfig(uniformLimit = 30))
        )

        val config = legacy.upgradeLegacyConfig().config!!

        assertTrue(config.schedule.everydayIntervals.single().endHour == 24)
        assertTrue(config.usage.uniformLimit == 30L)
    }

    @Test
    fun removingExcludedPackageIsStricter() {
        val old = ReelBlocker(
            isActive = true,
            excludedPackages = listOf("com.instagram.android")
        )
        val new = old.copy(excludedPackages = emptyList())

        assertTrue(RestrictionComparator.reelBlocker(old, new))
    }

    @Test
    fun emptyScheduleToAllDayIsWeaker() {
        val old = reels(allowed = hours())
        val new = reels(allowed = ReelTimeConfig.allDay())

        assertFalse(RestrictionComparator.reelBlocker(old, new))
    }

    @Test
    fun removingUsageLimitIsWeaker() {
        val old = reels(usageLimit = 30)
        val new = reels(usageLimit = 0)

        assertFalse(RestrictionComparator.reelBlocker(old, new))
    }

    @Test
    fun removingCountLimitIsWeaker() {
        val old = reels(countLimit = 30)
        val new = reels(countLimit = 0)

        assertFalse(RestrictionComparator.reelBlocker(old, new))
    }

    @Test
    fun addingUsageLimitIsStricter() {
        val old = reels(usageLimit = 0)
        val new = reels(usageLimit = 30)

        assertTrue(RestrictionComparator.reelBlocker(old, new))
    }

    @Test
    fun narrowingAllowedHoursIsStricter() {
        val old = reels(allowed = hours(TimeInterval(9, 0, 17, 0)))
        val new = reels(allowed = hours(TimeInterval(12, 0, 13, 0)))

        assertTrue(RestrictionComparator.reelBlocker(old, new))
    }

    @Test
    fun addingOvernightAllowedHoursIsWeaker() {
        val old = reels(allowed = hours(TimeInterval(9, 0, 17, 0)))
        val new = reels(allowed = hours(TimeInterval(9, 0, 17, 0), TimeInterval(22, 0, 6, 0)))

        assertFalse(RestrictionComparator.reelBlocker(old, new))
    }

    private fun allows(
        blocker: ReelBlocker,
        usedMillis: Long = 0,
        count: Int = 0
    ) = blocker.config.allowsReels(0, 12 * 60, { usedMillis }, { count })

    @Test
    fun anEmptyScheduleBlocksReels() {
        assertFalse(allows(reels(allowed = hours())))
    }

    @Test
    fun aUsageLimitOfZeroNeverBlocks() {
        assertTrue(allows(reels(usageLimit = 0), usedMillis = 86_400_000))
    }

    @Test
    fun aCountLimitOfZeroNeverBlocks() {
        assertTrue(allows(reels(countLimit = 0), count = 10_000))
    }

    @Test
    fun usedTimeBlocksFromTheLimitOn() {
        assertTrue(allows(reels(usageLimit = 30), usedMillis = 1_799_999))
        assertFalse(allows(reels(usageLimit = 30), usedMillis = 1_800_000))
    }

    @Test
    fun countBlocksFromTheLimitOn() {
        assertTrue(allows(reels(countLimit = 30), count = 29))
        assertFalse(allows(reels(countLimit = 30), count = 30))
    }

    @Test
    fun aChangeCalledStricterNeverAllowsWhatTheOldConfigBlocked() {
        val seed = 20261225L
        val random = Random(seed)
        var stricterChanges = 0

        repeat(1_500) { case ->
            val old = random.config()
            // Edits of the old config, because two unrelated configs are almost never comparable
            var new = random.edit(old)
            if (random.nextBoolean()) new = random.edit(new)
            val context = "seed=$seed case=$case\nold=${describe(old)}\nnew=${describe(new)}"

            assertTrue("not as strict as itself, $context", compare(old, old))
            if (!compare(old, new)) return@repeat
            if (describe(old) != describe(new)) stricterChanges++

            for (day in 0..6) {
                val usedPoints = pointsAround(old.usage.limitMinutesOn(day), new.usage.limitMinutesOn(day))
                    .map { it * 60_000L }
                val countPoints = pointsAround(
                    old.reelCount.limitOn(day)?.toLong(), new.reelCount.limitOn(day)?.toLong()
                ).map { it.toInt() }
                for (minute in 0 until 24 * 60) for (used in usedPoints) for (count in countPoints) {
                    if (new.allowsReels(day, minute, { used }, { count })) {
                        assertTrue(
                            "newly allowed day=$day minute=$minute used=$used count=$count, $context",
                            old.allowsReels(day, minute, { used }, { count })
                        )
                    }
                }
            }
        }

        assertTrue("too few stricter changes to mean much: $stricterChanges", stricterChanges > 100)
    }

    private fun compare(old: ReelBlockerConfig, new: ReelBlockerConfig) =
        RestrictionComparator.reelBlocker(
            ReelBlocker(isActive = true, config = old),
            ReelBlocker(isActive = true, config = new)
        )

    private fun describe(config: ReelBlockerConfig) = Gson().toJson(config)

    /** Nothing used, plus both sides of every limit. */
    private fun pointsAround(vararg limits: Long?) =
        (listOf(0L) + limits.filterNotNull().flatMap { listOf(it - 1, it) }).distinct()

    private fun Random.interval() =
        TimeInterval(nextInt(0, 24), listOf(0, 30).random(this), nextInt(0, 25), 0)

    private fun Random.intervals() = MutableList(nextInt(0, 3)) { interval() }

    private fun Random.schedule() = ReelTimeConfig(
        isEveryday = nextBoolean(),
        everydayIntervals = intervals(),
        dailyIntervals = (0..6).associateWith { intervals() }.toMutableMap()
    )

    private fun Random.usageLimit() = listOf(0L, 1L, 30L, 60L).random(this)

    private fun Random.countLimit() = listOf(0, 1, 30, 60).random(this)

    private fun Random.config() = ReelBlockerConfig(
        schedule = schedule(),
        usage = ReelUsageConfig(nextBoolean(), usageLimit(), LongArray(7) { usageLimit() }),
        reelCount = ReelCountConfig(nextBoolean(), countLimit(), IntArray(7) { countLimit() })
    )

    /** One small edit. The result shares no mutable state with [config]. */
    private fun Random.edit(config: ReelBlockerConfig): ReelBlockerConfig {
        val copy = Gson().fromJson(describe(config), ReelBlockerConfig::class.java)
        val schedule = copy.schedule
        val day = nextInt(0, 7)
        val intervals = if (schedule.isEveryday) {
            schedule.everydayIntervals
        } else {
            schedule.dailyIntervals.getValue(day)
        }
        when (nextInt(8)) {
            0 -> intervals.add(interval())
            1 -> if (intervals.isNotEmpty()) intervals.removeAt(nextInt(intervals.size))
            2 -> intervals.firstOrNull()?.let { it.endHour = nextInt(0, 25) }
            3 -> schedule.isEveryday = !schedule.isEveryday
            4 -> if (copy.usage.isDailyUniform) copy.usage.uniformLimit = usageLimit()
            else copy.usage.dailyLimits[day] = usageLimit()
            5 -> if (copy.reelCount.isDailyUniform) copy.reelCount.uniformLimit = countLimit()
            else copy.reelCount.dailyLimits[day] = countLimit()
            6 -> copy.usage.isDailyUniform = !copy.usage.isDailyUniform
            else -> copy.reelCount.isDailyUniform = !copy.reelCount.isDailyUniform
        }
        return copy
    }
}
