package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ratchet on private member reflection in instrumented tests. A test that reads or writes a
 * private field pins an implementation detail instead of an observable contract.
 *
 * Counts per file are compared EXACTLY with [baseline]: a new call fails (do not add one, assert
 * through a public seam), and a removed call also fails until the baseline is lowered, so the
 * count can only move down on purpose. Files absent from the map have a baseline of 0.
 *
 * What is counted: calls of the shared helpers (getField, setField, invokePrivate,
 * invokePrivateResult, awaitNonNullField) and direct getDeclared{Field,Method,Constructor}
 * lookups. Helper definitions (`fun getField(`) are not counted, but the getDeclaredField
 * inside them is, so a copied helper raises the count too. Comments and imports are ignored.
 */
class AndroidTestReflectionRatchetTest {

    // Measured at the arch-test-cleanup tip on 2026-12-09. Lower these when a ticket removes calls.
    private val baseline: Map<String, Int> = mapOf(
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerCallbackFlushOrderingRedTest.kt" to 17,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerCoherentOutcomeTest.kt" to 11,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerDestroyFaultRedTest.kt" to 62,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerGuardianWorkerIntegrationTest.kt" to 10,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerLongBoundaryRedTest.kt" to 14,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerOwnerTestSupport.kt" to 4,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerRecheckTest.kt" to 352,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerRefreshOrderingRedTest.kt" to 59,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerRestRuleTest.kt" to 11,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerVirtualDozeWakeRedTest.kt" to 11,
        "src/androidTest/java/neth/iecal/curbox/blockers/GuardianWorkerInstrumentationTestSupport.kt" to 19,
        "src/androidTest/java/neth/iecal/curbox/ui/activity/GuardianApprovalActivityLifecycleTest.kt" to 9,
    )

    private val reflectionCall = Regex(
        """(?<!fun )\b(?:getField|setField|awaitNonNullField|invokePrivateResult|invokePrivate)\(""" +
            """|getDeclared(?:Field|Method|Constructor)s?\(""",
    )

    /** Drops comments and imports. Line endings do not matter because matching is per token. */
    private fun code(file: File): String {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
            .replace(file.readText()) { m -> "\n".repeat(m.value.count { it == '\n' }) }
        return noBlock.lines().joinToString("\n") { line ->
            if (line.trimStart().startsWith("import ")) "" else line.substringBefore("//")
        }
    }

    @Test
    fun privateReflectionCallsInAndroidTestsMatchBaselineExactly() {
        val roots = listOf(File("src/androidTest"), File("src/androidTestFull"))
        val files = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }
        assertTrue("No androidTest sources found. Check the working dir: ${roots.map { it.absolutePath }}", files.isNotEmpty())
        val actual = files.associate { it.invariantSeparatorsPath to reflectionCall.findAll(code(it)).count() }
        val missing = baseline.keys - actual.keys
        assertTrue("Baseline lists files that no longer exist (moved or deleted?): $missing", missing.isEmpty())

        val problems = mutableListOf<String>()
        for ((path, count) in actual) {
            val expected = baseline[path] ?: 0
            if (count > expected) {
                problems += "$path: $count private reflection calls > baseline $expected. " +
                    "Do not reflect into private members; assert through a public or internal seam."
            } else if (count < expected) {
                problems += "$path: $count private reflection calls < baseline $expected. " +
                    "Lower this test's baseline to $count so the progress cannot be undone."
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
