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
 * OPT-IN AND COMPLETELY IDLE WHEN OFF: nothing is registered and no thread
 * exists until Settings → Frame timings is switched on, and switching it back
 * off removes the listener and stops the thread. A diagnostic that costs the
 * box something after the numbers have been read is a bug of its own.
 *
 * ONE WINDOW AT A TIME. The listener is registered on a specific [Window], and
 * a Window belongs to one Activity. An Activity recreated by the system (a
 * locale/theme change, a display change) gets a NEW window, and the listener
 * left on the old one would keep measuring a surface nobody draws to — so
 * [setEnabled] drops the old registration before it takes the new one, and
 * [release] only tears down if the calling Activity still owns it.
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

    private var worker: HandlerThread? = null
    private var window: Window? = null
    private var listener: Window.OnFrameMetricsAvailableListener? = null

    /** The Activity whose window the listener is registered on. */
    private var owner: Any? = null

    /**
     * UI thread only. Idempotent for the same owner+window; re-attaches when
     * either changes (a recreated Activity).
     */
    @Synchronized
    fun setEnabled(owner: Any, window: Window, enabled: Boolean) {
        if (!enabled) {
            detach()
            return
        }
        if (listener != null && this.window === window && this.owner === owner) return
        // A different window means the previous one is dead (or belongs to
        // another Activity): its registration must go before the new one is
        // made, or the watchdog reports frames from a surface that is gone.
        detach()
        attach(owner, window)
    }

    /**
     * Called from the Activity's onDestroy. Only tears the watchdog down when
     * THAT Activity still owns it: on a recreation the new Activity may already
     * have re-attached to its own window, and releasing it here would stop the
     * measurement the setting asks for.
     */
    @Synchronized
    fun release(owner: Any) {
        if (this.owner === owner) detach()
    }

    private fun attach(owner: Any, window: Window) {
        // FrameMetrics arrived in API 24. Below it the app simply has no frame
        // numbers; nothing else depends on them.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return

        val thread = HandlerThread("frame-stats").apply { start() }
        val handler = Handler(thread.looper)
        var frames = 0
        var slow = 0
        var worst = 0L
        var total = 0L
        var windowStart = 0L
        var lastLineAt = 0L

        val l = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val ms = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000L
            if (windowStart == 0L) windowStart = SystemClock.elapsedRealtime()
            frames++
            total += ms
            if (ms > JANK_MS) slow++
            if (ms > worst) worst = ms

            val now = SystemClock.elapsedRealtime()
            val elapsed = now - windowStart
            if (elapsed < WINDOW_MS) return@OnFrameMetricsAvailableListener
            if (frames < MIN_FRAMES) {
                // Nothing was animating for this whole window; start over so an
                // idle screen cannot produce a nonsense "5 frames in 30 s".
                frames = 0; slow = 0; worst = 0L; total = 0L; windowStart = 0L
                return@OnFrameMetricsAvailableListener
            }
            if (slow > 0 || now - lastLineAt >= CLEAN_HEARTBEAT_MS) {
                lastLineAt = now
                DebugLog.log(
                    "jank",
                    "$frames frames in ${elapsed}ms — $slow over ${JANK_MS}ms, " +
                        "worst ${worst}ms, avg ${total / frames}ms",
                )
            }
            frames = 0; slow = 0; worst = 0L; total = 0L; windowStart = 0L
        }

        window.addOnFrameMetricsAvailableListener(l, handler)
        this.listener = l
        this.window = window
        this.owner = owner
        this.worker = thread
        DebugLog.log("jank", "frame timings ON — switch off in Settings when done")
    }

    /** Removes the listener and stops the thread; safe to call when off. */
    private fun detach() {
        val w = window
        val l = listener
        if (w != null && l != null) runCatching { w.removeOnFrameMetricsAvailableListener(l) }
        listener = null
        window = null
        owner = null
        worker?.quitSafely()
        worker = null
        if (l != null) DebugLog.log("jank", "frame timings OFF")
    }
}
