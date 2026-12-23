package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SC3: 접근성 service process의 기능 하나가 던져도 process가 죽지 않게 하는 구조를 build 검사로 지킨다.
 *
 * 1. 직접 `CoroutineScope(`, `GlobalScope`, `MainScope(`를 만들 수 없다. 기능은 `featureScope`로 scope를 받는다.
 *    그 scope의 handler가 마지막 방어다. 직접 만든 scope는 handler가 없어 예외가 default handler(CrashLogger)로 가서 process를 끝낸다.
 * 2. `settings.collect`와 `settings.collectLatest`를 직접 부를 수 없다. `collectFeatureSettings`와
 *    `collectLatestFeatureSettings`가 읽기 실패를 다시 시도하고 본문이 던진 값만 건너뛴다.
 * 3. `onReceive`의 본문은 `containFeatureStep`이나 `try`로 시작한다. main thread에서 도는 receiver가 던지면 process가 끝난다.
 *    첫 줄만 보므로 본문 전체를 감쌌는지, post한 task를 감쌌는지는 review가 본다.
 *
 * 4. 다른 앱에 열린 receiver(`RECEIVER_EXPORTED`, flag 없는 `registerReceiver`)를 늘릴 수 없다. 열린 receiver는 다른 앱이
 *    broadcast 하나로 차단을 풀 수 있게 한다. 앱 안의 action을 package 없이 보낼 수도 없다. Android 14부터 그런
 *    broadcast는 열리지 않은 receiver에 닿지 않아, 조용히 끊긴다. 4는 process를 가리지 않고 app의 production 코드를 본다.
 *
 * 1~3의 검사 범위는 service process에서 도는 코드다. process는 정적으로 알 수 없어 file 목록으로 정한다.
 * 뺀 것(main process): services/의 JobService 셋, receivers/BootReceiver, nfc/, SettingsChangeDelayUtils, ui/fragments.
 * 목록에 없는 file과 kind의 허용은 0이다. 줄면 허용도 같이 내린다.
 */
class ServiceFeatureContainmentRatchetTest {

    private val mainRoot = File("src/main/java/neth/iecal/curbox")

    private val serviceProcessDirs = listOf(
        "anti_stimulants", "blockers", "trackers", "plugins", "ui/overlay", "domain/apprules",
    )

    /** service가 직접 호스팅하는 file. 같은 package의 main process file과 섞이지 않게 하나씩 적는다. */
    private val serviceProcessFiles = listOf(
        "services/AppBlockerService.kt", // 접근성 service 본체
        "services/BaseBlockingService.kt", // heartbeat와 보호 설정
        "services/FeatureScope.kt", // 기능 scope와 collector helper
        "utils/TimerNotification.kt", // Focus, Keyword, Reel blocker가 쓴다
        "utils/UsageStatsCleaner.kt", // service가 watch()를 부른다
    )

    private class Allowed(val count: Int, val reason: String)

    private val scopeKinds: Map<String, Regex> = mapOf(
        "CoroutineScope(" to Regex("""\bCoroutineScope\s*\("""),
        "GlobalScope" to Regex("""\bGlobalScope\b"""),
        "MainScope(" to Regex("""\bMainScope\s*\("""),
    )

    private val directCollect = Regex("""\.settings\s*\.\s*collect(?:Latest)?\b""")

    private val scopeCeilings: Map<String, Map<String, Allowed>> = mapOf(
        "services/FeatureScope.kt" to mapOf(
            "CoroutineScope(" to Allowed(1, "featureScope 자체. SupervisorJob과 handler를 붙이는 유일한 자리다."),
        ),
        "blockers/AppRuleBlocker.kt" to mapOf(
            "CoroutineScope(" to Allowed(
                1,
                "ARB의 scope. 설정 collector는 SC1의 collectSettingsWithRetry와 자체 catch(logNonFatal)가 지키고 " +
                    "생명주기가 setup/onDestroy(single-use)에 묶여 있다. featureScope로 바꾸면 ADR 0004의 취소 순서를 건드린다.",
            ),
        ),
        "domain/apprules/SerializedDecisionWorker.kt" to mapOf(
            "CoroutineScope(" to Allowed(
                2,
                "worker의 기본 scope(생성자 인자)와 요청별 requestScope. 둘 다 worker 안의 evaluateRequestSafely와 " +
                    "stop/drain 계약이 예외를 처리한다. ADR 0004가 worker를 IO에 남긴다.",
            ),
        ),
    )

    private val collectCeilings: Map<String, Allowed> = emptyMap()

    /** `onReceive` 본문이 `containFeatureStep`이나 `try`로 시작하지 않는 receiver. */
    private val uncontainedReceiver = Regex(
        """\bfun\s+onReceive\s*\([^)]*\)\s*\{(?!\s*(?:containFeatureStep|try)\b)"""
    )

    private val exportedCeilings: Map<String, Allowed> = mapOf(
        "blockers/AppRuleBlocker.kt" to Allowed(
            4,
            "설정 refresh는 기기 test 하네스가 shell로 보낸다. package와 화면 event는 system broadcast다. test gate는 debug용이다.",
        ),
        "ui/activity/GuardianApprovalActivity.kt" to Allowed(1, "debug build의 test gate다."),
    )

    /** `ContextCompat`을 거치지 않아 export flag를 빠뜨리기 쉬운 `registerReceiver(` 호출. */
    private val rawRegisterCeilings: Map<String, Allowed> = mapOf(
        "domain/apprules/AndroidAppRuleWakeScheduler.kt" to Allowed(1, "생성자로 받은 함수다. 실제 등록은 NOT_EXPORTED다."),
        "plugins/PluginServiceHost.kt" to Allowed(1, "화면 system broadcast만 받는다."),
        "services/NodePickerService.kt" to Allowed(2, "API 33 이상은 NOT_EXPORTED다. 그 아래는 flag가 없고 picker를 끄기만 한다."),
        "trackers/AppUsageTracker.kt" to Allowed(1, "화면 system broadcast만 받는다."),
    )

    private val exported = Regex("""\bRECEIVER_EXPORTED\b""")

    private val rawRegister = Regex("""(?<!ContextCompat\.)\bregisterReceiver\s*\(""")

    private val implicitOwnBroadcast = Regex(
        """\bIntent\(\s*(?:action|[\w.]*(?:INTENT_ACTION_\w+|ADD_NEW_INTENT|NodePicker\.ACTION_\w+))\s*\)(?!\s*\.\s*setPackage\b)"""
    )

    private fun appSources(): Map<String, File> =
        listOf("main", "full", "sync").flatMap { set ->
            val root = File("src/$set/java/neth/iecal/curbox")
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }
                .map { it.relativeTo(root).invariantSeparatorsPath to it }
                .toList()
        }.toMap().also {
            assertTrue("검사한 file이 너무 적다. 작업 디렉터리를 확인하라", "blockers/ReelBlocker.kt" in it && it.size > 100)
        }

    private fun countProblems(regex: Regex, ceilings: Map<String, Allowed>, message: String): List<String> =
        appSources().mapNotNull { (path, file) ->
            val actual = regex.findAll(code(file)).count()
            val allowed = ceilings[path]
            val ceiling = allowed?.count ?: 0
            when {
                actual > ceiling -> "$path: ${actual}회 > 허용 $ceiling. $message" +
                    (allowed?.let { " (이미 허용한 이유: ${it.reason})" } ?: "")
                actual < ceiling -> "$path: ${actual}회 < 허용 $ceiling. 허용을 $actual 로 낮춰라."
                else -> null
            }
        }

    private fun code(file: File): String {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
            .replace(file.readText()) { m -> "\n".repeat(m.value.count { it == '\n' }) }
        return noBlock.lines().joinToString("\n") { line ->
            if (line.trimStart().startsWith("import ")) "" else line.substringBefore("//")
        }
    }

    private fun scanned(): Map<String, File> {
        val fromDirs = serviceProcessDirs.flatMap { dir ->
            File(mainRoot, dir).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }
        val fromFiles = serviceProcessFiles.map { File(mainRoot, it) }
        val missing = fromFiles.filterNot { it.isFile }
        assertTrue("목록의 file이 없다(옮김/삭제?): $missing", missing.isEmpty())
        val byPath = (fromDirs + fromFiles).associateBy { it.relativeTo(mainRoot).invariantSeparatorsPath }
        assertTrue("검사한 file이 너무 적다. 작업 디렉터리를 확인하라: ${mainRoot.absolutePath}", byPath.size > 30)
        val featureFiles = listOf(
            "anti_stimulants/AutoDnd.kt", "blockers/KeywordBlocker.kt", "trackers/AppUsageTracker.kt",
            "ui/overlay/MindfulMessageOverlayManager.kt",
        )
        assertTrue("기능 file이 검사에서 빠졌다", featureFiles.all { it in byPath })
        return byPath
    }

    @Test
    fun serviceProcessCodeDoesNotBuildItsOwnScope() {
        val problems = mutableListOf<String>()
        for ((path, file) in scanned()) {
            val text = code(file)
            for ((kind, regex) in scopeKinds) {
                val actual = regex.findAll(text).count()
                val allowed = scopeCeilings[path]?.get(kind)
                val ceiling = allowed?.count ?: 0
                if (actual > ceiling) {
                    problems += "$path: `$kind` ${actual}회 > 허용 $ceiling. 직접 만든 scope는 handler가 없어 기능의 예외가 " +
                        "process를 끝낸다. neth.iecal.curbox.services.featureScope(dispatcher)를 써라." +
                        (allowed?.let { " (이미 허용한 이유: ${it.reason})" } ?: "")
                } else if (actual < ceiling) {
                    problems += "$path: `$kind` ${actual}회 < 허용 $ceiling. 이 test의 scopeCeilings를 $actual 로 낮춰라."
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun serviceProcessCodeDoesNotCollectSettingsDirectly() {
        val problems = mutableListOf<String>()
        for ((path, file) in scanned()) {
            val actual = directCollect.findAll(code(file)).count()
            val allowed = collectCeilings[path]
            val ceiling = allowed?.count ?: 0
            if (actual > ceiling) {
                problems += "$path: `settings.collect*` ${actual}회 > 허용 $ceiling. 본문이 던지면 그 collector가 끝난다. " +
                    "collectFeatureSettings 또는 collectLatestFeatureSettings(neth.iecal.curbox.services)를 써라."
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun serviceProcessReceiversContainTheirFailures() {
        val problems = mutableListOf<String>()
        for ((path, file) in scanned()) {
            val actual = uncontainedReceiver.findAll(code(file)).count()
            if (actual > 0) {
                problems += "$path: 격리 없는 `onReceive` ${actual}개. 던지면 service process가 끝난다. " +
                    "본문을 containFeatureStep(neth.iecal.curbox.services)으로 감싸라."
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun receiversStayClosedToOtherApps() {
        val problems = countProblems(
            exported, exportedCeilings,
            "`RECEIVER_EXPORTED` receiver는 다른 앱이 부를 수 있다. ContextCompat.RECEIVER_NOT_EXPORTED를 써라.",
        ) + countProblems(
            rawRegister, rawRegisterCeilings,
            "flag 없는 `registerReceiver`는 다른 앱에 열릴 수 있다. ContextCompat.registerReceiver에 NOT_EXPORTED를 줘라.",
        )
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun ownBroadcastsNameThePackage() {
        val problems = countProblems(
            implicitOwnBroadcast, emptyMap(),
            "package 없는 broadcast는 Android 14부터 NOT_EXPORTED receiver에 닿지 않는다. 바로 뒤에 .setPackage(...)를 붙여라.",
        )
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
