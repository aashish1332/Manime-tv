package me.desidubanime.tv.tools

import kotlinx.serialization.json.Json
import me.desidubanime.tv.data.model.AdhPost
import me.desidubanime.tv.player.QualityOrder
import me.desidubanime.tv.scrape.AdhScraper
import java.io.File

/**
 * Runs the REAL ADH episode-page parser ([AdhScraper.parsePage]) over saved
 * pages: `/movie/` pages and a `/episode/` page, straight from the live site.
 *
 *   gradlew.bat --init-script tools/search_check/check.init.gradle :app:adhParseCheck
 *
 * The movie case is the one that broke: a movie page has no "Episode: N"
 * heading, so it used to parse as ZERO episodes and the card was pruned as
 * "nothing to play". A series page must still parse as many episodes, so this
 * checks both.
 *
 * The six movie posts seen in the newest ADH posts on 2026-12-14 are checked
 * from tools/probe/adh_movies/<id>.json + <id>.html when present: each post
 * must make a card and parse as exactly ONE episode with links.
 *
 * Also checks [AdhScraper.episodeApiBase]: a movie URL must still resolve to
 * the episode host. The old cut at "/episode/" left a movie URL whole, so the
 * REST request 404ed, every card fell back to ADH's post date, and New
 * Episodes came out as the same list as New Releases.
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

/** The six ADH movie posts of 2026-12-14, in the order they were reported. */
private val SIX_MOVIES = listOf(4001, 4010, 4011, 4009, 4008, 3866)

fun main() {
    val movieFile = File(System.getenv("ADH_MOVIE_HTML") ?: "tools/probe/adh_movie.html")
    val seriesFile = File(System.getenv("ADH_SERIES_HTML") ?: "tools/probe/adh_series.html")
    if (!movieFile.exists() || !seriesFile.exists()) {
        println("SKIP — fixtures not found (${movieFile.path}, ${seriesFile.path})")
        return
    }

    println("== the episode host is found from any adhlinks page URL ==")
    check(
        "episode URL -> its origin",
        AdhScraper.episodeApiBase(SERIES_URL) == "https://new.adhlinks.com",
        AdhScraper.episodeApiBase(SERIES_URL),
    )
    check(
        "movie URL -> its origin (was the full /movie/ URL before)",
        AdhScraper.episodeApiBase(MOVIE_URL) == "https://new.adhlinks.com",
        AdhScraper.episodeApiBase(MOVIE_URL),
    )
    check("blank URL -> empty", AdhScraper.episodeApiBase("").isEmpty(), AdhScraper.episodeApiBase(""))
    check(
        "no scheme -> empty",
        AdhScraper.episodeApiBase("/episode/x/").isEmpty(),
        AdhScraper.episodeApiBase("/episode/x/"),
    )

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
    val movieHub = links.filter { it.hoster == "HubCloud" }.sortedWith(QualityOrder.linkOrder)
    val movieHq = movieHub.indexOfFirst { it.quality.contains("1080P") && QualityOrder.isHq(it.quality) }
    val movieTenBit = movieHub.indexOfFirst {
        it.quality.contains("1080P") && it.quality.contains("10bit", true) && !QualityOrder.isHq(it.quality)
    }
    check(
        "movie: 1080p HQ comes before plain 1080p 10bit",
        movieHq >= 0 && movieTenBit >= 0 && movieHq < movieTenBit,
        movieHub.map { it.quality }.toString(),
    )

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
    val seriesWithHq = s.firstOrNull { ep ->
        val hs = ep.links.filter { it.hoster == "HubCloud" }
        hs.any { it.quality.contains("1080P") && QualityOrder.isHq(it.quality) } &&
            hs.any {
                it.quality.contains("1080P") && it.quality.contains("10bit", true) && !QualityOrder.isHq(it.quality)
            }
    }
    val seriesHub = seriesWithHq?.links.orEmpty().filter { it.hoster == "HubCloud" }
        .sortedWith(QualityOrder.linkOrder)
    val seriesHq = seriesHub.indexOfFirst { it.quality.contains("1080P") && QualityOrder.isHq(it.quality) }
    val seriesTenBit = seriesHub.indexOfFirst {
        it.quality.contains("1080P") && it.quality.contains("10bit", true) && !QualityOrder.isHq(it.quality)
    }
    check(
        "series: 1080p HQ (1.41 GB) comes before 10bit",
        seriesWithHq != null && seriesHq >= 0 && seriesTenBit >= 0 && seriesHq < seriesTenBit,
        seriesHub.map { it.quality }.toString(),
    )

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

    println("== all six 2026-12-14 movie posts make a card and ONE playable episode ==")
    val json = Json { ignoreUnknownKeys = true }
    var seen = 0
    for (id in SIX_MOVIES) {
        val post = File("tools/probe/adh_movies/$id.json")
        val html = File("tools/probe/adh_movies/$id.html")
        if (!post.exists() || !html.exists()) {
            println("  skip  movie fixture missing: $id")
            continue
        }
        seen++
        val info = AdhScraper.infoOf(json.decodeFromString(AdhPost.serializer(), post.readText()))
        check("$id: post yields a card", info != null)
        check(
            "$id: card points at a /movie/ page",
            info?.episodesUrl?.contains("/movie/") == true,
            info?.episodesUrl.orEmpty(),
        )
        check(
            "$id: card keeps the post date",
            info != null && info.date == json.decodeFromString(AdhPost.serializer(), post.readText()).date,
        )
        val page = info?.let { AdhScraper.parsePage(html.readText(), it.episodesUrl) }
        val eps = page?.episodes.orEmpty()
        check("$id: parses at all", eps.isNotEmpty(), "0 episodes")
        check("$id: exactly one episode", eps.size == 1, "${eps.size} episodes")
        check("$id: numbered 1", eps.firstOrNull()?.number == 1, "${eps.firstOrNull()?.number}")
        val l = eps.firstOrNull()?.links.orEmpty()
        check("$id: has file links", l.isNotEmpty(), "0 links")
        check("$id: HubCloud present", l.any { it.hoster == "HubCloud" }, l.map { it.hoster }.toString())
        println("   $id: ${info?.displayTitle} -> ${l.size} links " + l.map { "${it.hoster} ${it.quality}" }.distinct().take(4))
    }
    if (seen == 0) println("  skip  no movie fixtures found in tools/probe/adh_movies/")
    else check("all six movies were checked", seen == SIX_MOVIES.size, "$seen of ${SIX_MOVIES.size}")

    println("== an empty page is still empty (not a fake episode) ==")
    val empty = AdhScraper.parsePage("<html><body><p>no files here</p></body></html>", MOVIE_URL)
    check("no links -> no episode", empty.episodes.isEmpty(), "${empty.episodes.size}")

    println()
    println(if (failures == 0) "PASS — $checks checks" else "FAIL — $failures of $checks checks")
    if (failures != 0) kotlin.system.exitProcess(1)
}
