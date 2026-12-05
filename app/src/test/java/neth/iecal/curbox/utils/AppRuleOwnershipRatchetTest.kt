package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR 0004: main looper가 앱 규칙 집행 상태의 유일한 소유자다.
 * 반복해서 brief에 적던 규칙을 build 검사로 옮긴 ratchet이다.
 *
 * 1. 대기/lock 사용 횟수는 ceiling을 넘을 수 없다. ceiling보다 줄면 ceiling도 따라 내려야 한다.
 * 2. production의 test 전용 hook(nullable 함수 type의 mutable property)도 같은 규칙을 따른다.
 * 3. test는 reflection으로 production lock/mutex를 읽지 않는다. 지금 남은 위반은 baseline으로 묶는다.
 *
 * 검사 대상 file 선정: AppRuleBlocker.kt, AppRuleDeps.kt, domain/apprules 전체.
 * RestCycleStore.kt는 ADR 0004가 허용한 예외(AtomicRestCycleStore의 lock)라서 뺀다.
 * ceiling 맵에 없는 file은 ceiling 0이므로, 새 file이 lock을 들이면 바로 실패한다.
 */
class AppRuleOwnershipRatchetTest {

    private val mainRoot = File("src/main/java/neth/iecal/curbox")

    private val blockingKinds: Map<String, Regex> = mapOf(
        "synchronized(" to Regex("""\bsynchronized\s*\("""),
        "runBlocking" to Regex("""\brunBlocking\b"""),
        "Mutex" to Regex("""Mutex\b"""),
        ".lock()" to Regex("""\.lock\(\)"""),
        "ReentrantLock" to Regex("""\bReentrantLock\b"""),
    )

    // 2026-12-05 tip(arch-test-cleanup) 기준 실측값. 줄이면 같이 내린다.
    private val blockingCeilings: Map<String, Map<String, Int>> = mapOf(
        "blockers/AppRuleBlocker.kt" to mapOf("synchronized(" to 98, "runBlocking" to 1, "Mutex" to 6),
        "domain/apprules/AndroidAppRuleWakeScheduler.kt" to mapOf("synchronized(" to 4),
        "domain/apprules/ForegroundEvidenceContract.kt" to mapOf("synchronized(" to 2),
        "domain/apprules/GuardianApprovalCoordinator.kt" to mapOf("synchronized(" to 10),
        "domain/apprules/SerializedDecisionWorker.kt" to mapOf("synchronized(" to 18),
    )

    private val hookCeilings: Map<String, Int> = mapOf(
        "blockers/AppRuleBlocker.kt" to 30,
        "domain/apprules/AndroidAppRuleWakeScheduler.kt" to 1, // onWake: wake port callback, not a test hook
        "domain/apprules/AppRuleWakeScheduler.kt" to 1, // onWake
    )

    private val hookDeclaration = Regex(
        """\bvar\s+(\w+)\s*:\s*\(\s*(?:suspend\s+)?\([^()]*\)\s*->\s*[\w.<>?, ]+\)\s*\?""",
    )

    /** 주석과 import는 낱말 하나로 횟수가 달라지므로 지우되, 줄 번호가 유지되게 줄바꿈은 남긴다. */
    private fun code(file: File): String {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
            .replace(file.readText()) { m -> "\n".repeat(m.value.count { it == '\n' }) }
        return noBlock.lines().joinToString("\n") { line ->
            if (line.trimStart().startsWith("import ")) "" else line.substringBefore("//")
        }
    }

    private fun scannedMainFiles(): Map<String, File> {
        val files = (
            listOf(File(mainRoot, "blockers/AppRuleBlocker.kt"), File(mainRoot, "blockers/AppRuleDeps.kt")) +
                File(mainRoot, "domain/apprules").walkTopDown().filter { it.isFile && it.extension == "kt" }
            )
            .filter { it.name != "RestCycleStore.kt" }
        assertTrue("검사한 소스 file이 없다. 작업 디렉터리를 확인하라: ${mainRoot.absolutePath}", files.isNotEmpty())
        val byPath = files.associateBy { it.relativeTo(mainRoot).invariantSeparatorsPath }
        val codeLines = byPath.values.sumOf { code(it).lines().count { l -> l.isNotBlank() } }
        assertTrue("검사한 코드가 0줄이다. 경로를 확인하라: ${mainRoot.absolutePath}", codeLines > 0)
        return byPath
    }

    @Test
    fun appRuleEnforcementDoesNotAddWaitingOrLocks() {
        val files = scannedMainFiles()
        val problems = mutableListOf<String>()
        for ((path, file) in files) {
            val text = code(file)
            for ((kind, regex) in blockingKinds) {
                val actual = regex.findAll(text).count()
                val ceiling = blockingCeilings[path]?.get(kind) ?: 0
                if (actual > ceiling) {
                    problems += "$path: `$kind` ${actual}회 > ceiling $ceiling. " +
                        "ADR 0004는 새 대기/lock을 금지한다. main looper가 상태를 소유하게 고쳐라."
                } else if (actual < ceiling) {
                    problems += "$path: `$kind` ${actual}회 < ceiling $ceiling. " +
                        "줄어든 만큼 이 test의 blockingCeilings를 $actual 로 낮춰라. 진전이 되돌아가면 안 된다."
                }
            }
        }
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
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerDestroyFaultRedTest.kt" to 1,
        "src/androidTest/java/neth/iecal/curbox/blockers/AppRuleBlockerRefreshOrderingRedTest.kt" to 2,
        "src/androidTest/java/neth/iecal/curbox/blockers/GuardianWorkerInstrumentationTestSupport.kt" to 1,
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
