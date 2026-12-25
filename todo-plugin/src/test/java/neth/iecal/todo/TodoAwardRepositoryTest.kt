package neth.iecal.todo

import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import neth.iecal.plugin.PluginRule
import neth.iecal.plugin.PluginTimeHost
import neth.iecal.plugin.PluginTimeState
import org.junit.Assert.*
import org.junit.Test

class TodoAwardRepositoryTest {
    @Test fun `an expired token signs in once and still offers the reported minutes`() = runBlocking {
        val store = signedInStore()
        val api = ExpiredTokenApi()
        val host = FakeTimeHost()

        val offer = requireNotNull(repository(host, store, api).offer("rule"))

        // 600 seconds of math and 330 of English are 15.5 minutes, which rounds up.
        assertEquals(16L, offer.proposedMinutes)
        assertEquals(1, api.signIns)
        assertEquals("new", store.readSession("ref").token)
        assertTrue(offer.prepared.withCurrentState(16) { true })
    }

    @Test fun `an expired token signs in once and still settles the ended day`() = runBlocking {
        val store = signedInStore()
        val api = ExpiredTokenApi()
        val host = FakeTimeHost(pendingDay = "2026-11-05")

        val retry = repository(host, store, api).settleEnded()

        assertEquals(listOf("2026-11-05" to 16L), host.settled)
        assertFalse(retry)
        assertEquals(1, api.signIns)
        assertEquals("new", store.readSession("ref").token)
    }

    @Test fun `a rejected automatic sign in is stored and not repeated`() = runBlocking {
        val store = signedInStore()
        val api = ExpiredTokenApi(rejectSignIn = true)
        val repository = repository(FakeTimeHost(), store, api)

        val failure = runCatching { repository.offer("rule") }.exceptionOrNull()

        assertTrue((failure as TodoApiException).authenticationRequired)
        assertEquals(LearningFailure.AUTHENTICATION, store.read().authFailure)
        assertNull(repository.offer("rule"))
        assertEquals(1, api.signIns)
    }

    private fun repository(host: PluginTimeHost, store: LearningStore, api: TodoApi) =
        TodoAwardRepository(host, store, api, "Todo")

    private val subjects = mapOf(Subject.MATH to "m", Subject.ENGLISH to "e")

    private fun signedInStore() = MemoryLearningStore().apply {
        writeSession("ref", TodoSession("account", "old", "person@example.test", "secret"))
        authTransaction { document ->
            document.copy(
                state = LearningState(accountId = "account"),
                sessionRef = "ref",
                monitor = MonitorState(accountId = "account", registrations = mapOf("Child" to 1L),
                    children = listOf(TodoChild("Child", subjects)))
            ) to Unit
        }
    }

    private inner class ExpiredTokenApi(private val rejectSignIn: Boolean = false) : TodoApi {
        var signIns = 0

        override fun signIn(email: String, password: String): TodoSession {
            signIns++
            if (rejectSignIn) throw TodoApiException(authenticationRequired = true)
            return TodoSession("account", "new")
        }

        override fun catalog(session: TodoSession): List<TodoChild> {
            rejectExpired(session)
            return listOf(TodoChild("Child", subjects))
        }

        override fun report(session: TodoSession, subject: Subject, userId: String, date: String): DailyReport {
            rejectExpired(session)
            val seconds = if (subject == Subject.MATH) "600" else "330"
            return DailyReport(0, mapOf("study" to BigDecimal(seconds)))
        }

        private fun rejectExpired(session: TodoSession) {
            if (session.token == "old") throw TodoApiException(authenticationRequired = true)
        }
    }

    /** One linked rule that rolls over, with at most one ended day waiting for its report. */
    private class FakeTimeHost(pendingDay: String? = null) : PluginTimeHost {
        val settled = mutableListOf<Pair<String, Long>>()
        private val link = TodoAwardConnection("account", "Child", "rule", "2026-11-01", "revision")
        private var state = PluginTimeState(
            useDayId = "2026-11-06",
            revision = "1",
            rules = listOf(PluginRule("rule", "Rule", eligibleForContributions = true,
                lastSettledUseDayId = "2026-11-06", rolloverEnabled = true)),
            linkedRuleId = "rule",
            data = com.google.gson.Gson().toJson(TodoAwardState(link,
                pending = listOfNotNull(pendingDay?.let { TodoPendingSettlement(link, it) })))
        )

        override suspend fun read() = state
        override suspend fun update(expected: PluginTimeState, data: String?, linkedRuleId: String?) = error("unused")
        override suspend fun settle(expected: PluginTimeState, endedUseDayId: String, minutes: Long, data: String): Boolean {
            if (expected != state) return false
            settled.add(endedUseDayId to minutes)
            state = state.copy(revision = "2", data = data)
            return true
        }
    }
}
