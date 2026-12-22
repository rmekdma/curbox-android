package neth.iecal.curbox.debug

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TestSettingsPatchTest {
    private val gson = Gson()

    private fun apply(current: Settings, patch: String): Settings =
        runBlocking { TestSettingsPatch.apply(gson, current, patch) }

    private fun assertRejected(current: Settings, patch: String): TestSettingsPatchRejected {
        try {
            apply(current, patch)
        } catch (e: TestSettingsPatchRejected) {
            return e
        }
        fail("patch should have been rejected: $patch")
        throw AssertionError()
    }

    @Test
    fun `unknown top level key is rejected even when other keys are valid`() {
        val e = assertRejected(Settings(), """{"useDayGenerationStartedAtMs":5,"notAField":1}""")
        assertTrue(e.message!!.contains("notAField"))
    }

    @Test
    fun `fields that serialize to defaults still count as known`() {
        // Null-valued fields are absent from Gson trees, so known names must not come from the tree.
        val patched = apply(Settings(useDayGenerationStartedAtMs = 9L), """{"useDayGenerationStartedAtMs":0}""")
        assertEquals(0L, patched.useDayGenerationStartedAtMs)
    }

    @Test
    fun `malformed json non object and empty patch are rejected`() {
        assertRejected(Settings(), """{"useDayGenerationStartedAtMs":""")
        assertRejected(Settings(), "[1,2]")
        assertRejected(Settings(), "{}")
    }

    @Test
    fun `wrong typed value is rejected instead of falling back to defaults`() {
        assertRejected(Settings(useDayResetHour = 7), """{"useDayResetHour":"not a number"}""")
    }

    @Test
    fun `nested snapshot value is replaced`() {
        val patched = apply(
            Settings(),
            """{"appRuleSnapshot":{"appGroups":[{"id":"g1","name":"Games","selectedPackages":["a.b"]}],
               "appRules":[{"id":"r1","name":"Limit","appGroupId":"g1","allowedMinutes":15}]}}"""
        )
        val rule = patched.appRuleSnapshot.appRules.single()
        assertEquals("r1", rule.id)
        assertEquals("g1", rule.appGroupId)
        assertEquals(15L, rule.allowedMinutes)
        assertEquals(listOf("a.b"), patched.appRuleSnapshot.appGroups.single().selectedPackages.toList())
    }

    @Test
    fun `untouched top level fields keep their current values`() {
        val current = Settings(useDayResetHour = 4, useDayResetMinute = 30, isReelCounterOn = false)
        val patched = apply(current, """{"useDayGenerationStartedAtMs":123}""")
        assertEquals(123L, patched.useDayGenerationStartedAtMs)
        assertEquals(4, patched.useDayResetHour)
        assertEquals(30, patched.useDayResetMinute)
        assertEquals(false, patched.isReelCounterOn)
    }

    @Test
    fun `patch goes through the production normalization`() {
        // The patch omits weekdays and timeRanges; only the production read path fills them in.
        val patched = apply(
            Settings(),
            """{"appRuleSnapshot":{"appRules":[{"id":"r1","appGroupId":"g1"}]}}"""
        )
        val rule = patched.appRuleSnapshot.appRules.single()
        assertEquals((0..6).toSet(), rule.weekdays)
        assertTrue(rule.isActive)
        assertTrue(rule.timeRanges.isEmpty())
    }
}
