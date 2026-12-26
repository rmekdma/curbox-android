package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SC3: 접근성 service process의 기능 하나가 던져도 process가 죽지 않게 하는 구조를 build 검사로 지킨다.
 *
 * 1. 직접 `CoroutineScope(`, `GlobalScope`, `MainScope(`를 만들 수 없다. 기능은 `featureScope`로 scope를 받는다.
 *    그 scope의 handler가 마지막 방어다. 직접 만든 scope는 handler가 없어 예외가 default handler(CrashLogger)로 가서 process를 끝낸다.
 * 2. 설정 flow(`.settings`)를 직접 collect할 수 없다. `.first()`로 한 번 읽거나 아래 helper에 넘기기만 한다. `collectFeatureSettings`와
 *    `collectLatestFeatureSettings`가 읽기 실패를 다시 시도하고 본문이 던진 값만 건너뛴다.
 * 3. `onReceive`의 본문 전체는 `containFeatureStep` 하나이거나 `Exception`, `Throwable`을 잡는 `try` 하나다.
 *    main thread에서 도는 receiver가 던지면 process가 끝난다. post한 task와 catch 본문이 던지는지는 review가 본다.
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
        "services/FrontApp.kt", // 앞에 있는 앱을 읽어 색과 문구에 알린다
        "utils/TimerNotification.kt", // Focus, Keyword, Reel blocker가 쓴다
        "utils/UsageStatsCleaner.kt", // service가 watch()를 부른다
    )

    private class Allowed(val count: Int, val reason: String)

    private val scopeKinds: Map<String, Regex> = mapOf(
        "CoroutineScope(" to Regex("""\bCoroutineScope\s*\("""),
        "GlobalScope" to Regex("""\bGlobalScope\b"""),
        "MainScope(" to Regex("""\bMainScope\s*\("""),
    )

    private val importLine = Regex("""(?m)^[ \t]*import .*$""")
    private val settingsReference = Regex("""\.\s*settings\b""")
    private val oneShotRead = Regex("""^\s*\??\.\s*first\s*\(\s*\)""")
    private val helperArgument = Regex("""\bcollect(?:Latest)?FeatureSettings\s*\(\s*[\w?.\s]*$""")
    private val argumentEnd = Regex("""^\s*[,)]""")

    private val onReceiveDeclaration = Regex("""\bfun\s+onReceive\s*\(""")

    /** parameter 뒤부터 본문의 `{`까지. `= 식` 본문은 맞지 않는다. */
    private val returnType = Regex("""^\s*(?::\s*Unit\s*)?\{""")
    private val blankRun = Regex("""\s*""")
    private val containStep = Regex("""containFeatureStep\b""")
    private val tryWord = Regex("""try\b""")
    private val catchWord = Regex("""\s*catch\b""")
    private val broadCatch = Regex(""":\s*(?:java\.lang\.|kotlin\.)?(?:Exception|Throwable)\s*$""")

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

    /**
     * 허용하는 선언. file 전체가 아니라 이 줄만 뺀다. `AppRuleSettingsInput.updates`는 flow를 그대로 넘기고
     * 받는 쪽은 collectSettingsWithRetry다.
     */
    private val allowedSettingsDeclarations: Map<String, String> = mapOf(
        "blockers/AppRuleDeps.kt" to "override val updates: Flow<Settings> get() = dataStoreManager.settings",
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

    /**
     * action 하나로 만들고 바로 package를 주지 않은 `Intent(...)`. Android가 정한 action만 뺀다.
     * 새 action의 이름을 어떻게 짓든 세도록, 우리 action의 이름을 나열하지 않는다.
     * `setAction(...)`이나 `apply { action = ... }`로 넣은 action은 보지 않는다.
     */
    private val implicitOwnBroadcast = Regex(
        """\bIntent\(\s*(?!(?:[\w.]*\.)?(?:Intent|Settings|DevicePolicyManager)\.ACTION_)""" +
            """(?:[\w.]+|"[^"]*")\s*,?\s*\)""" +
            """(?!\s*\.\s*(?:setPackage\b|apply\s*\{\s*setPackage\b))"""
    )

    private val implicitOwnBroadcastCeilings: Map<String, Allowed> = mapOf(
        "ui/fragments/main/usage/SetupShortcutViewModel.kt" to Allowed(1, "받는 receiver가 없는 옛 신호다."),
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

    /**
     * 읽기를 다시 시도하지 않고 설정 flow를 쓰는 `.settings` 참조의 수. 연산자를 어떻게 잇든, 변수에 담든
     * 세도록 모든 참조를 세고 `.first()`와 helper의 인자만 뺀다.
     */
    internal fun directSettingsCollects(source: String): Int {
        val text = withoutImports(source)
        return settingsReference.findAll(text).count { reference ->
            val after = text.substring(reference.range.last + 1)
            val handedToHelper = helperArgument.containsMatchIn(text.substring(0, reference.range.first)) &&
                argumentEnd.containsMatchIn(after)
            !oneShotRead.containsMatchIn(after) && !handedToHelper
        }
    }

    /**
     * 본문이 밖으로 던질 수 있는 `onReceive`의 수. 본문 전체가 `containFeatureStep { }` 하나이거나
     * `Exception`이나 `Throwable`을 잡는 `try` 하나여야 한다. 모양을 읽지 못하면 센다.
     */
    internal fun uncontainedReceivers(source: String): Int {
        val text = withoutImports(source)
        return onReceiveDeclaration.findAll(text).count { !isContained(text, it.range.last) }
    }

    private fun isContained(text: String, parameterOpen: Int): Boolean {
        val parameterClose = closingIndex(text, parameterOpen) ?: return false
        val bodyOpen = returnType.find(text.substring(parameterClose + 1))
            ?.let { parameterClose + it.value.length } ?: return false
        val bodyClose = closingIndex(text, bodyOpen) ?: return false
        val body = text.substring(bodyOpen + 1, bodyClose).trim()

        var at = 0
        fun skip(pattern: Regex): Boolean {
            val match = pattern.matchAt(body, at) ?: return false
            at = match.range.last + 1
            return true
        }
        fun group(open: Char): String? {
            skip(blankRun)
            if (body.getOrNull(at) != open) return null
            val close = closingIndex(body, at) ?: return null
            return body.substring(at + 1, close).also { at = close + 1 }
        }

        if (skip(containStep)) {
            group('(')
            return group('{') != null && at == body.length
        }
        if (!skip(tryWord) || group('{') == null) return false
        var catchesEverything = false
        while (skip(catchWord)) {
            val caught = group('(') ?: return false
            if (broadCatch.containsMatchIn(caught)) catchesEverything = true
            if (group('{') == null) return false
        }
        return catchesEverything && at == body.length
    }

    /** 모양을 읽는 두 검사용. [code]는 문자열 안의 `//`에서 줄을 잘라 literal이 닫히지 않으므로 쓰지 않는다. */
    private fun withoutImports(source: String): String = importLine.replace(maskNonCode(source), "")

    private fun code(file: File): String = code(file.readText())

    private fun code(source: String): String {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
            .replace(source) { m -> "\n".repeat(m.value.count { it == '\n' }) }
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
    fun everyWayToCollectTheSettingsFlowIsReported() {
        val spellings = listOf(
            "scope.launch { dataStoreManager.settings.collect { apply(it) } }",
            "scope.launch { dataStoreManager.settings.map { it.groups }.collect { apply(it) } }",
            "dataStoreManager.settings\n    .map { it.groups }\n    .distinctUntilChanged()\n    .collectLatest { apply(it) }",
            "dataStoreManager.settings.onEach { apply(it) }.launchIn(scope)",
            "val flow = dataStoreManager.settings\nflow.collect { apply(it) }",
            "combine(dataStoreManager.settings, other) { a, b -> a }.collect { apply(it) }",
            "val site = \"https://example.com\"\ndataStoreManager.settings.collect { apply(it) }",
        )
        assertEquals(emptyList<String>(), spellings.filter { directSettingsCollects(it) == 0 })
    }

    @Test
    fun readingSettingsOnceOrThroughTheHelpersIsNotReported() {
        val spellings = listOf(
            "val value = dataStoreManager.settings.first()",
            "collectFeatureSettings(service.dataStoreManager.settings) { apply(it) }",
            "collectLatestFeatureSettings(service.dataStoreManager.settings) { apply(it) }",
            "const val SETTINGS_PACKAGE = \"com.android.settings\"",
        )
        assertEquals(emptyList<String>(), spellings.filter { directSettingsCollects(it) != 0 })
    }

    @Test
    fun serviceProcessCodeDoesNotCollectSettingsDirectly() {
        val problems = mutableListOf<String>()
        val files = scanned()
        for ((path, file) in files) {
            var source = file.readText()
            allowedSettingsDeclarations[path]?.let { declaration ->
                if (source.split(declaration).size != 2) {
                    problems += "$path: 허용한 선언이 하나가 아니다. allowedSettingsDeclarations를 고쳐라: $declaration"
                }
                source = source.replaceFirst(declaration, "")
            }
            val actual = directSettingsCollects(source)
            if (actual > 0) {
                problems += "$path: 설정 flow를 직접 쓰는 `.settings` 참조 ${actual}회. 본문이 던지면 그 collector가 끝난다. " +
                    "collectFeatureSettings 또는 collectLatestFeatureSettings(neth.iecal.curbox.services)를 써라."
            }
        }
        val missing = allowedSettingsDeclarations.keys - files.keys
        assertTrue("허용 목록의 file이 검사에 없다(옮김/삭제?): $missing", missing.isEmpty())
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun aReceiverThatCanStillThrowIsReported() {
        val head = "override fun onReceive(context: Context?, intent: Intent?)"
        val spellings = listOf(
            "$head { apply(intent) }",
            "$head { containFeatureStep { a() }\n apply(intent) }",
            "$head { try { a() } finally { b() } }",
            "$head { try { a() } catch (e: IOException) { log(e) } }",
            "$head { try { a() } catch (e: Exception) { log(e) }\n apply(intent) }",
            "$head: Unit { apply(intent) }",
            "$head = apply(intent)",
            "override fun onReceive(context: Context?, intent: Intent? /* (x) */, block: () -> Unit) { apply(intent) }",
        )
        assertEquals(emptyList<String>(), spellings.filter { uncontainedReceivers(it) == 0 })
    }

    @Test
    fun aReceiverWhoseWholeBodyIsContainedIsNotReported() {
        val head = "override fun onReceive(context: Context?, intent: Intent?)"
        val spellings = listOf(
            "$head { containFeatureStep { if (intent == null) return\n a(\"}\") } }",
            "$head { containFeatureStep(report = ::logNonFatal) { a(\"${'$'}{b(\"{\")}\") } }\n fun next() {}",
            "$head { try { a() } catch (t: Throwable) { log(t) } }",
            "$head { try { a() } catch (e: IOException) { log(e) } catch (e: Exception) { log(e) } }",
        )
        assertEquals(emptyList<String>(), spellings.filter { uncontainedReceivers(it) != 0 })
    }

    @Test
    fun serviceProcessReceiversContainTheirFailures() {
        val problems = mutableListOf<String>()
        for ((path, file) in scanned()) {
            val actual = uncontainedReceivers(file.readText())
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
    fun anOwnActionWithoutAPackageIsReported() {
        listOf(
            "Intent(action)",
            "Intent(PROBE).putExtra(NONCE, nonce)",
            "Intent(UsageResetManager.ACTION_USAGE_RESET)\n    .putExtra(KEY, 1)",
            "Intent(\n    ACTION_APP_RULE_WAKE\n).apply { putExtra(KEY, 1) }",
            "android.content.Intent(ACTION_STOP_SERVICE)",
            "Intent(\"neth.iecal.curbox.some.action\")",
        ).forEach { assertEquals(it, 1, implicitOwnBroadcast.findAll(it).count()) }
    }

    @Test
    fun anOwnActionWithAPackageOrAnAndroidActionIsNotReported() {
        listOf(
            "Intent(action).setPackage(packageName)",
            "Intent(ACTION_USAGE_RESET)\n    .setPackage(packageName)",
            "Intent(ACTION_APP_RULE_WAKE).apply {\n    setPackage(packageName)\n}",
            "Intent(Intent.ACTION_MAIN).apply { addCategory(category) }",
            "Intent(android.provider.Settings.ACTION_SETTINGS)",
            "Intent(context, WarningActivity::class.java)",
            "Intent()",
            "onNewIntent(intent)",
        ).forEach { assertEquals(it, 0, implicitOwnBroadcast.findAll(it).count()) }
    }

    @Test
    fun ownBroadcastsNameThePackage() {
        val problems = countProblems(
            implicitOwnBroadcast, implicitOwnBroadcastCeilings,
            "package 없는 broadcast는 Android 14부터 NOT_EXPORTED receiver에 닿지 않는다. 바로 뒤에 .setPackage(...)를 붙여라.",
        )
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
