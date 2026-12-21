package neth.iecal.curbox.utils

import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import com.google.gson.Gson
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** The only input that makes a read throw while other parse failures still read defaults. */
    @Test
    fun aLegacyPluginKeyThatCannotMigrateFailsTheReadWithAnIOException() = runBlocking {
        assertTrue("todo plugin is not on the test classpath", PluginCatalog.factories.any { it.id == TODO })
        val file = fileWith(UNREADABLE)
        val fromSerializer = runCatching {
            serializer().readFrom(ByteArrayInputStream(UNREADABLE.toByteArray()))
        }.exceptionOrNull()

        val fromStore = runCatching { store(file).data.first() }.exceptionOrNull()

        assertEquals(PluginMigrationException::class.java, fromSerializer?.javaClass)
        // The store does not hand the serializer's exception through: it wraps it in a plain
        // IOException, so callers can only rely on the IOException type.
        assertTrue(fromStore is IOException)
        assertTrue(
            generateSequence(fromStore) { it.cause }.any { it is PluginMigrationException }
        )
        assertArrayEquals(UNREADABLE.toByteArray(), file.readBytes())
    }

    @Test
    fun theSameStoreReadsAgainAfterTheFileIsRepaired() = runBlocking {
        val file = fileWith(UNREADABLE)
        val store = store(file)
        assertTrue(runCatching { store.data.first() }.exceptionOrNull() is IOException)

        file.writeText(fixtureText())

        assertEquals("rule-fx-9c3", store.data.first().appRuleSnapshot.appRules.single().id)
    }

    private companion object {
        const val TODO = "todo"
        const val UNREADABLE = """{"todoAwardLedger":5}"""
    }
}
