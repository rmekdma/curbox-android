package neth.iecal.curbox.utils

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

/** The key that usage rows are stored under stays the same when the device language changes. */
class DayKeyTest {
    private val before = Locale.getDefault()

    @After
    fun restoreLanguage() = Locale.setDefault(before)

    @Test
    fun usageStoredBeforeALanguageChangeIsFoundAfterIt() {
        Locale.setDefault(Locale.ENGLISH)
        val stored = TimeTools.getCurrentDate()

        Locale.setDefault(Locale.KOREA)

        assertEquals(stored, TimeTools.getCurrentDate())
        assertEquals(stored, TimeTools.dayKey(LocalDate.now()))
    }
}
