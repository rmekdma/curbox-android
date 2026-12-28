package neth.iecal.todo

import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import neth.iecal.plugin.AdditionalTimeOfferResult
import neth.iecal.plugin.AdditionalTimeUnavailableReason
import neth.iecal.plugin.AdditionalTimeUnavailableReason.LOOKUP_FAILED
import neth.iecal.plugin.AdditionalTimeUnavailableReason.NONE_LEFT
import neth.iecal.plugin.AdditionalTimeUnavailableReason.SIGN_IN_NEEDED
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

        val offer = (repository(host, store, api).offer("rule") as AdditionalTimeOfferResult.Offered).offer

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

    @Test fun `an ended day whose report failed is paid once after the report recovers`() = runBlocking {
        var offline = true
        val api = StudyApi(onReport = { if (offline) throw TodoApiException(kind = LearningFailure.NETWORK) })
        val host = FakeTimeHost(pendingDay = "2026-11-05")
        val store = signedInStore()

        assertTrue("a failed report asks for another try", repository(host, store, api).settleEnded())
        assertEquals(emptyList<Pair<String, Long>>(), host.settled)

        offline = false
        // A new repository, as after a service restart, knows only what the host stored.
        assertFalse(repository(host, store, api).settleEnded())
        repository(host, store, api).settleEnded()
        assertEquals(listOf("2026-11-05" to 20L), host.settled)
    }

    @Test fun `a rejected automatic sign in is stored and not repeated`() = runBlocking {
        val store = signedInStore()
        val api = ExpiredTokenApi(rejectSignIn = true)
        val repository = repository(FakeTimeHost(), store, api)

        assertEquals(unavailable(SIGN_IN_NEEDED), repository.offer("rule"))
        assertEquals(LearningFailure.AUTHENTICATION, store.read().authFailure)
        assertEquals(unavailable(SIGN_IN_NEEDED), repository.offer("rule"))
        assertEquals(1, api.signIns)
    }

    @Test fun `a signed out parent is told to sign in`() = runBlocking {
        val store = signedInStore()
        store.authTransaction { it.copy(state = LearningState(), sessionRef = null) to Unit }

        assertEquals(unavailable(SIGN_IN_NEEDED), repository(FakeTimeHost(), store, StudyApi()).offer("rule"))
    }

    @Test fun `another account is told to sign in even though it has no such child`() = runBlocking {
        val store = signedInStore()
        store.authTransaction {
            it.copy(state = LearningState(accountId = "other"), monitor = MonitorState(accountId = "other")) to Unit
        }

        assertEquals(unavailable(SIGN_IN_NEEDED), repository(FakeTimeHost(), store, StudyApi()).offer("rule"))
    }

    @Test fun `a lost stored session is told to sign in`() = runBlocking {
        val store = signedInStore()
        store.clearSessions()

        assertEquals(unavailable(SIGN_IN_NEEDED), repository(FakeTimeHost(), store, StudyApi()).offer("rule"))
    }

    @Test fun `a child that is no longer watched is a failed lookup`() = runBlocking {
        val store = signedInStore()
        store.authTransaction { it.copy(monitor = it.monitor.copy(registrations = emptyMap())) to Unit }

        assertEquals(unavailable(LOOKUP_FAILED), repository(FakeTimeHost(), store, StudyApi()).offer("rule"))
    }

    @Test fun `no study time left to give is said as none left`() = runBlocking {
        val none = StudyApi(seconds = "0")

        assertEquals(unavailable(NONE_LEFT), repository(FakeTimeHost(), signedInStore(), none).offer("rule"))
    }

    @Test fun `a day that was already settled has none left`() = runBlocking {
        val host = FakeTimeHost(settledDay = "2026-11-06")

        assertEquals(unavailable(NONE_LEFT), repository(host, signedInStore(), StudyApi()).offer("rule"))
    }

    @Test fun `a network problem is a failed lookup and is logged`() = runBlocking {
        val logged = mutableListOf<Throwable>()
        val api = StudyApi(onReport = { throw TodoApiException(kind = LearningFailure.NETWORK) })
        val repository = TodoAwardRepository(FakeTimeHost(), signedInStore(), api, "Todo", { logged.add(it) })

        assertEquals(unavailable(LOOKUP_FAILED), repository.offer("rule"))
        assertEquals(1, logged.size)
    }

    @Test fun `a rule change during the lookup is a failed lookup`() = runBlocking {
        val host = FakeTimeHost()
        val api = StudyApi(onReport = { host.changeRevision() })

        assertEquals(unavailable(LOOKUP_FAILED), repository(host, signedInStore(), api).offer("rule"))
    }

    @Test fun `a rule that is not linked has no answer`() = runBlocking {
        assertNull(repository(FakeTimeHost(), signedInStore(), StudyApi()).offer("another"))
    }

    @Test fun `a cancelled lookup stays cancelled`() = runBlocking {
        val api = StudyApi(onReport = { throw kotlinx.coroutines.CancellationException("left") })

        val failure = runCatching { repository(FakeTimeHost(), signedInStore(), api).offer("rule") }.exceptionOrNull()

        assertTrue(failure is kotlinx.coroutines.CancellationException)
    }

    private fun unavailable(reason: AdditionalTimeUnavailableReason) =
        AdditionalTimeOfferResult.Unavailable("Todo", reason)

    private inner class StudyApi(private val seconds: String = "600", private val onReport: () -> Unit = {}) : TodoApi {
        override fun signIn(email: String, password: String) = TodoSession("account", "new")
        override fun catalog(session: TodoSession) = listOf(TodoChild("Child", subjects))
        override fun report(session: TodoSession, subject: Subject, userId: String, date: String): DailyReport {
            onReport()
            return DailyReport(0, mapOf("study" to BigDecimal(seconds)))
        }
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
    private class FakeTimeHost(pendingDay: String? = null, settledDay: String? = null) : PluginTimeHost {
        val settled = mutableListOf<Pair<String, Long>>()
        private val link = TodoAwardConnection("account", "Child", "rule", "2026-11-01", "revision")
        private var state = PluginTimeState(
            useDayId = "2026-11-06",
            revision = "1",
            rules = listOf(PluginRule("rule", "Rule", eligibleForContributions = true,
                lastSettledUseDayId = "2026-11-06", rolloverEnabled = true)),
            linkedRuleId = "rule",
            data = com.google.gson.Gson().toJson(TodoAwardState(link,
                ledger = listOfNotNull(settledDay?.let { TodoAwardLedgerEntry("account", "Child", it, settled = true) }),
                pending = listOfNotNull(pendingDay?.let { TodoPendingSettlement(link, it) })))
        )

        override suspend fun read() = state
        fun changeRevision() { state = state.copy(revision = "changed") }
        override suspend fun update(expected: PluginTimeState, data: String?, linkedRuleId: String?) = error("unused")
        override suspend fun settle(expected: PluginTimeState, endedUseDayId: String, minutes: Long, data: String): Boolean {
            if (expected != state) return false
            settled.add(endedUseDayId to minutes)
            state = state.copy(revision = "2", data = data)
            return true
        }
    }
}
