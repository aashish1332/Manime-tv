package me.desidubanime.tv.player

import me.desidubanime.tv.data.api.Api
import me.desidubanime.tv.data.api.DohDns
import me.desidubanime.tv.scrape.SessionJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Address preference for stream hosts.
 *
 * Measured live on 2026-12-24 from the same router:
 *  - `pixeldrain.dev` publishes 6 IPv4 and 6 IPv6 addresses, and the system
 *    resolver lists IPv6 first.
 *  - IPv4 edges gave 327-408 KB/s on a 2 MB range. One IPv6 edge gave
 *    127 KB/s, and another IPv6 edge gave 72-147 KB/s in earlier runs while
 *    IPv4 stayed above 400 KB/s.
 *  - The 1080p One-Hit Kill Sister episode 4 file needs 278 KB/s (0.28 MB/s).
 *
 * ExoPlayer's default HttpURLConnection took the resolver's order and stayed
 * on that one address. Trying IPv4 first (IPv6 stays in the list as fallback)
 * keeps the player off a slow IPv6 edge without dropping IPv6 support.
 */
object StreamDns : Dns {
    // DoH first (DohDns), with the system resolver as the fallback: a DNS
    // block must not hide the stream hosts either.
    override fun lookup(hostname: String): List<InetAddress> = order(DohDns.lookup(hostname))

    /** IPv4 addresses first, IPv6 after them. Order inside each family is kept. */
    fun order(addresses: List<InetAddress>): List<InetAddress> =
        addresses.filterNot { it is Inet6Address } + addresses.filterIsInstance<Inet6Address>()
}

/**
 * HTTP client for ExoPlayer's [androidx.media3.datasource.okhttp.OkHttpDataSource].
 *
 * Replaces DefaultHttpDataSource (HttpURLConnection) for three measured
 * reasons on these hosts:
 *  - It uses [SmartDns]: the fastest address measured for this video first
 *    (see [SmartDnsProbe]), then IPv4-first order from [StreamDns], plus
 *    OkHttp's route retry. HttpURLConnection stuck to the first address the
 *    system resolver returned.
 *  - A connect timeout of 6 s matches the app's other clients: a dead or
 *    blackholed edge is abandoned quickly instead of holding a 30 s timeout.
 *  - A 15 s read timeout recovers from a stalled server sooner. TTFB from
 *    pixeldrain measured 1.8-2.9 s, so healthy responses never reach 15 s.
 *
 * No header interceptor: the stream carries its own User-Agent and Referer
 * from the resolver (signed links reject a foreign Referer). SessionJar keeps
 * the cookies the resolver earned for gated hosts.
 */
object StreamHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .dns(SmartDns)
        .cookieJar(SessionJar)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** Headers for the player, always with one User-Agent. */
    fun headers(streamHeaders: Map<String, String>): Map<String, String> =
        if (streamHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            streamHeaders
        } else {
            streamHeaders + ("User-Agent" to Api.USER_AGENT)
        }
}
