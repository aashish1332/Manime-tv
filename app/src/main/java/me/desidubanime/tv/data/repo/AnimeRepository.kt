package me.desidubanime.tv.data.repo

import me.desidubanime.tv.data.DebugLog
import me.desidubanime.tv.data.api.InteractionGate
import me.desidubanime.tv.data.api.Network
import me.desidubanime.tv.data.cache.EpisodeProbeStore
import me.desidubanime.tv.data.cache.FeedCacheStore
import me.desidubanime.tv.data.cache.ProbeEntry
import me.desidubanime.tv.data.cache.FeedCursor
import me.desidubanime.tv.data.model.AdhEpisodePage
import me.desidubanime.tv.data.model.AdhInfo
import me.desidubanime.tv.data.model.Anime
import me.desidubanime.tv.data.model.Episode
import me.desidubanime.tv.data.model.HomeFeed
import me.desidubanime.tv.data.model.HomeSource
import me.desidubanime.tv.data.model.HubEpisode
import me.desidubanime.tv.data.model.HubLink
import me.desidubanime.tv.data.model.LinkSource
import me.desidubanime.tv.data.model.SearchResults
import me.desidubanime.tv.data.model.TwEpisode
import me.desidubanime.tv.data.model.TwEpisodePage
import me.desidubanime.tv.data.model.TwInfo
import me.desidubanime.tv.data.model.episodePageSlug
import me.desidubanime.tv.data.settings.AppSettings
import me.desidubanime.tv.scrape.AdhScraper
import me.desidubanime.tv.scrape.ToonWorldScraper
import me.desidubanime.tv.util.HomeRows
import me.desidubanime.tv.util.SearchMatch
import me.desidubanime.tv.util.Titles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.jsoup.parser.Parser

class AnimeRepository(
    private val settings: AppSettings,
    private val feedStore: FeedCacheStore? = null,
    private val probeStore: EpisodeProbeStore? = null,
) {
    private val adh = AdhScraper(settings)
    private val tw = ToonWorldScraper(settings)

    // ---- Only streamable hosters — download-only hosts (Mega, Appdrive,
    // GDrive, GDTot) must never reach the player as "hubs" (they'd load a web
    // page instead of playing). Applied at the link level for every source.
    private val STREAMABLE_HOSTERS = setOf("HubCloud", "GDFlix", "FilePress", "FileBee", "FileMoon", "StreamWish", "DoodStream", "DriveLeech", "DriveBot")


    private val bgScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
    )

    @Volatile
    private var sweepsStarted = false

    @Volatile
    private var catalogWarmStarted = false

    /**
     * Set [SOURCES_BADGE_GRACE_MS] after the first feed: from then on
     * [sourcesComplete] returns true even if a site's catalog never landed,
     * so source badges render (together) instead of staying hidden forever
     * behind a dead host.
     */
    @Volatile
    private var sourcesGraceElapsed = false

    /**
     * Fetch ALL full site catalogs. Cheap (~14 REST requests, no HTML pages)
     * and started immediately at process start, unlike the sweeps below — a
     * card's badge set is only final once ALL catalogs are on hand
     * ([sourcesComplete]), so the sooner they land the sooner badges appear.
     * This is not what caused the old cold-start stall; that was the ~600-page
     * slug sweep, which still waits for the first feed.
     */
    private fun startCatalogWarm() {
        if (catalogWarmStarted) return
        catalogWarmStarted = true
        bgScope.launch { runCatching { warmAdhCatalog() } }
        // ToonWorld4All is deliberately NOT warmed here any more. It has its
        // own home page now and must not be refreshed on its own: its
        // catalogue is fetched the first time the viewer opens the T4A home (or
        // one of its pages), and not before. Startup stays purely ADH — which
        // also keeps a slow or blocked T4A off the launch path.
    }

    /**
     * Kick the background sweeps — called once, after the FIRST home feed lands
     * (success or failure). Cold start used to fire ~600 background pages the
     * instant the process started, competing with both the feed the user is
     * staring at and their first click. Everything here is on the bulk lane,
     * which additionally yields to clicks at [InteractionGate].
     */
    private fun startBackgroundWork() {
        if (sweepsStarted) return
        sweepsStarted = true
        // THE UI COMES FIRST. This used to fire the three catalog fetches — and
        // the ~600-page slug sweep behind them — the instant the first feed
        // landed, while the grid was still binding posters and the viewer was
        // already moving the focus ring. Every one of those requests is an HTML
        // fetch plus a Jsoup parse on the same cores the renderer needs, which
        // is exactly the "sticky right after opening" the user reported.
        //
        // Now the chain waits out a settle window, then for the app to go
        // quiet (no click and no feed build in flight), and only then trickles
        // — the ADH catalog warm starts the slug sweep when it finishes, and
        // that sweep waits for quiet again before its first page.
        bgScope.launch {
            kotlinx.coroutines.delay(BACKGROUND_SETTLE_MS)
            InteractionGate.awaitQuiet(QUIET_BEFORE_BACKGROUND_MS)
            runCatching { startCatalogWarm() }
        }
        // The title sweep is the least urgent job in the app (it only improves
        // names already readable). It gets the longest delay so it lands after
        // the sweep above has begun and the viewer has settled into a screen.
        // BADGE RELEASE VALVE. sourcesComplete() waits for ALL three catalogs
        // so badges appear once, together — but a dead or rate-limited site
        // must not keep every card badge-less forever. After this grace the
        // gate opens with whatever the source maps know; a later catalog
        // landing still invalidates and re-merges (badges only ever GROW,
        // in one batch).
        bgScope.launch {
            kotlinx.coroutines.delay(SOURCES_BADGE_GRACE_MS)
            // Open the gate first, THEN refresh once — the re-merge stamps
            // cards with sourcesResolved=true and the source sets are final.
            sourcesGraceElapsed = true
            if (!sourcesCompleteRaw()) refreshAdhFeedSoon(delayMs = 0L)
        }
    }

    /** True when ALL catalogs are genuinely on hand (no grace applied). */
    private fun sourcesCompleteRaw(): Boolean =
        adhCatalog?.value?.isNotEmpty() == true && twCatalog?.value?.isNotEmpty() == true

    /**
     * True when a merge running right now can see every post on all sites, so
     * the cards it produces carry their FINAL source set. Recorded on
     * [Anime.sourcesResolved]; badges are no longer gated on it (they render
     * from whatever the merge matched), so this now only says whether the set
     * is final or may still gain a source when a catalogue lands.
     *
     * After the grace period ([sourcesGraceElapsed]) this relaxes to true —
     * one unreachable site must not keep claiming every set is provisional.
     */
    private fun sourcesComplete(): Boolean =
        sourcesGraceElapsed || sourcesCompleteRaw()

    /**
     * `<source>:<postId>` -> what that series page was last PROVEN to hold.
     *
     * Home promises episodes. All three sites publish a series page weeks
     * before the first file exists (measured 2026-11-27: an announced season
     * answers 200 with a normal-looking page carrying zero episode links), so
     * "the post exists" cannot be the test — the only proof is reading that
     * page, and the answer is worth keeping. Keys: `adh:` / `tw:`.
     */
    private val episodeProbes = java.util.concurrent.ConcurrentHashMap<String, ProbeEntry>()

    /**
     * Load last session's probes as soon as the repository exists. Until this
     * lands, every card counts as unproven and stays visible — the store can
     * only ever REMOVE cards, never invent them, so a slow load costs nothing
     * but a little patience. A zero that was already double-checked last
     * session triggers one re-merge so the stale card leaves the screen.
     */
    init {
        bgScope.launch {
            // AnimeDrive's `ad:<postId>` probes were written by older builds and
            // no merge can read them now; delete them instead of carrying them
            // forward into every later flush.
            runCatching { probeStore?.dropRetired() }
            runCatching { probeStore?.load() }.getOrNull().orEmpty()
                .forEach { (k, v) -> episodeProbes.putIfAbsent(k, v) }
            if (episodeProbes.values.any { it.count == 0 && it.zeros >= ZERO_STRIKES }) {
                runCatching { refreshAdhFeedSoon(delayMs = 0L) }
            }
        }
    }

    /** `<source>:<postId>` for every site this card can be played from. */
    private fun probeKeys(a: Anime): List<String> = buildList {
        a.adhPostId?.let { add("adh:$it") }
        a.twPostId?.let { add("tw:$it") }
    }

    /**
     * Remember what a series page held — ONLY when the read was genuine.
     *
     * An unreadable page proves nothing: a Cloudflare challenge, a timeout and
     * a real "no episodes yet" all parse to an empty list, and only the
     * caller's [ok] can tell them apart. Recording the first two would hide a
     * real ToonWorld-only anime on a day the CDN felt like challenging
     * everyone, which is exactly what must never happen.
     *
     * A genuine zero IS the proof, so it is stored conclusive: the card leaves
     * on the same refresh instead of waiting for a second look.
     */
    private fun recordProbe(key: String, count: Int, ok: Boolean) {
        if (!ok) return
        val now = System.currentTimeMillis()
        val next = if (count > 0) {
            ProbeEntry(count = count, at = now, zeros = 0)
        } else {
            ProbeEntry(count = 0, at = now, zeros = ZERO_STRIKES)
        }
        episodeProbes[key] = next
        bgScope.launch { runCatching { probeStore?.put(mapOf(key to next)) } }
    }

    /**
     * Keep a card only while at least one of its sites is not proven empty.
     *
     * "Unproven" always keeps the card: this filter removes titles that
     * provably have nothing to play, never things it is unsure about. A probe
     * is written ONLY after a genuine read ([recordProbe]), so a Cloudflare
     * challenge or a timeout can never reach this filter. One live source
     * keeps the card — the "announced on ToonWorld4All, already airing on ADH"
     * case.
     */
    private fun pruneEmpty(list: List<Anime>): List<Anime> {
        val now = System.currentTimeMillis()
        return list.filter { a ->
            val keys = probeKeys(a)
            if (keys.isEmpty()) return@filter true
            val fresh = keys.mapNotNull { k ->
                episodeProbes[k]?.takeIf { now - it.at < PROBE_TTL_MS }
            }
            if (fresh.size < keys.size) return@filter true
            fresh.any { it.count > 0 || it.zeros < ZERO_STRIKES }
        }
    }

    /**
     * Background proof for the newest cards, so an announced-but-unaired title
     * leaves Home on its own instead of waiting for the viewer to open it.
     *
     * Bounded on purpose: [VERIFY_CARDS_PER_BUILD] pages per feed build, two at
     * a time on the bulk lane, after a quiet window. Each verified page is
     * persisted, so a title costs ONE fetch on this device (and none again
     * until [PROBE_TTL_MS]).
     */
    private suspend fun verifyEmptyCards(cards: List<Anime>) {
        InteractionGate.awaitQuiet(QUIET_BEFORE_BACKGROUND_MS)
        val now = System.currentTimeMillis()
        val todo = cards.asSequence()
            .filter { a ->
                probeKeys(a).any { k ->
                    val p = episodeProbes[k]
                    p == null || now - p.at > PROBE_TTL_MS
                }
            }
            .take(VERIFY_CARDS_PER_BUILD)
            .toList()
        if (todo.isEmpty()) return
        val sem = kotlinx.coroutines.sync.Semaphore(VERIFY_CONCURRENCY)
        var emptySeen = false
        coroutineScope {
            todo.map { a ->
                async {
                    sem.withPermit {
                        me.desidubanime.tv.data.api.BackgroundYield.waitIfPaused()
                        if (verifyCard(a)) emptySeen = true
                    }
                }
            }.awaitAll()
        }
        if (emptySeen) {
            invalidateFeed()
            runCatching { refreshAdhFeedSoon(delayMs = 0L) }
        }
    }

    /** Read every series page this card has and record what each one held. */
    private suspend fun verifyCard(a: Anime): Boolean {
        var empty = false
        a.adhPostId?.let { id ->
            val info = adhByAnimeId[a.id] ?: return@let
            val page = runCatching { adhEpisodePage(info.episodesUrl, Network.bulk) }.getOrNull()
            if (page != null && page.ok) {
                val n = page.episodes.count { it.links.isNotEmpty() }
                recordProbe("adh:$id", n, ok = true)
                if (n == 0) empty = true
            }
        }
        a.twPostId?.let { id ->
            val info = twByAnimeId[a.id] ?: return@let
            val (n, ok) = twProbe(info)
            if (ok) {
                recordProbe("tw:$id", n, ok = true)
                if (n == 0) empty = true
            }
        }
        return empty
    }

    /**
     * Read a ToonWorld4All series until one page proves an episode exists.
     *
     * Returns (count, ok); ok = FALSE when ANY page could not be read, because
     * an unreadable page is not an empty season. TW serves one page per
     * episode, so the walk stops at the first page that has links.
     */
    private suspend fun twProbe(info: TwInfo): Pair<Int, Boolean> {
        val urls = info.episodeUrls.values.filter { it.isNotBlank() }.distinct()
            .ifEmpty {
                info.episodesUrl.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
            }
        if (urls.isEmpty()) return 0 to true
        for (u in urls) {
            val page = runCatching { twEpisodePage(u) }.getOrNull()
            if (page == null || !page.ok) return 0 to false
            val n = page.episodes.count { it.links.isNotEmpty() }
            if (n > 0) return n to true
        }
        return 0 to true
    }

    // In-memory caches so back-navigation and re-opens render instantly.
    private data class Cached<T>(val at: Long, val value: T)

    /**
     * ONE FEED PER HOME PAGE. ADH and T4A have separate homes now, each with
     * its own sections, its own stamps and its own refresh policy — ADH is
     * refreshed on startup / foreground, T4A only when the viewer opens it or
     * presses Refresh there.
     */
    private var adhFeedCache: Cached<HomeFeed>? = null
    private var twFeedCache: Cached<HomeFeed>? = null

    private fun feedCacheOf(source: HomeSource): Cached<HomeFeed>? =
        if (source == HomeSource.TW) twFeedCache else adhFeedCache

    /** In-flight feed loads — concurrent callers join one instead of duplicating. */
    private val feedLoadLock = Any()
    private val feedLoads = HashMap<HomeSource, CompletableDeferred<HomeFeed>>()

    /**
     * Bounded LRU map — the caches below outlive the activity but not the
     * process, so they must have an entry limit and evict oldest accessed.
     * Synchronized LinkedHashMap is cheap here: the maps are small (max ~200),
     * and every access is a hit (no misses in practice — misses trigger fresh
     * work, not map lookups).
     */
    private class LruMap<K, V>(private val max: Int) {
        private val map = object : LinkedHashMap<K, V>(max, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > max
        }
        @Synchronized fun getValue(key: K): V? = map[key]
        @Synchronized fun putValue(key: K, value: V) { map[key] = value }
        @Synchronized fun remove(key: K): V? = map.remove(key)
        @Synchronized fun clear() { map.clear() }
        // thread-safe [] operators for existing ConcurrentHashMap-style usage
        operator fun get(key: K): V? = getValue(key)
        operator fun set(key: K, value: V) = putValue(key, value)
    }

    private val animeCache = LruMap<Int, Cached<Anime>>(200)
    private val episodesCache = LruMap<Int, Cached<List<Episode>>>(200)
    private val seasonsCache = LruMap<Int, Cached<List<Anime>>>(200)

    /**
     * Recent searches keyed by normalized query. The screen debounces typing,
     * but a back-navigation or the detail screen's season switcher (which
     * searches by base name) repeats the exact same query — and that used to
     * re-ask all four sites every single time.
     */
    private val searchCache = LruMap<String, Cached<List<Anime>>>(SEARCH_CACHE_ENTRIES)

    /** animeId -> matched ADH post (positive ids = merged, negative = ADH-only). */
    private val adhByAnimeId = java.util.concurrent.ConcurrentHashMap<Int, AdhInfo>()

    /** animeId -> matched ToonWorld post. TW-only ids use -(postId + TW_ID_OFFSET). */
    private val twByAnimeId = java.util.concurrent.ConcurrentHashMap<Int, TwInfo>()

    /**
     * adhlinks episode-page slug -> when that page last got an episode.
     *
     * ADH's anime post does not move when an episode lands, so this map is the
     * only real episode time on the ADH side (see [AdhEpisodeStamp] and
     * [recencyStamp]). One request per ADH feed build fills it; an empty map
     * (offline, blocked host) falls back to ADH's own post stamps.
     */
    @Volatile
    private var adhEpisodeStamps: Map<String, String> = emptyMap()

    /**
     * adhlinks episode-page slug -> when that page was FIRST published, i.e.
     * when the first episode went up. The release date for New Releases: the
     * ADH post date is not reliable for that, because the post is dated (or
     * re-dated) on the day the last episode lands (see [releaseStamp]).
     */
    @Volatile
    private var adhEpisodeFirst: Map<String, String> = emptyMap()

    /**
     * T4A first-episode-page slug (e.g. "detective-is-already-dead-2x1") ->
     * when that page was last updated = when the first episode went up. T4A's
     * post date is the finale date, exactly like ADH's (see [twReleaseStamp]).
     * Filled by [loadTwFirstDates], one small page per candidate; dropped with
     * the T4A caches.
     */
    @Volatile
    private var twEpisodeFirst: Map<String, String> = emptyMap()

    /** adhlinks page URL -> parsed page (episode/quality/drive links + dda slug). */
    private val adhPageCache = LruMap<String, Cached<AdhEpisodePage>>(100)

    /** Full ADH catalog (~600 posts), refreshed every [ADH_CATALOG_TTL_MS]. */
    private var adhCatalog: Cached<List<AdhInfo>>? = null

    /** Full ToonWorld catalog, refreshed every [ADH_CATALOG_TTL_MS]. */
    private var twCatalog: Cached<List<TwInfo>>? = null

    /** TW-only / ADH-only episode-page caches — bounds at 100 each. */
    private val twPageCache = LruMap<String, Cached<TwEpisodePage>>(100)

    @Volatile
    private var catalogFetching = false

    /**
     * ADH posts for merging, WITHOUT blocking the home feed on ~6 heavy
     * requests: return the cached full catalog when we have it; otherwise
     * return the fast latest-100 window and warm the full catalog in the
     * background (feed cache invalidated when it lands, so the next refresh
     * merges everything).
     */
    /**
     * The user changed the ADH domain in settings — drop everything derived
     * from the old base URL so the next load re-scrapes from the new site.
     * Learned slugs and English titles are keyed by WP post id (stable across
     * domain rotations — same database), so they survive the swap.
     */
    fun invalidateAdhCaches() {
        invalidateFeed(HomeSource.ADH)
        libraryPageCache.clear()
        adhCatalog = null
        adhWindow = null
        // Episode times are re-read with the next feed (the episode host moved
        // with the domain, and a stale map would order New Episodes wrongly).
        adhEpisodeStamps = emptyMap()
        adhEpisodeFirst = emptyMap()
        adhByAnimeId.clear()
        adhPageCache.clear()
        feedStore?.clear()
    }

    /** ToonWorld4All domain changed — drop the TW catalog + merged feed. */
    fun invalidateTwCaches() {
        invalidateFeed(HomeSource.TW)
        libraryPageCache.clear()
        twCatalog = null
        twWindow = null
        twEpisodeFirst = emptyMap()
        twByAnimeId.clear()
        twPageCache.clear()
        feedStore?.clear()
    }

    /** Any source domain changed — full reset, next load re-scrapes all. */
    fun invalidateAllSourceCaches() {
        invalidateAdhCaches()
        invalidateTwCaches()
    }

    /**
     * Fetch the FULL ADH catalog into [adhCatalog] and kick the slug sweep.
     * Bulk lane, never on the critical path — callers that need posts NOW use
     * [adhPostsForMerge], which answers from cache or the fast latest window.
     */
    private suspend fun warmAdhCatalog() {
        if (adhCatalog.fresh(ADH_CATALOG_TTL_MS) != null) return
        if (catalogFetching) return
        // PLAYBACK OWNS THE NETWORK. The full catalog is several megabytes of
        // JSON; on a TV stick's wifi that is enough to drain the player's
        // forward buffer mid-episode, which is the rare stall. The sweeps
        // already park on this flag (BackgroundYield) — the catalog warm did
        // not, so it could start while a video was playing.
        me.desidubanime.tv.data.api.BackgroundYield.waitIfPaused()
        catalogFetching = true
        try {
            val posts = adh.allPosts()
            if (posts.isNotEmpty()) {
                adhCatalog = Cached(System.currentTimeMillis(), posts)
                invalidateFeed(HomeSource.ADH)
                // Only if the ADH home has already landed. The catalog fetch
                // itself now runs at process start, but the ~600-page slug
                // sweep it used to chain into must NOT — that was the whole
                // cause of the cold-start stall. startBackgroundWork() picks it
                // up if the catalog beat the feed here.
                refreshAdhFeedSoon(BADGE_REFIRE_MS)
            }
        } finally {
            catalogFetching = false
        }
    }

    /**
     * The FULL ToonWorld4All catalogue. Called only from the T4A home — never at
     * process start — so the complete T4A window costs one set of requests the
     * FIRST time the viewer opens that page, and nothing again until the
     * catalogue is invalidated.
     */
    private suspend fun warmTwCatalog() {
        if (twCatalog.fresh(ADH_CATALOG_TTL_MS) != null) return
        val posts = tw.allPosts()
        if (posts.isNotEmpty()) {
            twCatalog = Cached(System.currentTimeMillis(), posts)
        }
    }

    /**
     * Re-merge the feed the moment ALL catalogs are in, so every card's source
     * set is final without the user navigating anywhere. Badges render either
     * way; this merge is what adds a source to a card that only matched after
     * the full catalogue was on hand.
     */
    private var remergeJob: kotlinx.coroutines.Job? = null

    /**
     * Re-merge the feed after a short settle window, at most once per window.
     *
     * Each of the three catalogs landing used to fire its own full merge, and
     * every merge re-ran the scrape passes — so a cold start did three or four
     * complete merges (dozens of requests each) while the viewer was trying to
     * scroll. One debounced merge produces the same final feed.
     */
    /**
     * ONE LOW-PRIORITY THREAD for the feed's CPU-bound merge.
     *
     * The merge (title matching over thousands of posts, duplicate collapsing,
     * three full-list sorts) is pure computation, and on a TV box it ran on the
     * ordinary IO pool at normal priority. That starved the UI thread while the
     * grid was painting — the "laggy and stuttery right after opening, fine
     * once the refresh finishes" report. A single minimum-priority thread makes
     * the merge yield to the frame instead of competing with it; the feed is
     * already painted from cache by then, so nothing is waiting on its speed.
     */
    private val mergeLane = java.util.concurrent.Executors
        .newSingleThreadExecutor { runnable ->
            Thread(runnable, "feed-merge").apply { priority = Thread.MIN_PRIORITY }
        }
        .asCoroutineDispatcher()

    /**
     * Rebuild the ADH home in the background (its catalogue landed, a card was
     * proven empty, …). ADH ONLY: T4A is never re-merged behind the viewer's
     * back — its page updates when it is opened or refreshed.
     */
    private fun refreshAdhFeedSoon(delayMs: Long = RE_MERGE_DEBOUNCE_MS) {
        // Nothing on screen to refresh: the load in flight builds it anyway.
        if (adhFeedCache == null) return
        synchronized(feedLoadLock) {
            remergeJob?.cancel()
            remergeJob = bgScope.launch {
                kotlinx.coroutines.delay(delayMs)
                // A re-merge swaps the whole grid (every card rebinds its
                // poster). It must never land while the viewer is clicking
                // through the app — that is a visible hitch, not a refresh.
                InteractionGate.awaitQuiet(RE_MERGE_QUIET_MS)
                // A re-merge downloads the latest window again. Never while a
                // video is playing: that bandwidth belongs to the stream.
                me.desidubanime.tv.data.api.BackgroundYield.waitIfPaused()
                runCatching { fetchHomeFeed(HomeSource.ADH) }
            }
        }
    }

    /**
     * ADH posts for merging, WITHOUT ever blocking on the ~6-page full catalog:
     * cached catalog if we have one, else the fast latest-100 window. The full
     * catalog is warmed in the background by [startBackgroundWork].
     *
     * [client] picks the lane — the feed passes [Network.feed], click-time
     * callers (findAdhFor) pass the default click lane.
     */
    /**
     * The latest-100 window each source answered with, kept for a few seconds.
     *
     * A manual refresh asks every source "anything new?" and then, when the
     * answer is yes, immediately rebuilds the feed — and the rebuild asked the
     * SAME questions again. Each of those is a per_page=100 `_embed` payload
     * (megabytes of JSON over a TV stick's wifi), so one refresh downloaded
     * four of them, one after another, for no new information.
     * Remembering the window for [MERGE_WINDOW_TTL_MS] covers the probe →
     * rebuild pair and then expires, so the next refresh really does re-ask.
     *
     * Deliberately NOT stored in [adhCatalog]/[twCatalog]: those
     * mean "full catalog" and gate the background warmers, so a 100-post window
     * parked there would hold the full catalogue back for its whole 10-minute
     * TTL and cost badge/server matches for every older anime.
     */
    private var adhWindow: Cached<List<AdhInfo>>? = null
    private var twWindow: Cached<List<TwInfo>>? = null

    private fun <T> Cached<T>?.stillFresh(ttlMs: Long): T? {
        val cached = this ?: return null
        return cached.value.takeIf { System.currentTimeMillis() - cached.at < ttlMs }
    }

    private suspend fun adhPostsForMerge(client: OkHttpClient = Network.client): List<AdhInfo> =
        adhCatalog.fresh(ADH_CATALOG_TTL_MS)
            ?: adhCatalog?.value
            ?: adhWindow.stillFresh(MERGE_WINDOW_TTL_MS)
            ?: adh.latestPosts(perPage = 100, client = client).also { posts ->
                if (posts.isNotEmpty()) adhWindow = Cached(System.currentTimeMillis(), posts)
            }

    /** ToonWorld4All posts for merging — same lazy pattern. */
    private suspend fun twPostsForMerge(client: OkHttpClient = Network.client): List<TwInfo> =
        twCatalog.fresh(ADH_CATALOG_TTL_MS)
            ?: twCatalog?.value
            ?: twWindow.stillFresh(MERGE_WINDOW_TTL_MS)
            ?: tw.latestPosts(perPage = 100, client = client).also { posts ->
                if (posts.isNotEmpty()) twWindow = Cached(System.currentTimeMillis(), posts)
            }

    /** Drop the merged feed so the next load re-merges with fresher sources. */
    /**
     * Identity of a hub link for dedup: same site + same host + same quality.
     * The source matters — ADH's HubCloud 720p and T4A's HubCloud 720p are two
     * different files and both belong in the server list.
     */
    private fun linkKey(l: HubLink): String =
        "${l.source.name}|${l.hoster.lowercase()}|${l.quality.lowercase()}"

    /**
     * Stamp every card with the sources we ACTUALLY know about.
     *
     * [adhByAnimeId] / [twByAnimeId] are the same maps [episodes] reads when it
     * builds the server list, but a card only picked up `adhPostId` if an ADH
     * post happened to match during this merge. Matches discovered later — by
     * `findAdhFor` on a detail-open, or by the background slug sweep — landed
     * in the maps and never on the card. That is why an anime could play ADH
     * servers while its card showed no ADH badge.
     *
     * Running this last makes the badges and the server list agree by
     * construction, whenever the match was found.
     */
    private fun attachKnownSources(list: List<Anime>): List<Anime> {
        val complete = sourcesComplete()
        // COPY ONLY WHAT CHANGED. This used to be `list.map { a -> a.copy(...) }`
        // — one new Anime (twenty-odd fields) for every card on EVERY merge,
        // even the ~90% that already carried both source links. The feed
        // re-merges on each catalog landing and each badge refire, so a 600-card
        // catalog churned thousands of objects per build on its way to the same
        // values. Unchanged cards are now returned as the SAME instance, and if
        // nothing changed the input list itself comes back (StateFlow then sees
        // an equal feed and skips the recomposition entirely).
        var changed = false
        val out = ArrayList<Anime>(list.size)
        for (a in list) {
            val adh = adhByAnimeId[a.id]
            val tw = twByAnimeId[a.id]
            val adhPostId = a.adhPostId ?: adh?.postId
            val adhEpisodesUrl = a.adhEpisodesUrl ?: adh?.episodesUrl
            val twPostId = a.twPostId ?: tw?.postId
            val twEpisodesUrl = a.twEpisodesUrl ?: tw?.episodesUrl
            if (adhPostId == a.adhPostId && adhEpisodesUrl == a.adhEpisodesUrl &&
                twPostId == a.twPostId && twEpisodesUrl == a.twEpisodesUrl &&
                complete == a.sourcesResolved
            ) {
                out.add(a)
            } else {
                changed = true
                out.add(
                    a.copy(
                        adhPostId = adhPostId,
                        adhEpisodesUrl = adhEpisodesUrl,
                        twPostId = twPostId,
                        twEpisodesUrl = twEpisodesUrl,
                        sourcesResolved = complete,
                    ),
                )
            }
        }
        return if (changed) out else list
    }

    /** Drop a feed cache — both when [source] is omitted (a learned source). */
    private fun invalidateFeed(source: HomeSource? = null) {
        synchronized(feedLoadLock) {
            if (source == null || source == HomeSource.ADH) adhFeedCache = null
            if (source == null || source == HomeSource.TW) twFeedCache = null
        }
    }

    private fun <T> Cached<T>?.fresh(ttlMs: Long): T? =
        if (this != null && System.currentTimeMillis() - at < ttlMs) value else null

    // The numbered library pages are ONE REST request each, straight from the
    // site's own paging (see [libraryPage]) — there is no merged per-source
    // browse catalogue to keep in memory any more.

    /**
     * ADH posts already in memory, for fusing T4A cards — NEVER a network
     * call. A T4A card that cannot be fused right now still opens and plays:
     * the detail page resolves the other source on demand.
     */
    private fun knownAdhPosts(): List<AdhInfo> =
        adhCatalog?.value ?: adhWindow?.value ?: emptyList()

    /**
     * HOW MANY numbered pages one source's library has.
     *
     * Read from the SITE (WordPress's `X-WP-Total`), never from the cards that
     * happen to be in memory: the old count divided whatever merged catalogue
     * existed at that moment, so AnimeDubHindi — 673 posts — showed only 3 pages
     * until the full catalogue had been downloaded, and T4A's 2300+ posts were
     * cut off at the 8-page catalogue cap.
     *
     * 0 means "unknown" (offline / challenged); the caller keeps its estimate.
     */
    suspend fun libraryPages(source: HomeSource): Int = withContext(Dispatchers.IO) {
        val total = runCatching {
            if (source == HomeSource.TW) tw.postCount() else adh.postCount()
        }.getOrDefault(0)
        if (total <= 0) 0 else ((total + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)
    }

    /**
     * PAGE [page] (1+) of one source's library, newest update first.
     *
     * ONE request: the site's own post paging at [PAGE_SIZE] posts per page.
     * The old version built the entire merged catalogue (600 ADH posts, or 800
     * of T4A's 2300) before it could draw page 1, which is both slow and — when
     * it ran before the catalogue was complete — simply wrong. Cards keep the
     * same construction as the home feed (duplicates collapsed, known sources
     * attached, proven-empty titles dropped), and a card that also exists on the
     * other site keeps both source links when they are already known.
     */
    suspend fun libraryPage(source: HomeSource, page: Int): List<Anime> = withContext(Dispatchers.IO) {
        if (page < 1) return@withContext emptyList()
        // A page of T4A posts is a few megabytes. Flipping back to a page you
        // just looked at must not download it again.
        val key = "${source.name}:$page"
        libraryPageCache[key]?.fresh(ADH_CATALOG_TTL_MS)?.let { return@withContext it }
        val cards = if (source == HomeSource.TW) twLibraryPage(page) else adhLibraryPage(page)
        if (cards.isNotEmpty()) {
            libraryPageCache[key] = Cached(System.currentTimeMillis(), cards)
        }
        cards
    }

    /** Recently opened numbered pages, so paging back costs no request. */
    private val libraryPageCache = LruMap<String, Cached<List<Anime>>>(LIBRARY_PAGE_CACHE_ENTRIES)

    /** ADH's page [page] of its own post paging, as cards. */
    private suspend fun adhLibraryPage(page: Int): List<Anime> {
        val posts = runCatching { adh.postsPage(page, PAGE_SIZE) }.getOrDefault(emptyList())
        if (posts.isEmpty()) return emptyList()
        var cards = withContext(mergeLane) { mergeAdhFirst(posts, Network.bulk) }
        cards = withContext(mergeLane) { attachKnownSources(collapseDuplicates(cards)) }
        cards = pruneEmpty(cards).filter { it.adhPostId != null }
        cards = withContext(mergeLane) {
            cards.map { it.copy(latestEpisodeAt = recencyStamp(it), publishedAt = releaseStamp(it)) }
        }
        return withContext(mergeLane) {
            cards.sortedWith(compareByDescending<Anime> { it.latestEpisodeAt }.thenBy { it.id })
        }
    }

    /** T4A's page [page] of its own post paging, as cards. */
    private suspend fun twLibraryPage(page: Int): List<Anime> {
        val posts = runCatching { tw.postsPage(page, PAGE_SIZE) }.getOrDefault(emptyList())
        if (posts.isEmpty()) return emptyList()
        var cards = withContext(mergeLane) {
            mergeTw(mergeAdhFirst(knownAdhPosts(), Network.bulk), posts)
        }
        cards = withContext(mergeLane) { attachKnownSources(collapseDuplicates(cards)) }
        cards = pruneEmpty(cards).filter { it.twPostId != null }
        cards = withContext(mergeLane) {
            cards.map { it.copy(latestEpisodeAt = twStamp(it), publishedAt = twReleaseStamp(it)) }
        }
        return withContext(mergeLane) {
            cards.sortedWith(compareByDescending<Anime> { it.latestEpisodeAt }.thenBy { it.id })
        }
    }

    /** T4A's own newest-update stamp — the order T4A's home and library use. */
    private fun twStamp(a: Anime): String =
        a.twPostId?.let { twByAnimeId[a.id]?.modified }.orEmpty().ifBlank { a.updatedAt }

    /**
     * T4A's own release date — the "new releases" order of the T4A home.
     *
     * The EARLIEST of the T4A post date and the first episode page's date
     * ([twEpisodeFirst]). T4A dates the post on the day the LAST episode lands
     * (measured live 2026-12-23: Detective S2 post 12-23, its 2x1 page 10-28;
     * Blue Box S2 post 12-20, its 2x1 page 10-04), so the post date alone put
     * finished seasons at the front.
     */
    private fun twReleaseStamp(a: Anime): String {
        val info = a.twPostId?.let { twByAnimeId[a.id] }
        val twDate = info?.date.orEmpty()
        val first = info?.let { twFirstEpisodeUrl(it) }
            ?.let { twEpisodeFirst[episodePageSlug(it)] }.orEmpty()
        return HomeRows.earliest(twDate, first).ifBlank { a.publishedAt }
    }

    /** The first episode page of a T4A post (lowest episode number). */
    private fun twFirstEpisodeUrl(info: TwInfo): String =
        info.episodeUrls.entries.minByOrNull { it.key }?.value
            ?: info.episodesUrl.takeIf { it.isNotBlank() }.orEmpty()

    /**
     * Fill [twEpisodeFirst] for the T4A cards that can reach New Releases.
     *
     * T4A has no bulk endpoint for episode dates, so each candidate costs ONE
     * small episode page (~6 KB on the wire). The walk is bounded twice: it
     * stops once the next post date cannot beat the [NEW_RELEASES_COUNT] best
     * dates already found (an unchecked card's first date can only be older
     * than its post date), and it never reads more than [TW_FIRST_FETCHES]
     * pages. Cached dates are reused by later builds.
     */
    private data class TwFirstCandidate(val postDate: String, val url: String)

    private suspend fun loadTwFirstDates(cards: List<Anime>) {
        val todo = cards.mapNotNull { a ->
            val info = a.twPostId?.let { twByAnimeId[a.id] } ?: return@mapNotNull null
            val url = twFirstEpisodeUrl(info)
            if (url.isBlank()) return@mapNotNull null
            TwFirstCandidate(info.date.ifBlank { a.publishedAt }, url)
        }
            .filter { it.postDate.isNotBlank() }
            .sortedByDescending { it.postDate }
        if (todo.isEmpty()) return
        val known = twEpisodeFirst.toMutableMap()
        val best = ArrayList<String>()
        var done = 0
        var i = 0
        while (i < todo.size && done < TW_FIRST_FETCHES) {
            if (best.size >= NEW_RELEASES_COUNT) {
                val cutoff = best.sortedDescending()[NEW_RELEASES_COUNT - 1]
                if (todo[i].postDate < cutoff) break
            }
            val size = minOf(TW_FIRST_BATCH, todo.size - i, TW_FIRST_FETCHES - done)
            val batch = todo.subList(i, i + size)
            val got = coroutineScope {
                batch.map { c ->
                    async {
                        val slug = episodePageSlug(c.url)
                        val stamp = known[slug]?.takeIf { it.isNotBlank() }
                            ?: runCatching { tw.episodeUpdatedAt(c.url) }.getOrDefault("")
                        Triple(c, slug, stamp)
                    }
                }.awaitAll()
            }
            for ((c, slug, stamp) in got) {
                if (stamp.isNotBlank()) known[slug] = stamp
                best.add(HomeRows.earliest(c.postDate, stamp))
            }
            done += size
            i += size
        }
        if (known != twEpisodeFirst) twEpisodeFirst = known
    }

    /**
     * Home sections, merged across both live sites — ADH is the primary
     * source: every ADH post yields a card, and ToonWorld4All posts with no
     * ADH twin become their own cards.
     *
     * Cold start fires load() (init) and refresh() (ON_RESUME) back-to-back;
     * without the join guard below both would run a full feed fetch and
     * double the request burst that starves click-time requests. The first
     * caller wins, everyone waits on the SAME fetch, and the result is shared.
     */
    /**
     * Manual refresh from the refresh button, for the home page the viewer is
     * on: bypasses the TTL so it ALWAYS re-fetches. The join guard in
     * [homeFeed] still dedupes concurrent fetches, and the old feed stays
     * visible until the new one lands (no blank flash).
     *
     * ADH keeps its "anything new?" probe. T4A is ALWAYS a full rebuild — it is
     * only ever refreshed on request, which is exactly what this is.
     */
    suspend fun refreshHomeFeed(source: HomeSource = HomeSource.ADH): HomeFeed =
        withContext(Dispatchers.IO) {
            if (source == HomeSource.ADH) {
                val base = adhFeedCache?.value ?: feedStore?.load(HomeSource.ADH)
                val cursor = loadFeedCursor()
                if (base != null && cursor != null && cursor.savedAt > 0L) {
                    // Biased towards rebuilding: if the probe itself fails, fall
                    // through to the full merge rather than serving a possibly
                    // stale feed.
                    val changed = runCatching { probeForNewContent(cursor) }.getOrDefault(true)
                    if (!changed) {
                        DebugLog.log("feed", "refresh: nothing new since last build — cache reused")
                        adhFeedCache = Cached(System.currentTimeMillis(), base)
                        // The probe may be the only thing this session ran, and
                        // the sweeps still need their kick. Idempotent.
                        startBackgroundWork()
                        return@withContext base
                    }
                    DebugLog.log("feed", "refresh: something new — rebuilding")
                }
            }
            invalidateFeed(source)
            homeFeed(source)
        }

    /**
     * Last build's coverage, read from disk on each refresh instead of kept in
     * memory: the feed cache is dropped in several places (a changed ADH domain,
     * a settings reset), and a cursor that outlived those would describe a build
     * the app has already discarded — letting a refresh answer "nothing new"
     * about a feed it no longer has. One small file read per manual refresh is
     * cheaper than that class of bug.
     */
    private fun loadFeedCursor(): FeedCursor? = feedStore?.loadCursor()

    private fun saveFeedCursor(cursor: FeedCursor) {
        feedStore?.saveCursor(cursor)
    }

    /** Lexicographic max of ISO-8601 stamps — the ordering this app already uses. */
    private fun newestStamp(values: List<String>): String =
        values.filter { it.isNotBlank() }.maxOrNull().orEmpty()

    /**
     * Is anything newer than the last successful build?
     *
     * Every source is asked the same question — "what is your newest stamp?" —
     * and the answer is compared against the one the last build recorded. Every
     * site answers from the latest window already in memory, so the check costs
     * no network while the catalog cache is warm.
     *
     * Not `modified_after` / `after`. Measured against a live WordPress these
     * are silently ignored when the post type does not declare support for
     * them: the collection comes back unfiltered, the probe sees items, and the
     * refresh rebuilds forever — the feature would quietly do nothing. Ordering
     * by the field and reading one item cannot fail that way, and it also
     * catches EDITS, which bump an anime's `modified` and therefore make it the
     * newest row.
     *
     * Fails open: a failed request or a blank stamp reports "changed", so a
     * refresh degrades to the old full rebuild instead of hiding new episodes.
     */
    private suspend fun probeForNewContent(cursor: FeedCursor): Boolean = withContext(Dispatchers.IO) {
        // ADH ONLY. This answers "has the ADH home changed?"; T4A is its own
        // page and is not fetched on ADH's behalf any more.
        val startedAt = System.currentTimeMillis()
        val adh = runCatching { adhPostsForMerge(Network.feed) }.getOrDefault(emptyList())
        val adhChanged = adh.isNotEmpty() && newestStamp(adh.map { it.modified }) > cursor.adhModified
        val label = when {
            adhChanged -> "changed"
            adh.isEmpty() -> "no answer"
            else -> "same"
        }
        DebugLog.log(
            "feed",
            "probe in ${System.currentTimeMillis() - startedAt}ms: ADH=$label",
        )
        adhChanged
    }

    /**
     * One home page's feed.
     *
     * ADH answers from a 60s cache and is rebuilt on startup / foreground.
     * T4A NEVER refreshes itself: once its page has been built it is served
     * from memory until the viewer presses Refresh there (or the app restarts
     * and the page is opened again).
     */
    suspend fun homeFeed(source: HomeSource = HomeSource.ADH): HomeFeed = withContext(Dispatchers.IO) {
        if (source == HomeSource.ADH) {
            adhFeedCache.fresh(FEED_TTL_MS)?.let { return@withContext it }
        } else {
            twFeedCache?.let { return@withContext it.value }
        }
        val deferred = synchronized(feedLoadLock) {
            feedLoads[source] ?: CompletableDeferred<HomeFeed>().also { d ->
                feedLoads[source] = d
                bgScope.launch {
                    runCatching { fetchHomeFeed(source) }
                        .onSuccess { d.complete(it) }
                        .onFailure {
                            // A failed feed does NOT start the sweeps — they
                            // would then run every launch trying to re-fetch
                            // and starve the user's click on a slow connection.
                            // The sweeps only start after a successful feed.
                            d.completeExceptionally(it)
                        }
                }
            }
        }
        try {
            deferred.await()
        } finally {
            synchronized(feedLoadLock) {
                if (feedLoads[source] === deferred) feedLoads.remove(source)
            }
        }
    }

    /**
     * A feed build is exactly what the viewer is waiting on at launch, so it
     * holds the priority lane: background requests park at [InteractionGate]
     * for its duration instead of competing for host bandwidth and CPU with
     * the merge that paints Home. The per-source builders below are never
     * called directly.
     */
    private suspend fun fetchHomeFeed(source: HomeSource): HomeFeed =
        InteractionGate.holdFeed {
            if (source == HomeSource.TW) fetchTwHomeFeed() else fetchAdhHomeFeed()
        }

    /**
     * Fill [adhEpisodeStamps] for the ADH home.
     *
     * One request to the episode host's own WordPress list (it carries one post
     * per episode page), so the app learns when each anime's newest episode
     * went up without reading a single 230 KB episode page. Feed lane.
     *
     * A failed read keeps the previous map: an offline launch can only leave
     * the New Episodes row as it already was, never empty it.
     */
    private suspend fun loadAdhEpisodeStamps(posts: List<AdhInfo>) {
        // Prefer a series page URL: a movie post is the newest post on some
        // days (2026-12-14: the Slime movie) and its /movie/ URL is a valid
        // page on the same host, but an /episode/ URL is the shape this host
        // has always answered.
        val pageUrl = posts.firstNotNullOfOrNull { p ->
                p.episodesUrl.takeIf { it.isNotBlank() && !it.contains("/movie/", ignoreCase = true) }
            }
            ?: posts.firstNotNullOfOrNull { p -> p.episodesUrl.takeIf { it.isNotBlank() } }
            ?: return
        val stamps = runCatching { adh.episodeStamps(pageUrl) }.getOrDefault(emptyList())
        if (stamps.isEmpty()) return
        adhEpisodeStamps = stamps.associate { it.episodeSlug to it.modifiedAt }
        adhEpisodeFirst = stamps
            .filter { it.firstAt.isNotBlank() }
            .associate { it.episodeSlug to it.firstAt }
    }

    /**
     * THE ADH HOME — AnimeDubHindi on its own, the page the app always opened.
     *
     * T4A is not fetched here any more: it has its own home and must not be
     * refreshed on ADH's behalf. A card keeps T4A links only when they are
     * already known in memory; opening it still resolves T4A on demand, so a
     * show on both sites lists both sites' servers.
     */
    private suspend fun fetchAdhHomeFeed(): HomeFeed = withContext(Dispatchers.IO) {
        // The FEED lane (wpFeed / Network.feed) so a feed load and a click never
        // share a connection queue.
        // A failed ADH fetch must show as an error, not as "Nothing to show
        // yet": an empty successful feed tells the viewer the sites are empty
        // when the real problem is that the site did not answer.
        val adhPosts = runCatching { adhPostsForMerge(Network.feed) }.getOrElse {
            throw java.io.IOException("AnimeDubHindi did not answer: ${it.message ?: it.javaClass.simpleName}")
        }
        if (adhPosts.isEmpty()) throw java.io.IOException("AnimeDubHindi returned no posts.")

        // Real episode times before any card is stamped — the New Episodes row
        // is built from them. One small request, and it never fails the feed.
        loadAdhEpisodeStamps(adhPosts)

        // ---- AnimeDubHindi: the only source of this page ----
        var all = withContext(mergeLane) { mergeAdhFirst(adhPosts, Network.feed) }

        // Collapse near-duplicates into ONE card per anime: when matching fails,
        // the same show arrives as separate cards.
        all = withContext(mergeLane) { collapseDuplicates(all) }

        // Stamp sources learned outside this merge (detail-open findAdhFor /
        // findTwFor, a T4A page opened earlier this session) so badges match
        // the server list.
        all = withContext(mergeLane) { attachKnownSources(all) }

        // A card must have something to play — proof-based (see [pruneEmpty]).
        all = pruneEmpty(all)

        // THIS PAGE IS THE ADH LIBRARY: a T4A-only card belongs to the T4A home.
        all = all.filter { it.adhPostId != null }

        // Recency from AnimeDubHindi's own post stamp (bumped when new episode
        // links go up); the home screen compares it against the per-anime
        // "seen" stamp for NEW EPISODE badges.
        all = withContext(mergeLane) {
            all.map { it.copy(latestEpisodeAt = recencyStamp(it), publishedAt = releaseStamp(it)) }
        }
        all = withContext(mergeLane) { all.sortedWith(ALL_ORDER) }
        // Each row is built from its own date; a card may sit in both (see [buildRows]).
        val rows = buildRows(all)
        val feed = HomeFeed(
            newEpisodes = rows.episodes,
            newReleases = rows.releases,
            all = all,
        )
        adhFeedCache = Cached(System.currentTimeMillis(), feed)
        // Prove the newest cards in the background: an announced-but-unaired
        // season shows a normal page with zero episode links, and only that
        // page can say so. AFTER the feed is on screen, on the bulk lane.
        bgScope.launch { runCatching { verifyEmptyCards(feed.all) } }
        // DISK WRITES ARE NOT ON THE PAINT PATH.
        bgScope.launch { runCatching { feedStore?.save(HomeSource.ADH, feed) } }
        // Record what this build covered, so the next refresh can ask "anything
        // new?" instead of rebuilding. Stamped FROM the source, not the clock.
        bgScope.launch {
            runCatching {
                saveFeedCursor(
                    FeedCursor(
                        adhModified = newestStamp(adhPosts.map { p -> p.modified }),
                        savedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
        // The user is looking at a feed now — background sweeps may start.
        startBackgroundWork()
        feed
    }

    /**
     * THE T4A HOME — ToonWorld4All on its own. This is the ONLY place T4A is
     * fetched during normal use: the page is built when the viewer opens it (or
     * presses Refresh there), never from the ADH path and never in the
     * background.
     *
     * Cards are fused with the ADH posts already in memory (no request), so a
     * show on both sites opens from here with both sites' servers.
     */
    private suspend fun fetchTwHomeFeed(): HomeFeed = withContext(Dispatchers.IO) {
        // Full catalogue on the first open, so "All" and the page count are
        // complete instead of a 100-post window.
        runCatching { warmTwCatalog() }
        val twPosts = runCatching { twPostsForMerge(Network.feed) }.getOrDefault(emptyList())

        var all = withContext(mergeLane) {
            mergeTw(mergeAdhFirst(knownAdhPosts(), Network.feed), twPosts)
        }
        all = withContext(mergeLane) { collapseDuplicates(all) }
        all = withContext(mergeLane) { attachKnownSources(all) }
        all = pruneEmpty(all)

        // THIS PAGE IS THE T4A LIBRARY: an ADH-only card belongs to the ADH home.
        all = all.filter { it.twPostId != null }

        // First-episode dates for the New Releases candidates — one small
        // page per candidate, bounded (see [loadTwFirstDates]).
        loadTwFirstDates(all)

        // T4A's OWN stamps order this page — when T4A published the show and
        // when it last added an episode there. (ADH's stamps order ADH's page.)
        all = withContext(mergeLane) {
            all.map { it.copy(latestEpisodeAt = twStamp(it), publishedAt = twReleaseStamp(it)) }
        }
        all = withContext(mergeLane) { all.sortedWith(ALL_ORDER) }
        // Same rule as the ADH page, on T4A's own stamps — see [buildRows].
        val rows = buildRows(all)
        val feed = HomeFeed(
            newEpisodes = rows.episodes,
            newReleases = rows.releases,
            all = all,
        )
        twFeedCache = Cached(System.currentTimeMillis(), feed)
        bgScope.launch { runCatching { verifyEmptyCards(feed.all) } }
        bgScope.launch { runCatching { feedStore?.save(HomeSource.TW, feed) } }
        feed
    }

    /** The two home rows of one page, already ordered and capped. */
    private class HomeRowsSplit(val releases: List<Anime>, val episodes: List<Anime>)

    /**
     * Split one page's cards into its two rows.
     *
     * NEW RELEASES = the newest [NEW_RELEASES_COUNT] by their FIRST upload
     * ([Anime.publishedAt]) — "anime released recently", never ordered by a
     * later episode.
     *
     * NEW EPISODES = the newest [NEW_EPISODES_COUNT] by their newest episode
     * upload ([Anime.latestEpisodeAt]) — any anime, new or old.
     *
     * A brand-new anime is in both rows on purpose: its first episode is also
     * its newest episode. The rows used to be forced apart, which is exactly
     * what made them read as swapped.
     */
    private fun buildRows(all: List<Anime>): HomeRowsSplit {
        // The rule itself lives in [HomeRows.split], so the live check runs
        // exactly this code instead of a copy of it.
        val split = HomeRows.split(
            all = all,
            id = { it.id },
            releasedAt = { it.publishedAt },
            latestEpisodeAt = { it.latestEpisodeAt },
            releaseCount = NEW_RELEASES_COUNT,
            episodeCount = NEW_EPISODES_COUNT,
        )
        return HomeRowsSplit(releases = split.releases, episodes = split.episodes)
    }

    /**
     * Last persisted feed for instant paint (may be hours old). Null on
     * first-ever launch. Cheap: one small JSON file off disk.
     */
    suspend fun cachedFeed(source: HomeSource = HomeSource.ADH): HomeFeed? =
        withContext(Dispatchers.IO) {
            feedCacheOf(source)?.let { cached ->
                if (source == HomeSource.ADH) {
                    cached.fresh(FEED_TTL_MS) ?: return@withContext cached.value
                } else {
                    return@withContext cached.value
                }
            }
            feedStore?.load(source)
        }

    /**
     * EVERY AnimeDubHindi post becomes a card on its own: ADH carries the
     * English title, the poster, the dates and the hub links.
     *
     * This used to be a three-pass merge against DesiDubAnime's catalogue (title
     * key, learned adhlinks slug, then a DDA fetch by slug for posts outside the
     * window) whose only product was a DDA id on the card. That site now answers
     * every request with Cloudflare's challenge, so all three passes could only
     * add requests and latency to the launch path while producing identical
     * cards with a dead id.
     */
    private suspend fun mergeAdhFirst(
        adhPosts: List<AdhInfo>,
        client: OkHttpClient = Network.client,
    ): List<Anime> = coroutineScope {
        if (adhPosts.isEmpty()) return@coroutineScope emptyList()
        val merged = ArrayList<Anime>()
        for (post in adhPosts) {
            // Hard guard: an ADH post id must never cross into the TW-only id
            // range, which is offset by two million.
            if (post.postId >= TW_ID_OFFSET) continue
            val id = -post.postId
            adhByAnimeId[id] = post
            merged.add(
                Anime(
                    id = id,
                    slug = post.slug,
                    title = post.displayTitle,
                    synopsis = post.synopsis,
                    posterUrl = post.posterUrl,
                    link = post.link,
                    publishedAt = post.date,
                    updatedAt = post.modified,
                    adhPostId = post.postId,
                    adhEpisodesUrl = post.episodesUrl,
                ),
            )
        }
        merged
    }

    /**
     * Merge ToonWorld4All posts into the anime list.
     * Same pattern as the ADH merge: match by title key, then fuzzy. Unmatched
     * posts become TW-only entries with -(postId + TW_ID_OFFSET) ids.
     */
    private fun mergeTw(ddaAll: List<Anime>, twPosts: List<TwInfo>): List<Anime> {
        if (twPosts.isEmpty()) return ddaAll
        val byKey = HashMap<String, Anime>()
        for (a in ddaAll) for (k in Titles.keys(a.title)) byKey[k] = a

        val tokensById = HashMap<Int, Set<String>>()
        val bySeasonToken = HashMap<String, MutableList<Anime>>()
        for (a in ddaAll) {
            val t = Titles.baseTokens(a.title)
            if (t.isEmpty()) continue
            tokensById[a.id] = t
            val season = Titles.baseAndSeason(Titles.clean(a.title)).second
            for (w in t) bySeasonToken.getOrPut("$season|$w") { mutableListOf() }.add(a)
        }
        fun fuzzyHit(post: TwInfo): Anime? {
            val t = Titles.baseTokens(post.displayTitle)
            if (t.isEmpty()) return null
            val season = Titles.baseAndSeason(Titles.clean(post.displayTitle)).second
            return t.asSequence()
                .flatMap { w -> bySeasonToken["$season|$w"].orEmpty().asSequence() }
                .distinctBy { it.id }
                .firstOrNull { Titles.sameShow(t, tokensById[it.id].orEmpty()) }
        }

        val merged = ddaAll.toMutableList()
        // id -> index. `merged.indexOfFirst { it.id == hit.id }` scanned the
        // whole catalog for EVERY matched post — with ~600 posts and ~600 cards
        // that is over 300k comparisons per merge, and the feed merges twice
        // (AD, then TW) on every rebuild. Replaced by a map built once.
        val indexById = HashMap<Int, Int>(merged.size * 2)
        for (i in merged.indices) indexById[merged[i].id] = i
        val twOnly = ArrayList<Anime>()
        for (post in twPosts) {
            val hit = Titles.keys(post.displayTitle).firstNotNullOfOrNull { byKey[it] }
                ?: fuzzyHit(post)
            if (hit != null) {
                twByAnimeId[hit.id] = post
                val i = indexById[hit.id] ?: -1
                if (i >= 0) {
                    merged[i] = merged[i].copy(twPostId = post.postId, twEpisodesUrl = post.episodesUrl)
                }
            } else {
                val id = -(post.postId + TW_ID_OFFSET)
                twByAnimeId[id] = post
                twOnly.add(
                    Anime(
                        id = id,
                        slug = post.slug,
                        title = post.displayTitle,
                        synopsis = post.synopsis,
                        posterUrl = post.posterUrl,
                        link = post.link,
                        publishedAt = post.date,
                        updatedAt = post.modified,
                        twPostId = post.postId,
                        twEpisodesUrl = post.episodesUrl,
                    ),
                )
            }
        }
        return merged + twOnly
    }

    /**
     * COLLAPSE near-duplicate cards into a single card carrying every source.
     *
     * When cross-site matching fails (romaji vs English title, different season
     * numbering, one site wording the name differently), the same anime arrives
     * as separate ADH-only / TW-only cards. The old pass merely parked
     * them next to each other, so the user still saw the same show two or three
     * times, and each copy carried only its own site's badge and servers.
     *
     * Grouping is two-tier, because exact keys alone left most cross-site cards
     * unmatched:
     *  1. exact title key (base + season), then
     *  2. SAME SEASON + a strong token-set match ([Titles.sameShow]) — this is
     *     what catches "Wistoria: Wand and Sword" vs "Wistoria Wand & Sword".
     * Tier 2 only compares cards that share at least one significant word (via
     * the inverted index below), so this stays far from an O(n²) scan.
     *
     * The group is then fused: one card keeps the richest identity (poster,
     * synopsis, English title) and absorbs the others' source links, so its
     * badges and its server list agree. [adhByAnimeId] / [twByAnimeId] are
     * re-pointed at the surviving id — [episodes] reads those maps, so without
     * the re-point the absorbed source's episodes would vanish.
     *
     * Two entries that both carry a DISTINCT positive DDA id are never fused:
     * that means DDA itself has them as separate anime, and overriding that is
     * how unrelated shows get swallowed. Those stay adjacent instead.
     */
    private fun collapseDuplicates(all: List<Anime>): List<Anime> {
        if (all.size < 2) return all
        // Union-find over both tiers: entries that match join one group.
        val parent = IntArray(all.size) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) {
                parent[r] = parent[parent[r]]
                r = parent[r]
            }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        // Every card's own title is the comparison key: all three live sources
        // name their posts in English, so there is no romaji alias to swap in.
        val effective = all.map { it.title }

        // Tier 1: exact key.
        val firstForKey = HashMap<String, Int>()
        for (i in effective.indices) {
            for (k in Titles.keys(effective[i])) {
                val prev = firstForKey.putIfAbsent(k, i)
                if (prev != null) union(prev, i)
            }
        }

        // Tier 2: same season + strong token match, restricted to cards sharing
        // a word. Season comes from the cleaned title, so "Season 04" == "4".
        val tokens = effective.map { Titles.baseTokens(it) }
        val seasons = effective.map { Titles.baseAndSeason(Titles.clean(it)).second }
        val byToken = HashMap<String, MutableList<Int>>()
        for (i in tokens.indices) {
            for (w in tokens[i]) byToken.getOrPut(w) { mutableListOf() }.add(i)
        }
        val compared = HashSet<Long>()
        for ((_, idxs) in byToken) {
            // A word shared by half the catalog ("season", "world") says
            // nothing — skip those buckets instead of comparing everything.
            if (idxs.size > TOKEN_BUCKET_LIMIT) continue
            for (x in idxs.indices) {
                for (y in x + 1 until idxs.size) {
                    val i = idxs[x]
                    val j = idxs[y]
                    if (seasons[i] != seasons[j]) continue
                    if (find(i) == find(j)) continue
                    val pair = i.toLong() * all.size + j
                    if (!compared.add(pair)) continue
                    if (Titles.sameShow(tokens[i], tokens[j])) union(i, j)
                }
            }
        }

        // Group members, preserving feed order within each group.
        val groups = LinkedHashMap<Int, MutableList<Int>>()
        for (i in all.indices) groups.getOrPut(find(i)) { mutableListOf() }.add(i)

        val result = ArrayList<Anime>(all.size)
        val emitted = HashSet<Int>()      // group roots already emitted
        for (idx in all.indices) {
            val anime = all[idx]
            val root = find(idx)
            if (!emitted.add(root)) continue
            val members = groups[root] ?: listOf(idx)
            if (members.size == 1) {
                result.add(anime)
                continue
            }
            val cards = members.map { all[it] }
            // Refuse to fuse two different DDA anime — keep them adjacent.
            val ddaIds = cards.mapNotNull { it.id.takeIf { id -> id > 0 } }.distinct()
            if (ddaIds.size > 1) {
                result.addAll(cards)
                continue
            }
            result.add(fuse(cards))
        }
        return result
    }

    /**
     * Fuse one duplicate group into a single card. The primary (richest source)
     * supplies identity; the rest contribute whichever source links it lacks.
     */
    private fun fuse(cards: List<Anime>): Anime {
        // Richest first: a card carrying more sites beats a lone twin, and a
        // DDA-backed card (positive id) carries the poster/synopsis/episodes.
        // Both cross-site sources count: a fused "ADH+TW" is better than a
        // lone TW-only one.
        val primary = cards.minByOrNull { a ->
            when {
                a.adhPostId != null && a.id > 0 && a.twPostId != null -> 0  // ALL
                a.adhPostId != null && a.id > 0 -> 1   // merged with DDA
                a.id > 0 -> 2                          // DDA only
                a.adhPostId != null && a.twPostId != null -> 3  // ADH+TW
                a.adhPostId != null -> 4               // ADH-only
                else -> 7                              // TW-only
            }
        } ?: cards.first()
        val others = cards.filter { it !== primary }

        val adhSource = cards.firstOrNull { it.adhPostId != null }
        val twSource = cards.firstOrNull { it.twPostId != null }
        val fused = primary.copy(
            // ADH titles are English and carry the season — the best label we
            // have, so it outranks whatever the surviving card was called.
            title = adhSource?.title ?: primary.title,
            synopsis = primary.synopsis.ifBlank { others.firstOrNull { it.synopsis.isNotBlank() }?.synopsis.orEmpty() },
            posterUrl = primary.posterUrl.ifBlank { others.firstOrNull { it.posterUrl.isNotBlank() }?.posterUrl.orEmpty() },
            adhPostId = primary.adhPostId ?: adhSource?.adhPostId,
            adhEpisodesUrl = primary.adhEpisodesUrl ?: adhSource?.adhEpisodesUrl,
            twPostId = primary.twPostId ?: twSource?.twPostId,
            twEpisodesUrl = primary.twEpisodesUrl ?: twSource?.twEpisodesUrl,
            // Recency/first-release across every copy.
            updatedAt = cards.maxOf { it.updatedAt },
            latestEpisodeAt = cards.maxOf { it.latestEpisodeAt },
            publishedAt = cards.mapNotNull { it.publishedAt.ifBlank { null } }.minOrNull()
                ?: primary.publishedAt,
            // Upcoming only if EVERY copy is — one site having episodes is enough.
            upcoming = cards.all { it.upcoming },
        )
        // Re-point the source maps at the surviving id, otherwise episodes()
        // looks up the absorbed card's id and finds nothing.
        for (c in others) {
            adhByAnimeId[c.id]?.let { adhByAnimeId.putIfAbsent(fused.id, it) }
            twByAnimeId[c.id]?.let { twByAnimeId.putIfAbsent(fused.id, it) }
        }
        return fused
    }

    /**
     * Search across both sites, ranked by how well each result's TITLE
     * matches the query.
     *
     * ACCURACY — WordPress' `search` parameter matches the post BODY as well as
     * the title, and results come back in recency order, so a plain merge puts
     * shows whose synopsis merely mentions the word ahead of the show being
     * looked for. Results are therefore partitioned on their OWN titles after
     * the merge ([rankSearch]): exact > starts-with > contains > word-order >
     * one-typo. A content-only hit is hidden only when some real title match
     * exists, so recall is never silently lost. The in-memory catalogs are
     * scanned too: the sites' own search cannot find word-order variants
     * ("slime reincarnated") or typos, and those are exactly what a TV remote's
     * on-screen keyboard produces.
     *
     * SPEED — two things made searches slow: every press re-asked both sites
     * (the screen debounces, but back-navigation and the season switcher
     * re-ran the whole thing), and every merge re-scraped pages it had already
     * seen. Results are cached per normalized query for [SEARCH_TTL_MS] on a
     * small LRU, and the merge runs the feed lane ([Network.feed]), which
     * parks at InteractionGate whenever a click needs the network.
     */
    suspend fun search(query: String): List<Anime> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val qNorm = SearchMatch.normalize(query)
        if (qNorm.isEmpty()) return@withContext emptyList()
        searchCache[qNorm].fresh(SEARCH_TTL_MS)?.let { return@withContext it }
        coroutineScope {
            // ADH first-class: WP search + a local scan of the cached catalog.
            val adhDeferred = async { runCatching { adh.search(query) }.getOrDefault(emptyList()) }
            val twDeferred = async { runCatching { tw.search(query) }.getOrDefault(emptyList()) }
            val qTokens = SearchMatch.tokens(query)
            val scannable = qNorm.length >= SearchMatch.MIN_QUERY_LENGTH
            // STRICT title scan of the in-memory catalogs: no network once they
            // are warm, and the part that still works when a site's own search
            // is down, rate-limited, or has filled its 20 result slots with
            // content matches. The typo pass deliberately lives further down.
            fun strictHit(title: String): Boolean =
                scannable && SearchMatch.tier(title, qNorm, qTokens) > SearchMatch.TIER_NONE
            var fromAdhCatalog = adhCatalog?.value.orEmpty().filter { strictHit(it.displayTitle) }
            var fromTwCatalog = twCatalog?.value.orEmpty().filter { strictHit(it.displayTitle) }

            val adhSearch = adhDeferred.await()
            val twSearch = twDeferred.await()

            // TYPO PASS — only when NOTHING matched a title strictly. An answer
            // that already exists must never pay for a whole-catalog scan on
            // every key press: this box has few cores and little RAM. A dead end
            // is the one case where the scan is worth its cost, because the
            // viewer is looking at "No results".
            val anyStrict = fromAdhCatalog.isNotEmpty() || fromTwCatalog.isNotEmpty() ||
                adhSearch.any {
                    SearchMatch.tier(it.displayTitle, qNorm, qTokens) > SearchMatch.TIER_NONE
                } ||
                twSearch.any { SearchMatch.tier(it.displayTitle, qNorm, qTokens) > SearchMatch.TIER_NONE }
            if (!anyStrict && qNorm.length >= SearchMatch.FUZZY_MIN_LENGTH) {
                fun typoHit(title: String): Boolean =
                    SearchMatch.fuzzyTier(title, qTokens) > SearchMatch.TIER_NONE
                fromAdhCatalog = adhCatalog?.value.orEmpty().filter { typoHit(it.displayTitle) }
                fromTwCatalog = twCatalog?.value.orEmpty().filter { typoHit(it.displayTitle) }
            }

            val adhResults = (adhSearch + fromAdhCatalog).distinctBy { it.postId }
            val twResults = (twSearch + fromTwCatalog).distinctBy { it.postId }
            // Feed lane: a search is a critical path too, and the background
            // slug sweep finishes whatever this small budget skips.
            val merged = mergeAdhFirst(adhResults, Network.feed)
            // Collapse cross-site twins here too — a search for one show used to
            // return it two or three times, once per site. Different seasons
            // have different title keys, so the season switcher still sees them
            // all as separate entries. Upcoming placeholders stay hidden here
            // as well.
            val ranked = rankSearch(
                collapseDuplicates(attachKnownSources(mergeTw(merged, twResults)))
                    .let { pruneEmpty(it) },
                query,
            )
            // Never cache an EMPTY answer: a site hiccup would then read as "no
            // such anime" for the whole TTL.
            if (ranked.isNotEmpty()) searchCache[qNorm] = Cached(System.currentTimeMillis(), ranked)
            ranked
        }
    }

    /**
     * Search, SPLIT BY SOURCE so the UI can list the two sites separately.
     *
     * Costs nothing extra: [search] already merges and ranks (and caches), and
     * this only partitions that answer on the source links every fused card
     * carries. A title on both sites therefore appears in both groups.
     */
    suspend fun searchSplit(query: String): SearchResults {
        val ranked = search(query)
        return SearchResults(
            adh = ranked.filter { it.adhPostId != null },
            tw = ranked.filter { it.twPostId != null },
        )
    }

    /**
     * Order search hits by how well their title matches, then by recency.
     *
     * WordPress matches the search term against the post body, which is why a
     * query for one show also returned unrelated posts whose synopsis happens to
     * contain the word — in recency order, so they could sit above the show
     * itself. Tiering after the merge fixes the ORDER without narrowing what the
     * sites were asked for: content-only hits are hidden only when at least one
     * real title hit exists, and returned (recency-ordered, as before) when none
     * does. The search box must never answer "nothing" because the one show the
     * user wanted was titled differently from its own description.
     */
    private fun rankSearch(list: List<Anime>, query: String): List<Anime> {
        if (list.size < 2) return list
        val qNorm = SearchMatch.normalize(query)
        if (qNorm.isEmpty()) return list
        val qTokens = SearchMatch.tokens(query)
        val tiers = IntArray(list.size) { SearchMatch.tier(list[it].title, qNorm, qTokens) }
        // Typo pass ONLY when no title matched strictly: it exists to turn a
        // dead-end search into a result, so a key press that already had a real
        // answer never pays for it.
        if (tiers.none { it > SearchMatch.TIER_NONE } && qNorm.length >= SearchMatch.FUZZY_MIN_LENGTH) {
            for (i in tiers.indices) tiers[i] = SearchMatch.fuzzyTier(list[i].title, qTokens)
        }
        val titled = tiers.any { it > SearchMatch.TIER_NONE }
        val keep = if (titled) tiers.indices.filter { tiers[it] > SearchMatch.TIER_NONE } else tiers.indices.toList()
        return keep.sortedWith(
            compareByDescending<Int> { tiers[it] }
                .thenByDescending { maxOf(list[it].latestEpisodeAt, list[it].updatedAt, list[it].publishedAt) },
        ).map { list[it] }
    }

    /**
     * All seasons of one show, season-ascending, for the detail screen's
     * season switcher. Both sites are searched by the English base name; the
     * merge machinery pulls in cross-site identities (an ADH-only old season
     * still shows up, as does a DDA season ADH never uploaded). Only entries
     * whose base name matches exactly survive — "Slime" must not drag in
     * "I've Been Killing Slimes for 300 Years".
     */
    suspend fun seasons(anime: Anime): List<Anime> = withContext(Dispatchers.IO) {
        seasonsCache[anime.id].fresh(ANIME_TTL_MS)?.let { return@withContext it }
        val (base, _) = Titles.baseAndSeason(anime.title)
        val baseKey = base.lowercase().filter { it.isLetterOrDigit() }
        if (baseKey.isBlank()) return@withContext listOf(anime)
        val results = try {
            search(Titles.searchQuery(base))
        } catch (e: Exception) {
            emptyList()
        }
        val sameShow = results.filter {
            Titles.baseAndSeason(it.title).first.lowercase().filter(Char::isLetterOrDigit) == baseKey
        }
        (sameShow + anime)
            .distinctBy { it.id }
            // The same show can appear twice per season: the DDA card and an
            // ADH-only twin the merge hasn't collapsed yet (romaji vs English
            // title). One entry per (adhPostId) and one per season number —
            // prefer the merged/DDA card (positive id) over the ADH-only one.
            .sortedByDescending { if (it.id == anime.id) 2 else if (it.id > 0) 1 else 0 }
            .distinctBy { it.adhPostId ?: it.id }
            .distinctBy { Titles.baseAndSeason(it.title).second }
            .sortedBy { Titles.baseAndSeason(it.title).second }
            .also { seasonsCache[anime.id] = Cached(System.currentTimeMillis(), it) }
    }

    suspend fun anime(id: Int): Anime = withContext(Dispatchers.IO) {
        animeCache[id].fresh(ANIME_TTL_MS)?.let { return@withContext it }
        // Click-time: the user is staring at a spinner. Background sweeps park
        // at the gate until this returns.
        InteractionGate.priority { animeUncached(id) }
    }

    private suspend fun animeUncached(id: Int): Anime = withContext(Dispatchers.IO) {
        // TW-only anime (id <= -TW_ID_OFFSET) live entirely on ToonWorld4All.
        if (id <= -TW_ID_OFFSET) {
            val twPostId = -id - TW_ID_OFFSET
            val info = twByAnimeId[id] ?: tw.post(twPostId)?.also { twByAnimeId[id] = it }
                ?: throw java.io.IOException("ToonWorld4All post $twPostId not found")
            return@withContext Anime(
                id = id,
                slug = info.slug,
                title = info.displayTitle,
                synopsis = info.synopsis,
                posterUrl = info.posterUrl,
                link = info.link,
                publishedAt = info.date,
                updatedAt = info.modified,
                twPostId = info.postId,
                twEpisodesUrl = info.episodesUrl,
            ).also { animeCache[id] = Cached(System.currentTimeMillis(), it) }
        }
        // ADH-only anime (every other negative id) live on AnimeDubHindi.
        if (id < 0) {
            val info = adhByAnimeId[id] ?: adh.post(-id)?.also { adhByAnimeId[id] = it }
                ?: throw java.io.IOException("ADH post ${-id} not found")
            return@withContext Anime(
                id = id,
                slug = info.slug,
                title = info.displayTitle,
                synopsis = info.synopsis,
                posterUrl = info.posterUrl,
                link = info.link,
                publishedAt = info.date,
                updatedAt = info.modified,
                adhPostId = info.postId,
                adhEpisodesUrl = info.episodesUrl,
            ).also { animeCache[id] = Cached(System.currentTimeMillis(), it) }
        }
        // NOTHING LEFT TO LOAD. A positive id was a DesiDubAnime post id, and
        // that site answers every request with Cloudflare's challenge, so there
        // is no catalogue to read. Cached feeds from older builds can still
        // carry such ids, so this is a normal miss, not an impossible state.
        throw java.io.IOException("Anime $id is no longer available")
    }

    /**
     * Find the ToonWorld4All post for an anime the feed merge didn't cover.
     * Same pattern as findAdhFor: title-key match from the catalog, then search.
     */
    private suspend fun findTwFor(a: Anime): TwInfo? = withContext(Dispatchers.IO) {
        val myKeys = Titles.keys(a.title)
        val myTokens = Titles.baseTokens(a.title)
        val mySeason = Titles.baseAndSeason(Titles.clean(a.title)).second
        fun matches(post: TwInfo): Boolean {
            if (Titles.keys(post.displayTitle).any { it in myKeys }) return true
            if (Titles.baseAndSeason(Titles.clean(post.displayTitle)).second != mySeason) return false
            return Titles.sameShow(myTokens, Titles.baseTokens(post.displayTitle))
        }
        twCatalog?.value.orEmpty().firstOrNull(::matches)?.let { return@withContext it }
        val (englishBase, _) = Titles.baseAndSeason(a.title)
        runCatching { tw.search(Titles.searchQuery(englishBase)) }
            .getOrDefault(emptyList())
            .firstOrNull(::matches)
    }

    /**
     * Find the AnimeDubHindi post for a card the feed built without one (a
     * ToonWorld4All-only card).
     *
     * The catalog runs FIRST and the site's own search second: ADH's WP search
     * matches the post BODY, so a title that does not appear verbatim in a
     * synopsis comes back empty even when the post sits in the catalog. Both
     * paths are confirmed by title keys / tokens / season, so a content-only
     * search hit cannot attach the wrong show.
     */
    private suspend fun findAdhFor(a: Anime): AdhInfo? = withContext(Dispatchers.IO) {
        val catalog = adhCatalog?.value ?: runCatching { adhPostsForMerge() }.getOrDefault(emptyList())
        val (englishBase, season) = Titles.baseAndSeason(a.title)
        val myKeys = Titles.keys(a.title)
        val myTokens = Titles.baseTokens(a.title)

        fun matches(post: AdhInfo): Boolean {
            if (Titles.keys(post.displayTitle).any { it in myKeys }) return true
            if (Titles.baseAndSeason(Titles.clean(post.displayTitle)).second != season) return false
            return Titles.sameShow(myTokens, Titles.baseTokens(post.displayTitle))
        }

        catalog.firstOrNull(::matches)?.let { return@withContext it }
        runCatching { adh.search(Titles.searchQuery(englishBase)) }
            .getOrDefault(emptyList())
            .firstOrNull(::matches)
    }

    /**
     * All episodes for an anime, ascending, merged across both sites:
     * DDA episodes get hub quality links attached by number; episodes that only
     * exist on ADH yet are appended with a blank watchUrl (hub servers only).
     */
    /**
     * [onPartial] is called with an EPISODE LIST THAT IS ALREADY COMPLETE FOR
     * THE PRIMARY SOURCE as soon as AnimeDubHindi's page parses, before the
     * slow lanes are awaited. The detail screen paints from it instead of
     * holding a spinner for the whole fan-out (see [episodesUncached]). The
     * final list — every source merged — is still what this returns, so
     * callers that only care about the result (the player) pass nothing.
     */
    suspend fun episodes(
        animeId: Int,
        onPartial: (List<Episode>) -> Unit = {},
    ): List<Episode> = withContext(Dispatchers.IO) {
        episodesCache[animeId].fresh(EPISODES_TTL_MS)?.let { return@withContext it }
        // Click-time (detail open / Continue Watching -> player): holds the gate
        // so the sweeps stop competing for connections while this resolves.
        InteractionGate.priority { episodesUncached(animeId, onPartial) }
    }

    private suspend fun episodesUncached(
        animeId: Int,
        onPartial: (List<Episode>) -> Unit = {},
    ): List<Episode> = withContext(Dispatchers.IO) {
        coroutineScope {
            // TW-only anime (id <= -TW_ID_OFFSET): fetch from ToonWorld4All only.
            if (animeId <= -TW_ID_OFFSET) {
                val twPostId = -animeId - TW_ID_OFFSET
                val twInfo = twByAnimeId[animeId] ?: tw.post(twPostId)?.also { twByAnimeId[animeId] = it }
                val eps = twInfo?.let { info -> twEpisodePages(info) } ?: emptyList()
                return@coroutineScope eps.map { h ->
                    Episode(
                        id = -(animeId.hashCode() * 1000 + h.number),
                        number = "Episode ${h.number}",
                        numberInt = h.number,
                        title = "",
                        thumbnail = "",
                        hubLinks = h.links.filter { it.hoster in STREAMABLE_HOSTERS },
                    )
                }.filter { it.hubLinks.isNotEmpty() }.sortedBy { it.numberInt }.also {
                    if (it.isNotEmpty()) episodesCache[animeId] = Cached(System.currentTimeMillis(), it)
                }
            }

            // ADH-only anime may need their post re-fetched (e.g. Continue
            // Watching straight after process death, before any feed load).
            // DDA anime missing their ADH match (older ADH post outside the
            // feed window) get the on-demand search via anime() -> findAdhFor.
            var adhInfo = adhByAnimeId[animeId]
                ?: if (animeId < 0) {
                    adh.post(-animeId)?.also { adhByAnimeId[animeId] = it }
                } else {
                    runCatching { anime(animeId) }.getOrNull()
                    adhByAnimeId[animeId]
                }

            // No ADH match known yet? Search RIGHT NOW on detail open — even
            // when DDA has episodes. (Old bug: the fallback only ran when DDA
            // was empty, so romaji-titled anime with DDA episodes — Tsukimichi
            // S2 — never got their hub servers until the background sweep
            // finished.) findAdhFor is cheap after the first time: learned
            // slugs persist and adhlinks pages are cached.
            //
            // MUST run BEFORE the ToonWorld lookup below: after a cold process
            // death those maps start empty, and anime() (called here on a miss)
            // is what repopulates them via findAdhFor / findTwFor. Reading them
            // first left TW null even though the warm-up had just filled its
            // map — merged anime then opened with ADH servers only.
            if (adhInfo == null && animeId > 0) {
                val a = animeCache[animeId]?.value ?: runCatching { anime(animeId) }.getOrNull()
                if (a != null) {
                    adhInfo = findAdhFor(a)?.also {
                        adhByAnimeId[animeId] = it
                        animeCache.remove(animeId) // next anime() rebuilds with the link
                        invalidateFeed()           // and the card gets its ADH badge
                    }
                }
            }

            // ---- ANIMEDUBHINDI FIRST, ON ITS OWN ----
            // This is the only source that answers plain HTTP, and it is the
            // one every card is built from, so its page is fetched and parsed
            // by itself and handed straight to [onPartial]. Everything below
            // (one T4A page per episode) can take seconds to tens of seconds;
            // making the episode grid wait for it is what "the detail page
            // takes too long" was. Awaiting ADH here instead of inside an
            // async also means the first paint is not queued behind the
            // on-demand TW search further down.
            val adhPage = adhInfo?.let { info -> adhEpisodePage(info.episodesUrl) }
            val hub = adhPage?.episodes.orEmpty()
                .filter { it.number in 1..MAX_HUB_EPISODE_NUMBER }
                .map { ep ->
                    HubEpisode(
                        number = ep.number,
                        links = ep.links.filter { it.hoster in STREAMABLE_HOSTERS },
                    )
                }.filter { it.links.isNotEmpty() }

            /**
             * Merge every source's links per episode number: the first list
             * wins, later sources only add links this episode does not already
             * have. The key INCLUDES the source (see [linkKey]) — both sites
             * serve HubCloud 720p and both files are real.
             */
            fun mergeEpisodes(vararg lists: List<HubEpisode>): List<Episode> {
                val byNumber = HashMap<Int, List<HubLink>>()
                for (list in lists) {
                    for (h in list) {
                        val existing = byNumber[h.number]
                        byNumber[h.number] = if (existing == null) {
                            h.links
                        } else {
                            val existingKeys = existing.map { linkKey(it) }.toSet()
                            existing + h.links.filter { linkKey(it) !in existingKeys }
                        }
                    }
                }
                return byNumber.entries.sortedBy { it.key }.map { (num, links) ->
                    Episode(
                        id = -(animeId.hashCode() * 1000 + num),
                        number = "Episode $num",
                        numberInt = num,
                        title = "",
                        thumbnail = "",
                        hubLinks = links,
                    )
                }
            }

            // Paint what ADH proved, NOW.
            if (hub.isNotEmpty()) onPartial(mergeEpisodes(hub))

            // ToonWorld4All — same treatment. T4A now serves ONE PAGE PER
            // EPISODE, so every page of the post is fetched, not just the first.
            var twInfo = twByAnimeId[animeId]
            if (twInfo == null) {
                val a = animeCache[animeId]?.value ?: runCatching { anime(animeId) }.getOrNull()
                if (a != null) {
                    twInfo = findTwFor(a)?.also {
                        twByAnimeId[animeId] = it
                        invalidateFeed()
                    }
                }
            }
            var twHubDeferred: kotlinx.coroutines.Deferred<List<TwEpisode>>? =
                twInfo?.let { info -> async { twEpisodePages(info) } }

            // ToonWorld4All gets the same on-demand treatment.
            // (Moved ABOVE the awaits — see the ADH block comment.)

            val twHub = twHubDeferred?.await().orEmpty()
                .filter { it.number in 1..MAX_HUB_EPISODE_NUMBER }
                .map { tw ->
                    HubEpisode(
                        number = tw.number,
                        links = tw.links.filter { it.hoster in STREAMABLE_HOSTERS },
                    )
                }.filter { it.links.isNotEmpty() }

            // Debug: Log what was collected
            adhInfo?.let { recordProbe("adh:${it.postId}", hub.size, adhPage?.ok == true) }
            // TW is one page per episode; the merged list cannot say whether a
            // short list came from a parse failure, so its proof comes from the
            // background verifier ([twProbe]) alone.

            if (hub.isNotEmpty()) {
                me.desidubanime.tv.data.DebugLog.log("episodes", "ADH: ${hub.size} episodes (${hub.map { it.number }.joinToString(",")})")
            }
            if (twHub.isNotEmpty()) {
                me.desidubanime.tv.data.DebugLog.log("episodes", "TW: ${twHub.size} episodes (${twHub.map { it.number }.joinToString(",")})")
            }

            // EVERY source's links for a number become that episode's
            // servers: AnimeDubHindi first (its parse order), then
            // ToonWorld4All. A number only T4A carries is still a real
            // episode — its rows are marked "· unlock" in the menu, never hidden.
            // (The dedup key includes the source — see [mergeEpisodes]/[linkKey].)
            val merged = mergeEpisodes(hub, twHub)
            merged.also {
                // NEVER cache an empty list — a transient miss on a fresh
                // upload would otherwise stick as "0 episodes" for the TTL.
                if (it.isNotEmpty()) episodesCache[animeId] = Cached(System.currentTimeMillis(), it)
            }
        }
    }

    /**
     * Parse an adhlinks page with cache. The slug sweep passes [Network.bulk]
     * so its thousands of pages never queue ahead of click-time requests on
     * the fast client; results are still cached for the fast path to reuse.
     */
    private fun adhEpisodePage(url: String, client: OkHttpClient = Network.client): AdhEpisodePage {
        adhPageCache[url].fresh(EPISODES_TTL_MS)?.let { return it }
        val page = adh.episodePage(url, client)
        // Cache only parsed pages; a Cloudflare hiccup shouldn't stick as
        // "no hub links" until the TTL runs out.
        if (page.episodes.isNotEmpty()) {
            adhPageCache[url] = Cached(System.currentTimeMillis(), page)
        }
        return page
    }

    /** ToonWorld4All episode page cache — same pattern. */

    private fun twEpisodePage(url: String, client: OkHttpClient = Network.client): TwEpisodePage {
        twPageCache[url].fresh(EPISODES_TTL_MS)?.let { return it }
        val page = tw.episodePage(url, client)
        if (page.episodes.isNotEmpty()) {
            twPageCache[url] = Cached(System.currentTimeMillis(), page)
        }
        return page
    }

    /**
     * EVERY episode of a T4A post. T4A moved to one PAGE PER EPISODE
     * ("/episode/<slug>-<s>x<n>"), each carrying its own __PROPS__ JSON with
     * that episode's quality/hoster links — fetching only [TwInfo.episodesUrl]
     * (the first URL) is why T4A-sourced shows rendered 0 or 1 episodes.
     * Pages run in small parallel batches on the click-time client; results
     * land in the per-URL cache above, so a revisit costs nothing.
     */
    private suspend fun twEpisodePages(info: TwInfo): List<TwEpisode> = coroutineScope {
        val urls = info.episodeUrls.values.filter { it.isNotBlank() }.distinct()
            .ifEmpty {
                info.episodesUrl.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
            }
        if (urls.isEmpty()) return@coroutineScope emptyList()
        val sem = kotlinx.coroutines.sync.Semaphore(FEED_LOOKUP_PARALLELISM)
        urls.map { u ->
            async {
                sem.withPermit {
                    // Best-effort per page: one dead/404 episode page must not
                    // blank out the whole season.
                    runCatching { twEpisodePage(u) }.getOrNull()?.episodes.orEmpty()
                }
            }
        }.awaitAll()
            .flatten()
            .filter { it.links.isNotEmpty() && it.number in 1..MAX_HUB_EPISODE_NUMBER }
            .sortedBy { it.number }
    }

    // ---- TW4A standalone page + QR unlock ----

    /**
     * Every anime that exists on ToonWorld4All, newest-updated first —
     * data for the dedicated TW4A grid page. Cards carry negative
     * -(postId+TW_ID_OFFSET) ids, so detail/episodes flow through the
     * existing TW-only paths (pure TW episodes + TW servers).
     */
    suspend fun twOnlyAnime(): List<Anime> = withContext(Dispatchers.IO) {
        val posts = twCatalog?.value
            ?: runCatching { tw.latestPosts(perPage = 100, client = Network.bulk) }.getOrDefault(emptyList())
        posts.sortedByDescending { it.modified }
            .map { info ->
                Anime(
                    id = -(info.postId + TW_ID_OFFSET),
                    slug = info.slug,
                    title = info.displayTitle,
                    synopsis = info.synopsis,
                    posterUrl = info.posterUrl,
                    link = info.link,
                    publishedAt = info.date,
                    updatedAt = info.modified,
                    twPostId = info.postId,
                    twEpisodesUrl = info.episodesUrl,
                )
            }
    }

    // ---- mappers ----

    /** Strip HTML tags/entities that WordPress rendered fields carry. */
    private fun clean(html: String): String =
        Parser.unescapeEntities(html.replace(Regex("<[^>]*>"), " "), false)
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * When this anime's newest episode landed.
     *
     * ADH: the adhlinks stamp of this anime's episode page ([adhEpisodeStamps]),
     * which moves on every episode upload. ADH's OWN post stamp is only a
     * fallback — it does not move when episodes are added (measured 2026-12-14:
     * Classroom S4 posted and last modified 2026-12-01, episodes up to 12-12).
     *
     * T4A: its post `modified`, which does move on every episode upload. T4A
     * stamps order only the cards ADH does not carry at all.
     */
    private fun recencyStamp(a: Anime): String {
        val adh = a.adhPostId?.let { adhByAnimeId[a.id] }
        if (adh != null) {
            val real = adhEpisodeStamps[episodePageSlug(adh.episodesUrl)].orEmpty()
            if (real.isNotBlank()) return real
            return adh.modified
        }
        val twMod = a.twPostId?.let { twByAnimeId[a.id]?.modified }.orEmpty()
        return maxOf(a.updatedAt, twMod)
    }

    /**
     * Release date — when the anime FIRST went up (first episode added).
     *
     * ADH: the EARLIEST of the ADH post date and the adhlinks episode page's
     * creation date ([adhEpisodeFirst]). The post date alone is not the first
     * upload: measured live 2026-12-23, post 3940 (The Detective Is Already
     * Dead S2) is dated 12-23 18:06 while its episode page was created 10-28 —
     * ADH dates the post on the day the last episode lands, which put a
     * finished 12-episode season at the front of New Releases.
     *
     * Otherwise T4A's post date (earliest of it and the fallback stamp).
     * A later episode never moves this stamp.
     */
    private fun releaseStamp(a: Anime): String {
        val adh = a.adhPostId?.let { adhByAnimeId[a.id] }
        if (adh != null) {
            val first = adhEpisodeFirst[episodePageSlug(adh.episodesUrl)].orEmpty()
            val stamp = me.desidubanime.tv.util.HomeRows.earliest(adh.date, first)
            if (stamp.isNotBlank()) return stamp
        }
        val twDate = a.twPostId?.let { twByAnimeId[a.id]?.date }.orEmpty()
        return me.desidubanime.tv.util.HomeRows.earliest(a.publishedAt, twDate).ifBlank { a.publishedAt }
    }

    private companion object {
        /**
         * "All Anime" — the ADH-only recency in the shape this grid always had
         * (most recently updated OR newly released), with a total order.
         */
        private val ALL_ORDER: Comparator<Anime> =
            compareByDescending<Anime> { maxOf(it.latestEpisodeAt, it.publishedAt) }
                .thenBy { it.id }

        const val NEW_RELEASES_COUNT = 12
        /** T4A first-episode page reads per home build: 6 batches of 4. */
        const val TW_FIRST_FETCHES = 24
        const val TW_FIRST_BATCH = 4
        const val PAGE_SIZE = 30                   // sidebar catalog cards per page
        const val LIBRARY_PAGE_CACHE_ENTRIES = 6    // recently opened pages kept in memory
        const val NEW_EPISODES_COUNT = 20
        const val FEED_TTL_MS = 60_000L            // home refreshes at most once a minute
        /** How long a probe's latest-100 window is reused by the rebuild it triggered. */
        const val MERGE_WINDOW_TTL_MS = 20_000L
        const val ADH_CATALOG_TTL_MS = 10 * 60_000L // full ADH catalog (~6 requests) refetch
        const val ANIME_TTL_MS = 10 * 60_000L      // detail info rarely changes
        /** Search answers kept per normalized query; back-nav and seasons() reuse them. */
        const val SEARCH_TTL_MS = 3 * 60_000L
        const val SEARCH_CACHE_ENTRIES = 12
        /** How long a page's episode count is trusted before it is re-read. */
        const val PROBE_TTL_MS = 12 * 60 * 60_000L
        /** Marker stored with a PROVEN empty page (never a failed fetch). */
        const val ZERO_STRIKES = 2
        /** Pages verified per feed build (the newest cards only). */
        const val VERIFY_CARDS_PER_BUILD = 6
        /** ...of which this many are in flight at once. */
        const val VERIFY_CONCURRENCY = 2
        const val EPISODES_TTL_MS = 2 * 60_000L    // new episodes should show up quickly
        const val FEED_LOOKUP_PARALLELISM = 4      // ...of which this many run at once (scrapers use sync execute(), which Dispatcher doesn't throttle)
        /** Settle window before a background catalog/sweep result re-merges the feed. */
        const val RE_MERGE_DEBOUNCE_MS = 6_000L
        /** ...and the app must have been idle this long before that merge starts. */
        const val RE_MERGE_QUIET_MS = 1_500L
        /** Gap between the three catalog warm-ups (one Wi-Fi radio, weak SoC). */
        const val CATALOG_STAGGER_MS = 1_500L
        /**
         * Dead time after the first feed before ANY background job may start.
         * Covers the launch burst: poster decodes, the first focus moves and
         * the ON_RESUME refresh. Background work has no deadline; the user's
         * first impression does.
         */
        const val BACKGROUND_SETTLE_MS = 10_000L
        /** Idle window required before a background job may begin. */
        const val QUIET_BEFORE_BACKGROUND_MS = 2_000L
        const val TOKEN_BUCKET_LIMIT = 60          // words shared by more cards than this carry no signal for dedup
        const val TW_ID_OFFSET = 2_000_000         // TW-only ids: -(postId + offset), distinct from ADH-only (-postId)

        /**
         * Sanity cap on hub episode numbers. The scrapers used to mint
         * "episodes" from file sizes ("[Size: 69mb]" -> episode 69), which is
         * how the detail page filled up with grey zombie cards; the parsers
         * are fixed now, but a hard bound here means a future parse slip can
         * never resurrect them.
         */
        const val MAX_HUB_EPISODE_NUMBER = 2999

        /** How long badges wait for ALL source catalogs before releasing anyway. */
        const val SOURCES_BADGE_GRACE_MS = 8_000L
        /**
         * Settle window before a catalogue landing re-merges the feed. Much
         * shorter than [RE_MERGE_DEBOUNCE_MS]: this merge exists to complete the
         * source sets behind the badges, and it should land right after the
         * last catalogue rather than six seconds later.
         */
        const val BADGE_REFIRE_MS = 1_500L
    }
}
