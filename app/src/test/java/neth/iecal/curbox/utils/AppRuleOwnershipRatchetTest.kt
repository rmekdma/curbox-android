package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR 0004: main looper가 앱 규칙 집행 상태의 유일한 소유자다.
 * 반복해서 brief에 적던 규칙을 build 검사로 옮긴 ratchet이다.
 *
 * 1. lock과 대기(`synchronized`, `@Synchronized`, `.await()`, `.join()`, `.wait(`, `Thread.sleep` 등) 횟수는 ceiling을 넘을 수 없다.
 *    ceiling은 이유와 함께 둔다. ceiling보다 줄면 ceiling도 따라 내려야 한다.
 * 2. production의 test 전용 hook(nullable 함수 type의 mutable property)도 같은 규칙을 따른다.
 * 3. test는 reflection으로 production lock/mutex를 읽지 않는다. 지금 남은 위반은 baseline으로 묶는다.
 *
 * 검사 대상 file 선정: blockers/와 domain/apprules 전체. blockers/는 다른 기능의 file을 이름으로 빼서,
 * AppRuleBlocker에서 나눈 새 file이 목록에 넣지 않아도 검사되게 한다.
 * RestCycleStore.kt는 ADR 0004가 허용한 예외(AtomicRestCycleStore의 lock)라서 뺀다.
 * ceiling 맵에 없는 file은 ceiling 0이므로, 새 file이 lock을 들이면 바로 실패한다.
 */
class AppRuleOwnershipRatchetTest {

    private val mainRoot = File("src/main/java/neth/iecal/curbox")

    private val blockingKinds: Map<String, Regex> = mapOf(
        "synchronized(" to Regex("""\bsynchronized\s*\("""),
        "@Synchronized" to Regex("""@Synchronized\b"""),
        "runBlocking" to Regex("""\brunBlocking\b"""),
        "Mutex" to Regex("""Mutex\b"""),
        ".lock()" to Regex("""\.lock\(\)"""),
        "ReentrantLock" to Regex("""\bReentrantLock\b"""),
        ".await()" to Regex("""\.await\(\)"""),
        ".join()" to Regex("""\.join\(\)"""),
        ".wait(" to Regex("""\.wait\("""),
        "Thread.sleep" to Regex("""\bThread\.sleep\b"""),
    )

    /** 허용하는 횟수와 이유. 이유 없이 ceiling을 올리지 못하게 둘을 한 값으로 묶는다. */
    private class Allowed(val count: Int, val reason: String)

    // 2026-12-17 tip(work-c1b-f) 기준 실측값. 줄이면 같이 내린다. 목록에 없는 file과 kind는 0이다.
    private val blockingCeilings: Map<String, Map<String, Allowed>> = mapOf(
        "blockers/AppRuleBlocker.kt" to mapOf(
            "synchronized(" to Allowed(
                4,
                "GuardianApprovalEvaluationTestGates의 DEBUG test gate. 상태 하나만 감싸고 안에서 기다리거나 다른 lock을 잡지 않는다. " +
                    "AppRuleBlockerGuardianWorkerIntegrationTest의 test 14개가 arm/release broadcast와 GATE_REACHED ack로 쓴다. " +
                    "wrapSettingsInput으로 바꿔도 같은 지점이 되지 않는다. readCurrent 호출자가 둘(보호자 결과, dismissal)이라 " +
                    "같은 지점만 잡으려면 추가 상태가 필요하고, arm 거절, 같은 check 재진입, ack 횟수 단언도 다시 만들어야 한다. " +
                    "그래서 2026-12-17 C1b-F에서 두기로 했다.",
            ),
            ".await()" to Allowed(
                1,
                "gate.released.await(). CompletableDeferred를 코루틴에서 suspend로 기다리므로 thread를 막지 않는다. DEBUG test gate 안이다.",
            ),
        ),
        "domain/apprules/AndroidAppRuleWakeScheduler.kt" to mapOf(
            "synchronized(" to Allowed(4, "wake 등록 map을 지키는 lock. 알람 해제와 onWake callback은 lock 밖에서 한다."),
        ),
        "domain/apprules/ApplicationWindowProvenanceCache.kt" to mapOf(
            "@Synchronized" to Allowed(3, "필드 하나(cached)만 지키는 lock이다."),
        ),
        "domain/apprules/ForegroundEvidenceContract.kt" to mapOf(
            "synchronized(" to Allowed(1, "allocationLock. source order 증가 한 줄만 감싼다."),
        ),
        "domain/apprules/SerializedDecisionWorker.kt" to mapOf(
            "synchronized(" to Allowed(
                18,
                "worker 안쪽 상태를 지키는 stateLock(짧은 상태 갱신이고 main의 submit과 stop도 잡는다)과 drain 대기용 drainMonitor. ADR 0004가 worker를 IO에 남긴다.",
            ),
            ".await()" to Allowed(1, "evaluateRequestSafely의 async { }.await()는 suspend 함수 안이라 thread를 막지 않는다."),
            ".wait(" to Allowed(
                1,
                "drainMonitor.wait. stop(DeadlineDrainStop)의 측정 경로이고 production 생명주기는 부르지 않는다. 쓰는 곳은 SerializedDecisionWorkerTest뿐이다(ticket 14에서 정한다).",
            ),
        ),
    )

    private val hookCeilings: Map<String, Int> = mapOf(
        "blockers/AppRuleBlocker.kt" to 18,
        "domain/apprules/AndroidAppRuleWakeScheduler.kt" to 1, // onWake: wake port callback, not a test hook
        "domain/apprules/AppRuleWakeScheduler.kt" to 1, // onWake
    )

    private val hookDeclaration = Regex(
        """\bvar\s+(\w+)\s*:\s*\(\s*(?:suspend\s+)?\([^()]*\)\s*->\s*[\w.<>?, ]+\)\s*\?""",
    )

    /** 주석과 import는 낱말 하나로 횟수가 달라지므로 지우되, 줄 번호가 유지되게 줄바꿈은 남긴다. */
    private fun code(file: File): String = code(file.readText())

    private fun code(source: String): String {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
            .replace(source) { m -> "\n".repeat(m.value.count { it == '\n' }) }
        return noBlock.lines().joinToString("\n") { line ->
            if (line.trimStart().startsWith("import ")) "" else line.substringBefore("//")
        }
    }

    /** blockers/에서 앱 규칙 집행이 아닌 기능의 file. ADR 0004의 대상이 아니다. uihider/도 같다. */
    private val otherBlockers = setOf(
        "AntiUninstallBlocker.kt", "BaseBlocker.kt", "BrowserBlocker.kt", "FocusModeBlocker.kt",
        "KeywordBlocker.kt", "KeywordUsageLimit.kt", "ReelBlocker.kt", "ReelScriptRunner.kt",
    )

    /** 앱 규칙 집행 소스인가. path는 [mainRoot] 기준이다. */
    internal fun isEnforcementSource(path: String): Boolean = when {
        path.startsWith("blockers/uihider/") -> false
        path.startsWith("blockers/") -> path.removePrefix("blockers/") !in otherBlockers
        else -> path.startsWith("domain/apprules/") && !path.endsWith("/RestCycleStore.kt")
    }

    private fun scannedMainFiles(): Map<String, File> {
        val byPath = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associateBy { it.relativeTo(mainRoot).invariantSeparatorsPath }
            .filterKeys(::isEnforcementSource)
        assertTrue("검사한 소스 file이 없다. 작업 디렉터리를 확인하라: ${mainRoot.absolutePath}", byPath.isNotEmpty())
        val codeLines = byPath.values.sumOf { code(it).lines().count { l -> l.isNotBlank() } }
        assertTrue("검사한 코드가 0줄이다. 경로를 확인하라: ${mainRoot.absolutePath}", codeLines > 0)
        return byPath
    }

    /** [sources](path to 소스) 가운데 집행 소스의 lock과 대기가 ceiling과 다른 곳. */
    internal fun lockProblems(sources: Map<String, String>): List<String> {
        val problems = mutableListOf<String>()
        for ((path, source) in sources.filterKeys(::isEnforcementSource)) {
            val text = code(source)
            for ((kind, regex) in blockingKinds) {
                val actual = regex.findAll(text).count()
                val allowed = blockingCeilings[path]?.get(kind)
                val ceiling = allowed?.count ?: 0
                if (actual > ceiling) {
                    problems += "$path: `$kind` ${actual}회 > ceiling $ceiling. " +
                        "ADR 0004는 새 대기/lock을 금지한다. main looper가 상태를 소유하게 고쳐라." +
                        (allowed?.let { " (이미 허용한 이유: ${it.reason})" } ?: "")
                } else if (actual < ceiling) {
                    problems += "$path: `$kind` ${actual}회 < ceiling $ceiling. " +
                        "줄어든 만큼 이 test의 blockingCeilings를 $actual 로 낮춰라. 진전이 되돌아가면 안 된다."
                }
            }
        }
        return problems
    }

    @Test
    fun aLockInAFileSplitOutOfTheBlockerIsReported() {
        val lock = "class Split { fun add() = synchronized(this) {} }"
        val paths = listOf("blockers/AppRuleCovers.kt", "blockers/apprules/Covers.kt")

        assertEquals(emptyList<String>(), paths.filter { lockProblems(mapOf(it to lock)).isEmpty() })
    }

    @Test
    fun appRuleEnforcementDoesNotAddWaitingOrLocks() {
        val files = scannedMainFiles()
        val problems = lockProblems(files.mapValues { it.value.readText() })
        val missing = blockingCeilings.keys - files.keys
        assertTrue("ceiling에 적힌 file이 없다(옮김/삭제?): $missing", missing.isEmpty())
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun productionTestOnlyHooksDoNotGrow() {
        val files = scannedMainFiles()
        val found = files.mapValues { (_, file) -> hookDeclaration.findAll(code(file)).map { it.groupValues[1] }.toList() }
        val problems = mutableListOf<String>()
        for ((path, names) in found) {
            val ceiling = hookCeilings[path] ?: 0
            if (names.size > ceiling) {
                problems += "$path: nullable 함수 var ${names.size}개 > ceiling $ceiling. " +
                    "production에 test 전용 hook을 늘리지 마라. wakeScheduler/depsFactory처럼 생성자 인자로 주입하라. 발견: $names"
            } else if (names.size < ceiling) {
                problems += "$path: nullable 함수 var ${names.size}개 < ceiling $ceiling. " +
                    "이 test의 hookCeilings를 ${names.size} 로 낮춰라. 발견: $names"
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    // 지금 tip에 남아 있는 위반. 늘리지 말고, 고치면 같이 줄인다.
    private val reflectedLockBaseline: Map<String, Int> = mapOf(
    )

    private val reflectedLockRead = Regex(
        """\b(getField|setField|getDeclaredField|awaitNonNullField|invokePrivate)\(\s*[^\x22()]*?(?:\([^()]*\)[^\x22()]*?)*,?\s*\x22(\w*(?:Lock|Mutex)|lock|mutex)\x22""",
    )

    @Test
    fun testsDoNotReadProductionLocksByReflection() {
        val roots = listOf(File("src/test"), File("src/androidTest"))
        val files = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }.filter { it.name != "AppRuleOwnershipRatchetTest.kt" }
        assertTrue("검사한 test file이 없다. 작업 디렉터리를 확인하라: ${roots.map { it.absolutePath }}", files.isNotEmpty())
        assertTrue("검사한 test 코드가 0줄이다.", files.sumOf { code(it).lines().count { l -> l.isNotBlank() } } > 0)
        val found = files.associate { file ->
            file.invariantSeparatorsPath to reflectedLockRead.findAll(code(file)).map { it.groupValues[2] }.toList()
        }.filterValues { it.isNotEmpty() }
        val problems = mutableListOf<String>()
        for (path in found.keys + reflectedLockBaseline.keys) {
            val names = found[path].orEmpty()
            val ceiling = reflectedLockBaseline[path] ?: 0
            if (names.size > ceiling) {
                problems += "$path: reflection으로 production lock을 읽는다 $names (baseline $ceiling). " +
                    "test가 production lock을 쥐면 순서가 막힌다. 관측 seam이나 생성자 주입을 써라."
            } else if (names.size < ceiling) {
                problems += "$path: 위반이 ${names.size}개로 줄었다(baseline $ceiling). reflectedLockBaseline을 ${names.size} 로 낮춰라."
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

}
