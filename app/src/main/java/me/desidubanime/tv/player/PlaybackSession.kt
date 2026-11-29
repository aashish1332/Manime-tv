package me.desidubanime.tv.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.desidubanime.tv.data.model.Episode

/**
 * Holds the currently-open playlist so the Player screen can navigate the queue
 * (next / previous episode) without re-passing the whole list through nav args.
 */
object PlaybackSession {
    var animeId: Int = 0
    var animeTitle: String = ""
    var posterUrl: String = ""
    var episodes: List<Episode> = emptyList()
    var startIndex: Int = 0

    /**
     * Label of the last server that actually played (e.g. "CLOUD · SERVER 1").
     * The next episode tries this one first instead of re-racing everything.
     */
    var preferredServerLabel: String? = null

    // ---- track preferences, applied to every new ExoPlayer instance ----
    // Each episode builds a fresh player, so without these the user's picks
    // (Hindi audio, subtitles off, 720p) reset on every "next episode".

    /** Audio language code/label picked in the menu; null = player default. */
    var preferredAudioLang: String? = null

    /** Subtitle language; null = player default, "" = subtitles OFF. */
    var preferredSubLang: String? = null

    /** Video height picked in the menu (720, 1080…); null = auto/highest. */
    var preferredVideoHeight: Int? = null

    /**
     * Playback speed picked in the controls (0.5x…2x); null = 1x.
     * Episodes each build a fresh ExoPlayer, so without this every "next
     * episode" silently dropped back to normal speed mid-binge.
     */
    var preferredSpeed: Float? = null

    /** One-shot: seek here once the next stream opens (Continue Watching). */
    var resumePositionMs: Long = 0

    private val _serversRevision = MutableStateFlow(0)

    /** Bumped whenever [foldExtraServers] added links to the open playlist. */
    val serversRevision: StateFlow<Int> = _serversRevision.asStateFlow()

    /**
     * Fold a later, FULLER episode list into the playlist the player is on.
     *
     * Continue Watching opens on AnimeDubHindi's first answer so the viewer is
     * not held on Home, and the rest of the merge (AnimeDrive, ToonWorld4All)
     * lands while the episode plays. Those servers must reach the episode that
     * is ALREADY on screen, and they do — but only as LINKS: the list keeps its
     * order and its length, so [startIndex] and the player's own index still
     * point at the same episode. Nothing about the playing stream changes.
     *
     * @return the number of servers added (0 = nothing new), or null when the
     * playlist now belongs to a different anime than [forAnimeId].
     */
    fun foldExtraServers(forAnimeId: Int, full: List<Episode>): Int? {
        if (forAnimeId != animeId) return null
        var added = 0
        val folded = episodes.map { ep ->
            val more = full.firstOrNull { it.numberInt == ep.numberInt }?.hubLinks.orEmpty()
            val known = ep.hubLinks.mapTo(HashSet()) { it.driveUrl }
            val fresh = more.filter { it.driveUrl !in known }
            if (fresh.isEmpty()) {
                ep
            } else {
                added += fresh.size
                ep.copy(hubLinks = ep.hubLinks + fresh)
            }
        }
        if (added == 0) return 0
        episodes = folded
        _serversRevision.value += 1
        return added
    }

    fun set(id: Int, title: String, poster: String, eps: List<Episode>, index: Int) {
        animeId = id
        animeTitle = title
        posterUrl = poster
        episodes = eps
        startIndex = index
    }
}
