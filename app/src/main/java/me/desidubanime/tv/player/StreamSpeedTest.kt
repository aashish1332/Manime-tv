package me.desidubanime.tv.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import me.desidubanime.tv.data.api.Api
import me.desidubanime.tv.data.model.StreamCandidate
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Picks the fastest direct stream link for playback.
 *
 * Every candidate downloads the SAME small chunk at the same time; the FIRST
 * one to receive the whole chunk is the fastest and wins at once — the other
 * downloads are cancelled. So on a typical episode (one fast link, one slow)
 * the test costs about the time the fast link needs for the chunk (well under
 * a second), not the full window.
 *
 * If no link finishes the chunk inside [WINDOW_MS], the one with the best
 * measured rate so far wins; if nothing served real bytes, null is returned
 * and the caller keeps the resolver's first pick (the old behaviour).
 *
 * Pure Kotlin + OkHttp (no Android classes), so the debug check can run it.
 */
object StreamSpeedTest {

    /** How much of each link is downloaded for the comparison. */
    const val CHUNK_BYTES = 256 * 1024

    /** Hard cap on the whole comparison. */
    const val WINDOW_MS = 2_500L

    /** Same shape rule as FileHostResolver: a small text/html or JSON page is not a file. */
    private const val MIN_FILE_BYTES = 100_000L

    private const val READ_BLOCK = 16 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Same cookie session the resolvers used: signed links are only
            // served to the session that minted them.
            .cookieJar(me.desidubanime.tv.scrape.SessionJar)
            // Same address order as playback: a slow IPv6 edge must not make a
            // good link look bad in the speed test.
            .dns(StreamDns)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 8
                    maxRequestsPerHost = 8
                },
            )
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** One candidate's measurement. [kbps] is KiB/s (bytes * 1000 / ms). */
    data class Sample(
        val candidate: StreamCandidate,
        val ok: Boolean,
        val bytes: Long,
        val ms: Long,
        val kbps: Long,
        val index: Int = 0,
    )

    data class Result(val winner: StreamCandidate?, val samples: List<Sample>)

    /**
     * Test [candidates] in parallel and pick the fastest. Empty/one candidate,
     * or only HLS links: no test runs and the first candidate is returned.
     */
    suspend fun pick(
        candidates: List<StreamCandidate>,
        windowMs: Long = WINDOW_MS,
        chunkBytes: Int = CHUNK_BYTES,
    ): Result {
        if (candidates.isEmpty()) return Result(null, emptyList())
        // An HLS manifest is not a video chunk: never speed-test it.
        val testable = candidates.filter { !it.isHls }
        if (candidates.size <= 1 || testable.isEmpty()) return Result(candidates.first(), emptyList())

        val samples = java.util.concurrent.ConcurrentLinkedQueue<Sample>()
        val winner = CompletableDeferred<StreamCandidate?>()
        val startNs = System.nanoTime()
        val deadlineNs = startNs + windowMs * 1_000_000L
        return coroutineScope {
            val jobs = testable.mapIndexed { idx, c ->
                launch(Dispatchers.IO) {
                    val s = sampleOne(c, idx, chunkBytes, startNs, deadlineNs)
                    samples.add(s)
                    if (s.ok && s.bytes >= chunkBytes) winner.complete(c)
                }
            }
            val allDone = launch {
                jobs.joinAll()
                winner.complete(null)
            }
            val timer = launch {
                delay(windowMs)
                winner.complete(null)
            }
            val win = winner.await()
            timer.cancel()
            allDone.cancel()
            // The winner's job has finished; cancel every slower download now.
            jobs.forEach { it.cancel() }
            val ordered = samples.toList().sortedBy { it.index }
            Result(win ?: best(ordered), ordered)
        }
    }

    /** Highest measured rate; a tie keeps the earlier candidate (input order). */
    fun best(samples: List<Sample>): StreamCandidate? =
        samples
            .filter { it.ok && it.bytes > 0 }
            .sortedWith(compareByDescending<Sample> { it.kbps }.thenBy { it.index })
            .firstOrNull()
            ?.candidate

    private suspend fun sampleOne(
        c: StreamCandidate,
        index: Int,
        chunkBytes: Int,
        startNs: Long,
        deadlineNs: Long,
    ): Sample {
        val sampleStart = System.nanoTime()
        val reqBuilder = Request.Builder()
            .url(c.url)
            .header("Range", "bytes=0-${chunkBytes - 1}")
        var hasUa = false
        for ((k, v) in c.headers) {
            if (k.equals("Range", ignoreCase = true)) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            reqBuilder.header(k, v)
        }
        if (!hasUa) reqBuilder.header("User-Agent", Api.USER_AGENT)
        val call = client.newCall(reqBuilder.build())
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(done(c, index, false, 0, sampleStart))
                }

                override fun onResponse(call: Call, response: Response) {
                    var bytes = 0L
                    var ok = false
                    try {
                        response.use { resp ->
                            if (resp.isSuccessful) {
                                val type = resp.header("Content-Type").orEmpty()
                                val total = resp.header("Content-Range")
                                    ?.substringAfter('/', "")?.toLongOrNull() ?: 0L
                                // A web page / JSON envelope is not a stream. A 206
                                // with a big total is a streaming proxy lying about
                                // its content type — that IS the file.
                                val page = type.startsWith("text/html", ignoreCase = true) ||
                                    type.startsWith("application/json", ignoreCase = true)
                                val notFile = page && total <= MIN_FILE_BYTES
                                val body = resp.body
                                if (!notFile && body != null) {
                                    val source = body.source()
                                    val buf = ByteArray(READ_BLOCK)
                                    while (bytes < chunkBytes) {
                                        if (System.nanoTime() >= deadlineNs) break
                                        val want = minOf(READ_BLOCK.toLong(), chunkBytes - bytes).toInt()
                                        val n = source.read(buf, 0, want)
                                        if (n == -1) break
                                        bytes += n
                                    }
                                    ok = bytes > 0
                                }
                            }
                        }
                    } catch (e: Exception) {
                        ok = bytes > 0
                    }
                    if (cont.isActive) cont.resume(done(c, index, ok, bytes, sampleStart))
                }
            })
        }
    }

    private fun done(c: StreamCandidate, index: Int, ok: Boolean, bytes: Long, startNs: Long): Sample {
        val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        return Sample(c, ok, bytes, ms, bytes * 1000L / ms, index)
    }
}
