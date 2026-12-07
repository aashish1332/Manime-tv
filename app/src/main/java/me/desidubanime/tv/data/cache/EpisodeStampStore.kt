package me.desidubanime.tv.data.cache

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The NEWEST episode stamp ever seen for each anime, across every session.
 *
 * WHY THIS IS ON DISK — "New Episodes" is ordered by the newest `modified`
 * stamp of the sources matched for that card. Matching is PROGRESSIVE: a
 * process starts with empty match maps and merges the latest-100 window first,
 * so the same card is stamped by one site at launch and by two a few seconds
 * later, when the full catalog lands. Ordering straight off those per-session
 * values let the row reshuffle on every reopen — "the order changes by
 * itself".
 *
 * Keeping the maximum ever seen makes the value MONOTONIC: it can only move
 * when a source genuinely publishes (or re-saves) a post, so a card's place is
 * stable between launches and still rises when a new episode really lands.
 *
 * Best-effort by design: an unreadable file just means the record starts again
 * on the next build. The feed never depends on this store being healthy.
 */
class EpisodeStampStore(context: Context) {
    /**
     * v2 — v1 folded ToonWorld4All stamps in. Those describe when T4A uploaded
     * a series, not when its episode landed, and the record is monotonic, so
     * keeping them would keep ranking cards by the late source forever. A new
     * file starts the record clean; the old one is deleted below.
     */
    private val file = File(context.filesDir, "episode_stamps.v2.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    /** animeId -> stamp, read once and kept in memory (the file is small). */
    private var known: MutableMap<Int, String>? = null

    init {
        // The pre-ADH-only record is dead data; drop it once.
        runCatching {
            File(context.filesDir, "episode_stamps.json").takeIf { it.exists() }?.delete()
        }
    }

    /**
     * Fold one build's stamps in, keeping the largest ever seen per anime, and
     * return the merged view the feed should sort on. Writes only when a value
     * actually grew, so a rebuild that sees the same posts costs no I/O.
     */
    fun update(stamps: Map<Int, String>): Map<Int, String> = synchronized(lock) {
        val cur = readLocked()
        var changed = false
        for ((id, stamp) in stamps) {
            if (stamp.isBlank()) continue
            val prev = cur[id]
            if (prev == null || stamp > prev) {
                cur[id] = stamp
                changed = true
            }
        }
        if (changed) {
            if (cur.size > MAX_ENTRIES) {
                // Bounded — keep the newest stamps and forget the oldest ones.
                val keep = cur.entries.sortedByDescending { it.value }.take(MAX_ENTRIES)
                cur.clear()
                for ((id, stamp) in keep) cur[id] = stamp
            }
            runCatching { file.writeText(json.encodeToString(cur.toMap())) }
        }
        HashMap(cur)
    }

    private fun readLocked(): MutableMap<Int, String> = known ?: runCatching {
        if (file.exists()) {
            HashMap(json.decodeFromString<Map<Int, String>>(file.readText()))
        } else {
            HashMap()
        }
    }.getOrDefault(HashMap()).also { known = it }

    private companion object {
        /** Far more than the app ever shows; the oldest stamps are trimmed first. */
        const val MAX_ENTRIES = 4_000
    }
}
