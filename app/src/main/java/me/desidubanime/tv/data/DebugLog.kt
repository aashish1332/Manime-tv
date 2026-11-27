package me.desidubanime.tv.data

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * In-app diagnostic log for the server-resolution path.
 *
 * The app had no logging at all, which made "GDFlix is stuck loading" an
 * unanswerable question — and on a TV box there is no adb to hand, so asking
 * for logcat is not a real option either. Every step of a resolve is recorded
 * here and shown BOTH in Settings and on the player's own loading screen: a
 * failing resolve can only be read where it happens, since leaving the player
 * to go to Settings means pressing BACK, which cancels the resolve.
 *
 * Exposed as a [StateFlow] rather than a single callback so more than one
 * screen can observe it at once — with a single-listener slot, whichever
 * screen registered last silently blinded the other.
 *
 * Ring buffer, capped and in-memory only: it must never grow without bound or
 * survive to become another thing that needs clearing.
 */
object DebugLog {

    private const val TAG = "DesiDub"
    private const val MAX = 300

    private val entries = ArrayDeque<String>()
    private var startedAt = 0L

    private val _lines = MutableStateFlow<List<String>>(emptyList())

    /** Newest last. Collect for live updates while a resolve runs. */
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    /**
     * Publishes the buffer the moment a screen STARTS watching.
     *
     * [log] only materialises the list while something is subscribed (the
     * alternative was copying 300 strings on every log call, which the resolve
     * path makes dozens of times per episode). The catch is that a panel
     * opened later would collect the last list published before it went
     * unwatched — stale lines, the exact bug this watcher exists to fix.
     *
     * A subscription-count transition 0 -> n is precisely "a panel just
     * opened", and it costs nothing while no panel is open: the collector sits
     * suspended on a StateFlow and is never resumed by a log line.
     */
    private val watcher = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        watcher.launch {
            var wasWatched = false
            _lines.subscriptionCount.collect { n ->
                val watched = n > 0
                if (watched && !wasWatched) _lines.value = snapshot()
                wasWatched = watched
            }
        }
    }

    @Synchronized
    fun log(area: String, message: String) {
        if (startedAt == 0L) startedAt = System.currentTimeMillis()
        // Locale.US on purpose: the default locale can render the decimal
        // separator as a comma ("1,20s"), and this file is pasted into bug
        // reports.
        val t = (System.currentTimeMillis() - startedAt) / 1000.0
        val line = String.format(Locale.US, "[%6.2fs] %-9s %s", t, area, message)
        entries.addLast(line)
        while (entries.size > MAX) entries.removeFirst()
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, line)
        // ONLY MATERIALISE WHEN SOMETHING IS WATCHING — see [watcher] for how a
        // panel that opens later still gets the current buffer.
        if (_lines.subscriptionCount.value > 0) _lines.value = entries.toList()
    }

    /** Snapshot of the current buffer (for the crash handler and the watcher). */
    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun clear() {
        entries.clear()
        startedAt = 0L
        _lines.value = emptyList()
    }
}
