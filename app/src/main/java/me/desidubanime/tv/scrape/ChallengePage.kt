package me.desidubanime.tv.scrape

/**
 * Cloudflare-interstitial detection shared by the scrapers.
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
 * Conclusive markers are matched anywhere. The beacon is the one marker that
 * also rides on good pages, so it only counts on a document small enough to
 * BE an interstitial (~5-20 KB; generous ceiling below).
 */
object ChallengePage {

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
