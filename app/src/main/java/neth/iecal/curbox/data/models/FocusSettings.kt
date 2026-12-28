package neth.iecal.curbox.data.models

/**
 * True while a focus session runs. [nowMs], like the session's end, is
 * [neth.iecal.curbox.utils.EnforcementClock] time.
 */
fun Settings.isFocusRunning(nowMs: Long): Boolean {
    val (groupId, endsAt) = activeManualFocusGroupId
    return groupId != null && endsAt > nowMs
}

/**
 * The group of the focus session that cannot be ended at [nowMs], or null. Such a session and its
 * group stay as they are until its time is over, whoever asks. A session whose group is gone is not
 * locked, because nothing is blocked for it.
 */
fun Settings.lockedFocusGroup(nowMs: Long): ManualFocusGroup? {
    if (!isFocusRunning(nowMs)) return null
    val groupId = activeManualFocusGroupId.first
    return manualFocusGroups.firstOrNull { it.groupId == groupId }?.takeUnless { it.exitable }
}

/** The settings with [session] as the focus session, unchanged while the current one is locked. */
internal fun Settings.withFocusSession(session: Pair<String?, Long>, nowMs: Long): Settings =
    if (lockedFocusGroup(nowMs) != null) this else copy(activeManualFocusGroupId = session)

/** The settings with [groups] saved. The group of a locked session stays as stored. */
internal fun Settings.withManualFocusGroups(groups: List<ManualFocusGroup>, nowMs: Long): Settings {
    val locked = lockedFocusGroup(nowMs) ?: return copy(manualFocusGroups = groups)
    val kept = if (groups.any { it.groupId == locked.groupId }) {
        groups.map { if (it.groupId == locked.groupId) locked else it }
    } else {
        groups + locked
    }
    return copy(manualFocusGroups = kept)
}

/** The settings after another device reported that the focus session [group] runs until [endsAt]. */
internal fun Settings.withRemoteFocusStarted(group: ManualFocusGroup, endsAt: Long, nowMs: Long): Settings {
    if (lockedFocusGroup(nowMs) != null) return this
    // This device's own version of the group wins over the one carried by the session.
    val groups = if (manualFocusGroups.any { it.groupId == group.groupId }) {
        manualFocusGroups
    } else {
        manualFocusGroups + group
    }
    return copy(manualFocusGroups = groups, activeManualFocusGroupId = Pair(group.groupId, endsAt))
}

/** The settings after another device reported that no focus session is running. */
internal fun Settings.withRemoteFocusStopped(nowMs: Long): Settings =
    withFocusSession(Pair(null, 0L), nowMs)

/** The settings after focus groups were deleted or saved on another device. */
internal fun Settings.withRemoteFocusGroups(
    removed: Set<String>,
    upserts: Map<String, ManualFocusGroup>,
    nowMs: Long
): Settings {
    val byId = LinkedHashMap<String, ManualFocusGroup>()
    for (group in manualFocusGroups) byId[group.groupId] = group
    for (id in removed) byId.remove(id)
    for ((id, group) in upserts) byId[id] = group
    return withManualFocusGroups(byId.values.toList(), nowMs)
}
