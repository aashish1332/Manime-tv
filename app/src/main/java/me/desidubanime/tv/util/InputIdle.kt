package me.desidubanime.tv.util

import android.os.SystemClock

/**
 * When the remote was last pressed.
 *
 * Animations that are not the viewer's business stand down while they are
 * navigating. Home's banner crossfade is the one that matters: it is a
 * full-width fade of two image layers, and every 6 s it used to fire whether or
 * not someone was pressing D-pad — landing in the middle of a focus animation
 * is exactly how a frame gets dropped. Reading one volatile long per tick costs
 * nothing.
 */
object InputIdle {

    @Volatile
    private var lastKeyAt = 0L

    /** Recorded by MainActivity for every key event, down or up. */
    fun noteKey() {
        lastKeyAt = SystemClock.elapsedRealtime()
    }

    /** Milliseconds since the last key press; Long.MAX_VALUE before any. */
    fun idleForMs(): Long {
        val at = lastKeyAt
        return if (at == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - at
    }
}
