package me.desidubanime.tv

import android.app.Application
import android.graphics.Bitmap
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.CachePolicy
import kotlinx.coroutines.launch

class App : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        instance = this
        installCrashHandler()
        // Start the launch feed NOW instead of after the splash + first Home
        // composition. The fetch (or the cached feed it warms) is ready by the
        // time Home appears, and HomeViewModel's own load() joins the same
        // in-flight fetch rather than starting a second one. The app always
        // refreshes on start — this just removes the dead wait before it does.
        //
        // The saved DDA host is read INSIDE this coroutine, not with runBlocking
        // on the main thread. The first DataStore read is disk I/O, and blocking
        // the UI thread on it delayed the very first frame — one of the reasons
        // the app felt sticky right after opening. Nothing needs the host before
        // a request is made: WpService's interceptor resolves Api.HOST per call,
        // and this runs before the first one.
        // Warm the seen-state store off the main thread. Its first call parses
        // /seen_state.json, and the first call is made from the Home grid's
        // composition (firstRunAt + a lookup per poster). Doing it here means
        // the grid reads an in-memory map instead of touching the disk while it
        // is trying to paint its first frames.
        // Data older builds left behind for a source this one no longer has.
        // The AnimeDrive base URL is deleted rather than left claiming a site
        // the app cannot reach, and Continue Watching entries that point at an
        // AnimeDrive-only id are dropped — they could only open a dead card.
        // Off the main thread; both writes are skipped when there is nothing
        // to remove, so later launches cost one comparison.
        me.desidubanime.tv.data.ServiceLocator.appScope.launch {
            runCatching { me.desidubanime.tv.data.ServiceLocator.settings.dropRetiredSourceSettings() }
            val dropped = runCatching {
                me.desidubanime.tv.data.ServiceLocator.watchHistory.dropRetired()
            }.getOrDefault(0)
            // 1.3.6 shipped an episode-stamp record for the old ordering rule;
            // ordering is ADH-only now, so nothing reads it. Delete it instead
            // of leaving a stale file in the app's storage.
            runCatching {
                java.io.File(filesDir, "episode_stamps.v2.json")
                    .takeIf { it.exists() }?.delete()
                java.io.File(filesDir, "episode_stamps.json")
                    .takeIf { it.exists() }?.delete()
            }
            if (dropped > 0) {
                me.desidubanime.tv.data.DebugLog.log(
                    "history",
                    "dropped $dropped Continue Watching entr${if (dropped == 1) "y" else "ies"} " +
                        "for the retired source",
                )
            }
        }
        me.desidubanime.tv.data.ServiceLocator.appScope.launch {
            runCatching { me.desidubanime.tv.data.ServiceLocator.seenStore.firstRunAt() }
        }
        // BUILD COIL'S LOADER OFF THE MAIN THREAD. Coil creates it lazily on the
        // first poster request — i.e. inside Home's first composition — and the
        // constructor opens the disk-cache journal and builds a dedicated
        // OkHttp client. That was disk I/O sitting in the first frames of a
        // cold start. Asking for it here just moves the construction onto the
        // IO scope; the first AsyncImage then finds it ready.
        me.desidubanime.tv.data.ServiceLocator.appScope.launch {
            runCatching { coil.Coil.imageLoader(this@App) }
        }
        me.desidubanime.tv.data.ServiceLocator.appScope.launch {
            runCatching { me.desidubanime.tv.data.ServiceLocator.repository.homeFeed() }
        }
        // Self-update check, deliberately a few seconds BEHIND the feed: the
        // home grid and the GitHub lookup must never compete for the launch
        // network, and the notice should not land on top of a cold splash.
        me.desidubanime.tv.data.ServiceLocator.appScope.launch {
            kotlinx.coroutines.delay(5_000)
            runCatching { me.desidubanime.tv.data.update.UpdateManager.checkOnLaunch() }
        }
    }

    /**
     * Persists the stack trace + recent debug-log tail to disk on a crash.
     * Next launch the contents surface in Settings → Server log, so the user
     * can copy the exact failure from a TV box that has no adb access.
     */
    private fun installCrashHandler() {
        val crashFile = java.io.File(filesDir, "last_crash.txt")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val sw = java.io.StringWriter()
                error.printStackTrace(java.io.PrintWriter(sw))
                val tail = me.desidubanime.tv.data.DebugLog.snapshot()
                    .takeLast(120).joinToString("\n")
                crashFile.writeText(
                    "THREAD: ${thread.name}\n${sw}\n\n--- RECENT LOG ---\n$tail",
                )
            }
            previous?.uncaughtException(thread, error) ?: run {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
        // Surface the previous run's crash into the visible diagnostic log.
        // OFF THE MAIN THREAD: this is a file read plus up to 90 log appends,
        // and running it inside onCreate() put storage I/O in front of the
        // first frame — exactly the "sticky right after opening" feel a cold
        // start on a slow TV box has.
        me.desidubanime.tv.data.ServiceLocator.appScope.launch {
            if (!crashFile.exists()) return@launch
            runCatching {
                crashFile.readText().lineSequence()
                    .filter { it.isNotBlank() }
                    .take(90)
                    .forEach { me.desidubanime.tv.data.DebugLog.log("crash", it) }
            }
        }
    }

    /**
     * TV-tuned Coil loader. TV boxes have little RAM but plenty of flash, so:
     * RGB_565 halves every poster's memory footprint (no alpha needed),
     * the memory cache is capped small, and a big disk cache makes revisited
     * screens render instantly with zero network. Poster URLs are immutable,
     * so server cache headers are ignored — once cached, cached forever.
     * Sharing [me.desidubanime.tv.data.api.Network.client] reuses its
     * connection pool and auto-applies the UA/Referer Cloudflare headers.
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        // Dedicated image lane: poster traffic must never queue ahead of a
        // click-time request on the shared client's dispatcher.
        .okHttpClient { me.desidubanime.tv.data.api.Network.images }
        .bitmapConfig(Bitmap.Config.RGB_565)
        .allowRgb565(true)
        .memoryCache {
            MemoryCache.Builder(this)
                .maxSizePercent(0.15)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("image_cache"))
                .maxSizeBytes(100L * 1024 * 1024)
                .build()
        }
        .memoryCachePolicy(CachePolicy.ENABLED)
        .diskCachePolicy(CachePolicy.ENABLED)
        .respectCacheHeaders(false)
        // Off by default: a 100-card grid fade is 100 short animations on a GPU
        // that is also compositing focus scaling. The hero (one large image)
        // opts back in per request.
        .crossfade(false)
        .build()

    companion object {
        lateinit var instance: App
            private set
    }
}
