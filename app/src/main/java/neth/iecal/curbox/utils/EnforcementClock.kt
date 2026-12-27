package neth.iecal.curbox.utils

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import neth.iecal.curbox.CrashLogger

/**
 * The time that app rules are enforced with, in epoch milliseconds. It does not carry a time zone.
 *
 * Within one boot it ignores changes to the device clock: it advances with elapsed realtime from
 * the value the clock had when this boot was first seen. After a reboot it follows the device
 * clock again. Every process of the app gets the same value.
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

    internal fun installForTest(replacement: BootAnchoredClock?) {
        clock = replacement
    }
}

/** When this boot started, as [savedElapsedMs] after it the device clock told it. */
internal data class ClockAnchor(val bootCount: Int, val bootAtWallMs: Long, val savedElapsedMs: Long)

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
 * [nowMs] never throws. It is the device clock while [bootCount] is null, while [store] fails, and
 * while this boot has no anchor and the device clock is before [MIN_TRUSTED_WALL_MS].
 * The first such failure goes to [onError].
 */
internal class BootAnchoredClock(
    private val deviceWallMs: () -> Long,
    private val elapsedRealtimeMs: () -> Long,
    private val bootCount: () -> Int?,
    private val store: ClockAnchorStore,
    private val onError: (Exception) -> Unit = {}
) {
    // Neither the boot nor its anchor can change while the process lives.
    @Volatile
    private var anchor: ClockAnchor? = null
    private var retryAtElapsedMs = 0L
    private var reported = false

    fun nowMs(): Long {
        val known = anchor ?: loadAnchor() ?: return deviceWallMs()
        return known.bootAtWallMs + elapsedRealtimeMs()
    }

    @Synchronized
    private fun loadAnchor(): ClockAnchor? {
        anchor?.let { return it }
        // A broken store must not add file work to every rule decision.
        if (elapsedRealtimeMs() < retryAtElapsedMs) return null
        return try {
            val boot = checkNotNull(bootCount()) { "the boot count is unavailable" }
            store.update { stored ->
                // Read under the store's lock. An earlier reading could be older than an anchor
                // another process has just saved, and would look like another boot.
                val elapsed = elapsedRealtimeMs()
                if (stored != null && stored.bootCount == boot && elapsed >= stored.savedElapsedMs) {
                    stored
                } else {
                    // A drained battery can boot at 1970 until the network sets the clock.
                    deviceWallMs().takeIf { it >= MIN_TRUSTED_WALL_MS }
                        ?.let { ClockAnchor(boot, it - elapsed, elapsed) }
                }
            }.also { anchor = it }
        } catch (error: Exception) {
            retryAtElapsedMs = elapsedRealtimeMs() + RETRY_AFTER_MS
            reportOnce(error)
            null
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
        val fields = anchorFile.readText().split(' ')
        if (fields.size != 3) return null
        return ClockAnchor(
            fields[0].toIntOrNull() ?: return null,
            fields[1].toLongOrNull() ?: return null,
            fields[2].toLongOrNull() ?: return null
        )
    }

    private fun write(anchor: ClockAnchor) {
        temporaryFile.writeText("${anchor.bootCount} ${anchor.bootAtWallMs} ${anchor.savedElapsedMs}")
        Files.move(
            temporaryFile.toPath(), anchorFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
        )
    }

    private companion object {
        val processLock = Any()
    }
}
