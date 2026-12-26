package neth.iecal.curbox.plugins

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantBasis
import neth.iecal.plugin.AdditionalTimeOffer
import neth.iecal.plugin.AdditionalTimeOfferResult
import neth.iecal.plugin.AdditionalTimeProvider
import neth.iecal.plugin.AdditionalTimeUnavailableReason.LOOKUP_FAILED
import neth.iecal.plugin.AdditionalTimeUnavailableReason.NONE_LEFT
import neth.iecal.plugin.PluginTimeState
import org.junit.Assert.*
import org.junit.Test

class PluginTimeAnswerTest {
    private val basis = GuardianExtraTimeGrantBasis("rule", "2026-11-06", 0, 0)
    private val failures = mutableListOf<Throwable>()

    @Test fun `a valid offer and a reason pass through`() = runBlocking {
        val offered = ask(linked = true) { AdditionalTimeOfferResult.Offered(offer()) }
        assertEquals(16L, (offered as PluginTimeOffer).maxMinutes)

        val none = ask(linked = true) { AdditionalTimeOfferResult.Unavailable("Todo", NONE_LEFT) }
        assertEquals(PluginTimeUnavailable("Todo", NONE_LEFT), none)
    }

    @Test fun `a linked plugin that throws is a failed lookup`() = runBlocking {
        val answer = ask(linked = true) { error("broken") }

        assertEquals(PluginTimeUnavailable("Todo", LOOKUP_FAILED), answer)
        assertEquals(1, failures.size)
    }

    @Test fun `a linked plugin with an inconsistent offer is a failed lookup`() = runBlocking {
        val invalid = listOf(
            offer(max = 0, proposed = 0),
            offer(proposed = 17),
            offer(linkedRuleId = "another"),
            offer(useDayId = "2026-11-05")
        )

        for (candidate in invalid) {
            assertEquals(
                candidate.toString(), PluginTimeUnavailable("Todo", LOOKUP_FAILED),
                ask(linked = true) { AdditionalTimeOfferResult.Offered(candidate) }
            )
        }
    }

    @Test fun `an unlinked rule has no answer even when the plugin fails`() = runBlocking {
        assertNull(ask(linked = false) { error("broken") })
        assertNull(ask(linked = false) { AdditionalTimeOfferResult.Unavailable("Todo", NONE_LEFT) })
        assertNull(ask(linked = false) { AdditionalTimeOfferResult.Offered(offer(max = 0, proposed = 0)) })
        assertNull(ask(linked = true) { null })
    }

    @Test fun `cancellation is not turned into an answer`() = runBlocking {
        val failure = runCatching { ask(linked = true) { throw CancellationException("left") } }.exceptionOrNull()

        assertTrue(failure is CancellationException)
    }

    private fun offer(
        max: Long = 16, proposed: Long = max, linkedRuleId: String = "rule", useDayId: String = "2026-11-06"
    ) = AdditionalTimeOffer(
        "Todo", proposed, max, PluginTimeState(useDayId, "1", emptyList(), linkedRuleId, null),
        { _, _ -> false }
    )

    private suspend fun ask(linked: Boolean, answer: () -> AdditionalTimeOfferResult?) = askPluginForTime(
        "todo",
        object : AdditionalTimeProvider {
            override val displayName = "Todo"
            override suspend fun offer(ruleId: String) = answer()
            override suspend fun settleEnded() = false
        },
        basis, isLinked = { linked }, logFailure = { failures.add(it) }
    )
}
