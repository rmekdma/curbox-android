package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 설정의 뜻을 한 곳에서만 해석하고, 제한을 약하게 바꾸는 저장이 설정 변경 지연을 거치게 하는 ratchet이다.
 *
 * 1. 시간표와 한도 field(`dailyLimits`, `isEveryday` 등)는 아래 목록의 file만 읽는다. 차단, 지연 비교, 화면이
 *    저마다 읽으면 답이 갈린다. 다른 곳에서는 `intervalAt`, `limitMinutesOn`, `keywordLimitOn`, `graysAt` 같은 함수를 부른다.
 * 2. `DataStoreManager`에서 `updateGated`를 거치지 않고 저장하는 함수는 이유와 함께 목록에 둔다.
 *
 * 이름으로만 찾는다. 목록에 있는 file 안에서 해석이 둘로 갈리는 것은 review가 본다.
 */
class SettingsMeaningRatchetTest {

    private val mainRoot = File("src/main/java/neth/iecal/curbox")

    private val editors = "ui/fragments/main/reducers"

    private val scheduleReaders: Map<String, String> = mapOf(
        "data/models/AppBlocker.kt" to "field 선언",
        "data/models/KeywordBlocker.kt" to "키워드 한도의 뜻",
        "data/models/ReelBlocker.kt" to "field 선언과 짧은 영상 설정의 뜻",
        "data/models/GrayscaleGroup.kt" to "흑백 화면 시간의 뜻",
        "data/models/AutoDndGroup.kt" to "자동 방해금지 시간의 뜻",
        "utils/TimeGroupWindow.kt" to "키워드 시간표의 뜻",
        "utils/AppScheduleUtils.kt" to "편집 화면이 보여 줄 한 주 시간표",
        "data/models/AppGroupConfigMigration.kt" to "예전 저장 형식 변환",
        "data/models/KeywordGroupConfigMigration.kt" to "예전 저장 형식 변환",
        "data/models/LegacyAppRuleMigration.kt" to "예전 저장 형식 변환",
        "$editors/anti_stimulants/grayscale/CreateGrayscaleGroupFragment.kt" to "편집 화면",
        "$editors/blockertools/reelBlocker/ReelBlockerCountSettingsFragment.kt" to "편집 화면",
        "$editors/blockertools/reelBlocker/ReelBlockerTimeSettingsFragment.kt" to "편집 화면",
        "$editors/blockertools/reelBlocker/ReelBlockerUsageSettingsFragment.kt" to "편집 화면",
        "$editors/blockertools/reelBlocker/ReelBlockerViewModel.kt" to "편집 화면",
        "$editors/blockertools/shared/BaseTimeSettingsFragment.kt" to "편집 화면",
        "$editors/blockertools/shared/BaseUsageSettingsFragment.kt" to "편집 화면",
    )

    private val scheduleField =
        Regex("""\b(?:isDailyUniform|uniformLimit|dailyLimits|isEveryday|everydayIntervals|dailyIntervals)\b""")

    private val ungatedWriters: Map<String, String> = mapOf(
        "updateGated" to "지연을 적용하는 곳",
        "updateFromSync" to "field마다 SettingsChangeGate를 직접 거친다",
        "applyDuePendingChanges" to "이미 기다린 변경을 적용한다",
        "cancelPendingSettingsChange" to "기다리는 약화를 버린다",
        "setGuardianPasswordAuthorized" to "보호자 암호를 확인한다",
        "grantAppRuleTime" to "보호자 승인",
        "grantPluginTime" to "보호자 승인",
        "grantAppRuleTimeFromAuthenticatedSession" to "보호자 승인",
        "approveAccumulatedTimeWithReceipt" to "보호자 승인",
        "skipAppRuleUntilWithReceipt" to "보호자 승인",
        "writeAppRuleOverrideState" to "실행 상태",
        "writeManualAppRuleRolloverPool" to "누적 시간",
        "writeAppRuleRolloverState" to "누적 시간",
        "updatePluginTime" to "plugin 상태",
        "settlePluginTime" to "plugin 정산",
        "updateManualFocusGroups" to "집중 모드는 잠금으로 지킨다",
        "updateFocusSession" to "집중 모드는 잠금으로 지킨다",
        "temporarilyDisableKeywordGroup" to "사용자가 켠 잠시 끄기. temporaryDisableAllowed를 확인한다",
        "temporarilyDisableReelBlocker" to "사용자가 켠 잠시 끄기. temporaryDisableAllowed를 확인한다",
        "restoreDueTemporaryAppGroups" to "잠시 끈 제한을 다시 켠다",
        "updateUsageTrackerIgnoredApps" to "사용 기록 표시에만 쓴다",
        "updateReelCounterOverlayConfig" to "횟수 표시의 모양",
        "updateNextWebsiteRecheckTime" to "실행 상태",
        "updateAntiUninstallConfig" to "삭제 방지는 자기 해제 절차가 있다",
        "updateServiceProtectionConfig" to "접근성 보호는 사용 제한이 아니다",
        // 다시 시작한 사용일은 쓴 시간을 새로 센다. 지연에 넣을지는 아직 정하지 않았다.
        "updateUseDayResetTime" to "정해지지 않음",
    )

    private val functionName = Regex("""\bfun\s+(?:<[^>]*>\s*)?(\w+)\s*\(""")
    private val directWrite = Regex("""\bsettingsDataStore\s*\.\s*(?:updateData|edit)\b""")

    internal fun scheduleReads(sources: Map<String, String>): Set<String> =
        sources.filterValues { scheduleField.containsMatchIn(code(it)) }.keys

    /** updateData를 직접 부르는 함수의 이름. */
    internal fun directWriters(source: String): Set<String> {
        val text = code(source)
        val functions = functionName.findAll(text).toList()
        return directWrite.findAll(text).map { write ->
            functions.lastOrNull { it.range.first < write.range.first }?.groupValues?.get(1) ?: "(함수 밖)"
        }.toSet()
    }

    private fun code(source: String): String {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL).replace(source, "")
        return noBlock.lines().filterNot { it.trimStart().startsWith("import ") }
            .joinToString("\n") { it.substringBefore("//") }
    }

    private fun mainSources(): Map<String, String> {
        val sources = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(mainRoot).invariantSeparatorsPath to it.readText() }
        assertTrue("검사한 소스 file이 없다: ${mainRoot.absolutePath}", sources.isNotEmpty())
        return sources
    }

    @Test
    fun aNewReaderAndANewUngatedWriterAreFound() {
        val reader = "val limit = if (usage.isDailyUniform) usage.uniformLimit else 0"
        assertEquals(setOf("a.kt"), scheduleReads(mapOf("a.kt" to reader, "b.kt" to "// $reader")))

        val writer = """
            suspend fun gated(value: Int) { updateGated(FIELD) { value } }
            suspend fun loosen(value: Int) {
                settingsDataStore
                    .updateData { it.copy(limit = value) }
            }
        """
        assertEquals(setOf("loosen"), directWriters(writer))
    }

    @Test
    fun onlyListedFilesReadScheduleAndLimitFields() {
        val actual = scheduleReads(mainSources())
        assertEquals(
            "새 file이면 시간표나 한도를 직접 읽지 말고 뜻을 정한 함수를 불러라.",
            emptySet<String>(), actual - scheduleReaders.keys
        )
        assertEquals("더는 읽지 않는 file을 목록에서 빼라.", emptySet<String>(), scheduleReaders.keys - actual)
    }

    @Test
    fun onlyListedFunctionsSaveSettingsWithoutTheChangeDelay() {
        val actual = directWriters(mainSources().getValue("utils/DataStore.kt"))
        assertEquals(
            "제한을 약하게 할 수 있는 저장이면 updateGated를 써라. 아니면 이유와 함께 목록에 넣어라.",
            emptySet<String>(), actual - ungatedWriters.keys
        )
        assertEquals("없어진 함수를 목록에서 빼라.", emptySet<String>(), ungatedWriters.keys - actual)
    }
}
