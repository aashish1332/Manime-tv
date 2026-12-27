package me.desidubanime.tv.data.api

import me.desidubanime.tv.data.DebugLog
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DNS over HTTPS for the app's own requests.
 *
 * Measured on the user's TV network 2026-12-27: T4A (toonworld4all.me) loaded,
 * the ADH home stayed empty. The ADH domain moved to animedubhindi.link and
 * the TV's system DNS cannot resolve it (the same lookup from another network
 * answers with Cloudflare's IPs 104.21.87.181 / 172.67.170.129). On networks
 * that block a site by DNS, the system resolver returns a wrong address or no
 * address at all, so the app's requests fail before they start.
 *
 * This [Dns] asks Cloudflare (1.1.1.1) and Google (8.8.8.8) directly over
 * HTTPS. Both are called by IP, so no system DNS is needed to reach them.
 * Answers are cached for the TTL the server sends (1 minute to 1 hour).
 * When both DoH endpoints fail, the system resolver is used as before, so a
 * network that blocks DoH keeps its old behaviour.
 */
object DohDns : Dns {

    private const val MIN_TTL_MS = 60_000L
    private const val MAX_TTL_MS = 60 * 60 * 1000L

    /** Total time one host may spend on DoH before the system resolver is used. */
    private const val BUDGET_MS = 4_000L

    private val endpoints = listOf(
        "https://1.1.1.1/dns-query?name=%s&type=%s",
        "https://8.8.8.8/resolve?name=%s&type=%s",
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private data class Entry(val addresses: List<InetAddress>, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    /** One parsed DoH answer: IP strings and the smallest TTL in the answer. */
    data class Answer(val addresses: List<String>, val ttlSeconds: Long)

    override fun lookup(hostname: String): List<InetAddress> {
        val host = normalize(hostname)
        if (host.isEmpty() || isIpLiteral(host)) return Dns.SYSTEM.lookup(hostname)
        val now = System.currentTimeMillis()
        cache[host]?.let { if (now < it.expiresAt) return it.addresses }
        val started = System.currentTimeMillis()
        val doh = resolveDoh(host)
        if (doh.isNotEmpty()) {
            val ttlMs = doh.first().second.coerceIn(MIN_TTL_MS / 1000, MAX_TTL_MS / 1000) * 1000
            cache[host] = Entry(doh.map { it.first }, started + ttlMs)
            log("DoH $host -> ${doh.joinToString(",") { it.first.hostAddress }} in ${System.currentTimeMillis() - started}ms")
            return doh.map { it.first }
        }
        val system = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
        if (!system.isNullOrEmpty()) {
            cache[host] = Entry(system, started + MIN_TTL_MS)
            log("DoH failed for $host in ${System.currentTimeMillis() - started}ms — system DNS used")
            return system
        }
        throw UnknownHostException("$hostname: no answer from DoH or system DNS")
    }

    /** True when [host] is a literal IP address (no DNS needed). */
    fun isIpLiteral(host: String): Boolean =
        host.isNotEmpty() && (host.all { it.isDigit() || it == '.' } || host.contains(':'))
            && runCatching { InetAddress.getByName(host) }.isSuccess

    /**
     * Resolve [host] with A and AAAA records over DoH. IPv4 addresses come
     * first. Empty list when every endpoint failed.
     */
    private fun resolveDoh(host: String): List<Pair<InetAddress, Long>> {
        val deadline = System.currentTimeMillis() + BUDGET_MS
        for (endpoint in endpoints) {
            if (System.currentTimeMillis() >= deadline) break
            val v4 = query(endpoint, host, "A") ?: continue
            val v6 = if (System.currentTimeMillis() < deadline) query(endpoint, host, "AAAA") else null
            val out = ArrayList<Pair<InetAddress, Long>>()
            for (a in listOfNotNull(v4, v6)) {
                for (raw in a.addresses) {
                    val addr = parseIp(raw) ?: continue
                    if (out.none { it.first.address.contentEquals(addr.address) }) {
                        out.add(addr to a.ttlSeconds)
                    }
                }
            }
            return out.filterNot { it.first is java.net.Inet6Address } +
                out.filter { it.first is java.net.Inet6Address }
        }
        return emptyList()
    }

    /** One DoH query. Null = the endpoint did not answer with a DNS status 0. */
    private fun query(endpoint: String, host: String, type: String): Answer? = runCatching {
        val req = Request.Builder()
            .url(String.format(endpoint, host, type))
            .header("Accept", "application/dns-json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string() ?: return@use null
            parseAnswer(body)
        }
    }.getOrNull()

    /**
     * Parse a Cloudflare / Google DoH JSON answer. Only A (1) and AAAA (28)
     * records are read. Status other than 0 gives an empty answer. The TTL is
     * the smallest positive TTL in the answer, 0 when none was sent.
     */
    fun parseAnswer(body: String): Answer? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val status = root["Status"]?.jsonPrimitive?.intOrNull ?: return null
        if (status != 0) return Answer(emptyList(), 0)
        val answers = root["Answer"]?.let { runCatching { it.jsonArray }.getOrNull() } ?: return Answer(emptyList(), 0)
        val addresses = ArrayList<String>()
        var ttl = Long.MAX_VALUE
        for (el in answers) {
            val o = runCatching { el.jsonObject }.getOrNull() ?: continue
            val type = o["type"]?.jsonPrimitive?.intOrNull ?: continue
            if (type != 1 && type != 28) continue
            val data = o["data"]?.jsonPrimitive?.content ?: continue
            addresses.add(data)
            val t = o["TTL"]?.jsonPrimitive?.longOrNull ?: 0L
            if (t > 0) ttl = minOf(ttl, t)
        }
        return Answer(addresses, if (ttl == Long.MAX_VALUE) 0 else ttl)
    }

    /** Drop all cached answers (tests, or a changed network). */
    fun clearCache() = cache.clear()

    private fun parseIp(raw: String): InetAddress? {
        val s = raw.trim()
        if (!isIpLiteral(s)) return null
        return runCatching { InetAddress.getByName(s) }.getOrNull()
    }

    private fun normalize(hostname: String) = hostname.lowercase(Locale.US).trimEnd('.')

    private fun log(message: String) {
        runCatching { DebugLog.log("dns", message) }
    }
}
