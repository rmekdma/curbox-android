package neth.iecal.curbox.utils

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import com.google.gson.Gson
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.plugins.PluginCatalog
import neth.iecal.curbox.plugins.PluginMigrationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * P1: production [GsonSerializer] on real bytes, behind a real single process DataStore on a temp
 * file. Production uses the multi process factory and adds a migration; neither is exercised here.
 */
class GsonSerializerFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun closeStores() = scope.cancel()

    private fun serializer() = GsonSerializer(Gson(), Settings::class.java, Settings())

    private fun store(file: File): DataStore<Settings> =
        DataStoreFactory.create(serializer = serializer(), scope = scope) { file }

    private fun fileWith(text: String): File =
        File(folder.root, "settings.json").apply { writeText(text) }

    private fun fixtureText(): String =
        checkNotNull(javaClass.classLoader!!.getResource("settings-fixture-2026-12.json")).readText()

    @Test
    fun intactFileReadsItsValues() = runBlocking {
        val settings = store(fileWith(fixtureText())).data.first()

        assertEquals(5, settings.useDayResetHour)
        assertEquals(47, settings.useDayResetMinute)
        assertEquals("rule-fx-9c3", settings.appRuleSnapshot.appRules.single().id)
        assertEquals(37L, settings.appRuleSnapshot.appRules.single().allowedMinutes)
    }

    @Test
    fun noFileReadsDefaultsAndCreatesNoFile() = runBlocking {
        val file = File(folder.root, "settings.json")

        val settings = store(file).data.first()

        assertEquals(Settings(), settings)
        assertFalse(file.exists())
    }

    @Test
    fun oldJsonWithMissingFieldsKeepsItsValue() = runBlocking {
        val settings = store(fileWith("""{"isReelCounterOn":false}""")).data.first()

        assertFalse(settings.isReelCounterOn)
        assertTrue(settings.isAppUsageTrackingEnabled)
        assertTrue(settings.appRuleSnapshot.appRules.isEmpty())
    }

    /**
     * Every content that cannot be read as settings, as real bytes. None of them may read as
     * "no rules", and none may be replaced by a write on top.
     */
    private fun unreadableContents(): Map<String, ByteArray> {
        val intact = fixtureText()
        return mapOf(
            "truncated json" to intact.substring(0, intact.length / 2),
            "NUL bytes" to "\u0000".repeat(64),
            "trailing garbage" to """{"isReelCounterOn":false}garbage""",
            "top level array" to "[]",
            "a string in an Int field" to """{"useDayResetHour":"abc"}""",
            "no bytes" to "",
            "blanks" to " \n\t  ",
            "a null document" to "null",
            "a plugin key that cannot migrate" to UNREADABLE
        ).mapValues { it.value.toByteArray() }
    }

    private fun brokenFile(name: String, bytes: ByteArray): File =
        folder.newFile("$name.json").apply { writeBytes(bytes) }

    @Test
    fun unreadableContentFailsEveryReadWithOneFixedCorruptionAndKeepsTheBytes() = runBlocking {
        assertTrue("todo plugin is not on the test classpath", PluginCatalog.factories.any { it.id == TODO })
        val wrong = unreadableContents().mapNotNull { (name, bytes) ->
            val file = brokenFile(name, bytes)
            val store = store(file)

            val reads = List(2) { runCatching { store.data.first() } }

            // The collector logs a failure once while class and message stay the same.
            val seen = reads.map { read -> read.exceptionOrNull()?.let { it.javaClass to it.message } }
            // DataStore wraps the serializer's failure in one of its own that names the file.
            val reported = reads.all { read ->
                generateSequence(read.exceptionOrNull()) { it.cause }.any { it.message == MESSAGE }
            }
            when {
                seen.distinct().size != 1 || seen[0]?.first != CorruptionException::class.java || !reported ->
                    "$name: ${reads.map { it.getOrNull() ?: it.exceptionOrNull() }}"
                !file.readBytes().contentEquals(bytes) -> "$name: the file changed"
                else -> null
            }
        }

        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aWriteOnTopOfUnreadableContentFailsAndKeepsTheBytes() = runBlocking {
        val wrong = unreadableContents().mapNotNull { (name, bytes) ->
            val file = brokenFile(name, bytes)
            var transformRan = false

            val write = runCatching {
                store(file).updateData { transformRan = true; it.copy(isReelCounterOn = false) }
            }

            when {
                write.exceptionOrNull() !is IOException -> "$name: ${write.exceptionOrNull() ?: "accepted"}"
                transformRan -> "$name: the transform ran"
                !file.readBytes().contentEquals(bytes) -> "$name: the file changed"
                else -> null
            }
        }

        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aFailedPluginMigrationStaysTheCause() = runBlocking {
        val failure = runCatching { serializer().readFrom(ByteArrayInputStream(UNREADABLE.toByteArray())) }
            .exceptionOrNull()

        assertEquals(CorruptionException::class.java, failure?.javaClass)
        assertEquals(PluginMigrationException::class.java, failure?.cause?.javaClass)
    }

    @Test
    fun aCancellationDuringTheReadIsNotTurnedIntoCorruption() = runBlocking {
        val cancelled = CancellationException("cancelled")
        val serializer = GsonSerializer(Gson(), Settings::class.java, Settings()) { _, _ -> throw cancelled }

        val failure = runCatching { serializer.readFrom(ByteArrayInputStream("{}".toByteArray())) }
            .exceptionOrNull()

        assertSame(cancelled, failure)
    }

    @Test
    fun theSameStoreReadsAgainAfterTheFileIsRepaired() = runBlocking {
        val file = fileWith("")
        val store = store(file)
        assertTrue(runCatching { store.data.first() }.exceptionOrNull() is IOException)

        file.writeText(fixtureText())

        assertEquals("rule-fx-9c3", store.data.first().appRuleSnapshot.appRules.single().id)
    }

    private companion object {
        const val TODO = "todo"
        const val MESSAGE = "settings.json cannot be read as settings"
        const val UNREADABLE = """{"todoAwardLedger":5}"""
    }
}
