package neth.iecal.curbox.blockers

import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AppRuleBlockerDestroyDrainTest {

    private companion object {
        const val TEST_PACKAGE = "com.example.target"
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun invokePrivate(target: Any, name: String, vararg args: Any?): Any? {
        val method = target.javaClass.declaredMethods.first {
            (it.name == name || it.name.startsWith("$name-")) && it.parameterTypes.size == args.size
        }
        method.isAccessible = true
        return method.invoke(target, *args)
    }

    // C1b에서 함께 삭제: `inFlightCallbacks` 읽기와 `workAtInvalidation.callbacks` assert만
    // 지운다. deadline과 completed assert는 남긴다 (redesign/C1b-edge-check.md).
    @Test
    fun destroyDrainMeasurementTracksCallbacksAndDrainsCleanly() {
        val blocker = AppRuleBlocker().apply {
            elapsedRealtimeMsProvider = { 10_000L }
            wakeScheduler = FakeWakeScheduler()
        }
        val inFlightCallbacks = getField(blocker, "inFlightCallbacks") as AtomicInteger
        assertEquals(0, inFlightCallbacks.get())

        val measurement = blocker.onDestroyForMeasurement(totalDrainBudgetMs = 100L)
        assertEquals(10_000L, measurement.requestedAtElapsedMs)
        assertEquals(10_100L, measurement.deadlineElapsedMs)
        assertEquals(0, measurement.workAtInvalidation.callbacks)
        assertEquals(0, measurement.workAtCompletion.callbacks)
        assertTrue(measurement.completed)
    }

    @Test
    fun destroyCancelsScheduledRechecksAndLateWakeHasNoEffect() {
        val fakeScheduler = FakeWakeScheduler()
        val visibleChecks = AtomicInteger(0)
        val blocker = AppRuleBlocker().apply {
            wallClockMsProvider = { 1_000_000_000L }
            elapsedRealtimeMsProvider = { 10_000L }
            visibleApplicationCheckPostDelayed = { _, _ ->
                visibleChecks.incrementAndGet()
                true
            }
            wakeScheduler = fakeScheduler
        }
        // Arrange only: this is the ready state that setup() reaches on a device.
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(TEST_PACKAGE))
        (getField(blocker, "snapshot") as AppRuleSnapshotCoordinator).accept(
            AppRuleSnapshot(
                appGroups = listOf(AppRuleAppGroup(id = "grp1", name = "Group 1", selectedPackages = listOf(TEST_PACKAGE))),
                appRules = listOf(AppRule(id = "rule1", name = "Rule 1", appGroupId = "grp1", allowedMinutes = 60))
            )
        )
        invokePrivate(blocker, "scheduleRecheck", TEST_PACKAGE, 5_000L, 20_000L, 0L)
        val scheduled = checkNotNull(fakeScheduler.getScheduled(TEST_PACKAGE)) { "recheck was not scheduled" }
        val staleWake = checkNotNull(fakeScheduler.onWake) { "wake callback was not installed" }

        blocker.onDestroy()

        assertFalse("destroy must cancel the pending recheck", fakeScheduler.hasScheduled(TEST_PACKAGE))
        staleWake(TEST_PACKAGE, scheduled.token)
        assertEquals("a wake delivered after destroy must not start a check", 0, visibleChecks.get())
    }

    // C1b에서 함께 삭제: permit과 inFlightCallbacks 불변식만 확인한다. C1b가 둘 다 지운다.
    @Test
    fun externalEffectPermitTracksInFlightCallbacksLifecycle() {
        val blocker = AppRuleBlocker().apply {
            wakeScheduler = FakeWakeScheduler()
        }
        setField(blocker, "setupReady", true)
        val inFlightCallbacks = getField(blocker, "inFlightCallbacks") as AtomicInteger
        assertEquals(0, inFlightCallbacks.get())

        // Reserve an external effect
        val isCurrent: () -> Boolean = { true }
        val permit = invokePrivate(blocker, "reserveExternalEffectLocked", isCurrent)
        assertEquals(1, inFlightCallbacks.get())

        // Finish the external effect
        invokePrivate(blocker, "finishExternalEffect", permit)
        assertEquals(0, inFlightCallbacks.get())
    }
}
