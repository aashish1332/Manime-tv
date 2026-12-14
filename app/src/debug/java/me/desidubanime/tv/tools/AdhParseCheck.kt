package me.desidubanime.tv.tools

import kotlinx.serialization.json.Json
import me.desidubanime.tv.data.model.AdhPost
import me.desidubanime.tv.scrape.AdhScraper
import java.io.File

/**
 * Runs the REAL ADH episode-page parser ([AdhScraper.parsePage]) over saved
 * pages: a `/movie/` page and a `/episode/` page, both straight from the live
 * site.
 *
 *   gradlew.bat --init-script tools/search_check/check.init.gradle :app:adhParseCheck
 *
 * The movie case is the one that broke: a movie page has no "Episode: N"
 * heading, so it used to parse as ZERO episodes and the card was pruned as
 * "nothing to play". A series page must still parse as many episodes, so this
 * checks both.
 *
 * Fixtures are tools/probe/adh_movie.html and tools/probe/adh_series.html
 * (override with $ADH_MOVIE_HTML / $ADH_SERIES_HTML).
 *
 * DEBUG SOURCE SET: never ships in a release APK.
 */

private var checks = 0
private var failures = 0

private fun check(name: String, ok: Boolean, detail: String = "") {
    checks++
    if (!ok) failures++
    println((if (ok) "  ok    " else "  FAIL  ") + name + if (ok || detail.isBlank()) "" else "  -> $detail")
}

private const val MOVIE_URL =
    "https://new.adhlinks.com/movie/that-time-i-got-reincarnated-as-a-slime-the-movie-tears-of-the-azure-sea-2026/"

private const val SERIES_URL =
    "https://new.adhlinks.com/episode/classroom-of-the-elite-s4/"

fun main() {
    val movieFile = File(System.getenv("ADH_MOVIE_HTML") ?: "tools/probe/adh_movie.html")
    val seriesFile = File(System.getenv("ADH_SERIES_HTML") ?: "tools/probe/adh_series.html")
    if (!movieFile.exists() || !seriesFile.exists()) {
        println("SKIP — fixtures not found (${movieFile.path}, ${seriesFile.path})")
        return
    }

    println("== a /movie/ page is ONE episode (the Slime movie) ==")
    val movie = AdhScraper.parsePage(movieFile.readText(), MOVIE_URL)
    val m = movie.episodes
    check("movie parses at all", m.isNotEmpty(), "0 episodes")
    check("movie is exactly one episode", m.size == 1, "${m.size} episodes")
    check("its number is 1", m.firstOrNull()?.number == 1, "${m.firstOrNull()?.number}")
    val links = m.firstOrNull()?.links.orEmpty()
    check("it has file links", links.isNotEmpty(), "0 links")
    check("HubCloud is one of them", links.any { it.hoster == "HubCloud" }, links.map { it.hoster }.toString())
    check("GDFlix is one of them", links.any { it.hoster == "GDFlix" }, links.map { it.hoster }.toString())
    check(
        "qualities carry no brackets",
        links.all { !it.quality.contains('[') && !it.quality.contains(']') },
        links.map { it.quality }.distinct().toString(),
    )
    check(
        "the 480p group is labelled",
        links.any { it.quality.startsWith("480P") },
        links.map { it.quality }.distinct().toString(),
    )
    println("   movie links: ${links.size} — " + links.map { "${it.hoster} ${it.quality}" }.distinct().joinToString(", "))

    println("== a /episode/ page still parses every episode ==")
    val series = AdhScraper.parsePage(seriesFile.readText(), SERIES_URL)
    val s = series.episodes
    check("series is not empty", s.isNotEmpty(), "0 episodes")
    check("series has more than one episode", s.size > 5, "${s.size} episodes")
    check("every episode has links", s.all { it.links.isNotEmpty() })
    check("every episode is numbered above 0", s.all { it.number > 0 })
    check("numbers are unique", s.map { it.number }.distinct().size == s.size)
    check("sorted by number", s.map { it.number } == s.map { it.number }.sorted())
    check("HubCloud present somewhere", s.any { ep -> ep.links.any { it.hoster == "HubCloud" } })
    println("   series episodes: ${s.size}, numbers ${s.map { it.number }}")

    println("== a movie POST becomes a card (the real Slime movie post) ==")
    val postFile = File(System.getenv("ADH_MOVIE_POST") ?: "tools/probe/adh_movie_post.json")
    if (postFile.exists()) {
        val post = Json { ignoreUnknownKeys = true }
            .decodeFromString(AdhPost.serializer(), postFile.readText())
        val info = AdhScraper.infoOf(post)
        check("movie post yields an info (it was null before this fix)", info != null)
        check(
            "its page is the /movie/ page",
            info?.episodesUrl?.contains("/movie/") == true,
            info?.episodesUrl.orEmpty(),
        )
        check("the title is readable", !info?.titleBase.isNullOrBlank(), info?.titleBase.orEmpty())
        check("the post date is kept", info?.date == post.date, info?.date.orEmpty())
        check("the post link is kept", info?.link == post.link)
        println("   ${info?.displayTitle} -> ${info?.episodesUrl}")
    } else {
        println("  skip  post fixture missing: ${postFile.path}")
    }

    println("== an empty page is still empty (not a fake episode) ==")
    val empty = AdhScraper.parsePage("<html><body><p>no files here</p></body></html>", MOVIE_URL)
    check("no links -> no episode", empty.episodes.isEmpty(), "${empty.episodes.size}")

    println()
    println(if (failures == 0) "PASS — $checks checks" else "FAIL — $failures of $checks checks")
    if (failures != 0) kotlin.system.exitProcess(1)
}
