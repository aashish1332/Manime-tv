package me.desidubanime.tv.scrape

import kotlinx.serialization.builtins.ListSerializer
import me.desidubanime.tv.data.api.Api
import me.desidubanime.tv.data.api.Network
import me.desidubanime.tv.data.model.AdhEpisodePage
import me.desidubanime.tv.data.model.AdhEpisodeStamp
import me.desidubanime.tv.data.model.AdhInfo
import me.desidubanime.tv.data.model.AdhPost
import me.desidubanime.tv.data.model.HubEpisode
import me.desidubanime.tv.data.model.HubLink
import me.desidubanime.tv.data.model.episodePageSlug
import me.desidubanime.tv.data.settings.AppSettings
import me.desidubanime.tv.util.Titles
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/**
 * AnimeDubHindi (ADH) â€” the user's second source. A standard WordPress site
 * whose posts each cover one anime season and link an adhlinks episode page
 * carrying per-episode / per-quality hubcloud download links.
 *
 * The ADH domain rotates every few months (structure never changes), so the
 * base URL comes from [AppSettings] instead of a constant. The adhlinks domain
 * is never hardcoded either â€” it is read from post content each time.
 */
class AdhScraper(private val settings: AppSettings) {

    // ---- WordPress REST ----

    suspend fun latestPosts(perPage: Int = 40, client: OkHttpClient = Network.client): List<AdhInfo> =
        fetchPosts("/wp-json/wp/v2/posts?per_page=$perPage&orderby=modified&order=desc&_embed=1", client)

    /**
     * The FULL ADH catalog (~600 posts, few pages of 100). Matching DDA's
     * romaji titles against ADH is only reliable via the learned adhlinks
     * slugs, and those need every post on hand â€” the latest-40 window left
     * most older anime without their hub servers or English names.
     * Runs on the low-priority bulk client: this is background catalog work
     * and must never starve click-time requests on the fast client.
     */
    suspend fun allPosts(): List<AdhInfo> {
        val out = ArrayList<AdhInfo>()
        for (page in 1..8) {
            val batch = fetchPosts("/wp-json/wp/v2/posts?per_page=100&page=$page&orderby=modified&order=desc&_embed=1", Network.bulk)
            out += batch
            if (batch.size < 100) break
        }
        return out
    }

    /**
     * ONE page of ADH's own post paging (30 posts per page by default). The
     * numbered library pages use this instead of a full-catalogue download:
     * the site already knows its own page boundaries, and a TV stick should not
     * pull ~2 MB of JSON per page of a 670-post library.
     */
    suspend fun postsPage(page: Int, perPage: Int, client: OkHttpClient = Network.feed): List<AdhInfo> =
        fetchPosts("/wp-json/wp/v2/posts?per_page=$perPage&page=$page&orderby=modified&order=desc&_embed=1", client)

    /**
     * HOW MANY posts ADH has, from WordPress's own `X-WP-Total` header.
     *
     * The library page count used to be derived from whatever cards happened to
     * be in memory — an early press therefore showed 3 pages for a 670-post
     * site. The site's own total is the only honest answer. 0 = unknown (the
     * caller keeps its estimate).
     */
    suspend fun postCount(): Int = try {
        val req = Request.Builder()
            .url(settings.adhBase() + "/wp-json/wp/v2/posts?per_page=1&_fields=id")
            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
            .header("User-Agent", Api.USER_AGENT)
            .header("Accept", "application/json")
            .build()
        // The feed lane, not the bulk lane: this answers while the viewer is
        // looking at the rail, and bulk parks for the whole feed build.
        Network.feed.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) resp.header("X-WP-Total")?.toIntOrNull() ?: 0 else 0
        }
    } catch (e: Exception) {
        0
    }

    suspend fun search(query: String): List<AdhInfo> =
        fetchPosts("/wp-json/wp/v2/posts?search=${java.net.URLEncoder.encode(query, "UTF-8")}&per_page=20&_embed=1")

    /** Single post by id â€” used to recover ADH-only anime after process death. */
    suspend fun post(id: Int): AdhInfo? = try {
        val body = get(Network.client, "${settings.adhBase()}/wp-json/wp/v2/posts/$id?_embed=1")
        Network.json.decodeFromString(AdhPost.serializer(), body).let { infoOf(it) }
    } catch (e: Exception) {
        null
    }

    private suspend fun fetchPosts(pathAndQuery: String, client: OkHttpClient = Network.client): List<AdhInfo> = try {
        val body = get(client, settings.adhBase() + pathAndQuery)
        Network.json.decodeFromString(ListSerializer(AdhPost.serializer()), body)
            .mapNotNull { infoOf(it) }
    } catch (e: Exception) {
        emptyList()
    }

    // ---- adhlinks episode page ----

    /**
     * WHEN each anime's newest episode landed — one small request.
     *
     * The adhlinks host is its own WordPress site with one post per episode
     * page, so its REST list answers "which episode page changed last, and
     * when" for the whole site at once. That is the only honest episode time
     * on the ADH side: the anime post on the main site is NOT bumped when an
     * episode is added (see [AdhEpisodeStamp]).
     *
     * [anyEpisodePageUrl] is any episode page URL already in hand (a post's
     * content carries one); its host is where the list is asked from. Not a
     * constant: the episode host rotates with the ADH domain.
     *
     * Fails to an empty list — the caller then keeps its previous stamps, so a
     * flaky request can only leave the row as it was, never empty it.
     */
    suspend fun episodeStamps(
        anyEpisodePageUrl: String,
        limit: Int = 100,
        client: OkHttpClient = Network.feed,
    ): List<AdhEpisodeStamp> {
        val base = episodeApiBase(anyEpisodePageUrl)
        if (base.isBlank()) return emptyList()
        return try {
            val body = get(
                client,
                "$base/wp-json/wp/v2/posts?per_page=$limit&orderby=modified&order=desc" +
                    "&_fields=id,date,modified,link",
            )
            Network.json.decodeFromString(ListSerializer(AdhEpisodePost.serializer()), body)
                .mapNotNull { p ->
                    val slug = episodePageSlug(p.link)
                    if (slug.isBlank() || p.modified.isBlank()) null
                    else AdhEpisodeStamp(slug, p.modified, p.date)
                }
        } catch (e: Exception) {
            me.desidubanime.tv.data.DebugLog.log(
                "ADH-scrape",
                "episode stamps unreadable (${e.javaClass.simpleName}: ${e.message})",
            )
            emptyList()
        }
    }

    /** One adhlinks post, narrowed to the fields the stamps need. */
    @Serializable
    private data class AdhEpisodePost(
        val id: Int = 0,
        val date: String = "",
        val modified: String = "",
        val link: String = "",
    )

    /**
     * Parse an adhlinks page. TWO layouts exist side by side (the site is
     * migrating page by page â€” seen live 2026-07):
     *
     *  OLD: <h2>Episode: 01</h2> then <h4>s whose text nodes are quality
     *       labels ("480P x264 [Size: 80mb]") with hubcloud anchors inside.
     *  NEW: <div class="pro-ep-card"> with <h4 class="pro-ep-title">Episode: 01</h4>,
     *       <span class="pro-ep-quality">[480P x264]</span> and a
     *       <a href="â€¦/drive/â€¦">HubCloud</a> button per quality block.
     *
     * A single DOCUMENT-ORDER node walk covers both (and future re-skins):
     * a text node "Episode: N" starts a new episode, a text node carrying a
     * resolution updates the current quality, and every hub-cloud anchor
     * (drive path or "Hcloud" label â€” see [isDriveHref]) joins the current
     * episode+quality, so drive hosts/paths can rotate without breaking the
     * parser. A "Watch online" anchor points at the matching desidubanime
     * /anime/ page â€” our definitive cross-site key.
     * [client] defaults to the fast shared client; the slug sweep passes
     * [Network.bulk] so its thousands of pages stay off the fast queue.
     */
    fun episodePage(url: String, client: OkHttpClient = Network.client): AdhEpisodePage {
        val html = try {
            get(client, url)
        } catch (e: Exception) {
            // Say WHY, not just that it failed. "0 episodes" on a TV with no adb
            // is unreadable without this line: a dead edge IP surfaces here as
            // SocketTimeoutException("Connect timed out"), a challenge as a 403.
            me.desidubanime.tv.data.DebugLog.log(
                "ADH-scrape",
                "episode page unreadable (${e.javaClass.simpleName}: ${e.message}) ${url.substringAfterLast("/")}",
            )
            return AdhEpisodePage(emptyList(), ok = false)
        }
        // An interstitial is not an empty season. Reporting it as one would let
        // the empty-card pruner hide a title that is simply unreachable today.
        if (ChallengePage.looksLikeChallenge(html)) {
            me.desidubanime.tv.data.DebugLog.log("ADH-scrape", "episode page is a challenge page - unknown, not empty")
            return AdhEpisodePage(emptyList(), ok = false)
        }
        val page = parsePage(html, url)
        me.desidubanime.tv.data.DebugLog.log(
            "ADH-scrape",
            "Found ${page.episodes.size} episodes with links from ${url.substringAfterLast("/")}",
        )
        return page
    }

    companion object {

        /**
         * Parse one adhlinks page. No network and no settings, so the checks
         * can run it over a saved page (see :app:adhParseCheck).
         *
         * A SERIES page (`/episode/<slug>/`) lists its files under "Episode: N"
         * headings.
         *
         * A MOVIE page (`/movie/<slug>/`) has NO episode heading at all: it is
         * ONE file set under "[480P x264]" quality headings. Its links are
         * therefore episode 1. Parsing a movie page as a series found zero
         * episodes, and a card with zero episodes is pruned as "nothing to
         * play" — that is how the new Slime movie stayed off the ADH home.
         */
        fun parsePage(html: String, url: String): AdhEpisodePage {
            val doc = Jsoup.parse(html, url)

            // STRICT episode matcher. The old pattern allowed a bare "E", which
            // matched inside words: "480P x264 [Size: 69mb]" matched "e: 69" and
            // turned the FILE SIZE into the current episode number, so real
            // episodes lost their links while "zombie" cards carried them.
            // \b plus requiring "Ep"/"Episode" makes that impossible.
            val epRx = Regex("""\bEp(?:isode)?\s*:?\s*0*(\d{1,4})\b""", RegexOption.IGNORE_CASE)
            val qualityRx = Regex("""\d{3,4}[Pp]""", RegexOption.IGNORE_CASE)

            val byNumber = LinkedHashMap<Int, ArrayList<HubLink>>()
            // A movie page has no "Episode: N" heading, so its single file set
            // starts as episode 1 instead of waiting for one that never comes.
            var current = if (isMoviePage(url)) 1 else -1
            var quality = ""
            doc.body()?.let { body ->
                walk(body) { node ->
                    when (node) {
                        is TextNode -> {
                            val t = node.text().trim()
                            if (t.isEmpty()) return@walk
                            val ep = epRx.find(t)
                            when {
                                // "Episode: 01", but never the page headline
                                // ("... Episodes Download Links" has no digits).
                                ep != null && t.length < 40 -> {
                                    current = ep.groupValues[1].toIntOrNull() ?: current
                                    quality = ""
                                }
                                qualityRx.containsMatchIn(t) && t.length < 80 ->
                                    quality = Hosters.normalizeQuality(t)
                            }
                        }
                        is Element -> if (node.tagName() == "a" && current > 0) {
                            val href = node.attr("abs:href").ifBlank { node.attr("href") }
                            // EVERY hoster button is a file link: HubCloud
                            // (/drive/), GDFlix / FilePress / FileBee (/file/).
                            // Collect them all, tagged with their hoster, so the
                            // player can label them and route HubCloud to the
                            // fast plain-HTTP resolver. The site's own anchors
                            // (re.php, MEGA redirect.php) never match.
                            val hoster = Hosters.detect(href)
                            if (hoster != null) {
                                // Quality from anchor text, title or data attributes.
                                val anchorText = node.text().trim()
                                val anchorTitle = node.attr("title").trim()
                                val anchorDataQuality = node.attr("data-quality").trim()
                                val anchorClass = node.attr("class").trim()
                                val candidateQuality = listOf(
                                    anchorText,
                                    anchorTitle,
                                    anchorDataQuality,
                                    anchorClass,
                                )
                                    .firstOrNull { qualityRx.containsMatchIn(it) }
                                    ?.let { Hosters.normalizeQuality(it) }
                                val finalQuality = candidateQuality ?: quality.ifBlank { "Default" }
                                byNumber.getOrPut(current) { ArrayList() }
                                    .add(
                                        HubLink(
                                            quality = finalQuality,
                                            driveUrl = href,
                                            hoster = hoster,
                                            source = me.desidubanime.tv.data.model.LinkSource.ADH,
                                        ),
                                    )
                            }
                        }
                    }
                }
            }
            val episodes = byNumber.mapNotNull { (num, links) ->
                if (links.isEmpty()) null else HubEpisode(number = num, links = dedupe(links))
            }
            return AdhEpisodePage(episodes = episodes.sortedBy { it.number })
        }

        /**
         * One ADH post -> matchable info, or null when the post links neither
         * an episode page nor a movie page: with no page there is nothing to
         * play, so it must not become a card.
         *
         * No settings and no network, so the checks can run it on a saved post
         * (see :app:adhParseCheck).
         */
        fun infoOf(post: AdhPost): AdhInfo? {
            // "Eren the Southpaw Season 1 Hindi, Tamil ... WEB-DL Episodes
            // Download" -> "Eren the Southpaw Season 1" (see Titles.clean).
            val cut = Titles.clean(post.title.rendered)
            if (cut.isBlank()) return null
            val (base, season) = Titles.baseAndSeason(cut)

            val doc = Jsoup.parse(post.content.rendered)
            // A MOVIE post links a /movie/<slug> page instead of
            // /episode/<slug>. Asking for an /episode/ link only returned null
            // for every movie, so the post became no card at all (measured
            // 2026-12-14: the Slime movie and 5 more in the newest 60 posts).
            val episodesUrl = doc
                .select("a[href*=/episode/], a[href*=/movie/]")
                .firstOrNull()?.attr("href")
                ?: return null
            val synopsis = doc.select("p:contains(Synopsis)").firstOrNull()?.text()
                ?.removePrefix("Synopsis:")?.trim().orEmpty()
            val poster = post.embedded?.featuredMedia?.firstOrNull()?.let { m ->
                m.mediaDetails?.sizes?.get("large")?.sourceUrl?.ifBlank { null }
                    ?: m.sourceUrl.ifBlank { null }
            } ?: doc.select("figure img[src]").firstOrNull()?.attr("src").orEmpty()

            return AdhInfo(
                postId = post.id,
                slug = post.slug,
                link = post.link,
                date = post.date,
                modified = post.modified,
                titleBase = base,
                season = season,
                posterUrl = poster,
                synopsis = synopsis,
                episodesUrl = episodesUrl,
            )
        }

        /**
         * The origin (scheme://host) of any adhlinks page URL — the host that
         * serves the episode list.
         *
         * A post's link is a SERIES page (/episode/<slug>/) or a MOVIE page
         * (/movie/<slug>/); both live on the same episode host. The old code
         * cut the URL at "/episode/", so a movie URL passed through WHOLE and
         * the REST request went to .../movie/<slug>/wp-json/... (404). Every
         * stamp lookup then failed, [recencyStamp] fell back to ADH's own post
         * date, and New Episodes came out as the same list as New Releases
         * (measured 2026-12-14, the day the Slime movie was the newest post).
         */
        fun episodeApiBase(url: String): String =
            Regex("""^https?://[^/?#]+""", RegexOption.IGNORE_CASE).find(url.trim())?.value.orEmpty()

        /** True for a movie page — one file set, no episode headings. */
        private fun isMoviePage(url: String): Boolean =
            url.contains("/movie/", ignoreCase = true)

        /** One link per (quality, hoster) pair, highest resolution first, HubCloud before others. */
        private fun dedupe(links: List<HubLink>): List<HubLink> =
            links.distinctBy { "${it.quality}|${it.hoster}" }
                .sortedWith(compareByDescending<HubLink> {
                    Regex("""(\d{3,4})P""", RegexOption.IGNORE_CASE).find(it.quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                }.thenBy { if (it.hoster == "HubCloud") 0 else 1 })

        private fun walk(root: Element, visit: (org.jsoup.nodes.Node) -> Unit) {
            for (node in root.childNodes()) {
                visit(node)
                if (node is Element) walk(node, visit)
            }
        }
    }

    // ---- plumbing ----

    private fun get(client: OkHttpClient, url: String): String {
        val req = Request.Builder()
            .url(url)
            // FORCE_NETWORK: a cached body captured by an older build must
            // never shadow today's page (see ToonWorldScraper for the full
            // cache-poisoning story).
            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
            .header("User-Agent", Api.USER_AGENT)
            .header("Accept", "application/json, text/html, */*")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code} for $url")
            return resp.body?.string().orEmpty()
        }
    }
}

