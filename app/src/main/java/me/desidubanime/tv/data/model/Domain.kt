package me.desidubanime.tv.data.model

/** Clean domain models used by the UI layer (decoded / normalised). */

data class Anime(
    val id: Int,                     // >0 unused now; ADH cards use -adhPostId
    val slug: String,
    val title: String,
    val synopsis: String,
    val posterUrl: String,
    val link: String,
    val publishedAt: String = "",    // ISO date the anime post was created
    val updatedAt: String = "",      // ISO date of the last update (episode add)
    /** Set when this anime also (or only) exists on AnimeDubHindi. */
    val adhPostId: Int? = null,
    val adhEpisodesUrl: String? = null,
    /** Set when this anime also exists on ToonWorld4All (second source). */
    val twPostId: Int? = null,
    val twEpisodesUrl: String? = null,
    /**
     * True when the source marks this "Upcoming" / "Not yet released" — the
     * card has 0 episodes and must stay off the home screen until the first
     * upload.
     */
    val upcoming: Boolean = false,
    /**
     * When this anime's newest EPISODE was uploaded — the adhlinks episode-page
     * stamp on ADH, the post `modified` stamp on T4A. Set on home-feed entries;
     * drives NEW EPISODE badges and the New Episodes row.
     */
    val latestEpisodeAt: String = "",
    /**
     * True once this card was built with ALL full site catalogs on hand, so
     * its source set is final. Cards built from a partial catalog (cold start,
     * cached feed) leave it false and render NO badges — badges appear once, together.
     */
    val sourcesResolved: Boolean = false,
) {
    /** Which sources have this anime — for source badges on cards. */
    val hasAdh: Boolean get() = adhPostId != null
    val hasTw: Boolean get() = twPostId != null
}

/** Sections shown on the home screen. */
data class HomeFeed(
    /** Newest episode uploads, any anime, newest first. May repeat a release. */
    val newEpisodes: List<Anime>,
    /** Newest anime releases (FIRST upload), newest first. */
    val newReleases: List<Anime>,
    /** Everything we know about, most recently updated first. */
    val all: List<Anime>,
)

/**
 * Which site's home page is open. The two sources have their own homes and
 * their own browse pages; only the default ([ADH]) refreshes by itself.
 */
enum class HomeSource { ADH, TW }

/**
 * One search answer, SPLIT BY SOURCE.
 *
 * The sites are searched together but listed separately, so the viewer can see
 * which one has the title. A show that exists on both appears in both lists —
 * both entries are the same fused card, so either one opens with both sources'
 * servers.
 */
data class SearchResults(
    val adh: List<Anime> = emptyList(),
    val tw: List<Anime> = emptyList(),
) {
    val total: Int get() = adh.size + tw.size
    val isEmpty: Boolean get() = adh.isEmpty() && tw.isEmpty()
}

data class Episode(
    val id: Int,
    val number: String,          // "Episode 1"
    val numberInt: Int,          // 1  (parsed for ordering / next)
    val title: String,
    val thumbnail: String,
    /** HubCloud quality links from AnimeDubHindi for this episode. */
    val hubLinks: List<HubLink> = emptyList(),
)

enum class ServerGroup { SUB, DUB, RAW }

/** Result of resolving a server to something the player can use. */
sealed interface Playable {
    /** A direct stream URL (m3u8/mp4) + headers -> native Media3. */
    data class Stream(
        val url: String,
        val headers: Map<String, String>,
        val isHls: Boolean,
        /** Sidecar subtitle files (.vtt/.srt) intercepted alongside the stream. */
        val subtitles: List<SubtitleTrack> = emptyList(),
    ) : Playable

    /** Could not extract a direct stream -> play this embed in a WebView. */
    data class Embed(val url: String) : Playable
}

/**
 * One direct stream link found during a resolve pass, before the play-time
 * speed test picks among the links that are alive.
 */
data class StreamCandidate(
    val url: String,
    val headers: Map<String, String>,
    val isHls: Boolean,
    val label: String,
) {
    fun toStream(): Playable.Stream = Playable.Stream(url = url, headers = headers, isHls = isHls)
}

/** Short host-family name for a direct link ("R2", "PixelDrain", "GDFlix", "FastDL", ...). */
fun streamLabelOf(url: String): String {
    val u = url.lowercase()
    return when {
        u.contains("pixeldrain") -> "PixelDrain"
        u.contains("cloudflarestorage") || u.contains("r2.dev") -> "R2"
        u.contains("gdflix") -> "GDFlix"
        u.contains("fastdl") || u.contains("busycdn") || u.contains("instadl") -> "FastDL"
        u.contains("workers.dev") -> "Worker"
        else -> Regex("""^https?://([^/]+)""").find(u)?.groupValues?.get(1)
            ?.removePrefix("www.") ?: "link"
    }
}

fun Playable.Stream.toCandidate(): StreamCandidate =
    StreamCandidate(url = url, headers = headers, isHls = isHls, label = streamLabelOf(url))

/** A sidecar subtitle file for native playback. */
data class SubtitleTrack(
    val url: String,
    val label: String,           // best-effort, from the file name
    val isVtt: Boolean,
)
