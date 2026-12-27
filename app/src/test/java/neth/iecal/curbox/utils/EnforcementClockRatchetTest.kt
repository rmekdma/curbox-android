package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 앱 규칙이 쓰는 시각과 사용일은 [EnforcementClock]에서 읽는다. 아래 file에 기기 시계 읽기가 다시 들어오면
 * 아이가 시계를 옮겨 오늘 사용시간을 지우거나 앱 규칙을 피할 수 있고, 두 시계를 비교하게 된다.
 * 검사 대상 file의 허용은 0이 기본이다. 남기는 자리는 이유와 함께 센다. 줄면 허용도 같이 내린다.
 */
class EnforcementClockRatchetTest {

    private val mainRoot = File("src/main/java/neth/iecal/curbox")

    private val checkedDirs = listOf("domain/apprules")

    private val checkedFiles = listOf(
        "blockers/AppRuleBlocker.kt",
        "trackers/AppUsageTracker.kt",
        "plugins/PluginRuntime.kt",
        "plugins/PluginServiceHost.kt",
        "services/PendingSettingsChangeJob.kt",
        "ui/activity/GuardianApprovalActivity.kt",
        "ui/activity/PendingChangeReviewActivity.kt",
        "ui/fragments/main/reducers/advanced/SettingsChangeDelayFragment.kt",
        "ui/fragments/main/reducers/blockertools/appRules/AppRuleGroupsFragment.kt",
        "ui/fragments/main/usage/AllAppsUsageViewModel.kt",
        "ui/fragments/main/usage/AppUsageBreakdown.kt",
        "ui/widgets/ScreentimeWidgetProvider.kt",
        "utils/DataStore.kt",
        "utils/SettingsChangeGate.kt",
        "utils/UsageResetManager.kt",
        "utils/UsageStatsCleaner.kt",
        "utils/UsageStatsHelper.kt",
    )

    private class Allowed(val count: Int, val reason: String)

    private val ceilings = mapOf(
        "utils/DataStore.kt" to Allowed(5, "집중 모드 시각 2곳과 앱, keyword, reel의 임시 끄기 3곳은 기기 시계다."),
        "utils/UsageStatsCleaner.kt" to Allowed(2, "하루 한 번 표시와, 집행용 날짜와 견줘 이른 쪽을 고르는 기기 날짜다."),
    )

    private val deviceClockRead = Regex(
        """\bSystem\s*(?:\.|::)\s*currentTimeMillis\b|\bClock\s*\.\s*system\w*|""" +
            """\b(?:Instant|LocalDate|LocalDateTime|ZonedDateTime)\s*\.\s*now\b|\bTimeTools\s*\.\s*get(?:Current|Previous)Date\b"""
    )

    private fun reads(source: String): Int {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL).replace(source, "")
        return noBlock.lines().sumOf { deviceClockRead.findAll(it.substringBefore("//")).count() }
    }

    @Test
    fun appRuleTimeIsNotReadFromTheDeviceClock() {
        val fromDirs = checkedDirs.flatMap { dir ->
            File(mainRoot, dir).walkTopDown().filter { it.extension == "kt" }.toList()
        }
        val fromFiles = checkedFiles.map { File(mainRoot, it) }
        val missing = fromFiles.filterNot { it.isFile }
        assertTrue("목록의 file이 없다(옮김/삭제?): $missing", missing.isEmpty())
        assertTrue("검사한 file이 너무 적다. 작업 디렉터리를 확인하라", fromDirs.size > 20)

        val problems = (fromDirs + fromFiles).mapNotNull { file ->
            val path = file.relativeTo(mainRoot).invariantSeparatorsPath
            val actual = reads(file.readText())
            val ceiling = ceilings[path]?.count ?: 0
            when {
                actual > ceiling -> "$path: 기기 시계 읽기 ${actual}회 > 허용 $ceiling. EnforcementClock.nowMs()를 써라."
                actual < ceiling -> "$path: ${actual}회 < 허용 $ceiling. 허용을 $actual 로 낮춰라."
                else -> null
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun everySpellingOfADeviceClockReadIsCounted() {
        listOf(
            "val now = System.currentTimeMillis()",
            "now: () -> Long = System::currentTimeMillis",
            "clock: Clock = Clock.systemUTC()",
            "val today = LocalDate.now()",
            "val at = Instant.now()",
            "val date = TimeTools.getCurrentDate()",
        ).forEach { assertEquals(it, 1, reads(it)) }
    }
}
