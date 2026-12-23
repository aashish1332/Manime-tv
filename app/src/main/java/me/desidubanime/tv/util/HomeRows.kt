package me.desidubanime.tv.util

/**
 * The two home rows answer TWO DIFFERENT QUESTIONS, so each one is built from
 * its own date. A card may sit in both rows, and that is correct.
 *
 *  NEW RELEASES — "which anime came out recently?" — the FIRST upload: the
 *  date the site published the anime ([releasedAt]). A later episode must
 *  never move a card up or down this row.
 *
 *  NEW EPISODES — "which anime got an episode recently?" — the newest episode
 *  upload ([latestEpisodeAt]), for ANY anime, old or new.
 *
 * A brand-new anime is the one card where both answers meet: its first episode
 * IS its newest episode. It shows in both rows. That is not a duplicate bug —
 * the rows are not two halves of one list.
 *
 * The previous rule tried to keep the rows disjoint and decided each card's
 * row from the gap between its two stamps. That put anime posted on one day and
 * finished on the next into New Episodes (they were new releases) and left the
 * genuinely new uploads only in New Releases (they were new episodes) — the
 * rows read as swapped. One date per question removes the whole class of bug:
 * there is no test, no gap and no exclusion left to get wrong.
 */
object HomeRows {

    /** One page's two rows, already ordered and capped. */
    data class Split<T>(val releases: List<T>, val episodes: List<T>)

    /**
     * Split one page into its two rows — THE production rule.
     *
     * The repository calls this, and so does the live check, so the check can
     * never drift from what the app paints: one function, one answer.
     *
     * New Releases: the [releaseCount] newest by [releasedAt] (the anime's
     * first upload), newest first.
     *
     * New Episodes: the [episodeCount] newest by [latestEpisodeAt] (the newest
     * episode upload), newest first.
     *
     * Stamps are ISO-8601 strings from the same sites, so plain string order is
     * time order. A blank or unreadable stamp sorts last: the card stays in the
     * feed, it just cannot claim to be the newest thing in the row.
     */
    fun <T> split(
        all: List<T>,
        id: (T) -> Int,
        releasedAt: (T) -> String,
        latestEpisodeAt: (T) -> String,
        releaseCount: Int,
        episodeCount: Int,
    ): Split<T> = Split(
        releases = all
            .sortedWith(compareByDescending<T> { sortKey(releasedAt(it)) }.thenBy { id(it) })
            .take(releaseCount),
        episodes = all
            .sortedWith(compareByDescending<T> { sortKey(latestEpisodeAt(it)) }.thenBy { id(it) })
            .take(episodeCount),
    )

    /**
     * The stamp as a sort key, or "" when it is not a WordPress date.
     *
     * Needed because a plain string sort puts junk FIRST: "garbage" is larger
     * than "2026-…", so one bad stamp would jump to the top of New Releases.
     * An empty key sorts below every real date.
     */
    private fun sortKey(stamp: String): String =
        if (stamp.length >= 16 && stamp[4] == '-' && stamp[7] == '-') stamp else ""

    /**
     * The EARLIEST real date among the site's first-upload evidence.
     *
     * Used for the release date: a site may date its post on the day the last
     * episode lands (ADH does — post 3940 was dated 2026-12-23 while its
     * episode page was created 2026-10-28), so the release date is the oldest
     * of the post date and the episode page's creation date. Junk or blank
     * stamps are ignored; all blank gives "".
     */
    fun earliest(vararg stamps: String): String =
        stamps.filter { sortKey(it).isNotEmpty() }.minOrNull().orEmpty()
}
