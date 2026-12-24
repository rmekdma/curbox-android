package neth.iecal.curbox.data.models

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A focus session that cannot be ended stays as this device stored it until its time is over,
 * whatever another device reports.
 */
class RemoteFocusTest {

    private val now = System.currentTimeMillis()
    private val later = now + 60 * 60_000L
    private val earlier = now - 60_000L

    private val locked = ManualFocusGroup(
        groupId = "locked",
        groupName = "Locked",
        packages = hashSetOf("com.example.game"),
        exitable = false
    )
    private val other = ManualFocusGroup(groupId = "other", groupName = "Other")
    private val incoming = ManualFocusGroup(groupId = "incoming", groupName = "Incoming")

    private fun running(group: ManualFocusGroup = locked, endsAt: Long = later) = Settings(
        manualFocusGroups = listOf(group, other),
        activeManualFocusGroupId = Pair(group.groupId, endsAt)
    )

    @Test
    fun remoteStopDoesNotEndALockedSession() {
        assertEquals(running(), running().withRemoteFocusStopped(now))
    }

    @Test
    fun remoteStartOfAnotherSessionIsIgnoredWhileLocked() {
        assertEquals(running(), running().withRemoteFocusStarted(incoming, later, now))
    }

    @Test
    fun remoteStartCannotChangeTheEndOfALockedSession() {
        assertEquals(running(), running().withRemoteFocusStarted(locked, now + 60_000L, now))
    }

    @Test
    fun remoteDeleteKeepsTheRunningLockedGroup() {
        val after = running().withRemoteFocusGroups(setOf("locked"), emptyMap(), now)

        assertEquals(listOf(other, locked).toSet(), after.manualFocusGroups.toSet())
    }

    @Test
    fun remoteEditKeepsTheRunningLockedGroupAsStoredHere() {
        val edited = locked.copy(exitable = true, packages = hashSetOf())

        val after = running().withRemoteFocusGroups(emptySet(), mapOf("locked" to edited), now)

        assertEquals(running(), after)
    }

    @Test
    fun otherGroupsStillChangeWhileLocked() {
        val renamed = other.copy(groupName = "Renamed")

        val after = running().withRemoteFocusGroups(
            emptySet(),
            mapOf("other" to renamed, "incoming" to incoming),
            now
        )

        assertEquals(listOf(locked, renamed, incoming), after.manualFocusGroups)
    }

    @Test
    fun otherGroupsCanStillBeDeletedWhileLocked() {
        val after = running().withRemoteFocusGroups(setOf("other"), emptyMap(), now)

        assertEquals(listOf(locked), after.manualFocusGroups)
    }

    @Test
    fun remoteStopEndsASessionWhoseTimeIsOver() {
        val after = running(endsAt = earlier).withRemoteFocusStopped(now)

        assertEquals(Pair<String?, Long>(null, 0L), after.activeManualFocusGroupId)
    }

    @Test
    fun aSessionIsNoLongerLockedAtItsEndTime() {
        val after = running(endsAt = now).withRemoteFocusStopped(now)

        assertEquals(Pair<String?, Long>(null, 0L), after.activeManualFocusGroupId)
    }

    @Test
    fun aSessionWhoseGroupIsGoneIsNotLocked() {
        val orphan = Settings(activeManualFocusGroupId = Pair("locked", later))

        val after = orphan.withRemoteFocusStopped(now)

        assertEquals(Pair<String?, Long>(null, 0L), after.activeManualFocusGroupId)
    }

    @Test
    fun remoteCanReplaceASessionThatCanBeEnded() {
        val open = locked.copy(exitable = true)

        val after = running(open).withRemoteFocusStarted(incoming, later, now)

        assertEquals("incoming" to later, after.activeManualFocusGroupId)
        assertEquals(listOf(open, other, incoming), after.manualFocusGroups)
    }

    @Test
    fun remoteCanStopASessionThatCanBeEnded() {
        val after = running(locked.copy(exitable = true)).withRemoteFocusStopped(now)

        assertEquals(Pair<String?, Long>(null, 0L), after.activeManualFocusGroupId)
    }

    @Test
    fun remoteCanDeleteARunningGroupThatCanBeEnded() {
        val after = running(locked.copy(exitable = true))
            .withRemoteFocusGroups(setOf("locked"), emptyMap(), now)

        assertEquals(listOf(other), after.manualFocusGroups)
    }
}
