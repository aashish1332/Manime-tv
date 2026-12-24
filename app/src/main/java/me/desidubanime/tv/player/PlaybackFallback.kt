package me.desidubanime.tv.player

/**
 * Chooses the next stream to try when playback fails or keeps stalling.
 *
 * Only another HubCloud quality from the SAME site is eligible: the server
 * menu order is highest resolution first (ADH: 1080p, 720p, 480p), so the next
 * row is a lower-bitrate file from the same hoster. A different source or a
 * ToonWorld4All locked row is never picked here — those have their own flows.
 *
 * Pure Kotlin, so the debug check can exercise it without Android classes.
 */
object PlaybackFallback {

    /** One stream row per HubCloud drive URL within a single episode. */
    fun key(option: PlayOption): String = option.embedUrl

    fun nextSameSource(
        options: List<PlayOption>,
        failed: Set<String>,
        current: PlayOption,
    ): PlayOption? {
        val currentKey = key(current)
        val sameSource = options.filter { opt ->
            opt.isHub &&
                opt.hoster.equals("HubCloud", ignoreCase = true) &&
                opt.sourceLabel == current.sourceLabel
        }
        val start = sameSource.indexOfFirst { key(it) == currentKey }
        if (start < 0) return null
        return sameSource.drop(start + 1).firstOrNull { key(it) !in failed && key(it) != currentKey }
    }
}
