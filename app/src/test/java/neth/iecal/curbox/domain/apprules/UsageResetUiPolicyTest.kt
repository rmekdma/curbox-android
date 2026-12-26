package neth.iecal.curbox.domain.apprules

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageResetUiPolicyTest {
    @Test
    fun currentDayEligibilityExpiresAtTheNextCalendarDay() {
        assertTrue(UsageResetUiPolicy.isCurrentResetEligible(100L until 200L, 199L))
        assertFalse(UsageResetUiPolicy.isCurrentResetEligible(100L until 200L, 200L))
        assertFalse(UsageResetUiPolicy.isCurrentResetEligible(null, 150L))
    }

    @Test
    fun completionRequiresTheDisplayedPackageAndEligibility() {
        assertTrue(
            UsageResetUiPolicy.completionMatchesPackage(
                packageName = "app",
                completedPackages = setOf("app", "other"),
                resetEligible = true
            )
        )
        assertFalse(
            UsageResetUiPolicy.completionMatchesPackage(
                packageName = "app",
                completedPackages = setOf("other"),
                resetEligible = true
            )
        )
        assertFalse(
            UsageResetUiPolicy.completionMatchesPackage(
                packageName = "app",
                completedPackages = setOf("app"),
                resetEligible = false
            )
        )
        assertTrue(
            UsageResetUiPolicy.completionMatchesPackage(
                packageName = "app",
                completedPackages = setOf("app"),
                resetEligible = false,
                resetRequested = true
            )
        )
    }

    @Test
    fun groupScreenOnlyToastsForAffectingPackages() {
        val groups = listOf(listOf("first"), listOf("second", "third"))
        assertTrue(UsageResetUiPolicy.affectsGroupTotals(groups, setOf("third")))
        assertFalse(UsageResetUiPolicy.affectsGroupTotals(groups, setOf("unrelated")))
    }
}
