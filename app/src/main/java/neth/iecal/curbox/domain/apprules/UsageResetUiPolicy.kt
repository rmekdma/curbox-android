package neth.iecal.curbox.domain.apprules

/** Pure guards shared by usage reset screens and their completion broadcasts. */
object UsageResetUiPolicy {
    /** A screen left open past the reset time must not clear the use day that started since. */
    fun isCurrentResetEligible(
        shownUseDayWindow: LongRange?,
        nowMs: Long
    ): Boolean = shownUseDayWindow != null && nowMs in shownUseDayWindow

    fun completionMatchesPackage(
        packageName: String,
        completedPackages: Collection<String>,
        resetEligible: Boolean,
        resetRequested: Boolean = false
    ): Boolean =
        (resetRequested || resetEligible) && packageName in completedPackages

    fun affectsGroupTotals(
        groupPackages: Collection<Collection<String>>,
        completedPackages: Collection<String>
    ): Boolean = groupPackages.any { packages ->
        packages.any { packageName -> packageName in completedPackages }
    }
}
