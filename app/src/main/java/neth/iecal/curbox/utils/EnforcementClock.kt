package neth.iecal.curbox.utils

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Calendar
import java.util.TimeZone
import neth.iecal.curbox.CrashLogger

/**
 * The time that app rules, site, keyword and short video limits, grayscale and do not disturb hours,
 * focus sessions and their records, temporary breaks, the proceed limit and the uninstall protection
 * wait are enforced with, in epoch milliseconds. [nowMs] does not carry a time zone; [zone] is the
 * one that goes with it.
 *
 * Within one boot it ignores changes to the device clock and time zone: the time advances with
 * elapsed realtime from the value the clock had when this boot was first seen, and the zone stays
 * the one the device had then. After a reboot it follows the device again. A boot that starts
 * before [BootAnchoredClock.MIN_TRUSTED_WALL_MS] follows the device once more, when the device clock
 * first passes this time. Every process of the app gets the same values.
 */
object EnforcementClock {
    @Volatile
    private var clock: BootAnchoredClock? = null

    /** Call once in every process before anything reads rules. Until then [nowMs] is the device clock. */
    fun init(context: Context) {
        if (clock != null) return
        try {
            val app = context.applicationContext ?: context
            val logger = CrashLogger(app)
            clock = BootAnchoredClock(
                deviceWallMs = System::currentTimeMillis,
                elapsedRealtimeMs = SystemClock::elapsedRealtime,
                bootCount = {
                    Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
                        .takeIf { it >= 0 }
                },
                store = FileClockAnchorStore(app.filesDir),
                onError = logger::logNonFatalError
            ).also { it.nowMs() }
        } catch (error: Exception) {
            CrashLogger(context).logNonFatalError(error)
        }
    }

    /** Never throws. */
    fun nowMs(): Long = clock?.nowMs() ?: System.currentTimeMillis()

    /** The zone that calendar days and times of day are read in. Never throws. */
    fun zone(): ZoneId = clock?.zone() ?: zoneOf(deviceZoneId())

    /** The date of [nowMs] in [zone]. Never throws. */
    fun today(): LocalDate = Instant.ofEpochMilli(nowMs()).atZone(zone()).toLocalDate()

    /** A new [Calendar] set to [atMs] in [zone]. Never throws. */
    fun calendar(atMs: Long = nowMs()): Calendar =
        Calendar.getInstance(TimeZone.getTimeZone(zone())).apply { timeInMillis = atMs }

    internal fun installForTest(replacement: BootAnchoredClock?) {
        clock = replacement
    }
}

private fun deviceZoneId(): String = TimeZone.getDefault().id

private fun zoneOf(id: String): ZoneId = try {
    ZoneId.of(id, ZoneId.SHORT_IDS)
} catch (_: Exception) {
    // A zone id that java.time does not know. A fixed zone, so every process reads the same day.
    ZoneOffset.UTC
}

/**
 * When this boot started, as [savedElapsedMs] after it the device clock told it, and the time zone
 * the device had then.
 */
internal data class ClockAnchor(
    val bootCount: Int,
    val bootAtWallMs: Long,
    val savedElapsedMs: Long,
    val zoneId: String
) {
    /** False when the device clock was too early to be right, as after a drained battery. */
    val isPlausible: Boolean
        get() = bootAtWallMs + savedElapsedMs >= BootAnchoredClock.MIN_TRUSTED_WALL_MS
}

internal interface ClockAnchorStore {
    /**
     * Gives [decide] the stored anchor, stores what it returns and returns that. No other thread or
     * process changes the anchor in between. A null result stores nothing. Throws when the anchor
     * cannot be read or written.
     */
    fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor?
}

/**
 * The [EnforcementClock] contract over injected sources.
 *
 * [nowMs] and [zone] never throw. They are the device clock and zone while this boot has no anchor
 * because [bootCount] is null or [store] fails. The first such failure goes to [onError].
 */
internal class BootAnchoredClock(
    private val deviceWallMs: () -> Long,
    private val elapsedRealtimeMs: () -> Long,
    private val bootCount: () -> Int?,
    private val store: ClockAnchorStore,
    private val onError: (Exception) -> Unit = {},
    private val deviceZoneId: () -> String = ::deviceZoneId
) {
    // The boot cannot change while the process lives. A plausible anchor cannot change either.
    @Volatile
    private var anchor: ClockAnchor? = null
    private var retryAtElapsedMs = 0L

    // Another process may have replaced an implausible anchor.
    @Volatile
    private var rereadAtElapsedMs = 0L
    private var reported = false

    fun nowMs(): Long {
        val known = currentAnchor() ?: return deviceWallMs()
        return known.bootAtWallMs + elapsedRealtimeMs()
    }

    fun zone(): ZoneId = zoneOf(currentAnchor()?.zoneId ?: deviceZoneId())

    private fun currentAnchor(): ClockAnchor? = anchor?.takeUnless(::mayBeReplaced) ?: loadAnchor()

    private fun mayBeReplaced(known: ClockAnchor): Boolean = !known.isPlausible &&
        (deviceWallMs() >= MIN_TRUSTED_WALL_MS || elapsedRealtimeMs() >= rereadAtElapsedMs)

    @Synchronized
    private fun loadAnchor(): ClockAnchor? {
        anchor?.takeUnless(::mayBeReplaced)?.let { return it }
        // A broken store must not add file work to every rule decision.
        if (elapsedRealtimeMs() < retryAtElapsedMs) return anchor
        return try {
            val boot = checkNotNull(bootCount()) { "the boot count is unavailable" }
            store.update { stored ->
                // Read under the store's lock. An earlier reading could be older than an anchor
                // another process has just saved, and would look like another boot.
                val elapsed = elapsedRealtimeMs()
                val read = ClockAnchor(boot, deviceWallMs() - elapsed, elapsed, deviceZoneId())
                // A drained battery can boot at 1970 until the network sets the clock.
                stored?.takeIf {
                    it.bootCount == boot && elapsed >= it.savedElapsedMs &&
                        (it.isPlausible || !read.isPlausible)
                } ?: read
            }.also {
                rereadAtElapsedMs = elapsedRealtimeMs() + RETRY_AFTER_MS
                anchor = it
            }
        } catch (error: Exception) {
            retryAtElapsedMs = elapsedRealtimeMs() + RETRY_AFTER_MS
            reportOnce(error)
            anchor
        }
    }

    private fun reportOnce(error: Exception) {
        if (reported) return
        reported = true
        try {
            onError(error)
        } catch (_: Exception) {
        }
    }

    companion object {
        /** 2026-12-01T00:00Z. */
        const val MIN_TRUSTED_WALL_MS = 1_796_083_200_000L
        const val RETRY_AFTER_MS = 60_000L
    }
}

/** One anchor file in [directory], shared by the app's processes through a lock file. */
internal class FileClockAnchorStore(directory: File) : ClockAnchorStore {
    private val anchorFile = File(directory, "enforcement_clock")
    private val temporaryFile = File(directory, "enforcement_clock.tmp")
    private val lockFile = File(directory, "enforcement_clock.lock")

    // A FileLock excludes other processes only. Two threads of one process that both ask for it
    // get OverlappingFileLockException.
    override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? = synchronized(processLock) {
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use {
                val stored = read()
                val next = decide(stored)
                if (next != null && next != stored) write(next)
                next
            }
        }
    }

    /** A damaged file counts as no anchor. */
    private fun read(): ClockAnchor? {
        if (!anchorFile.exists()) return null
        // The zone id comes last, so whatever it holds stays in one field.
        val fields = anchorFile.readText().split(' ', limit = 4)
        if (fields.size != 4) return null
        return ClockAnchor(
            fields[0].toIntOrNull() ?: return null,
            fields[1].toLongOrNull() ?: return null,
            fields[2].toLongOrNull() ?: return null,
            fields[3]
        )
    }

    private fun write(anchor: ClockAnchor) {
        temporaryFile.writeText(
            "${anchor.bootCount} ${anchor.bootAtWallMs} ${anchor.savedElapsedMs} ${anchor.zoneId}"
        )
        Files.move(
            temporaryFile.toPath(), anchorFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
        )
    }

    private companion object {
        val processLock = Any()
    }
}
