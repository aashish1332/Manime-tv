package me.desidubanime.tv.player

import me.desidubanime.tv.data.api.DohDns
import okhttp3.Dns
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * DNS for the player and the stream checks.
 *
 * Base order is [StreamDns] (IPv4 first, then IPv6). On top of that it keeps
 * the fastest address found for a stream host by [SmartDnsProbe] for the
 * current video: [lookup] then returns that address FIRST, so OkHttp opens
 * the stream from the fastest server that was measured for this video.
 *
 * A pin expires after [TTL_MS]; CDN edges change over time, and every new
 * stream URL is probed again.
 */
object SmartDns : Dns {
    data class Pin(
        val address: InetAddress,
        val url: String,
        val rateKbps: Long,
        val expiresAt: Long,
    )

    const val TTL_MS = 10 * 60 * 1000L

    private val pins = ConcurrentHashMap<String, Pin>()

    override fun lookup(hostname: String): List<InetAddress> =
        preferPinned(hostname, DohDns.lookup(hostname))

    /**
     * Pinned address first (only when the pin is valid and the fresh DNS
     * answer still contains that address), then the normal IPv4-first order.
     */
    fun preferPinned(
        hostname: String,
        resolved: List<InetAddress>,
        now: Long = System.currentTimeMillis(),
    ): List<InetAddress> {
        val base = StreamDns.order(resolved)
        val key = normalize(hostname)
        val pin = pins[key] ?: return base
        if (now >= pin.expiresAt) {
            pins.remove(key, pin)
            return base
        }
        val index = base.indexOfFirst { it.address.contentEquals(pin.address.address) }
        if (index <= 0) return base
        return listOf(base[index]) + base.subList(0, index) + base.subList(index + 1, base.size)
    }

    fun pin(
        hostname: String,
        address: InetAddress,
        url: String,
        rateKbps: Long,
        now: Long = System.currentTimeMillis(),
        ttlMs: Long = TTL_MS,
    ) {
        pins[normalize(hostname)] = Pin(address, url, rateKbps, now + ttlMs)
    }

    fun unpin(hostname: String) {
        pins.remove(normalize(hostname))
    }

    fun pinned(hostname: String, now: Long = System.currentTimeMillis()): Pin? {
        val key = normalize(hostname)
        val pin = pins[key] ?: return null
        if (now >= pin.expiresAt) {
            pins.remove(key, pin)
            return null
        }
        return pin
    }

    fun clearPins() = pins.clear()

    private fun normalize(hostname: String) = hostname.lowercase().trimEnd('.')
}
