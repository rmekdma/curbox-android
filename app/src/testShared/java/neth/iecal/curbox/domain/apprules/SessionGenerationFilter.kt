package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.ForegroundSession

/**
 * Test fakes use this for the generation-aware read so they keep the same meaning as
 * `RoomCurrentUseDaySessionRepository`: a generation of 0 or less keeps every row, otherwise only
 * rows stamped with that generation or a later one survive.
 */
fun List<ForegroundSession>.sinceGeneration(generationStartedAtMs: Long): List<ForegroundSession> =
    filter { generationStartedAtMs <= 0L || it.useDayGenerationStartedAtMs >= generationStartedAtMs }
