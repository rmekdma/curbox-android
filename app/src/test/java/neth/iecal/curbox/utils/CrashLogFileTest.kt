package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashLogFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun smallEntriesAreAppendedInOrder() {
        val file = File(tmp.root, "crash_log.txt")
        val log = CrashLogFile(file, maxBytes = 1_000)
        log.append("first\n")
        log.append("second\n")
        assertEquals("first\nsecond\n", file.readText())
    }

    @Test
    fun fileStaysUnderCapAndKeepsNewestEntries() {
        val file = File(tmp.root, "crash_log.txt")
        val cap = 1_000L
        val log = CrashLogFile(file, maxBytes = cap)
        repeat(200) { log.append("entry-$it ${"x".repeat(40)}\n") }
        assertTrue("size=${file.length()}", file.length() <= cap)
        val text = file.readText()
        assertTrue(text.contains("entry-199 "))
        assertTrue(!text.contains("entry-0 "))
    }

    @Test
    fun singleEntryLargerThanCapIsTruncatedToCap() {
        val file = File(tmp.root, "crash_log.txt")
        val log = CrashLogFile(file, maxBytes = 100)
        log.append("a".repeat(500) + "END\n")
        assertTrue(file.length() <= 100)
        assertTrue(file.readText().endsWith("END\n"))
    }
}
