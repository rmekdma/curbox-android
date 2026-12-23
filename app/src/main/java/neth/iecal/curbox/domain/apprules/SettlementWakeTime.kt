package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.utils.UseDayCalculator

private const val FIRST_SETTLEMENT_RETRY_MS = 60_000L
private const val MAX_SETTLEMENT_RETRY_MS = 3_600_000L

/** The wait after attempt number [attempts] (1 or more): 1, 2, 4 and so on, at most 60 minutes. */
internal fun settlementRetryDelayMs(attempts: Int): Long =
    (FIRST_SETTLEMENT_RETRY_MS shl (attempts - 1).coerceIn(0, 6)).coerceAtMost(MAX_SETTLEMENT_RETRY_MS)

/**
 * When settlement should next run. A result at or before [nowMs] means it is due at once.
 *
 * It is due at the first reset after [settledAtMs], the time of the last settlement that was
 * stored, or now when there is none. It never comes before [retryAtMs], the hold after an attempt.
 */
internal fun settlementWakeAtMs(
    settledAtMs: Long?,
    retryAtMs: Long,
    nowMs: Long,
    calculator: UseDayCalculator
): Long {
    // Both minimums guard against a clock that was set back, which would leave a time far ahead.
    val dueAtMs = settledAtMs?.let { calculator.nextResetBoundaryAfter(minOf(it, nowMs)) } ?: nowMs
    return maxOf(dueAtMs, minOf(retryAtMs, nowMs + MAX_SETTLEMENT_RETRY_MS))
}
