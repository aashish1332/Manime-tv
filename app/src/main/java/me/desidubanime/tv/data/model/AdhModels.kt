package me.desidubanime.tv.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** ---- AnimeDubHindi (ADH) WordPress posts ---- */

@Serializable
data class AdhPost(
    val id: Int = 0,
    val slug: String = "",
    val link: String = "",
    val date: String = "",           // post created (new release on ADH)
    val modified: String = "",       // bumped when new episode links are added
    val title: WpRendered = WpRendered(),
    val content: WpRendered = WpRendered(),
    @SerialName("_embedded") val embedded: WpEmbedded? = null,
)

/** Parsed, matchable info about one ADH post (one anime season). */
data class AdhInfo(
    val postId: Int,
    val slug: String,
    val link: String,
    val date: String,
    val modified: String,
    /** English title without the season/audio boilerplate ("Eren the Southpaw"). */
    val titleBase: String,
    val season: Int,
    val posterUrl: String,
    val synopsis: String,
    /** The adhlinks episode-list page URL found in the post content. */
    val episodesUrl: String,
) {
    /** Title shown in the UI when this anime exists only on ADH. */
    val displayTitle: String get() = if (season > 1) "$titleBase Season $season" else titleBase
}

/**
 * When one anime's episode page was last given an episode.
 *
 * ADH's own post does NOT move when an episode lands — measured live
 * 2026-12-14: Classroom of the Elite S4 was posted 2026-12-01 and still says
 * modified 2026-12-01, while its adhlinks page already had episodes up to
 * 2026-12-12. The adhlinks host is a SECOND WordPress site that carries one
 * post per episode page, and THAT post's [modifiedAt] does move (12-13). So
 * "when was the newest episode uploaded" is answerable, and it is this.
 */
data class AdhEpisodeStamp(
    /** Episode-page slug, e.g. "classroom-of-the-elite-s4". */
    val episodeSlug: String,
    /** Last episode upload on that page ("2026-12-13T21:37:32"). */
    val modifiedAt: String,
    /**
     * When the episode page was FIRST published = when the first episode went
     * up ("2026-10-28T18:15:00").
     *
     * This is the release date. ADH's own post date is NOT: measured live
     * 2026-12-23, post 3940 (The Detective Is Already Dead S2) carries post
     * date 12-23 18:06 while its episode page was created 10-28 — the post was
     * dated on the day the last episode landed.
     */
    val firstAt: String = "",
)

/**
 * "https://new.adhlinks.com/episode/classroom-of-the-elite-s4/" ->
 * "classroom-of-the-elite-s4".
 *
 * The episode host rotates with the ADH domain, so the URL is never compared
 * whole — the slug is the part both sites agree on.
 */
fun episodePageSlug(url: String): String =
    url.substringBefore('#').substringBefore('?').trimEnd('/').substringAfterLast('/')

/** Which site a hub link was scraped from — both carry HubCloud, GDFlix, … */
enum class LinkSource(val label: String) {
    ADH("ADH"),
    TW("ToonWorld"),
}

/** One quality option pointing at a file-host drive page. */
data class HubLink(
    val quality: String,             // "1080P x265 10bit · 253mb"
    val driveUrl: String,            // https://hubcloud.xxx/drive/<id> or gdflix.dev/file/xxx
    /** Which file host this link points to — "HubCloud", "GDFlix", "FilePress", etc.
     *  Used for server labels and priority ordering (HubCloud > GDFlix > others). */
    val hoster: String = "HubCloud",
    /**
     * Which SITE supplied the link. Both sites host the same file hosts, so
     * "HubCloud · 720p" alone is ambiguous — the user could not tell an ADH
     * server from a ToonWorld4All one, or notice when only one site's links
     * were showing. The player labels every option with this.
     */
    val source: LinkSource = LinkSource.ADH,
)

/** All hubcloud links for one episode, parsed from the adhlinks page. */
data class HubEpisode(
    val number: Int,
    val links: List<HubLink>,
)

/** Everything parsed from an adhlinks episode page. */
data class AdhEpisodePage(
    val episodes: List<HubEpisode>,
    /**
     * True when the page was really fetched and parsed. FALSE means "unknown"
     * (Cloudflare challenge, timeout, non-2xx): the page may well have
     * episodes, so it must never be remembered as an empty one — that is how
     * a gated episode host would hide a title that really does have episodes.
     */
    val ok: Boolean = true,
)
