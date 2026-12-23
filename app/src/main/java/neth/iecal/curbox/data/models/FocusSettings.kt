package neth.iecal.curbox.data.models

/** The settings after another device reported that the focus session [group] runs until [endsAt]. */
internal fun Settings.withRemoteFocusStarted(group: ManualFocusGroup, endsAt: Long, nowMs: Long): Settings {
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
    copy(activeManualFocusGroupId = Pair(null, 0L))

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
    return copy(manualFocusGroups = byId.values.toList())
}
