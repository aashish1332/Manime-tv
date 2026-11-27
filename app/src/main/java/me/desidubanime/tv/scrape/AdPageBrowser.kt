package me.desidubanime.tv.scrape

/**
 * Bridge that lets a page only a BROWSER can open be fetched from the scraper.
 *
 * AnimeDrive publishes every episode's files on `link.animedrive.in`, and that
 * host now sits behind a Cloudflare managed challenge: measured live
 * (2026-11-26) it answers `403` with `cf-mitigated: challenge` for OkHttp,
 * curl and requests alike, on every User-Agent (Android TV, desktop Chrome,
 * Googlebot, bingbot, none), on `/feed/` and on `/wp-json/` too — only
 * `/robots.txt` gets through. A real Chromium clears it in a few seconds, and
 * the page it then serves has the SAME layout the parser already handles
 * (1 `.adc-epname`, 5 `.adc-hoster-lbl`, 11 `.adc-btn`, every link a
 * `link.animedrive.in/dl/<base64>` token that decodes to a GDFlix / send.cm
 * file page).
 *
 * So the fix is not a new host and not a new parser — it is to let the app
 * fetch that one page through the WebView it already has for Cloudflare-gated
 * file hosts. The player installs the fetcher; scrapers call [html].
 */
object AdPageBrowser {

    /** Installed by the player (it owns the WebView + Context). */
    @Volatile
    private var fetcher: (suspend (String) -> String?)? = null

    fun install(block: suspend (String) -> String?) {
        fetcher = block
    }

    /** The page as a browser sees it, or null when no browser is available. */
    suspend fun html(url: String): String? = fetcher?.invoke(url)

    /**
     * True when [body] is a Cloudflare interstitial rather than the page.
     *
     * "challenge-platform" ON ITS OWN PROVES NOTHING. Cloudflare injects an
     * invisible bot-detection beacon into ORDINARY pages —
     * `/cdn-cgi/challenge-platform/scripts/jsd/main.js?ray=…` — and that beacon
     * appeared on every adhlinks episode page (measured live 2026-11-27: a
     * 196 KB page with its real <title>, five "Episode: N" blocks and working
     * hubcloud/gdflix links). Matching the raw word threw those pages away as
     * challenges, so every episode list came back empty with `ok = false`:
     * every card opened with 0 episodes, and because an unknown read is
     * deliberately never recorded as empty, nothing was pruned either.
     *
     * Conclusive markers are matched anywhere. The beacon is the one marker
     * that also rides on good pages, so it only counts on a document small
     * enough to BE an interstitial (~5-20 KB; generous ceiling below).
     */
    fun looksLikeChallenge(body: String): Boolean {
        val h = body.lowercase()
        if ("just a moment" in h ||
            "__cf_chl" in h ||
            "cf-browser-verification" in h ||
            "attention required! | cloudflare" in h ||
            "enable javascript and cookies to continue" in h ||
            (h.contains("performing security verification") && h.contains("cloudflare"))
        ) {
            return true
        }
        return h.length < INTERSTITIAL_MAX_CHARS && "challenge-platform" in h
    }

    /** A real Cloudflare interstitial is a small page; a content page is not. */
    private const val INTERSTITIAL_MAX_CHARS = 30_000
}
