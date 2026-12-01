package me.desidubanime.tv.data.perf

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import me.desidubanime.tv.data.DebugLog

/**
 * Frame-time watchdog: what the television panel actually received.
 *
 * Every other measurement in this app is wall-clock ("the feed took 900 ms").
 * A D-pad animation is judged in frames, so this records the platform's own
 * [FrameMetrics] for the app window: a frame over 24 ms is one the viewer can
 * see (60 Hz budget is 16.7 ms, 50 Hz is 20 ms), a frame over 100 ms is a
 * freeze. The numbers land in the same in-app log as everything else
 * (Settings → Server log) because a set-top box in a living room has no adb.
 *
 * Deliberately NOT a Choreographer callback: that runs on the UI thread on
 * every frame and would itself keep the app from ever going idle. This is fed
 * from a background [HandlerThread] by the system, so the cost to the frame
 * being measured is nil.
 *
 * A smooth window is quiet (one line a minute, so "no jank lines" can be told
 * apart from "not measuring"); every window that had a slow frame is reported.
 */
object FrameStats {

    private const val WINDOW_MS = 5_000L
    private const val MIN_FRAMES = 5
    private const val JANK_MS = 24L
    private const val CLEAN_HEARTBEAT_MS = 60_000L

    @Volatile
    private var attached = false

    /** Call once, after the window has a decor view (i.e. after setContent). */
    fun attach(window: Window) {
        // FrameMetrics arrived in API 24. Below it the app simply has no
        // frame numbers — nothing else depends on them.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || attached) return
        attached = true
        val thread = HandlerThread("frame-stats").apply { start() }
        val handler = Handler(thread.looper)

        var frames = 0
        var slow = 0
        var worst = 0L
        var total = 0L
        var windowStart = 0L
        var lastLineAt = 0L

        window.addOnFrameMetricsAvailableListener({ _, metrics, _ ->
            val ms = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000L
            if (windowStart == 0L) windowStart = SystemClock.elapsedRealtime()
            frames++
            total += ms
            if (ms > JANK_MS) slow++
            if (ms > worst) worst = ms

            val now = SystemClock.elapsedRealtime()
            val elapsed = now - windowStart
            if (elapsed < WINDOW_MS) return@addOnFrameMetricsAvailableListener
            if (frames < MIN_FRAMES) {
                // Nothing was animating for this whole window; start over so an
                // idle screen cannot produce a nonsense "5 frames in 30 s".
                frames = 0; slow = 0; worst = 0L; total = 0L; windowStart = 0L
                return@addOnFrameMetricsAvailableListener
            }
            if (slow > 0 || now - lastLineAt >= CLEAN_HEARTBEAT_MS) {
                lastLineAt = now
                DebugLog.log(
                    "jank",
                    "${frames} frames in ${elapsed}ms — $slow over ${JANK_MS}ms, " +
                        "worst ${worst}ms, avg ${total / frames}ms",
                )
            }
            frames = 0; slow = 0; worst = 0L; total = 0L; windowStart = 0L
        }, handler)
    }
}
