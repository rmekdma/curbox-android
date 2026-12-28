package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 앱 규칙, 집중 모드, 임시 끄기, "계속하기" 횟수 제한, 삭제 방지 대기처럼 제한을 집행하는 코드는 시각을
 * [EnforcementClock]에서 읽는다. 기기 시계를 읽으면 아이가 시계를 옮겨 시간을 벌 수 있다. 달력과 시간대를
 * 읽는 곳도 [EnforcementClock] 하나여야 나중에 시간대를 한 곳에서 고정할 수 있다.
 * app의 모든 Kotlin file을 검사하고 허용은 0이 기본이다. 남기는 자리는 이유와 함께 센다. 줄면 허용도 같이
 * 내린다.
 */
class EnforcementClockRatchetTest {

    private val sourceSets = listOf("main", "sync", "full", "debug")

    private class Allowed(val count: Int, val reason: String)

    private val ceilings = mapOf(
        // 시계 자체
        "main/utils/EnforcementClock.kt" to Allowed(3, "부팅 기준을 잡는 읽기, 초기화 전의 값, [EnforcementClock.calendar]의 구현이다."),
        // 제한이 아직 기기 시계를 쓰는 곳
        "main/api/CurboxApiCommands.kt" to Allowed(1, "reel 횟수의 날짜다. 다음 조각에서 옮긴다."),
        "main/blockers/KeywordBlocker.kt" to Allowed(13, "keyword 시간대, 한도, cooldown, 사용 기록이다. 다음 조각에서 옮긴다."),
        "main/blockers/ReelBlocker.kt" to Allowed(4, "reel 횟수의 날짜와 요일이다. 다음 조각에서 옮긴다."),
        "main/trackers/ReelDailyCount.kt" to Allowed(1, "reel 횟수의 날짜다. 다음 조각에서 옮긴다."),
        "main/trackers/ReelUsageTracker.kt" to Allowed(4, "reel 사용 기록의 날짜와 시각이다. 다음 조각에서 옮긴다."),
        "main/trackers/WebsiteUsageTracker.kt" to Allowed(4, "사이트 사용 기록과 다시 볼 시각이다. 다음 조각에서 옮긴다."),
        "main/ui/fragments/main/reducers/anti_stimulants/reel_counter/ReelCounterViewModel.kt" to Allowed(3, "reel 화면의 오늘이다. 다음 조각에서 옮긴다."),
        "main/ui/fragments/main/reducers/blockertools/keywordBlocker/KeywordBlockerViewModel.kt" to Allowed(3, "keyword 화면의 시간대와 사용량이다. 다음 조각에서 옮긴다."),
        "main/ui/fragments/main/usage/WebsiteUsageViewModel.kt" to Allowed(1, "사이트 화면의 오늘 사용일이다. 다음 조각에서 옮긴다."),
        "main/ui/widgets/ReelsWidgetProvider.kt" to Allowed(2, "widget의 오늘과 어제다. 다음 조각에서 옮긴다."),
        "main/utils/TimeGroupWindow.kt" to Allowed(4, "시간대를 정하는 기본 시각과 Calendar다. 다음 조각에서 옮긴다."),
        "main/utils/TimeTools.kt" to Allowed(3, "날짜와 시각 글자를 만드는 함수다. 다음 조각에서 옮긴다."),
        "main/utils/UsageStatsCleaner.kt" to Allowed(2, "하루 한 번 표시와, 아직 기기 날짜로 적는 row를 남기려고 이른 쪽을 고르는 날짜다. 다음 조각에서 옮긴다."),
        "sync/data/sync/RemoteUsageStore.kt" to Allowed(1, "다른 기기 사용시간을 남길 날짜다. 다음 조각에서 옮긴다."),
        // 기기 시계를 옮겨도 시간을 벌지 않거나, 옮길지 아직 정하지 않았다
        "main/anti_stimulants/AutoDnd.kt" to Allowed(1, "방해 금지 시간대다. 시계를 옮기면 알림이 다시 온다. 아직 옮길지 정하지 않았다."),
        "main/anti_stimulants/GrayScaleFilter.kt" to Allowed(1, "흑백 시간대다. 시계를 옮기면 흑백이 일찍 꺼진다. 아직 옮길지 정하지 않았다."),
        "main/anti_stimulants/MindfulMessage.kt" to Allowed(2, "사용 이유를 보여 주는 기간이다. 화면 위 글자만 바뀐다."),
        "main/ui/overlay/MindfulMessageOverlayManager.kt" to Allowed(2, "화면 위에 보여 주는 이번 사용시간이다."),
        // 기기 시계가 맞는 곳
        "main/CrashLogger.kt" to Allowed(2, "log에 적는 시각이다."),
        "main/api/ApiAuthStore.kt" to Allowed(1, "API 허용을 준 시각의 기록이다."),
        "main/nfc/NfcFocusHandler.kt" to Allowed(2, "tag를 쓴 직후의 재인식 막기다."),
        "main/services/ServiceWatchdogJob.kt" to Allowed(2, "꺼짐 알림을 다시 보내기까지의 간격이다."),
        "main/ui/activity/WarningActivity.kt" to Allowed(1, "사용 이유 기록의 시각이다. 남기기만 하고 제한에 쓰지 않는다."),
        "main/ui/fragments/main/InfoFragment.kt" to Allowed(1, "Todo 진단 log를 켜 두는 기간이다."),
        "main/ui/fragments/main/reducers/analytics/IntentsLogAdapter.kt" to Allowed(1, "기기 시계로 적은 기록을 \"몇 분 전\"으로 보여 준다."),
        "main/ui/fragments/main/reducers/blockertools/TimeRangeAdapters.kt" to Allowed(1, "시와 분을 글자로 바꾼다. 오늘 날짜를 쓰지 않는다."),
        "main/ui/fragments/main/reducers/blockertools/appRules/CreateAppRuleFragment.kt" to Allowed(1, "시와 분을 글자로 바꾼다. 오늘 날짜를 쓰지 않는다."),
        "main/ui/fragments/main/reducers/blockertools/shared/WarningConfigQrController.kt" to Allowed(1, "저장하는 file 이름이다."),
        "main/ui/fragments/main/reducers/blockertools/uiHider/UiHiderViewModel.kt" to Allowed(1, "새 script의 id다."),
        "main/ui/fragments/main/usage/AllAppsUsageFragment.kt" to Allowed(1, "OS가 기기 시계로 적은 설치 시각과 견준다."),
        "main/utils/DonationPrompt.kt" to Allowed(1, "후원 안내를 띄우는 간격이다."),
        "sync/data/sync/PlaystoreSyncProvider.kt" to Allowed(10, "token 만료, 올리는 row의 시각, 마지막 동기화 표시다. 사용시간의 날짜 2곳은 다음 조각에서 옮긴다."),
        "sync/data/sync/SupabaseRest.kt" to Allowed(2, "server token의 만료와 기기를 마지막으로 본 시각이다."),
    )

    private val deviceClockRead = Regex(
        listOf(
            """\bSystem\s*(?:\.|::)\s*currentTimeMillis\b""",
            """\bClock\s*\.\s*system\w*""",
            """\b(?:Instant|LocalDate|LocalTime|LocalDateTime|ZonedDateTime|OffsetDateTime|OffsetTime|YearMonth|Year|MonthDay)""" +
                """\s*(?:\.|::)\s*now\b""",
            """\bCalendar\s*\.\s*getInstance\s*\(""",
            """\bGregorianCalendar\s*\(\s*\)""",
            """\bDate\s*\(\s*\)""",
            """\bDateUtils\s*\.\s*isToday\b""",
            // 안에서 기기 시계를 읽는 함수다.
            """\bTimeTools\s*(?:\.|::)\s*get(?:CurrentDate|CurrentTime|PreviousDate)\b""",
            """\b(?:activeWindow|nextChangeAfter)\s*\(\s*\)""",
        ).joinToString("|")
    )

    private val comment = Regex("""/\*.*?\*/|(?<!:)//[^\n]*""", RegexOption.DOT_MATCHES_ALL)

    private fun reads(source: String): Int = deviceClockRead.findAll(comment.replace(source, "")).count()

    @Test
    fun deviceClockIsReadOnlyWhereListed() {
        val counts = sourceSets.flatMap { set ->
            val root = File("src/$set")
            root.walkTopDown().filter { it.extension == "kt" }.map { file ->
                val path = file.relativeTo(root).invariantSeparatorsPath.removePrefix("java/neth/iecal/curbox/")
                "$set/$path" to reads(file.readText())
            }
        }.toMap()
        assertTrue("검사한 file이 너무 적다. 작업 디렉터리를 확인하라", counts.size > 200)

        val problems = (counts.keys + ceilings.keys).sorted().mapNotNull { path ->
            val actual = counts[path] ?: return@mapNotNull "$path: 목록의 file이 없다(옮김/삭제?)."
            val ceiling = ceilings[path]?.count ?: 0
            when {
                actual > ceiling -> "$path: 기기 시계 읽기 ${actual}회 > 허용 $ceiling. EnforcementClock을 써라."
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
            "val month = YearMonth.now()",
            "val at = OffsetDateTime.now()",
            "val at = OffsetTime.now()",
            "val time = LocalTime.now()",
            "val date = TimeTools.getCurrentDate()",
            "val date = TimeTools.getPreviousDate()",
            "val window = schedule.activeWindow()",
            "val next = schedule.nextChangeAfter()",
            "val isToday = DateUtils.isToday(at)",
            "val today = java.util.Date()",
            "val text = SimpleDateFormat(\"HH:mm\", Locale.US).format(Date())",
            "val cal = Calendar.getInstance()",
            "val day = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)",
            "Calendar.getInstance().apply { timeInMillis = now }",
            "Calendar.getInstance()\n    .apply { timeInMillis = now }",
            "open(\"https://example.com\", System.currentTimeMillis())",
        ).forEach { assertEquals(it, 1, reads(it)) }
        listOf(
            "val cal = EnforcementClock.calendar(now)",
            "val window = schedule.activeWindow(now)",
            "val date = Date(now)",
            "// System.currentTimeMillis()",
            "/* LocalDate.now() */",
        ).forEach { assertEquals(it, 0, reads(it)) }
    }
}
