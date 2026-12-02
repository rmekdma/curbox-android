package neth.iecal.curbox.utils

import java.io.File
import java.lang.reflect.Field
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * test source가 문자열 이름으로 reflection 호출하는 field와 method가 대상 class에 아직 선언되어 있는지 확인한다.
 * 컴파일러는 이 문자열을 확인하지 못하므로, 이름을 바꾸면 기기에서 androidTest가 실패하기 전까지 알 수 없다.
 *
 * 검사하는 호출:
 * - helper: `getField`, `setField`, `invokePrivate`, `awaitNonNullField`(target, "name", ...)
 * - 직접 호출: `X::class.java` 또는 `expr.javaClass` 뒤의 `getDeclaredField`, `getDeclaredMethod`, `getMethod`
 *
 * 대상 class를 정적으로 정할 수 없는 호출은 [unresolved]로 출력하고 검사하지 않는다.
 */
class TestReflectionNamesExistTest {

    private data class Call(val file: File, val line: Int, val member: String, val isMethod: Boolean, val receiver: String)

    private val helperCall = Regex(
        """\b(getField|setField|invokePrivate|awaitNonNullField)\(\s*(getField\(\s*[\w.!]+\s*,\s*"\w+"\s*\)!*|[\w.!]+)\s*,\s*"(\w+)"""",
    )
    private val directCall = Regex(
        """((?:[\w.!]+\.)?javaClass|[A-Z]\w*::class\.java)\s*\.\s*(getDeclaredField|getDeclaredMethod|getMethod)\(\s*"(\w+)"""",
    )

    // 위 두 regex로 읽지 못한 호출이 조용히 빠지지 않도록, 문자열 이름이 있는 호출 시작점을 따로 센다.
    private val anyLiteralCall = Regex(
        """\b(getField|setField|invokePrivate|awaitNonNullField|getDeclaredField|getDeclaredMethod|getMethod)\([^)]{0,120}?"\w+"""",
    )

    // test가 AppRuleBlocker를 담는 변수 이름. 선언 형태가 제각각이라 이름으로 정한다.
    private val blockerNames = setOf("blocker", "createdBlocker")

    private val unresolved = mutableListOf<String>()

    @Test
    fun reflectionNamesUsedByTestsStillExistInTargetClasses() {
        val files = listOf("src/test", "src/androidTest")
            .map { File(it) }
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .filter { it.name != "TestReflectionNamesExistTest.kt" }
        assertTrue("검사한 test 소스 파일이 없다. 작업 디렉터리를 확인하라: ${File("src").absolutePath}", files.isNotEmpty())

        val classIndex = indexMainClasses()
        val failures = mutableListOf<String>()
        var checked = 0
        for (file in files) {
            val text = file.readText()
            val covered = mutableListOf<IntRange>()
            for (call in collectCalls(file, text, covered)) {
                val target = resolveClass(call.receiver, text, call.line, classIndex)
                val where = "${call.file.path}:${call.line}"
                if (target == null) {
                    unresolved += "$where  ${call.receiver} -> \"${call.member}\""
                    continue
                }
                checked++
                if (!declares(target, call.member, call.isMethod)) {
                    failures += "$where  ${target.simpleName}에 ${if (call.isMethod) "method" else "field"} \"${call.member}\"가 없다"
                }
            }
            anyLiteralCall.findAll(text)
                .filter { m -> covered.none { m.range.first in it } && !isDefinition(text, m.range.first) }
                .forEach { unresolved += "${file.path}:${lineOf(text, it.range.first)}  (읽지 못한 호출) ${it.value}" }
        }

        println("reflection 이름 검사: ${checked}건 검사, 대상 class를 정하지 못한 호출 ${unresolved.size}건")
        unresolved.forEach { println("  unresolved: $it") }
        assertTrue("검사한 reflection 호출이 없다. 정규식과 소스 경로를 확인하라.", checked > 0)
        assertTrue("대상 class에 없는 reflection 이름:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    private fun collectCalls(file: File, text: String, covered: MutableList<IntRange>): List<Call> {
        val calls = mutableListOf<Call>()
        for (m in helperCall.findAll(text)) {
            covered += m.range
            val isMethod = m.groupValues[1] == "invokePrivate"
            calls += Call(file, lineOf(text, m.range.first), m.groupValues[3], isMethod, m.groupValues[2])
            // getField(getField(a, "x")!!, "y")의 안쪽 호출도 이름 검사 대상이다.
            Regex("""getField\(\s*([\w.!]+)\s*,\s*"(\w+)"""").find(m.groupValues[2])?.let {
                calls += Call(file, lineOf(text, m.range.first), it.groupValues[2], false, it.groupValues[1])
            }
        }
        for (m in directCall.findAll(text)) {
            covered += m.range
            val isMethod = m.groupValues[2] != "getDeclaredField"
            calls += Call(file, lineOf(text, m.range.first), m.groupValues[3], isMethod, m.groupValues[1])
        }
        return calls
    }

    private fun isDefinition(text: String, index: Int): Boolean =
        text.substring(maxOf(0, index - 40), index).contains("fun ") &&
            !text.substring(maxOf(0, index - 40), index).substringAfterLast("fun ").contains("\n")

    /** receiver 식에서 대상 class를 정한다. 정하지 못하면 null. */
    private fun resolveClass(receiver: String, text: String, line: Int, classIndex: Map<String, String>): Class<*>? {
        val expr = receiver.trim().removeSuffix("!!").removeSuffix("!")
        val classLiteral = Regex("""^([A-Z]\w*)::class\.java$""").find(expr)
        if (classLiteral != null) return classIndex[classLiteral.groupValues[1]]?.let { Class.forName(it) }

        val javaClassOwner = expr.removeSuffix("javaClass").removeSuffix(".")
        if (expr.endsWith("javaClass")) {
            if (javaClassOwner.isEmpty()) return extensionReceiver(text, line, classIndex)
            return resolveClass(javaClassOwner, text, line, classIndex)
        }

        val nested = Regex("""^getField\(\s*([\w.!]+)\s*,\s*"(\w+)"\s*\)$""").find(expr)
        if (nested != null) return fieldType(resolveClass(nested.groupValues[1], text, line, classIndex), nested.groupValues[2])

        val last = expr.substringAfterLast('.')
        if (last in blockerNames) return classIndex["AppRuleBlocker"]?.let { Class.forName(it) }
        if (expr == "this") return enclosingApplyClass(text, line, classIndex)

        // val x = getField(owner, "name") 으로 받은 변수는 field 선언 type을 쓴다.
        val assignment = Regex("""\bval\s+${Regex.escape(expr)}\s*=\s*\(?\s*getField\(\s*([\w.!]+)\s*,\s*"(\w+)"\s*\)""").find(text)
        if (assignment != null) return fieldType(resolveClass(assignment.groupValues[1], text, line, classIndex), assignment.groupValues[2])
        return null
    }

    private fun fieldType(owner: Class<*>?, name: String): Class<*>? =
        owner?.let { findField(it, name)?.type }

    /** `fun Foo.bar()` 안의 bare `javaClass`는 확장 receiver Foo다. */
    private fun extensionReceiver(text: String, line: Int, classIndex: Map<String, String>): Class<*>? {
        val before = linesBefore(text, line)
        val name = Regex("""fun\s+(?:<[^>]*>\s*)?([A-Z]\w*)\.""").findAll(before).lastOrNull()?.groupValues?.get(1)
        return name?.let { classIndex[it] }?.let { Class.forName(it) }
    }

    /** `Foo(...).apply {` 블록 안의 `this`는 Foo다. */
    private fun enclosingApplyClass(text: String, line: Int, classIndex: Map<String, String>): Class<*>? {
        val before = linesBefore(text, line)
        val name = Regex("""\b([A-Z]\w*)\([^)]*\)\.apply\s*\{""").findAll(before).lastOrNull()?.groupValues?.get(1)
        return name?.let { classIndex[it] }?.let { Class.forName(it) }
    }

    private fun linesBefore(text: String, line: Int): String = text.lines().take(line).joinToString("\n")

    private fun lineOf(text: String, index: Int): Int = text.substring(0, index).count { it == '\n' } + 1

    private fun findField(type: Class<*>, name: String): Field? =
        generateSequence(type) { it.superclass }.flatMap { it.declaredFields.asSequence() }.firstOrNull { it.name == name }

    private fun declares(type: Class<*>, name: String, isMethod: Boolean): Boolean {
        if (!isMethod) return findField(type, name) != null
        // internal 함수는 `name$module`로 mangling된다.
        return generateSequence(type) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .any { it.name == name || it.name.startsWith("$name$") }
    }

    /** main 소스의 class, object, interface 단순 이름을 정규화된 이름으로 바꾸는 표. */
    private fun indexMainClasses(): Map<String, String> {
        val decl = Regex("""(?m)^\s*(?:[\w ]+\s)?(?:class|object|interface)\s+([A-Z]\w*)""")
        val index = mutableMapOf<String, String>()
        File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            val pkg = Regex("""(?m)^package\s+([\w.]+)""").find(text)?.groupValues?.get(1) ?: return@forEach
            decl.findAll(text).forEach { index.putIfAbsent(it.groupValues[1], "$pkg.${it.groupValues[1]}") }
        }
        assertTrue("main 소스 class를 하나도 찾지 못했다.", index.isNotEmpty())
        return index
    }
}
