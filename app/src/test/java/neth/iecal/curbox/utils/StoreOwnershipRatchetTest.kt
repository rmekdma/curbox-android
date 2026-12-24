package neth.iecal.curbox.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The app runs in several processes. Each stored file has one owner that opens it, because a second
 * DataStore on the same file breaks it, and a second Room database misses the other's changes.
 */
class StoreOwnershipRatchetTest {

    private val owners = mapOf(
        "app/src/main/java/neth/iecal/curbox/data/db/AppDatabase.kt" to 1,
        "app/src/main/java/neth/iecal/curbox/utils/DataStore.kt" to 1,
        // Each plugin has a file of its own, and this is the only place that opens one.
        "app/src/main/java/neth/iecal/curbox/plugins/PluginRuntime.kt" to 1,
    )

    private val storeOpening = Regex(
        """\b(?:databaseBuilder|inMemoryDatabaseBuilder|dataStore|preferencesDataStore)\s*(?:<[^()]*>)?\s*\(""" +
            """|DataStoreFactory\s*\.\s*create\w*\s*(?:<[^()]*>)?\s*\(""",
    )

    private fun openings(source: String): Int {
        val noBlock = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL).replace(source, "")
        return storeOpening.findAll(noBlock.lines().joinToString("\n") { it.substringBefore("//") }).count()
    }

    @Test
    fun onlyTheOwnersOpenAStore() {
        val root = File("..")
        val found = listOf("app", "apitester", "plugin-contract", "todo-plugin")
            .flatMap { module -> File(root, "$module/src").listFiles().orEmpty().toList() }
            .filterNot { it.name.contains("test", ignoreCase = true) }
            .flatMap { sourceSet -> sourceSet.walkTopDown().filter { it.extension == "kt" } }
            .associate { it.relativeTo(root).invariantSeparatorsPath to openings(it.readText()) }
            .filterValues { it > 0 }

        assertEquals(
            "Use AppDatabase.getInstance() for Room, and DataStoreManager from utils/DataStore.kt for settings",
            owners,
            found,
        )
    }

    @Test
    fun everyWayToOpenAStoreIsCounted() {
        listOf(
            "Room.databaseBuilder(context, AppDatabase::class.java, NAME)",
            "androidx.room.Room.inMemoryDatabaseBuilder<AppDatabase>(context)",
            "MultiProcessDataStoreFactory.create(serializer) { file }",
            "androidx.datastore.core.DataStoreFactory\n    .create(serializer) { file }",
            "PreferenceDataStoreFactory.createWithPath(produceFile = { path })",
            "private val Context.store by dataStore(\"settings.json\", serializer)",
            "val Context.store: DataStore<Settings> by androidx.datastore.dataStore<Settings>(NAME, serializer)",
            "val Context.prefs by preferencesDataStore(name = NAME)",
        ).forEach { assertEquals(it, 1, openings(it)) }
    }

    @Test
    fun usingAnOpenStoreIsNotCounted() {
        listOf(
            "AppDatabase.getInstance(context)",
            "DataStoreManager(context)",
            "getSettingsDataStore(context, gson)",
            "// DataStoreFactory.create( would open a second store",
        ).forEach { assertEquals(it, 0, openings(it)) }
    }
}
