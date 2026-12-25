package neth.iecal.curbox.utils

import com.google.gson.Gson
import java.util.Calendar
import kotlin.random.Random
import neth.iecal.curbox.blockers.isKeywordUsageLimitExceeded
import neth.iecal.curbox.data.models.AppTimeConfig
import neth.iecal.curbox.data.models.AppUsageConfig
import neth.iecal.curbox.data.models.KeywordBlocker
import neth.iecal.curbox.data.models.KeywordGroup
import neth.iecal.curbox.data.models.ScheduledUsageConfig
import neth.iecal.curbox.data.models.TimeInterval
import neth.iecal.curbox.data.models.keywordLimitOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeywordGroupRestrictionComparatorTest {
    private val oldBlocker = blocker(startHour = 9, usageMinutes = 60)

    @Test
    fun lowerUsageAllowanceIsStricter() {
        assertTrue(
            RestrictionComparator.keywordBlocker(
                oldBlocker,
                blocker(startHour = 9, usageMinutes = 30)
            )
        )
    }

    @Test
    fun shorterActiveScheduleIsWeaker() {
        assertFalse(
            RestrictionComparator.keywordBlocker(
                oldBlocker,
                blocker(startHour = 10, usageMinutes = 60)
            )
        )
    }

    @Test
    fun higherUsageAllowanceIsWeaker() {
        assertFalse(
            RestrictionComparator.keywordBlocker(
                oldBlocker,
                blocker(startHour = 9, usageMinutes = 90)
            )
        )
    }

    @Test
    fun splittingHoursWithAUsageAllowanceIsWeaker() {
        val old = blocker(usageMinutes = 30, TimeInterval(9, 0, 17, 0))
        val new = blocker(
            usageMinutes = 30,
            *Array(8) { TimeInterval(9 + it, 0, 10 + it, 0) }
        )

        assertFalse(RestrictionComparator.keywordBlocker(old, new))
    }

    @Test
    fun joiningTouchingHoursWithAUsageAllowanceIsStricter() {
        val old = blocker(usageMinutes = 30, TimeInterval(9, 0, 12, 0), TimeInterval(12, 0, 17, 0))
        val new = blocker(usageMinutes = 30, TimeInterval(9, 0, 17, 0))

        assertTrue(RestrictionComparator.keywordBlocker(old, new))
    }

    @Test
    fun splittingHoursThatBlockAtOnceIsNotWeaker() {
        val old = blocker(usageMinutes = 0, TimeInterval(9, 0, 17, 0))
        val new = blocker(usageMinutes = 0, TimeInterval(9, 0, 12, 0), TimeInterval(12, 0, 17, 0))

        assertTrue(RestrictionComparator.keywordBlocker(old, new))
    }

    @Test
    fun shrinkingOvernightHoursIsWeaker() {
        val old = blocker(usageMinutes = 30, TimeInterval(22, 0, 6, 0))
        val new = blocker(usageMinutes = 30, TimeInterval(23, 0, 6, 0))

        assertFalse(RestrictionComparator.keywordBlocker(old, new))
    }

    @Test
    fun removingOvernightHoursIsWeaker() {
        val old = blocker(usageMinutes = 30, TimeInterval(9, 0, 17, 0), TimeInterval(22, 0, 6, 0))
        val new = blocker(usageMinutes = 30, TimeInterval(9, 0, 17, 0))

        assertFalse(RestrictionComparator.keywordBlocker(old, new))
    }

    @Test
    fun aChangeCalledStricterNeverUnblocksWhatTheOldGroupBlocked() {
        val seed = 20261225L
        val random = Random(seed)
        var stricterChanges = 0

        repeat(3_000) { case ->
            var old = random.config()
            if (random.nextBoolean()) old = random.edit(old)
            // Edits of the old config, because two unrelated configs are almost never comparable
            var new = random.edit(old)
            if (random.nextBoolean()) new = random.edit(new)
            val context = "seed=$seed case=$case\nold=${describe(old)}\nnew=${describe(new)}"

            assertTrue("not as strict as itself, $context", compare(old, old))
            if (!compare(old, new)) return@repeat
            var oldBlockedByUsage = false

            // Full use, where every limit is reached as early as it can be, and two patchy weeks
            val histories = listOf(IntArray(SLOTS_PER_WEEK) { 30 }, random.history(), random.history())
            for ((historyIndex, history) in histories.withIndex()) {
                for (slot in 0 until SLOTS_PER_WEEK) {
                    if (!blocks(old, slot, history)) continue
                    if (old.usage.keywordLimitOn(slot / SLOTS_PER_DAY) > 0) oldBlockedByUsage = true
                    assertTrue(
                        "no longer blocked, history=$historyIndex day=${slot / SLOTS_PER_DAY} " +
                            "minute=${slot % SLOTS_PER_DAY * 30 + 29}, $context",
                        blocks(new, slot, history)
                    )
                }
            }
            // An edit that changed nothing, or of a group that never counts usage, proves little
            if (oldBlockedByUsage && describe(old) != describe(new)) stricterChanges++
        }

        assertTrue("too few stricter changes to mean much: $stricterChanges", stricterChanges > 200)
    }

    /**
     * Whether the blocker would block at the end of this half hour of the week, after [history]
     * minutes of use in each half hour. Every generated interval starts and ends on a half hour.
     */
    private fun blocks(config: ScheduledUsageConfig, slot: Int, history: IntArray): Boolean {
        // A June week, away from daylight saving changes
        val sunday = Calendar.getInstance().apply { clear(); set(2026, Calendar.JUNE, 14) }
        assertEquals(Calendar.SUNDAY, sunday.get(Calendar.DAY_OF_WEEK))
        val nowMs = sunday.timeInMillis + (slot * 30L + 29L) * 60_000L
        val window = config.schedule.activeWindow(nowMs) ?: return false
        val startSlot = Math.floorDiv(window.startMs - sunday.timeInMillis, 30 * 60_000L).toInt()
        return isKeywordUsageLimitExceeded(config.usage.keywordLimitOn(slot / SLOTS_PER_DAY)) {
            (startSlot..slot).sumOf { history[Math.floorMod(it, SLOTS_PER_WEEK)] } * 60_000L
        }
    }

    private fun compare(old: ScheduledUsageConfig, new: ScheduledUsageConfig) =
        RestrictionComparator.keywordBlocker(blocker(old), blocker(new))

    private fun describe(config: ScheduledUsageConfig) = Gson().toJson(config)

    private fun Random.history() =
        IntArray(SLOTS_PER_WEEK) { listOf(0, 0, 0, 1, 15, 30).random(this) }

    private fun Random.halfHour() = listOf(0, 30).random(this)

    private fun Random.interval(): TimeInterval {
        val endHour = nextInt(0, 25)
        return TimeInterval(nextInt(0, 24), halfHour(), endHour, if (endHour == 24) 0 else halfHour())
    }

    private fun Random.intervals() = MutableList(nextInt(0, 3)) { interval() }

    private fun Random.limit() = listOf(0L, 1L, 30L, 60L, 90L, 240L).random(this)

    private fun Random.config() = ScheduledUsageConfig(
        schedule = AppTimeConfig(
            isEveryday = nextBoolean(),
            everydayIntervals = intervals(),
            dailyIntervals = (0..6).associateWith { intervals() }.toMutableMap()
        ),
        usage = AppUsageConfig(nextBoolean(), limit(), LongArray(7) { limit() })
    )

    /** One small edit. The result shares no mutable state with [config]. */
    private fun Random.edit(config: ScheduledUsageConfig): ScheduledUsageConfig {
        val copy = Gson().fromJson(describe(config), ScheduledUsageConfig::class.java)
        val schedule = copy.schedule
        val day = nextInt(0, 7)
        val intervals = if (schedule.isEveryday) {
            schedule.everydayIntervals
        } else {
            schedule.dailyIntervals.getValue(day)
        }
        when (nextInt(9)) {
            0 -> intervals.add(interval())
            1 -> if (intervals.isNotEmpty()) intervals.removeAt(nextInt(intervals.size))
            2 -> intervals.firstOrNull()?.let {
                it.startHour = nextInt(0, 24)
                it.startMinute = halfHour()
            }
            3 -> intervals.firstOrNull()?.let {
                it.endHour = nextInt(0, 24)
                it.endMinute = halfHour()
            }
            4 -> split(intervals)
            5 -> join(intervals)
            6 -> schedule.isEveryday = !schedule.isEveryday
            7 -> if (copy.usage.isDailyUniform) copy.usage.uniformLimit = limit()
            else copy.usage.dailyLimits[day] = limit()
            else -> copy.usage.isDailyUniform = !copy.usage.isDailyUniform
        }
        return copy
    }

    /** Cuts one interval into two that touch. Random intervals almost never touch on their own. */
    private fun Random.split(intervals: MutableList<TimeInterval>) {
        if (intervals.isEmpty()) return
        val index = nextInt(intervals.size)
        val whole = intervals[index]
        val start = whole.startHour * 60 + whole.startMinute
        val end = whole.endHour * 60 + whole.endMinute
        if (end - start < 60) return
        val cut = start + 30 * nextInt(1, (end - start) / 30)
        intervals[index] = TimeInterval(whole.startHour, whole.startMinute, cut / 60, cut % 60)
        intervals.add(index + 1, TimeInterval(cut / 60, cut % 60, whole.endHour, whole.endMinute))
    }

    private fun join(intervals: MutableList<TimeInterval>) {
        for (first in intervals) {
            val second = intervals.firstOrNull {
                it !== first && it.startHour == first.endHour && it.startMinute == first.endMinute
            } ?: continue
            first.endHour = second.endHour
            first.endMinute = second.endMinute
            intervals.removeAt(intervals.indexOfFirst { it === second })
            return
        }
    }

    private fun blocker(usageMinutes: Long, vararg intervals: TimeInterval) = blocker(
        ScheduledUsageConfig(
            schedule = AppTimeConfig(everydayIntervals = intervals.toMutableList()),
            usage = AppUsageConfig(uniformLimit = usageMinutes)
        )
    )

    private fun blocker(config: ScheduledUsageConfig) = KeywordBlocker(
        isActive = true,
        keywordGroups = listOf(
            KeywordGroup(
                id = "group",
                selectedKeywords = listOf("example"),
                config = config,
                isActive = true
            )
        )
    )

    private fun blocker(startHour: Int, usageMinutes: Long) =
        blocker(usageMinutes, TimeInterval(startHour, 0, 17, 0))

    private companion object {
        const val SLOTS_PER_DAY = 48
        const val SLOTS_PER_WEEK = 7 * SLOTS_PER_DAY
    }
}
