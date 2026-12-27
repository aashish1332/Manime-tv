package me.desidubanime.tv.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import me.desidubanime.tv.data.api.Api
import me.desidubanime.tv.data.api.DohDns
import me.desidubanime.tv.scrape.SessionJar
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Smart DNS for one particular video URL.
 *
 * Resolves the stream host to all its IP addresses, downloads the same small
 * range from the real video URL through every address at the same time, and
 * pins the fastest address in [SmartDns]. The player then opens the stream
 * from that address first. A faster edge cancels the slower downloads at
 * once, so the check costs about the time the fastest edge needs for one
 * chunk.
 *
 * If nothing serves real bytes inside [WINDOW_MS], no address is pinned and
 * [SmartDns] keeps its default IPv4-first order. Pure Kotlin + OkHttp (no
 * Android classes), so the debug check can run it.
 */
object SmartDnsProbe {

    /** How much of the actual video each address downloads for the test. */
    const val CHUNK_BYTES = 64 * 1024

    /** Hard cap on the whole address race. */
    const val WINDOW_MS = 4_000L

    private const val READ_BLOCK = 16 * 1024

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Non-target hosts (a CDN redirect) resolve through SmartDns.
            .dns(SmartDns)
            .cookieJar(SessionJar)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 24
                    // One host can publish 12+ addresses (pixeldrain: 6 IPv4 +
                    // 6 IPv6). Every address must be tested in parallel.
                    maxRequestsPerHost = 16
                },
            )
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** One address's measurement. [kbps] is KiB/s (bytes * 1000 / ms). */
    data class Sample(
        val address: InetAddress,
        val ok: Boolean,
        val bytes: Long,
        val ms: Long,
        val kbps: Long,
        val index: Int,
    )

    data class Result(
        val host: String?,
        val winner: InetAddress?,
        val samples: List<Sample>,
    )

    /**
     * Test every address of [url]'s host on the real video range and pin the
     * fastest one. One address (or a bad URL) skips the test.
     */
    suspend fun pick(
        url: String,
        headers: Map<String, String>,
        windowMs: Long = WINDOW_MS,
        chunkBytes: Int = CHUNK_BYTES,
        resolve: (String) -> List<InetAddress> = { DohDns.lookup(it) },
    ): Result {
        val host = url.toHttpUrlOrNull()?.host
            ?: return Result(null, null, emptyList())
        val addresses = try {
            StreamDns.order(resolve(host)).distinctBy { it.hostAddress }
        } catch (e: Exception) {
            emptyList()
        }
        // Nothing to compare: the one address is already the only route.
        if (addresses.size <= 1) return Result(host, null, emptyList())

        val samples = java.util.concurrent.ConcurrentLinkedQueue<Sample>()
        val winner = CompletableDeferred<Pair<InetAddress, Sample>?>()
        val startNs = System.nanoTime()
        val deadlineNs = startNs + windowMs * 1_000_000L
        return coroutineScope {
            val jobs = addresses.mapIndexed { idx, address ->
                launch(Dispatchers.IO) {
                    val s = sampleOne(url, host, headers, address, idx, chunkBytes, startNs, deadlineNs)
                    samples.add(s)
                    if (s.ok && s.bytes >= chunkBytes) winner.complete(address to s)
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
            // The fastest address finished its chunk; cancel slower downloads now.
            jobs.forEach { it.cancel() }
            val ordered = samples.toList().sortedBy { it.index }
            val chosen = win ?: best(ordered)
            if (chosen != null) {
                SmartDns.pin(host, chosen.first, url, chosen.second.kbps)
            } else if (ordered.isNotEmpty()) {
                SmartDns.unpin(host)
            }
            Result(host, chosen?.first, ordered)
        }
    }

    /** Highest measured rate; a tie keeps the earlier address (IPv4-first order). */
    fun best(samples: List<Sample>): Pair<InetAddress, Sample>? =
        samples
            .filter { it.ok && it.bytes > 0 }
            .sortedWith(compareByDescending<Sample> { it.kbps }.thenBy { it.index })
            .firstOrNull()
            ?.let { it.address to it }

    private suspend fun sampleOne(
        url: String,
        host: String,
        headers: Map<String, String>,
        address: InetAddress,
        index: Int,
        chunkBytes: Int,
        startNs: Long,
        deadlineNs: Long,
    ): Sample {
        val sampleStart = System.nanoTime()
        // Fixed DNS: the target host goes to this one address. Any other host
        // (a redirect to a CDN) resolves normally, so it never lands on the
        // wrong server.
        val fixedDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname.equals(host, ignoreCase = true)) listOf(address)
                else SmartDns.lookup(hostname)
        }
        val client = baseClient.newBuilder().dns(fixedDns).build()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${chunkBytes - 1}")
        var hasUa = false
        for ((k, v) in headers) {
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
                    if (cont.isActive) cont.resume(done(address, index, false, 0, sampleStart))
                }

                override fun onResponse(call: Call, response: Response) {
                    var bytes = 0L
                    var ok = false
                    try {
                        response.use { resp ->
                            // A redirect to another host says nothing about
                            // THIS host's address speed; skip that sample.
                            val sameHost = resp.request.url.host.equals(host, ignoreCase = true)
                            if (resp.isSuccessful && sameHost) {
                                val body = resp.body
                                if (body != null) {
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
                    if (cont.isActive) cont.resume(done(address, index, ok, bytes, sampleStart))
                }
            })
        }
    }

    private fun done(
        address: InetAddress,
        index: Int,
        ok: Boolean,
        bytes: Long,
        startNs: Long,
    ): Sample {
        val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        return Sample(address, ok, bytes, ms, bytes * 1000L / ms, index)
    }
}
