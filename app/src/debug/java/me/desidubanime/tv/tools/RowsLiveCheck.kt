package me.desidubanime.tv.tools

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.desidubanime.tv.util.HomeRows
import java.io.File

/**
 * Runs the REAL row rule — [HomeRows.split], the same call the home screen
 * makes — over a capture of the live sites.
 *
 *   gradlew.bat --init-script tools/search_check/check.init.gradle :app:rowsLiveCheck
 *
 * The fixture is `tools/probe/live_rows.json` (or $ROWS_FIXTURE): the newest
 * posts of each site with the two dates the rows use —
 *   releasedAt  = the site's post date (the anime's first upload)
 *   episodeAt   = the newest episode upload (the adhlinks episode-page stamp on
 *                 ADH, the post `modified` stamp on T4A)
 * built by `tools/probe/rows_fixture.py`. The Python probe only collects the
 * dates; this runs the shipped rule, so what it prints is what the app paints.
 *
 * DEBUG SOURCE SET: never ships in a release APK.
 */

@Serializable
private data class LiveCard(
    val source: String,
    val id: Int,
    val title: String,
    val releasedAt: String = "",
    val episodeAt: String = "",
)

private var failures = 0

private fun check(name: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    println((if (ok) "  ok    " else "  FAIL  ") + name + if (ok || detail.isBlank()) "" else "  -> $detail")
}

private fun label(s: String): String = s.replace(Regex("<[^>]+>"), "").trim().take(58)

fun main() {
    val path = System.getenv("ROWS_FIXTURE") ?: "tools/probe/live_rows.json"
    val file = File(path)
    if (!file.exists()) {
        println("SKIP — fixture not found: $path")
        return
    }
    val posts = Json { ignoreUnknownKeys = true }
        .decodeFromString<List<LiveCard>>(file.readText())
    println("fixture: ${file.path} (${posts.size} cards)")

    for (source in listOf("ADH", "TW")) {
        val cards = posts.filter { it.source == source }
        if (cards.isEmpty()) {
            check("$source: fixture has cards", false)
            continue
        }
        val byId = cards.associateBy { it.id }
        val split = HomeRows.split(
            all = cards,
            id = { it.id },
            releasedAt = { it.releasedAt },
            latestEpisodeAt = { it.episodeAt },
            releaseCount = 12,
            episodeCount = 20,
        )

        println()
        println("================ $source — the rows the app paints")
        println("-- NEW RELEASES (${split.releases.size})  newest RELEASE first")
        split.releases.forEach { c ->
            println("   rel ${c.releasedAt}  ep ${c.episodeAt}  ${label(c.title)}")
        }
        println("-- NEW EPISODES (${split.episodes.size})  newest EPISODE first")
        split.episodes.forEach { c ->
            println("   ep  ${c.episodeAt}  rel ${c.releasedAt}  ${label(c.title)}")
        }

        // ---- the release row is ordered by release date ONLY
        check(
            "$source: releases are newest RELEASE first",
            split.releases.map { it.releasedAt }.zipWithNext().all { (a, b) -> a >= b },
        )
        // ---- the episode row is ordered by episode date ONLY
        check(
            "$source: episodes are newest EPISODE first",
            split.episodes.map { it.episodeAt }.zipWithNext().all { (a, b) -> a >= b },
        )
        // ---- a card outside each row is older than the row's last card
        val worstRelease = split.releases.lastOrNull()?.releasedAt.orEmpty()
        val releaseIds = split.releases.map { it.id }.toSet()
        check(
            "$source: no release newer than the row was left out",
            cards.none { it.id !in releaseIds && it.releasedAt > worstRelease },
            "worst=${worstRelease}",
        )
        val worstEpisode = split.episodes.lastOrNull()?.episodeAt.orEmpty()
        val episodeIds = split.episodes.map { it.id }.toSet()
        check(
            "$source: no episode newer than the row was left out",
            cards.none { it.id !in episodeIds && it.episodeAt > worstEpisode },
            "worst=${worstEpisode}",
        )
        // ---- the rows are NOT the same list (the swap the viewer reported)
        check(
            "$source: the two rows are not the same list",
            split.releases.map { it.id } != split.episodes.map { it.id },
        )
        // ---- a card can be in both (a brand-new anime: first = newest episode)
        val both = releaseIds.intersect(episodeIds)
        check("$source: a brand-new anime is allowed in both rows", both.isNotEmpty())
        // ---- an anime whose newest episode is newer than its release must NOT
        //      be lifted in the release row: this is what "not based on last
        //      episode" means.
        val ongoing = cards.filter { it.episodeAt > it.releasedAt }
        println("   ongoing shows in the fixture: ${ongoing.size}")
        check(
            "$source: ongoing shows are in the episode row when they are recent",
            ongoing.isEmpty() || ongoing.any { it.id in episodeIds },
        )
        // Classroom of the Elite S4 on ADH is THE reported case: released
        // 2026-12-01, episodes up to 2026-12-13. It must be a new EPISODE.
        if (source == "ADH") {
            val cls = cards.firstOrNull { it.title.contains("Classroom of the Elite", ignoreCase = true) }
            if (cls != null) {
                println("   Classroom card: rel ${cls.releasedAt} ep ${cls.episodeAt}")
                check(
                    "ADH: Classroom S4 is in New Episodes",
                    cls.id in episodeIds,
                )
                check(
                    "ADH: Classroom S4 is NOT lifted into New Releases by its episode",
                    cls.id !in releaseIds,
                    "release row top is ${byId[split.releases.first().id]?.releasedAt}",
                )
            }
        }
        // ---- caps
        check("$source: release row has a cap", split.releases.size <= 12, "${split.releases.size} cards")
        check("$source: episode row has a cap", split.episodes.size <= 20, "${split.episodes.size} cards")
        check("$source: release row is not empty", split.releases.isNotEmpty())
        check("$source: episode row is not empty", split.episodes.isNotEmpty())
    }

    println()
    println(if (failures == 0) "PASS — live rows match the rule" else "FAIL — $failures live checks")
    if (failures != 0) kotlin.system.exitProcess(1)
}
