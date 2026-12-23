package neth.iecal.curbox.utils

import com.google.gson.Gson
import neth.iecal.curbox.data.models.AppBlockerWarningScreenConfig
import neth.iecal.curbox.data.models.AppBlockingType
import neth.iecal.curbox.data.models.AppGroup
import neth.iecal.curbox.data.models.AppTimeConfig
import neth.iecal.curbox.data.models.AppUsageConfig
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.domain.apprules.AppRuleMembershipResolver
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.domain.apprules.AppRuleSchedule
import neth.iecal.curbox.data.models.AutoDndGroup
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.GrayscaleGroup
import neth.iecal.curbox.data.models.KeywordBlocker
import neth.iecal.curbox.data.models.KeywordGroup
import neth.iecal.curbox.data.models.MindfulMessageConfig
import neth.iecal.curbox.data.models.ReelBlocker
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import neth.iecal.curbox.data.models.TimeInterval
import neth.iecal.curbox.data.models.UiHiderConfig
import neth.iecal.curbox.data.models.upgradeLegacyConfig
import neth.iecal.curbox.hardcoded.allScripts

/**
 * Decides whether a proposed settings value keeps every restriction at least as strong as
 * the current one. The settings change delay applies "same or stricter" changes right away
 * and holds everything else for the countdown.
 *
 * The comparison is deliberately conservative: whenever a change cannot be proven to be
 * same or stricter (unparseable config, incomparable blocking types, unknown fields), it is
 * treated as a reduction and delayed. A restriction that is currently switched off imposes
 * nothing, so any change to it passes. App rules also compare the app group memberships of the
 * current use day, so a change that stops counting time already used today is a reduction.
 */
object RestrictionComparator {

    private val gson = Gson()

    private data class ContributorPackageResolution(
        val packages: Set<String>,
        val hasMissingGroup: Boolean
    )

    /**
     * [proposed] is the value exactly as it would be stored, group edit effective times included.
     * [nowMs] is the time of the save and picks the use day whose memberships must be kept.
     */
    fun isSameOrStricter(
        field: GatedSettingsField,
        current: Settings,
        proposed: Settings,
        nowMs: Long
    ): Boolean {
        return try {
            when (field) {
                GatedSettingsField.APP_GROUPS ->
                    appGroups(current.blockedAppGroups, proposed.blockedAppGroups)
                GatedSettingsField.APP_RULES ->
                    appRuleSnapshots(
                        current.appRuleSnapshot,
                        proposed.appRuleSnapshot,
                        useDayStartMs(current, nowMs)
                    )
                GatedSettingsField.AUTO_DND_GROUPS ->
                    autoDndGroups(current.autoDndGroups, proposed.autoDndGroups)
                GatedSettingsField.REEL_BLOCKER ->
                    reelBlocker(current.reelBlockerConfig, proposed.reelBlockerConfig)
                GatedSettingsField.KEYWORD_BLOCKER ->
                    keywordBlocker(current.keywordBlockerConfig, proposed.keywordBlockerConfig)
                GatedSettingsField.REEL_COUNTER ->
                    !current.isReelCounterOn || proposed.isReelCounterOn
                GatedSettingsField.GRAYSCALE_GROUPS ->
                    grayscaleGroups(current.grayscaleGroups, proposed.grayscaleGroups)
                GatedSettingsField.MINDFUL_MESSAGES ->
                    mindfulMessages(current.mindfulMessageConfig, proposed.mindfulMessageConfig)
                GatedSettingsField.UI_HIDER ->
                    uiHider(current.uiHiderConfig, proposed.uiHiderConfig)
                GatedSettingsField.APP_USAGE_TRACKING ->
                    !current.isAppUsageTrackingEnabled || proposed.isAppUsageTrackingEnabled
                GatedSettingsField.WEBSITE_USAGE_TRACKING ->
                    !current.isWebsiteUsageTrackingEnabled || proposed.isWebsiteUsageTrackingEnabled
                GatedSettingsField.CHANGE_DELAY ->
                    changeDelay(current.settingsChangeDelayConfig2, proposed.settingsChangeDelayConfig2)
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun useDayStartMs(settings: Settings, nowMs: Long): Long {
        val calculator = ConfigurableUseDayCalculator(resetTime = settings.useDayResetTime)
        return calculator.windowFor(calculator.idAt(nowMs)).first
    }

    fun changeDelay(old: SettingsChangeDelayConfig, new: SettingsChangeDelayConfig): Boolean {
        // Off or set to no wait means the timer holds nothing, so any change to it passes
        val timeOk = !old.isEnabled || old.delayMinutes <= 0 ||
            (new.isEnabled && new.delayMinutes >= old.delayMinutes)
        // Turning this off is itself a reduction, so it has to earn its own way past the gate
        val tamperGateOk = !old.requireTamperProtectionOff || new.requireTamperProtectionOff
        return timeOk && tamperGateOk
    }

    fun appGroups(old: List<AppGroup>, new: List<AppGroup>): Boolean {
        return old.filter { it.isActive }.all { o ->
            val n = new.find { it.id == o.id } ?: return@all false
            appGroup(o, n)
        }
    }

    /**
     * A unified app-rule edit is stricter only when every previously active rule remains at least
     * as restrictive. New rules are allowed because they add protection; weakening an existing
     * rule, removing a previously covered target, or deleting it is delayed.
     *
     * Targets and contributors are compared for the current group lists and for every membership
     * in force from [useDayStartMs] on, because usage is counted with the membership at the time
     * it happened. Targets must not lose an app at any of those times and contributors must not
     * gain one. Memberships that ended before [useDayStartMs] count no usage and are ignored.
     */
    fun appRuleSnapshots(old: AppRuleSnapshot, new: AppRuleSnapshot, useDayStartMs: Long): Boolean {
        if (!old.isValid || !new.isValid) return false
        val newRules = new.appRules.associateBy { it.id }
        // Guardian time can be granted while a rule is inactive, so restoring this allowance
        // must still wait even though the rule currently blocks no apps.
        if (old.appRules.any { oldRule ->
                !oldRule.guardianExtraTimeAllowed &&
                    newRules[oldRule.id]?.guardianExtraTimeAllowed == true
            }
        ) return false
        val memberships = Memberships(old, new, useDayStartMs)
        return old.appRules.filter { it.isActive }.all { oldRule ->
            val newRule = newRules[oldRule.id] ?: return@all false
            appRule(oldRule, newRule, memberships)
        }
    }

    /** The two sides of an app rule change, as the evaluator would read them during this use day. */
    private class Memberships(
        old: AppRuleSnapshot,
        new: AppRuleSnapshot,
        useDayStartMs: Long
    ) {
        val oldGroups = old.appGroups
        val newGroups = new.appGroups
        val oldAt = AppRuleMembershipResolver(old)
        val newAt = AppRuleMembershipResolver(new)

        /** Memberships only change at a boundary, so these instants cover the whole use day. */
        val instants: List<Long> = listOf(useDayStartMs) +
            (oldGroups + newGroups).flatMap { it.membershipBoundaries() }
                .filter { it > useDayStartMs }
                .distinct()

        /** Includes apps that are only in the history: an all apps rule may have counted them. */
        val knownPackages: Set<String> = (oldGroups + newGroups)
            .flatMap { group ->
                group.selectedPackages + group.membershipHistory.flatMap { it.selectedPackages }
            }
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
    }

    private fun appRule(old: AppRule, new: AppRule, memberships: Memberships): Boolean {
        if (!new.isActive) return false
        // Turning guardian extra time off removes usable allowance immediately. Turning it back
        // on weakens the rule and stays behind the existing app-rule delay.
        if (!old.guardianExtraTimeAllowed && new.guardianExtraTimeAllowed) return false
        // A wider target set adds protection and is safe to apply immediately. Removing a
        // previously covered package weakens the rule and must stay behind the delay.
        if (!appRuleScopeSameOrWider(old, new, memberships)) return false
        val oldRest = old.restConfig
        val newRest = new.restConfig
        if ((oldRest == null) != (newRest == null)) return false
        if (oldRest != null && newRest != null) {
            if (newRest.usageLimitMinutes > oldRest.usageLimitMinutes ||
                newRest.restWindowMinutes > oldRest.restWindowMinutes ||
                newRest.requiredRestMinutes < oldRest.requiredRestMinutes
            ) return false
        }
        if (new.allowedMinutes > old.allowedMinutes) return false
        if (!appRuleContributionSameOrStricter(old, new, memberships)) return false
        if (!appRuleRolloverSameOrStricter(old, new)) return false
        val oldCoverage = ruleCoverage(old)
        val newCoverage = ruleCoverage(new)
        return oldCoverage.indices.all { !oldCoverage[it] || newCoverage[it] }
    }

    /**
     * Unused extra time rollover and unlock days comparison:
     * Enabling rollover or adding unlock days weakens the restriction and must be held by the settings delay.
     * Disabling rollover or removing unlock days makes the rule stricter and applies immediately.
     */
    fun appRuleRolloverSameOrStricter(old: AppRule, new: AppRule): Boolean {
        if (!old.rolloverEnabled) {
            return !new.rolloverEnabled
        }
        if (!new.rolloverEnabled) {
            return true
        }
        return old.unlockDays.containsAll(new.unlockDays)
    }

    private fun appRuleScopeSameOrWider(
        old: AppRule,
        new: AppRule,
        memberships: Memberships
    ): Boolean {
        val known = memberships.knownPackages
        // A dynamic all-apps scope includes future launchable packages. A finite replacement can
        // never be proven to retain that future coverage, even when current package sets match.
        if (old.effectiveScope().includeAllApps && !new.effectiveScope().includeAllApps) return false
        val currentKept = new.effectiveScope().resolve(memberships.newGroups, known)
            .containsAll(old.effectiveScope().resolve(memberships.oldGroups, known))
        return currentKept && memberships.instants.all { atMs ->
            memberships.newAt.targetPackagesAt(new, atMs, known)
                .containsAll(memberships.oldAt.targetPackagesAt(old, atMs, known))
        }
    }

    private fun ruleCoverage(rule: AppRule): BooleanArray {
        return AppRuleSchedule.weeklyCoverage(rule)
    }

    /** Public schedule seam: every previously restricted minute must remain covered. */
    fun appRuleScheduleSameOrWider(old: AppRule, new: AppRule): Boolean {
        val oldCoverage = ruleCoverage(old)
        val newCoverage = ruleCoverage(new)
        return oldCoverage.indices.all { !oldCoverage[it] || newCoverage[it] }
    }

    /**
     * Contributor usage is an input that can only increase a rule's allowance or unlock it
     * sooner. A change is immediately safe only when it removes contributor capability or makes
     * the condition harder; anything that cannot be proven is held by the settings delay.
     */
    private fun appRuleContributionSameOrStricter(
        old: AppRule,
        new: AppRule,
        memberships: Memberships
    ): Boolean {
        val oldGroups = memberships.oldGroups
        val newGroups = memberships.newGroups
        if (old.usageConditionEnabled) {
            if (!new.usageConditionEnabled) return false
            if (new.usageConditionMinutes < old.usageConditionMinutes) return false
            val oldGroupConds = old.effectiveContributorGroupConditionMinutes()
            val newGroupConds = new.effectiveContributorGroupConditionMinutes()
            val newContributorIds = new.effectiveContributorGroupIds()
            for (groupId in old.effectiveContributorGroupIds()) {
                val oldMins = oldGroupConds[groupId] ?: 0L
                if (oldMins <= 0L) continue
                // Minutes left behind for a group that no longer contributes are not enforced.
                val newMins = if (groupId in newContributorIds) newGroupConds[groupId] ?: 0L else 0L
                if (newMins < oldMins) return false
                // Each group fills its own condition, so an app that already contributes through
                // another group still makes this one easier.
                val oldPackages = contributorPackages(groupId, oldGroups).orEmpty()
                val newPackages = contributorPackages(groupId, newGroups).orEmpty()
                if (!oldPackages.containsAll(newPackages)) return false
                if (memberships.instants.any { atMs ->
                        !memberships.oldAt.packagesForGroupAt(groupId, atMs)
                            .containsAll(memberships.newAt.packagesForGroupAt(groupId, atMs))
                    }
                ) return false
            }
        } else if (new.usageConditionEnabled) {
            return false
        }
        if (!old.earnedAllowanceEnabled && new.earnedAllowanceEnabled) return false

        val oldResolution = resolveContributorPackages(old, oldGroups)
        val newResolution = resolveContributorPackages(new, newGroups)
        // A newly missing contributor cannot unlock or earn time, so preserving its stale ID is
        // an immediate strengthening. Repairing or removing an old missing reference restores
        // capability and must wait behind the settings delay, even with no condition or earned
        // time: the missing reference alone blocks the rule's apps.
        if (newResolution.hasMissingGroup) return true
        if (oldResolution.hasMissingGroup) return false

        val oldDependsOnContributors = old.usageConditionEnabled || old.earnedAllowanceEnabled
        val newDependsOnContributors = new.usageConditionEnabled || new.earnedAllowanceEnabled
        if (!oldDependsOnContributors && !newDependsOnContributors) return true
        return newResolution.packages.all { it in oldResolution.packages } &&
            memberships.instants.all { atMs ->
                memberships.oldAt.contributorPackagesAt(old, atMs)
                    .containsAll(memberships.newAt.contributorPackagesAt(new, atMs))
            }
    }

    private fun resolveContributorPackages(
        rule: AppRule,
        groups: List<AppRuleAppGroup>
    ): ContributorPackageResolution {
        val packages = linkedSetOf<String>()
        var hasMissingGroup = false
        rule.effectiveContributorGroupIds().forEach { id ->
            val groupPackages = contributorPackages(id, groups)
            if (groupPackages == null) hasMissingGroup = true else packages += groupPackages
        }
        return ContributorPackageResolution(packages, hasMissingGroup)
    }

    /** Null when no group has this id. */
    private fun contributorPackages(id: String, groups: List<AppRuleAppGroup>): Set<String>? =
        groups.lastOrNull { it.id.trim() == id }
            ?.selectedPackages
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            ?.toSet()

    private fun appGroup(o: AppGroup, n: AppGroup): Boolean {
        if (!n.isActive) return false
        if (!n.selectedPackages.containsAll(o.selectedPackages)) return false
        if (!warningConfig(o.warningScreenConfig, n.warningScreenConfig)) return false
        val oldConfig = o.config ?: return false
        val newConfig = n.config ?: return false
        return appTimeCoverageSameOrWider(oldConfig.schedule, newConfig.schedule) &&
            usageLimitSameOrLower(oldConfig.usage, newConfig.usage)
    }

    fun keywordBlocker(old: KeywordBlocker, new: KeywordBlocker): Boolean {
        if (!old.isActive) return true
        if (!new.isActive) return false
        if (old.blockAllExceptSupported && !new.blockAllExceptSupported) return false
        return old.keywordGroups.filter { it.isActive }.all { o ->
            val n = new.keywordGroups.find { it.id == o.id } ?: return@all false
            keywordGroup(o, n)
        }
    }

    private fun keywordGroup(o: KeywordGroup, n: KeywordGroup): Boolean {
        if (!n.isActive) return false
        if (!n.selectedKeywords.containsAll(o.selectedKeywords)) return false
        if (!warningConfig(o.warningScreenConfig, n.warningScreenConfig)) return false
        val oldConfig = o.config ?: return false
        val newConfig = n.config ?: return false
        return appTimeCoverageSameOrWider(oldConfig.schedule, newConfig.schedule) &&
            usageLimitSameOrLower(oldConfig.usage, newConfig.usage)
    }

    fun reelBlocker(old: ReelBlocker, new: ReelBlocker): Boolean {
        val o = old.upgradeLegacyConfig(gson)
        val n = new.upgradeLegacyConfig(gson)
        if (!o.isActive) return true
        if (!n.isActive) return false
        if (!o.excludedPackages.containsAll(n.excludedPackages)) return false
        if (!warningConfig(o.warningScreenConfig, n.warningScreenConfig)) return false
        val oldConfig = o.config ?: return false
        val newConfig = n.config ?: return false
        val oldUsage = if (oldConfig.usage.isDailyUniform) List(7) { oldConfig.usage.uniformLimit } else oldConfig.usage.dailyLimits.toList()
        val newUsage = if (newConfig.usage.isDailyUniform) List(7) { newConfig.usage.uniformLimit } else newConfig.usage.dailyLimits.toList()
        val oldCount = if (oldConfig.reelCount.isDailyUniform) List(7) { oldConfig.reelCount.uniformLimit } else oldConfig.reelCount.dailyLimits.toList()
        val newCount = if (newConfig.reelCount.isDailyUniform) List(7) { newConfig.reelCount.uniformLimit } else newConfig.reelCount.dailyLimits.toList()
        return timeCoverageSameOrWider(
            oldFor = { day -> if (oldConfig.schedule.isEveryday) oldConfig.schedule.everydayIntervals else oldConfig.schedule.dailyIntervals[day] ?: mutableListOf() },
            newFor = { day -> if (newConfig.schedule.isEveryday) newConfig.schedule.everydayIntervals else newConfig.schedule.dailyIntervals[day] ?: mutableListOf() }
        ) && newUsage.indices.all { newUsage[it] <= oldUsage[it] } &&
            newCount.indices.all { newCount[it] <= oldCount[it] }
    }

    fun grayscaleGroups(old: List<GrayscaleGroup>, new: List<GrayscaleGroup>): Boolean {
        return old.filter { it.isActive }.all { o ->
            val n = new.find { it.groupId == o.groupId } ?: return@all false
            n.isActive &&
                n.packages.containsAll(o.packages) &&
                appTimeCoverageSameOrWider(o.timeConfig, n.timeConfig)
        }
    }

    fun autoDndGroups(old: List<AutoDndGroup>, new: List<AutoDndGroup>): Boolean {
        return old.all { o ->
            val n = new.find { it.groupId == o.groupId } ?: return@all false
            (!o.autoTurnOnDnd || n.autoTurnOnDnd) &&
                appTimeCoverageSameOrWider(o.timeConfig, n.timeConfig)
        }
    }

    fun mindfulMessages(old: MindfulMessageConfig, new: MindfulMessageConfig): Boolean {
        if (!old.isActive) return true
        return new.isActive && new.selectedApps.containsAll(old.selectedApps)
    }

    fun uiHider(old: UiHiderConfig, new: UiHiderConfig): Boolean {
        if (!old.isActive) return true
        if (!new.isActive) return false
        return old.allScripts().filter { it.isEnabled }.all { o ->
            val n = new.allScripts().find { it.id == o.id } ?: return@all false
            n.isEnabled && n.packageName == o.packageName && n.source == o.source
        }
    }

    private fun blockingSetting(type: AppBlockingType, oldJson: String, newJson: String): Boolean {
        if (oldJson == newJson) return true
        return when (type) {
            AppBlockingType.Usage -> {
                val o = parse<AppUsageConfig>(oldJson) ?: return false
                val n = parse<AppUsageConfig>(newJson) ?: return false
                usageLimitSameOrLower(o, n)
            }
            AppBlockingType.Timed -> {
                val o = parse<AppTimeConfig>(oldJson) ?: return false
                val n = parse<AppTimeConfig>(newJson) ?: return false
                appTimeCoverageSameOrWider(o, n)
            }
            // OnOpen has no comparable knobs; a changed config is treated as a reduction
            AppBlockingType.OnOpen -> false
        }
    }

    /**
     * The intervals are the times when the restriction is in force, so stricter means the new
     * intervals cover at least every minute the old ones did, on every day of the week.
     */
    private fun appTimeCoverageSameOrWider(old: AppTimeConfig, new: AppTimeConfig): Boolean {
        return timeCoverageSameOrWider(
            oldFor = { day -> if (old.isEveryday) old.everydayIntervals else old.dailyIntervals[day] ?: mutableListOf() },
            newFor = { day -> if (new.isEveryday) new.everydayIntervals else new.dailyIntervals[day] ?: mutableListOf() }
        )
    }

    private fun usageLimitSameOrLower(old: AppUsageConfig, new: AppUsageConfig): Boolean {
        val oldLimits =
            if (old.isDailyUniform) List(7) { old.uniformLimit } else old.dailyLimits.toList()
        val newLimits =
            if (new.isDailyUniform) List(7) { new.uniformLimit } else new.dailyLimits.toList()
        return newLimits.indices.all { newLimits[it] <= oldLimits[it] }
    }

    private fun timeCoverageSameOrWider(
        oldFor: (Int) -> List<TimeInterval>,
        newFor: (Int) -> List<TimeInterval>
    ): Boolean {
        // Day keys are checked over 0..7 so both 0 based and Calendar style maps are covered
        return (0..7).all { day -> covers(newFor(day), oldFor(day)) }
    }

    /** True when the union of [covering] contains every minute of every interval in [covered]. */
    private fun covers(covering: List<TimeInterval>, covered: List<TimeInterval>): Boolean {
        val merged = mergeRanges(covering.map { it.toMinuteRange() })
        return covered.map { it.toMinuteRange() }
            .filter { it.first < it.second }
            .all { (start, end) -> merged.any { it.first <= start && end <= it.second } }
    }

    private fun TimeInterval.toMinuteRange(): Pair<Int, Int> =
        Pair(startHour * 60 + startMinute, endHour * 60 + endMinute)

    private fun mergeRanges(ranges: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        val sorted = ranges.filter { it.first < it.second }.sortedBy { it.first }
        val merged = mutableListOf<Pair<Int, Int>>()
        for (range in sorted) {
            val last = merged.lastOrNull()
            if (last != null && range.first <= last.second) {
                merged[merged.size - 1] = Pair(last.first, maxOf(last.second, range.second))
            } else {
                merged.add(range)
            }
        }
        return merged
    }

    fun warningConfig(o: AppBlockerWarningScreenConfig, n: AppBlockerWarningScreenConfig): Boolean {
        // Message and typing sentence wording never change how strong the block is
        if (o.copy(message = "", typingSentence = "") == n.copy(message = "", typingSentence = "")) return true

        val onEachOpenOk = !o.isOnOpenConfig || n.isOnOpenConfig
        val cooldownOk = n.isOnOpenConfig || n.timeInterval <= o.timeInterval
        val dynamicIntervalOk = n.isOnOpenConfig ||
            !n.isDynamicIntervalSettingAllowed ||
            o.isDynamicIntervalSettingAllowed
        val proceedDisabledOk = !o.isProceedDisabled || n.isProceedDisabled
        val dialogHiddenOk = !o.isWarningDialogHidden || n.isWarningDialogHidden
        val proceedDelayOk = n.proceedDelayInSecs >= o.proceedDelayInSecs
        val vibrateOk = !o.vibrateAndIncBrightness || n.vibrateAndIncBrightness
        val proceedLimitOk = when {
            o.proceedLimitEnabled && !n.proceedLimitEnabled -> false
            o.proceedLimitEnabled && n.proceedLimitEnabled ->
                n.allowedProceeds <= o.allowedProceeds && n.proceedsTimeWindowMn >= o.proceedsTimeWindowMn
            else -> true
        }
        // QR and NFC share the same rule: a key/tag is a new way to unlock, so keys may only be
        // kept or removed, and a kept key may not unlock for longer than before.
        val qrOk = unlockKeysOk(o.isQrUnlockRequirementEnabled, n.isQrUnlockRequirementEnabled, o.qrKeys, n.qrKeys)
        val nfcOk = unlockKeysOk(o.isNfcUnlockRequirementEnabled, n.isNfcUnlockRequirementEnabled, o.nfcKeys, n.nfcKeys)
        val typingOk = !o.isTypingRequirementEnabled || n.isTypingRequirementEnabled
        val intentOk = !o.isIntentRequirementEnabled || n.isIntentRequirementEnabled
        val adaptiveMathOk = !o.isAdaptiveMathRequirementEnabled ||
            n.isAdaptiveMathRequirementEnabled
        val adaptiveMathQuestionCountOk = when {
            !o.isAdaptiveMathRequirementEnabled || !n.isAdaptiveMathRequirementEnabled -> true
            else -> n.adaptiveMathQuestionCount.coerceAtLeast(1) >=
                o.adaptiveMathQuestionCount.coerceAtLeast(1)
        }
        val adaptiveMathStartingLevelOk = when {
            !o.isAdaptiveMathRequirementEnabled || !n.isAdaptiveMathRequirementEnabled -> true
            else -> n.adaptiveMathStartingLevel.coerceIn(1, 10) >=
                o.adaptiveMathStartingLevel.coerceIn(1, 10)
        }
        val focusGoalOk = when {
            o.isFocusGoalRequirementEnabled && !n.isFocusGoalRequirementEnabled -> false
            o.isFocusGoalRequirementEnabled && n.isFocusGoalRequirementEnabled ->
                n.focusGoalGroupId == o.focusGoalGroupId &&
                    n.focusGoalRequiredMinutes.coerceAtLeast(1) >=
                    o.focusGoalRequiredMinutes.coerceAtLeast(1)
            else -> true
        }
        val intentMinLengthOk = when {
            !o.isIntentRequirementEnabled || !n.isIntentRequirementEnabled -> true
            else -> n.minIntentLength.coerceAtLeast(1) >= o.minIntentLength.coerceAtLeast(1)
        }

        return onEachOpenOk && cooldownOk && dynamicIntervalOk &&
            proceedDisabledOk && dialogHiddenOk &&
            proceedDelayOk && vibrateOk && proceedLimitOk && qrOk && nfcOk && typingOk && intentOk &&
            adaptiveMathOk && adaptiveMathQuestionCountOk && adaptiveMathStartingLevelOk &&
            focusGoalOk && intentMinLengthOk
    }

    /**
     * Shared "unlock keys may only get stricter" rule for QR and NFC. Disabling the requirement or
     * adding a new key/tag weakens the block; a kept key may not unlock for longer than before, and
     * dynamic timing (-1) is only same-or-stricter when it is unchanged.
     */
    private fun unlockKeysOk(
        oldEnabled: Boolean,
        newEnabled: Boolean,
        oldKeys: Map<String, Long>,
        newKeys: Map<String, Long>
    ): Boolean = when {
        oldEnabled && !newEnabled -> false
        oldEnabled && newEnabled -> newKeys.all { (key, duration) ->
            val oldDuration = oldKeys[key] ?: return@all false
            if (oldDuration == -1L || duration == -1L) duration == oldDuration
            else duration <= oldDuration
        }
        else -> true
    }

    private inline fun <reified T> parse(json: String): T? =
        runCatching { gson.fromJson(json, T::class.java) }.getOrNull()
}
