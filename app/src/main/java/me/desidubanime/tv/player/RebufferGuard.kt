package me.desidubanime.tv.player

/**
 * Decides when repeated mid-playback buffering justifies trying a lower
 * quality. Any seek resets the counters and ignores the buffering that follows
 * it, so jumping around the timeline can never lower the quality.
 *
 * Pure Kotlin, so the debug check can exercise it without a device.
 */
class RebufferGuard(
    private val minStallMs: Long = 3_000L,
    private val minStalls: Int = 2,
    private val totalStallMs: Long = 15_000L,
    private val hardStallMs: Long = 30_000L,
) {
    enum class PlayState { IDLE, BUFFERING, READY, ENDED }

    private var started = false
    private var ignoring = false
    private var stallStart = 0L
    private var stalledMs = 0L
    private var stalls = 0
    private var fired = false

    /** A seek happened: drop any open stall and ignore buffering until READY. */
    fun onSeek() {
        stallStart = 0L
        stalledMs = 0L
        stalls = 0
        ignoring = true
    }

    /** Returns true once, when the player should try the next lower quality. */
    fun onState(state: PlayState, nowMs: Long, playWhenReady: Boolean): Boolean {
        if (state == PlayState.ENDED) return false
        if (state == PlayState.READY) {
            ignoring = false
            if (playWhenReady) started = true
        }
        if (ignoring || !started || fired) return false
        if (state == PlayState.BUFFERING) {
            if (stallStart == 0L) stallStart = nowMs
            return false
        }
        if (state == PlayState.IDLE || stallStart == 0L) return false
        val dur = (nowMs - stallStart).coerceAtLeast(0L)
        stallStart = 0L
        if (dur < minStallMs) return false
        stalledMs += dur
        stalls++
        if ((stalls >= minStalls && stalledMs >= totalStallMs) || stalledMs >= hardStallMs) {
            fired = true
            return true
        }
        return false
    }
}
