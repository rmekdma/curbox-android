package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * release 빌드는 minify를 쓰지 않아 R8로 로그를 제거할 수 없다.
 * 그래서 Log.i/d/v 직접 호출을 금지하고 [AppLog]만 허용한다.
 */
class NoDirectInfoLogTest {

    private val directCall = Regex("""\bLog\.(i|d|v)\s*\(""")

    @Test
    fun appSourcesDoNotCallInfoDebugVerboseLogDirectly() {
        val srcRoot = File("src")
        val scanned = srcRoot.listFiles { f -> f.isDirectory && f.name != "test" && f.name != "androidTest" }
            .orEmpty()
            .flatMap { it.walkTopDown().filter { f -> f.isFile && (f.extension == "kt" || f.extension == "java") }.toList() }
            .filter { it.name != "AppLog.kt" }
        // 작업 디렉터리가 바뀌어 아무것도 검사하지 못하면 빈 offenders로 항상 통과하므로 막는다.
        assertTrue("검사한 소스 파일이 없다. 작업 디렉터리를 확인하라: ${srcRoot.absolutePath}", scanned.isNotEmpty())
        val offenders = scanned
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    if (directCall.containsMatchIn(line)) "${file.path}:${index + 1}" else null
                }
            }
        assertTrue(
            "Log.i/d/v 직접 호출 금지. AppLog를 사용하라: $offenders",
            offenders.isEmpty(),
        )
    }
}
