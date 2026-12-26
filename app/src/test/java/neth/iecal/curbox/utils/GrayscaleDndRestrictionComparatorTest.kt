package neth.iecal.curbox.utils

import neth.iecal.curbox.data.models.AppTimeConfig
import neth.iecal.curbox.data.models.AutoDndGroup
import neth.iecal.curbox.data.models.GrayscaleGroup
import neth.iecal.curbox.data.models.TimeInterval
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrayscaleDndRestrictionComparatorTest {

    private val nineToTen = TimeInterval(9, 0, 10, 0)
    private val nineToFive = TimeInterval(9, 0, 17, 0)

    private fun everyday(vararg intervals: TimeInterval) =
        AppTimeConfig(everydayIntervals = intervals.toMutableList())

    /**
     * Every day of the week is 9 to 17, except Sunday (day 6, as 0 is Monday). Sunday gets
     * [sunday], or no entry at all when it is null, which is how an unset day is stored.
     */
    private fun perDay(vararg sunday: TimeInterval) = AppTimeConfig(
        isEveryday = false,
        dailyIntervals = (0..6)
            .filter { it < 6 || sunday.isNotEmpty() }
            .associateWith { if (it == 6) sunday.toMutableList() else mutableListOf(nineToFive) }
            .toMutableMap()
    )

    private fun gray(old: AppTimeConfig, new: AppTimeConfig) = RestrictionComparator.grayscaleGroups(
        listOf(GrayscaleGroup(groupId = "g", timeConfig = old)),
        listOf(GrayscaleGroup(groupId = "g", timeConfig = new))
    )

    @Test
    fun grayscaleWithNoHoursToOneHourIsWeaker() {
        assertFalse(gray(everyday(), everyday(nineToTen)))
    }

    @Test
    fun removingOneDaysGrayscaleHoursIsWeaker() {
        assertFalse(gray(perDay(nineToFive), perDay()))
    }

    @Test
    fun givingAGrayscaleDayWithNoHoursOneHourIsStricter() {
        assertTrue(gray(perDay(), perDay(nineToTen)))
    }

    @Test
    fun removingTheGrayscaleHoursOfEveryDayIsStricter() {
        assertTrue(gray(perDay(nineToFive), AppTimeConfig(isEveryday = false)))
    }

    @Test
    fun removingTheOnlyGrayscaleHoursIsStricter() {
        assertTrue(gray(everyday(nineToFive), everyday()))
    }

    @Test
    fun shrinkingOvernightGrayscaleHoursIsWeaker() {
        assertFalse(gray(everyday(TimeInterval(22, 0, 6, 0)), everyday(TimeInterval(23, 0, 5, 0))))
    }

    @Test
    fun splittingTouchingGrayscaleHoursIsNotWeaker() {
        val split = everyday(TimeInterval(9, 0, 12, 0), TimeInterval(12, 0, 17, 0))

        assertTrue(gray(everyday(nineToFive), split))
    }

    private fun dnd(old: AppTimeConfig, new: AppTimeConfig) = RestrictionComparator.autoDndGroups(
        listOf(AutoDndGroup(groupId = "d", timeConfig = old)),
        listOf(AutoDndGroup(groupId = "d", timeConfig = new))
    )

    @Test
    fun removingTheOnlyDndHoursIsWeaker() {
        assertFalse(dnd(everyday(nineToFive), everyday()))
    }

    @Test
    fun givingDndItsFirstHoursIsStricter() {
        assertTrue(dnd(everyday(), everyday(nineToFive)))
    }

    @Test
    fun shrinkingOvernightDndHoursIsWeaker() {
        assertFalse(dnd(everyday(TimeInterval(22, 0, 6, 0)), everyday(TimeInterval(23, 0, 5, 0))))
    }

    @Test
    fun removingOneDaysDndHoursIsWeaker() {
        assertFalse(dnd(perDay(nineToFive), perDay()))
    }

    @Test
    fun splittingTouchingDndHoursIsNotWeaker() {
        val split = everyday(TimeInterval(9, 0, 12, 0), TimeInterval(12, 0, 17, 0))

        assertTrue(dnd(everyday(nineToFive), split))
    }
}
