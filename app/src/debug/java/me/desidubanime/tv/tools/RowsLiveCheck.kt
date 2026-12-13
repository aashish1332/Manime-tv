package me.desidubanime.tv.tools

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.desidubanime.tv.util.HomeRows
import java.io.File

/**
 * Runs the REAL row rule — [HomeRows.split], the same call the home screen
 * makes — over a capture of the live sites' newest posts.
 *
 *   gradlew.bat --init-script tools/search_check/check.init.gradle :app:rowsLiveCheck
 *
 * The fixture is `tools/probe/live_posts.json` (or $ROWS_FIXTURE): the newest
 * 100 posts of each site, straight from WordPress, with just the four fields
 * the rows use. The Python probes can only mirror the rule; this runs the
 * shipped code, so what it prints is what the app will show.
 *
 * DEBUG SOURCE SET: never ships in a release APK.
 */

@Serializable
private data class LivePost(
    val source: String,
    val id: Int,
    val title: String,
    val date: String = "",
    val modified: String = "",
)

/** A card as the feed holds it: id, post date, newest stamp, label. */
private data class Card(
    val id: Int,
    val publishedAt: String,
    val latestEpisodeAt: String,
    val title: String,
)

private var failures = 0

private fun check(name: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    println((if (ok) "  ok    " else "  FAIL  ") + name + if (ok || detail.isBlank()) "" else "  -> $detail")
}

private fun label(s: String): String =
    s.replace(Regex("<[^>]+>"), "").trim().take(58)

fun main() {
    val path = System.getenv("ROWS_FIXTURE") ?: "tools/probe/live_posts.json"
    val file = File(path)
    if (!file.exists()) {
        println("SKIP — fixture not found: $path")
        return
    }
    val posts = Json { ignoreUnknownKeys = true }
        .decodeFromString<List<LivePost>>(file.readText())
    println("fixture: ${file.path} (${posts.size} posts)")

    val nowMinutes = System.currentTimeMillis() / 60_000L

    for (source in listOf("ADH", "TW")) {
        val cards = posts.filter { it.source == source }.mapIndexed { i, p ->
            Card(
                // ADH ids are -postId; T4A-only ids are -(postId + 2 000 000).
                id = if (source == "ADH") -p.id else -(p.id + 2_000_000),
                publishedAt = p.date,
                latestEpisodeAt = p.modified,
                title = label(p.title),
            )
        }.sortedWith(compareByDescending<Card> { maxOf(it.latestEpisodeAt, it.publishedAt) }.thenBy { it.id })

        val split = HomeRows.split(
            all = cards,
            id = { it.id },
            publishedAt = { it.publishedAt },
            latestEpisodeAt = { it.latestEpisodeAt },
            nowMinutes = nowMinutes,
            releaseCount = 12,
            episodeCount = 20,
        )

        println()
        println("================ $source — the rows the app paints")
        println("-- NEW RELEASES (${split.releases.size})")
        split.releases.forEach { c ->
            println("   post ${c.publishedAt}  upd ${c.latestEpisodeAt}  ${c.title}")
        }
        println("-- NEW EPISODES (${split.episodes.size})")
        split.episodes.forEach { c ->
            println("   upd  ${c.latestEpisodeAt}  post ${c.publishedAt}  ${c.title}")
        }

        check("$source: release row is not empty", split.releases.isNotEmpty())
        check(
            "$source: release row has a cap",
            split.releases.size <= 12,
            "${split.releases.size} cards",
        )
        check(
            "$source: episode row has a cap",
            split.episodes.size <= 20,
            "${split.episodes.size} cards",
        )
        val episodeIds = split.episodes.map { it.id }.toSet()
        check(
            "$source: no card sits in both rows",
            split.releases.none { it.id in episodeIds },
        )
        check(
            "$source: releases are newest post first",
            split.releases.map { it.publishedAt } == split.releases.map { it.publishedAt }.sortedDescending(),
        )
        check(
            "$source: episodes are newest update first",
            split.episodes.map { it.latestEpisodeAt } ==
                split.episodes.map { it.latestEpisodeAt }.sortedDescending(),
        )
        check(
            "$source: every episode is on a later day than its post",
            split.episodes.all { it.latestEpisodeAt.take(10) > it.publishedAt.take(10) },
        )
        check(
            "$source: every episode is inside the 30-day window",
            split.episodes.all {
                val at = HomeRows.stampMinutes(it.latestEpisodeAt)
                at == null || nowMinutes - at <= HomeRows.NEW_EPISODE_MAX_AGE_DAYS * 1_440L
            },
        )
        check(
            "$source: a same-day update is not an episode (whole feed)",
            cards.none { c ->
                c.publishedAt.take(10) == c.latestEpisodeAt.take(10) &&
                    HomeRows.rowOf(c.publishedAt, c.latestEpisodeAt) == HomeRows.Row.EPISODE
            },
        )
    }

    println()
    println(if (failures == 0) "PASS — live rows match the rule" else "FAIL — $failures live checks")
    if (failures != 0) kotlin.system.exitProcess(1)
}
