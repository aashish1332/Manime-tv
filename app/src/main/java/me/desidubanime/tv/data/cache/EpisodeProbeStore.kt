package me.desidubanime.tv.data.cache

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * What each source post was last PROVEN to hold.
 *
 * A card on Home promises episodes. Both sites publish a *series* page weeks
 * before the first file is uploaded (measured 2026-11-27: an announced
 * ToonWorld season answers with a normal page holding zero episode links), so
 * "post exists" is not the same as "has an episode". The only
 * honest proof is reading that series page — one request per post — and the
 * answer is worth remembering: it never gets cheaper, it changes rarely, and
 * losing it costs a refetch, never correctness.
 *
 * Keyed `<source>:<postId>` (adh/tw). [zeros] counts how many consecutive
 * checks found nothing, because ONE empty parse can also be a dropped
 * connection; a card is only declared empty after two independent looks.
 */
@Serializable
data class ProbeEntry(
    /** Episode links found the last time this page was parsed. */
    val count: Int = 0,
    /** Wall clock of that look. */
    val at: Long = 0L,
    /** Consecutive looks that found nothing. */
    val zeros: Int = 0,
)

class EpisodeProbeStore(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    private val file: File
        get() = File(context.filesDir, "episode_probes.json")

    /** Last contents read from or written to disk — avoids a read+parse per put(). */
    private var known: Map<String, ProbeEntry>? = null

    /** Probes recorded since the last flush. */
    private val pending = HashMap<String, ProbeEntry>()

    private var flushJob: Job? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Everything known right now — the file's contents PLUS probes that are
     * still queued for the next flush. Without the [pending] overlay a caller
     * that loads while a burst is in flight (e.g. a second detail open during
     * a verification run) would read the pre-burst file and miss looks that
     * have already been recorded. A queued entry always wins: it is newer than
     * what is on disk.
     */
    fun load(): Map<String, ProbeEntry> = synchronized(lock) {
        if (pending.isEmpty()) {
            readLocked()
        } else {
            HashMap(readLocked()).apply { putAll(pending) }
        }
    }

    /**
     * Delete every probe recorded for a source this build no longer has.
     *
     * AnimeDrive wrote `ad:<postId>` keys. No merge can read them any more, so
     * keeping them only leaves the file describing a dead site — and a later
     * [flush] would carry them forward forever. Nothing is rewritten when the
     * file is already clean, so this is free on every launch after the first.
     */
    fun dropRetired() {
        synchronized(lock) {
            pending.keys.removeAll { isRetired(it) }
            val current = readLocked()
            val kept = current.filterKeys { !isRetired(it) }
            if (kept.size == current.size) return
            write(kept)
            known = kept
        }
    }

    private fun isRetired(key: String): Boolean = key.startsWith(RETIRED_PREFIX)

    /**
     * Merge + persist.
     *
     * WRITES ARE COALESCED. One detail open probes up to three sources, and the
     * verifier probes several cards back to back, and every single call used to
     * re-read, re-parse, re-sort and re-serialise the whole 600-entry file —
     * flash writes and a JSON parse per probe, on the same box that is decoding
     * the video. The map is now kept in memory and the file is written once per
     * burst. Pruning reads the repository's in-memory copy, so nothing the
     * viewer sees depends on the file; a probe lost to a kill is a refetch.
     */
    fun put(entries: Map<String, ProbeEntry>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            pending.putAll(entries)
            if (flushJob?.isActive != true) {
                flushJob = scope.launch {
                    delay(FLUSH_DELAY_MS)
                    flush()
                }
            }
        }
    }

    private fun readLocked(): Map<String, ProbeEntry> = known ?: runCatching {
        if (!file.exists()) emptyMap() else json.decodeFromString(SERIAL, file.readText())
    }.getOrDefault(emptyMap()).also { known = it }

    private fun flush() {
        synchronized(lock) {
            if (pending.isEmpty()) return
            val batch = HashMap(pending)
            pending.clear()
            runCatching {
                val merged = HashMap(readLocked())
                merged.putAll(batch)
                // Bounded, newest first, so a long-lived install stays small.
                val trimmed = merged.entries
                    .sortedByDescending { it.value.at }
                    .take(MAX_ENTRIES)
                    .associate { it.key to it.value }
                write(trimmed)
                known = trimmed
            }.onFailure {
                // Keep them for the next burst rather than losing the look.
                pending.putAll(batch)
            }
        }
    }

    private fun write(entries: Map<String, ProbeEntry>) {
        val text = json.encodeToString(SERIAL, entries)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    private companion object {
        val SERIAL = MapSerializer(String.serializer(), ProbeEntry.serializer())

        /** ~600 posts covers the visible catalogue several times over, at ~40 bytes each. */
        const val MAX_ENTRIES = 600

        /** One write per burst, not per probe. */
        const val FLUSH_DELAY_MS = 1_500L

        /**
         * Probe-key prefix of a source this app no longer scrapes — AnimeDrive
         * (`ad:<postId>`). Kept only so old entries can be recognised and
         * deleted; nothing writes it any more.
         */
        const val RETIRED_PREFIX = "ad:"
    }
}
