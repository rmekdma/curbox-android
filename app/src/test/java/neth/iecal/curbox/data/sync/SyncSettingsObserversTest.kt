package neth.iecal.curbox.data.sync

import androidx.datastore.core.DataStoreFactory
import com.google.gson.Gson
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.GsonSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** P1: sync's settings observers over the production serializer and a real DataStore. */
class SyncSettingsObserversTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val escaped = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error -> escaped += error }
    )

    @After
    fun stop() = scope.cancel()

    @Test
    fun anUnreadableFileReachesNoCallbackAndBothResumeOnceItIsRepaired() = runBlocking {
        val file = File(folder.root, "settings.json").apply { writeText("""{"todoAwardLedger":5}""") }
        val store = DataStoreFactory.create(
            serializer = GsonSerializer(Gson(), Settings::class.java, Settings()),
            scope = scope
        ) { file }
        val reported = CopyOnWriteArrayList<Exception>()
        val bothWaiting = CountDownLatch(2)
        val repaired = CompletableDeferred<Unit>()
        val configValues = CopyOnWriteArrayList<Settings>()
        val focusValues = CopyOnWriteArrayList<Settings>()
        val configSeen = CompletableDeferred<Settings>()
        val focusSeen = CompletableDeferred<Settings>()

        scope.observeSettingsForSync(
            settings = store.data,
            report = { reported += it },
            // Holding the retry here means the file is never read while it is rewritten.
            pause = { bothWaiting.countDown(); repaired.await() },
            onConfig = { configValues += it; configSeen.complete(it) },
            onFocus = { focusValues += it; focusSeen.complete(it) }
        )

        assertTrue("observers did not wait to retry: $escaped", bothWaiting.await(10, TimeUnit.SECONDS))
        assertEquals(emptyList<Settings>(), configValues + focusValues)
        assertTrue(reported.isNotEmpty() && reported.all { it is IOException })

        file.writeText(
            checkNotNull(javaClass.classLoader!!.getResource("settings-fixture-2026-12.json")).readText()
        )
        repaired.complete(Unit)

        withTimeout(10_000) {
            assertEquals("rule-fx-9c3", configSeen.await().appRuleSnapshot.appRules.single().id)
            assertEquals("focus-fx-1", focusSeen.await().activeManualFocusGroupId.first)
        }
        assertEquals(emptyList<Throwable>(), escaped)
    }
}
