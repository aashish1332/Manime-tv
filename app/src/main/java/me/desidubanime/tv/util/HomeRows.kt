package me.desidubanime.tv.util

/**
 * The two home rows mean different things, so they must not be the same list.
 *
 * Both sites stamp a post with the date it was CREATED and the date it was last
 * CHANGED. A brand-new post carries both stamps seconds apart — that is a new
 * release. A post that got another episode later carries an update stamp well
 * after its creation date — that is a new episode. Sorting both rows on "the
 * newest stamp" made them the same list in the same order, which is what the
 * viewer saw on both home pages.
 */
object HomeRows {

    /**
     * An update on a LATER day, this long after the post date, counts as a new
     * episode.
     */
    const val NEW_EPISODE_MIN_GAP_MINUTES = 60L

    /**
     * True when a new episode landed AFTER the anime was added: the newest
     * stamp falls on a later calendar day than the post, at least
     * [minGapMinutes] after it.
     *
     * THE DAY IS THE WHOLE POINT. Both sites write a post first and fill in its
     * episode links over the following hours of the SAME day. Measured live on
     * ToonWorld4All (2026-12-12): Ranma S3 posted 22:30 and finished 23:32,
     * Love Unseen 15:30 → 20:37, A Wild Last Boss 19:00 → 23:16, Classroom S4
     * 20:55 → 21:03. Under the old one-hour rule those brand-new anime were
     * called "new episodes", so they vanished from New Releases and filled the
     * top of New Episodes — two rows showing the same new shows, which is what
     * the viewer saw.
     *
     * AnimeDubHindi behaves the same way: Oggy S3-9 (13:31 → 18:18), JoJo S6
     * (13:55 → 21:18) and Frontier Lord (17:21 → 19:30) were all posted and
     * finished on one day, while a real later episode (Blue Box S2, posted
     * 2026-10-04, updated 2026-11-22) sits on a different day.
     *
     * Unreadable stamps keep the card unless the two stamps are identical: a
     * format change can then only put a card back in the row, never empty it.
     */
    fun gotNewEpisode(
        publishedAt: String,
        latestEpisodeAt: String,
        minGapMinutes: Long = NEW_EPISODE_MIN_GAP_MINUTES,
    ): Boolean {
        if (latestEpisodeAt.isBlank()) return false
        if (publishedAt.isBlank()) return true
        // "2026-12-12T22:30:57" -> "2026-12-12". Same day = one upload.
        val addedDay = publishedAt.take(10)
        val updatedDay = latestEpisodeAt.take(10)
        if (addedDay.length == 10 && updatedDay.length == 10 && addedDay == updatedDay) return false
        val added = stampMinutes(publishedAt)
        val updated = stampMinutes(latestEpisodeAt)
        if (added == null || updated == null) return latestEpisodeAt != publishedAt
        return updated - added >= minGapMinutes
    }

    /** Which of the two home rows a card belongs to. */
    enum class Row { RELEASE, EPISODE }

    /**
     * How old an episode upload may be and still count as "new".
     *
     * A site bumps a post for ANY edit, including a re-upload of a pack that
     * went up years ago (measured live on AnimeDubHindi: Villainess Level 99,
     * posted 2024-04-17 and edited 2026-11-11, and Naruto S01-09, edited two
     * years after its post). Without a limit those old packs padded the row to
     * 20 cards, so "New Episodes" showed anime that were not new at all.
     */
    const val NEW_EPISODE_MAX_AGE_DAYS = 30L

    /**
     * True when [stamp] is at most [maxAgeDays] before [nowMinutes] (device
     * minutes since the epoch, the same unit as [stampMinutes]).
     *
     * An unreadable stamp keeps the card: a format change may only add a card
     * to the row, never empty it. A stamp in the future (a site clock ahead of
     * the device) also keeps it.
     */
    fun isRecent(
        stamp: String,
        nowMinutes: Long,
        maxAgeDays: Long = NEW_EPISODE_MAX_AGE_DAYS,
    ): Boolean {
        val at = stampMinutes(stamp) ?: return true
        return nowMinutes - at <= maxAgeDays * 1_440L
    }

    /**
     * The row a card belongs to: ONE card, ONE row.
     *
     * Releases hold the anime whose FIRST upload is the newest fact about them
     * (nothing was added on a later day). Episodes hold the anime that gained
     * an episode after they were added. The rows are disjoint by CONSTRUCTION,
     * so nothing has to be removed afterwards.
     *
     * That removal was the last bug: the two rows used to be "the newest cards
     * by post date" and "the newest cards by update date, minus the first row".
     * On ToonWorld4All a post is created in the afternoon and finished in the
     * evening, so the newest episode uploads (Love Unseen, Devil's Crest, The
     * Exiled Heavy Knight, The Ramparts of Ice, Dragon Ball Super: Beerus, The
     * Laid-Off Mage) were also the newest post dates — they filled the release
     * row and were then dropped from New Episodes, which emptied the TOP of
     * that row instead of its bottom.
     */
    fun rowOf(
        publishedAt: String,
        latestEpisodeAt: String,
        minGapMinutes: Long = NEW_EPISODE_MIN_GAP_MINUTES,
    ): Row = if (gotNewEpisode(publishedAt, latestEpisodeAt, minGapMinutes)) Row.EPISODE else Row.RELEASE

    /** One page's two rows, already ordered and capped. */
    data class Split<T>(val releases: List<T>, val episodes: List<T>)

    /**
     * Split one page into its two rows — THE production rule.
     *
     * The repository calls this, and so does the live check, so the check can
     * never drift from what the app paints: one function, one answer.
     *
     * New Releases: [releaseCount] cards, newest post date first.
     * New Episodes: [episodeCount] cards, newest episode first, only uploads
     * from the last [maxAgeDays] days, never a card the release row shows.
     */
    fun <T> split(
        all: List<T>,
        id: (T) -> Int,
        publishedAt: (T) -> String,
        latestEpisodeAt: (T) -> String,
        nowMinutes: Long,
        releaseCount: Int,
        episodeCount: Int,
        maxAgeDays: Long = NEW_EPISODE_MAX_AGE_DAYS,
    ): Split<T> {
        val releases = all
            .filter { rowOf(publishedAt(it), latestEpisodeAt(it)) == Row.RELEASE }
            .sortedWith(
                compareByDescending<T> { publishedAt(it) }
                    .thenByDescending { latestEpisodeAt(it) }
                    .thenBy { id(it) },
            )
            .take(releaseCount)
        val episodes = episodesWithoutReleases(
            all.filter { rowOf(publishedAt(it), latestEpisodeAt(it)) == Row.EPISODE }
                .filter { isRecent(latestEpisodeAt(it), nowMinutes, maxAgeDays) }
                .sortedWith(
                    compareByDescending<T> { latestEpisodeAt(it) }
                        .thenByDescending { publishedAt(it) }
                        .thenBy { id(it) },
                ),
            releases,
            id = id,
        ).take(episodeCount)
        return Split(releases = releases, episodes = episodes)
    }

    /**
     * Drop from [episodes] every card that [releases] already shows.
     *
     * Kept as a guard: [rowOf] already keeps the rows apart, and this makes sure
     * a future change to the rule cannot put one card in both rows.
     *
     * The rows answer two different questions: New Releases asks "which anime
     * is new?" (its FIRST episode, the post date) and New Episodes asks "which
     * anime got another episode?" (a later update). A card that is new AND got
     * a second episode the same day answered both, so it filled both rows and
     * the two rows read as one list. It stays in the release row: being new is
     * the newer fact, and the episode row is for shows that were already there.
     */
    fun <T> episodesWithoutReleases(
        episodes: List<T>,
        releases: List<T>,
        id: (T) -> Int,
    ): List<T> {
        if (episodes.isEmpty() || releases.isEmpty()) return episodes
        val shown = HashSet<Int>(releases.size * 2)
        for (r in releases) shown.add(id(r))
        return episodes.filter { id(it) !in shown }
    }

    /**
     * Minutes since 1970-01-01T00:00 for a WordPress stamp
     * ("2026-12-09T17:53:06", no zone), or null when it does not parse.
     *
     * Hand-rolled on purpose: java.time needs API 26 and this app runs on
     * API 21. Any trailing zone or fraction is ignored — both sites write the
     * same shape, and the comparison only needs the two stamps to agree.
     */
    fun stampMinutes(s: String): Long? {
        if (s.length < 16) return null
        val year = s.substring(0, 4).toIntOrNull() ?: return null
        val month = s.substring(5, 7).toIntOrNull() ?: return null
        val day = s.substring(8, 10).toIntOrNull() ?: return null
        val hour = s.substring(11, 13).toIntOrNull() ?: return null
        val minute = s.substring(14, 16).toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null
        // Days since the epoch (Howard Hinnant's days_from_civil).
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yearOfEra = y - era * 400
        val dayOfYear = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        val days = era.toLong() * 146_097L + dayOfEra - 719_468L
        return days * 1_440L + hour * 60L + minute
    }
}
