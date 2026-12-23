package me.desidubanime.tv.data.cache

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.desidubanime.tv.data.model.Anime
import me.desidubanime.tv.data.model.HomeFeed
import me.desidubanime.tv.data.model.HomeSource
import java.io.File

/**
 * What the last successful feed build already covered.
 *
 * Remembering the newest stamp each source contributed turns a refresh into a
 * "what changed since …" question plus a few string comparisons instead of
 * re-downloading and re-merging every catalog.
 *
 * Stamps are kept as the sites' own ISO strings, not parsed dates: this app
 * already orders by those strings everywhere, and comparing them needs no
 * timezone guessing or date parser on a set-top box.
 */
@Serializable
data class FeedCursor(
    val adhModified: String = "",
    /** Unused since the homes split; kept so older files still parse. */
    val twModified: String = "",
    /** 0 = no build yet, which forces a full rebuild. */
    val savedAt: Long = 0L,
)

/**
 * Last successful home feed per source, persisted as one JSON file each. On a
 * cold start the ADH home renders from this instantly (posters come from Coil's
 * disk cache) while the fresh feed loads behind it — the TV equivalent of
 * stale-while-revalidate. Losing it is harmless; it regenerates on next load.
 *
 * The two homes are separate now (ADH and ToonWorld4All), so they persist
 * separately: the ADH file keeps its old name so an installed app still paints
 * its first frame from last session's cache.
 *
 * The build's coverage is stored beside them ([FeedCursor]) so a refresh can
 * ask "is anything new?" before doing any merge work.
 */
class FeedCacheStore(context: Context) {
    private val adhFile = File(context.filesDir, "home_feed.json")
    private val twFile = File(context.filesDir, "home_feed_tw.json")
    private val cursorFile = File(context.filesDir, "home_feed.cursor")
    private val json = Json { ignoreUnknownKeys = true }

    private fun fileOf(source: HomeSource): File =
        if (source == HomeSource.TW) twFile else adhFile

    fun load(source: HomeSource = HomeSource.ADH): HomeFeed? = try {
        val file = fileOf(source)
        if (!file.exists()) null
        else json.decodeFromString<FeedDto>(file.readText())
            // A cache written by an older schema can hold cards whose source no
            // longer exists (an id from a retired site), which would render and
            // then fail to open. Ignore it — the fresh feed replaces it.
            .takeIf { it.version == CACHE_VERSION }
            ?.toFeed()
    } catch (e: Exception) {
        null
    }

    /** Drop every persisted feed (e.g. a source domain changed — cached cards
     *  would point at the old site). Harmless: regenerates on next load. */
    fun clear() {
        try {
            if (adhFile.exists()) adhFile.delete()
            if (twFile.exists()) twFile.delete()
            // The cursor describes a feed that no longer exists; keeping it
            // would let a refresh conclude "nothing new" against a build the
            // app just discarded.
            if (cursorFile.exists()) cursorFile.delete()
        } catch (e: Exception) {
            // Best-effort.
        }
    }

    /** Coverage of the last successful ADH build, or null when there is none. */
    fun loadCursor(): FeedCursor? = try {
        if (cursorFile.exists()) json.decodeFromString<FeedCursor>(cursorFile.readText())
        else null
    } catch (e: Exception) {
        null
    }

    fun saveCursor(cursor: FeedCursor) {
        try {
            cursorFile.writeText(json.encodeToString(cursor))
        } catch (e: Exception) {
            // Best-effort: without it the next refresh is a full rebuild.
        }
    }

    fun save(source: HomeSource, feed: HomeFeed) {
        try {
            // Cap "all" so the file stays small enough to parse in a few ms.
            val dto = FeedDto(
                version = CACHE_VERSION,
                newEpisodes = feed.newEpisodes.map { it.toDto() },
                newReleases = feed.newReleases.map { it.toDto() },
                all = feed.all.take(MAX_ALL).map { it.toDto() },
            )
            fileOf(source).writeText(json.encodeToString(dto))
        } catch (e: Exception) {
            // Best-effort cache; never let it break the feed path.
        }
    }

    @Serializable
    private data class AnimeDto(
        val id: Int,
        val slug: String,
        val title: String,
        val synopsis: String = "",
        val posterUrl: String = "",
        val link: String = "",
        val publishedAt: String = "",
        val updatedAt: String = "",
        val adhPostId: Int? = null,
        val adhEpisodesUrl: String? = null,
        val latestEpisodeAt: String = "",
        // ToonWorld4All links were missing once, and their absence was
        // visible: the T4A badge (and its episode pages) vanished on every
        // restart and popped back in after the fresh merge, breaking the
        // "badges appear once, together" rule.
        val twPostId: Int? = null,
        val twEpisodesUrl: String? = null,
        // Upcoming cards must STAY hidden across restarts; dropping the flag
        // resurrected them until the first fresh merge re-filtered the feed.
        val upcoming: Boolean = false,
        val sourcesResolved: Boolean = false,
    )

    @Serializable
    private data class FeedDto(
        /** [CACHE_VERSION] the file was written with. */
        val version: Int = 0,
        val newEpisodes: List<AnimeDto>,
        val newReleases: List<AnimeDto>,
        val all: List<AnimeDto>,
    )

    private fun Anime.toDto() = AnimeDto(
        id, slug, title, synopsis, posterUrl, link, publishedAt, updatedAt, adhPostId, adhEpisodesUrl,
        latestEpisodeAt = latestEpisodeAt,
        twPostId = twPostId,
        twEpisodesUrl = twEpisodesUrl,
        upcoming = upcoming,
        sourcesResolved = sourcesResolved,
    )

    private fun AnimeDto.toAnime() = Anime(
        id, slug, title, synopsis, posterUrl, link, publishedAt, updatedAt, adhPostId, adhEpisodesUrl,
        twPostId = twPostId,
        twEpisodesUrl = twEpisodesUrl,
        latestEpisodeAt = latestEpisodeAt,
        upcoming = upcoming,
        sourcesResolved = sourcesResolved,
    )

    private fun FeedDto.toFeed() = HomeFeed(
        newEpisodes = newEpisodes.map { it.toAnime() },
        newReleases = newReleases.map { it.toAnime() },
        all = all.map { it.toAnime() },
    )

    private companion object {
        const val MAX_ALL = 120

        /**
         * Bumped whenever the persisted card shape changes. Version 2 dropped
         * AnimeDrive: an older file still carries its AD-only cards (and their
         * ids), which no live source can answer for any more. Version 3 split
         * the homes: the old file held ONE merged feed, and painting its
         * T4A-only cards onto the (now ADH-only) first page would be wrong.
         * Version 4 changed what the rows MEAN: New Episodes now holds only
         * the shows that gained an episode after they were added, so an older
         * file's two identical rows must not be painted again.
         * Version 5 made the rows disjoint: a card that is in New Releases is
         * no longer repeated in New Episodes, so a version-4 file's overlapping
         * rows must not be painted again either.
         * Version 6 assigns every card to ONE row by its own stamps: the
         * version-5 build cut the newest episode uploads out of New Episodes
         * because they were also the newest post dates, and those rows must not
         * come back from disk.
         * Version 7 moves an episode to a LATER DAY than the post: a show that
         * was finished on its posting day belongs to New Releases, and rows
         * from version 6 put those brand-new shows in New Episodes.
         * Version 8 builds each row from its own date — New Releases from the
         * anime's first upload, New Episodes from the newest episode — so the
         * rows may share a card. Version 7's rows were disjoint and swapped.
         * Version 9 changes the New Releases DATE on ADH: it is the episode
         * page's creation date (first episode), not ADH's post date (dated on
         * the last episode). A version-8 file still puts those seasons first.
         * Version 10 does the same on T4A (first episode page's date). A
         * version-9 file still puts T4A's finished seasons first.
         */
        const val CACHE_VERSION = 10
    }
}
