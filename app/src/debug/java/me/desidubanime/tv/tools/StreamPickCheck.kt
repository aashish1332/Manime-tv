package me.desidubanime.tv.tools

import kotlinx.coroutines.runBlocking
import me.desidubanime.tv.data.api.DohDns
import me.desidubanime.tv.data.model.StreamCandidate
import me.desidubanime.tv.player.QualityOrder
import me.desidubanime.tv.player.SmartDns
import me.desidubanime.tv.player.SmartDnsProbe
import me.desidubanime.tv.player.StreamDns
import me.desidubanime.tv.player.StreamRetryRule
import me.desidubanime.tv.player.StreamSpeedTest
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Runs the REAL play-time speed picker ([StreamSpeedTest]) against a local
 * loopback HTTP server — no internet, no device.
 *
 *   gradlew.bat --init-script tools/search_check/check.init.gradle :app:streamPickCheck
 *
 * Checks:
 *   - the fastest link wins, even when it is listed last;
 *   - the test ends as soon as the fast link finishes its chunk (early exit);
 *   - an HTML page and a dead connection are never picked;
 *   - all-bad links return null (the player then keeps its first pick);
 *   - one link, or only HLS links, skips the test (no request made);
 *   - best() ties keep the earlier candidate.
 *
 * DEBUG SOURCE SET: never ships in a release APK.
 */

private var checks = 0
private var failures = 0

private fun check(name: String, ok: Boolean, detail: String = "") {
    checks++
    if (!ok) failures++
    println((if (ok) "  ok    " else "  FAIL  ") + name + (if (ok || detail.isBlank()) "" else "  -> $detail"))
}

/** Smaller than the real chunk so the check runs in about a second. */
private const val TEST_CHUNK = 64 * 1024
private const val SLOW_BLOCK_MS = 120L

private fun readLine(input: InputStream): String {
    val sb = StringBuilder()
    while (true) {
        val b = input.read()
        if (b == -1) break
        if (b == '\n'.code) break
        if (b != '\r'.code) sb.append(b.toChar())
    }
    return sb.toString()
}

private fun sendVideo(client: java.net.Socket, blockMs: Long) {
    val body = ByteArray(TEST_CHUNK) { 7 }
    val head = "HTTP/1.1 206 Partial Content\r\n" +
        "Content-Type: video/mp4\r\n" +
        "Accept-Ranges: bytes\r\n" +
        "Content-Range: bytes 0-${body.size - 1}/${body.size}\r\n" +
        "Content-Length: ${body.size}\r\n" +
        "Connection: close\r\n\r\n"
    val out = client.getOutputStream()
    out.write(head.toByteArray())
    out.flush()
    var off = 0
    while (off < body.size) {
        val n = minOf(16 * 1024, body.size - off)
        out.write(body, off, n)
        out.flush()
        off += n
        if (blockMs > 0) Thread.sleep(blockMs)
    }
    client.close()
}

private fun sendHtml(client: java.net.Socket) {
    val body = "<html><body>not a video</body></html>".toByteArray()
    val head = "HTTP/1.1 200 OK\r\n" +
        "Content-Type: text/html; charset=utf-8\r\n" +
        "Content-Length: ${body.size}\r\n" +
        "Connection: close\r\n\r\n"
    val out = client.getOutputStream()
    out.write(head.toByteArray())
    out.write(body)
    out.flush()
    client.close()
}

/** Minimal loopback HTTP/1.1 server: /fast, /fast2, /slow, /html, /dead. */
private class TinyServer {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort
    @Volatile private var running = true

    fun start() {
        thread(name = "pick-check-server", isDaemon = true) {
            while (running) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                thread(name = "pick-check-conn", isDaemon = true) {
                    try {
                        val input = BufferedInputStream(client.getInputStream())
                        val requestLine = readLine(input)
                        while (true) {
                            val l = readLine(input)
                            if (l.isEmpty()) break
                        }
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        when {
                            path.startsWith("/fast") -> sendVideo(client, 0)
                            path.startsWith("/slow") -> sendVideo(client, SLOW_BLOCK_MS)
                            path.startsWith("/html") -> sendHtml(client)
                            else -> client.close() // /dead: close without a response
                        }
                    } catch (e: Exception) {
                        runCatching { client.close() }
                    }
                }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { socket.close() }
    }
}

private suspend fun timed(block: suspend () -> Unit): Long {
    val t0 = System.nanoTime()
    block()
    return (System.nanoTime() - t0) / 1_000_000L
}

fun main() = runBlocking {
    val server = TinyServer()
    server.start()
    val port = server.port

    fun cand(path: String, label: String, hls: Boolean = false) =
        StreamCandidate("http://127.0.0.1:$port$path", emptyMap(), hls, label)

    try {
        println("== best(): pure chooser ==")
        val cSlow = cand("/slow", "slow")
        val cFast = cand("/fast", "fast")
        val sSlow = StreamSpeedTest.Sample(cSlow, true, TEST_CHUNK.toLong(), 320, 200, 0)
        val sFast = StreamSpeedTest.Sample(cFast, true, TEST_CHUNK.toLong(), 20, 3200, 1)
        check("highest rate wins, not first in list", StreamSpeedTest.best(listOf(sSlow, sFast)) == cFast)
        val sTieA = StreamSpeedTest.Sample(cSlow, true, 1000, 10, 100, 0)
        val sTieB = StreamSpeedTest.Sample(cFast, true, 1000, 10, 100, 1)
        check("tie keeps the earlier candidate", StreamSpeedTest.best(listOf(sTieA, sTieB)) == cSlow)
        check(
            "failed samples are ignored",
            StreamSpeedTest.best(
                listOf(
                    StreamSpeedTest.Sample(cFast, false, 0, 1, 0, 0),
                    StreamSpeedTest.Sample(cSlow, false, 500, 10, 50, 1),
                ),
            ) == null,
        )
        check("no samples -> null", StreamSpeedTest.best(emptyList()) == null)

        println("== StreamDns: IPv4 first, IPv6 fallback ==")
        val v4a = InetAddress.getByAddress(byteArrayOf(103, 107, 198.toByte(), 177.toByte()))
        val v4b = InetAddress.getByAddress(byteArrayOf(103, 107, 199.toByte(), 58))
        val v6a = InetAddress.getByAddress(ByteArray(15) + byteArrayOf(1))
        val v6b = InetAddress.getByAddress(ByteArray(15) + byteArrayOf(2))
        val mixed = StreamDns.order(listOf(v6a, v4a, v6b, v4b))
        check("IPv4 addresses come first", mixed[0] is Inet4Address && mixed[1] is Inet4Address, mixed.toString())
        check("IPv6 addresses stay as fallback", mixed[2] is Inet6Address && mixed[3] is Inet6Address, mixed.toString())
        check("order inside each family is kept", mixed == listOf(v4a, v4b, v6a, v6b))
        check("IPv6-only host is unchanged", StreamDns.order(listOf(v6b, v6a)) == listOf(v6b, v6a))

        println("== DohDns: DNS-over-HTTPS answers ==")
        val dohA = DohDns.parseAnswer(
            "{\"Status\":0,\"Answer\":[{\"name\":\"www.animedubhindi.link\",\"type\":1,\"TTL\":268,\"data\":\"104.21.87.181\"},{\"name\":\"www.animedubhindi.link\",\"type\":1,\"TTL\":300,\"data\":\"172.67.170.129\"}]}",
        )
        check(
            "A records are read with the smallest TTL",
            dohA?.addresses == listOf("104.21.87.181", "172.67.170.129") && dohA.ttlSeconds == 268L,
            dohA.toString(),
        )
        val dohBoth = DohDns.parseAnswer(
            "{\"Status\":0,\"Answer\":[{\"type\":1,\"TTL\":300,\"data\":\"104.21.87.181\"},{\"type\":28,\"TTL\":300,\"data\":\"2606:4700:3030::6815:57b5\"},{\"type\":5,\"TTL\":10,\"data\":\"alias.example.\"}]}",
        )
        check(
            "A and AAAA are read, CNAME is skipped",
            dohBoth?.addresses == listOf("104.21.87.181", "2606:4700:3030::6815:57b5"),
            dohBoth.toString(),
        )
        val dohFail = DohDns.parseAnswer("{\"Status\":2}")
        check("SERVFAIL gives an empty answer", dohFail?.addresses?.isEmpty() == true)
        check("non-JSON gives null", DohDns.parseAnswer("<html>blocked</html>") == null)
        check("IP literal is detected", DohDns.isIpLiteral("1.1.1.1") && DohDns.isIpLiteral("2606:4700::1"))
        check("a hostname is not an IP literal", !DohDns.isIpLiteral("www.animedubhindi.link"))

        println("== SmartDns: fastest pinned address goes first ==")
        SmartDns.clearPins()
        val noPin = SmartDns.preferPinned("example.test", listOf(v6a, v4a, v4b), now = 1_000L)
        check("no pin keeps IPv4 first", noPin == listOf(v4a, v4b, v6a), noPin.toString())
        SmartDns.pin("example.test", v4b, "https://example.test/v.mp4", 900, now = 1_000L, ttlMs = 60_000)
        val pinnedV4 = SmartDns.preferPinned("example.test", listOf(v6a, v4a, v4b), now = 2_000L)
        check("pinned IPv4 address goes first", pinnedV4.first() == v4b && pinnedV4.size == 3, pinnedV4.toString())
        SmartDns.pin("example.test", v6b, "https://example.test/v.mp4", 1200, now = 1_000L, ttlMs = 60_000)
        val pinnedV6 = SmartDns.preferPinned("example.test", listOf(v4a, v4b, v6a, v6b), now = 2_000L)
        check("pinned IPv6 address goes first when it was faster", pinnedV6.first() == v6b, pinnedV6.toString())
        val goneAddress = SmartDns.preferPinned("example.test", listOf(v4a, v6a), now = 2_000L)
        check("pin not in fresh DNS answer is ignored", goneAddress == listOf(v4a, v6a), goneAddress.toString())
        val afterTtl = SmartDns.preferPinned("example.test", listOf(v6a, v4a, v4b), now = 200_000L)
        check("pin expires after TTL", afterTtl == listOf(v4a, v4b, v6a) && SmartDns.pinned("example.test", now = 200_000L) == null)
        SmartDns.clearPins()

        println("== SmartDnsProbe: best address by measured rate ==")
        val dSlow = SmartDnsProbe.Sample(v4a, true, TEST_CHUNK.toLong(), 320, 200, 0)
        val dFast = SmartDnsProbe.Sample(v4b, true, TEST_CHUNK.toLong(), 20, 3200, 1)
        check("highest measured rate wins", SmartDnsProbe.best(listOf(dSlow, dFast))?.first == v4b)
        val dTieA = SmartDnsProbe.Sample(v4a, true, 1000, 10, 100, 0)
        val dTieB = SmartDnsProbe.Sample(v4b, true, 1000, 10, 100, 1)
        check("tie keeps the earlier address", SmartDnsProbe.best(listOf(dTieA, dTieB))?.first == v4a)
        check(
            "failed addresses are ignored",
            SmartDnsProbe.best(
                listOf(
                    SmartDnsProbe.Sample(v4a, false, 0, 1, 0, 0),
                    SmartDnsProbe.Sample(v4b, true, 0, 10, 0, 1),
                ),
            ) == null,
        )
        check("no samples -> null", SmartDnsProbe.best(emptyList()) == null)

        println("== StreamRetryRule: stall reconnect retries ==")
        check(
            "a read timeout gets a retry delay",
            StreamRetryRule.delayMsFor(1, java.net.SocketTimeoutException()) == 1_000L,
        )
        check(
            "retry delay grows and stops at the cap",
            StreamRetryRule.delayMsFor(4, java.io.IOException()) == 4_000L &&
                StreamRetryRule.delayMsFor(6, java.io.IOException()) == StreamRetryRule.MAX_DELAY_MS,
        )
        check(
            "retries stop after the limit",
            StreamRetryRule.delayMsFor(StreamRetryRule.MAX_RETRIES + 1, java.io.IOException()) == null,
        )
        check(
            "HTTP 403/404 (expired link) are not temporary",
            !StreamRetryRule.isTemporaryHttpCode(403) && !StreamRetryRule.isTemporaryHttpCode(404),
        )
        check(
            "HTTP 408/429/5xx are temporary",
            StreamRetryRule.isTemporaryHttpCode(408) &&
                StreamRetryRule.isTemporaryHttpCode(429) &&
                StreamRetryRule.isTemporaryHttpCode(503),
        )
        check(
            "a non-network error is not retried",
            StreamRetryRule.delayMsFor(1, IllegalStateException("bad")) == null,
        )

        println("== QualityOrder: higher resolution, larger file, then HQ ==")
        val hq = "ADH - HubCloud - 1080P x264 HQ - 1.41 GB"
        val tenBit = "ADH - HubCloud - 1080P x265 10bit - 166.33 MB"
        val hqNoSize = "ADH - HubCloud - 1080P x265 10bit HQ"
        val tenBitNoSize = "ADH - HubCloud - 1080P x265 10bit"
        val hd = "ADH - HubCloud - 720P x264 HQ - 1.41 GB"
        check("HQ 1.41 GB comes before 10bit 166 MB", QualityOrder.labelOrder.compare(hq, tenBit) < 0)
        check("HQ comes before 10bit when sizes are absent", QualityOrder.labelOrder.compare(hqNoSize, tenBitNoSize) < 0)
        check("1080p stays before 720p even when 720p has a bigger size", QualityOrder.labelOrder.compare(tenBit, hd) < 0)
        check("size units are compared correctly", QualityOrder.sizeBytes("1.41 GB") > QualityOrder.sizeBytes("900 MB"))

        // WARM-UP: the first HTTP call in a fresh JVM pays class loading and
        // connection setup (about 1.5 s on a cold box). The app is always warm
        // here (resolution already used OkHttp), so warm the test client first
        // and keep the measured windows out of that one-time cost.
        val warmMs = timed {
            StreamSpeedTest.pick(listOf(cSlow, cFast), windowMs = 14_000, chunkBytes = TEST_CHUNK)
        }
        println("   warm-up ${warmMs}ms")

        println("== pick(): fastest wins ==")
        val r1 = StreamSpeedTest.pick(listOf(cSlow, cFast), windowMs = 3_000, chunkBytes = TEST_CHUNK)
        check("fast listed last still wins", r1.winner == cFast, "${r1.winner?.label}")

        println("== pick(): early exit ==")
        val took = timed {
            StreamSpeedTest.pick(listOf(cSlow, cFast), windowMs = 3_000, chunkBytes = TEST_CHUNK)
        }
        // The slow link needs 4 x 120 ms = about 480 ms for the chunk; the fast link a few ms.
        check("returns before the slow link could finish (${took}ms)", took < 400, "${took}ms")

        println("== pick(): bad links never win ==")
        val html = cand("/html", "html")
        val dead = cand("/dead", "dead")
        val r2 = StreamSpeedTest.pick(
            listOf(html, dead, cSlow, cFast),
            windowMs = 3_000,
            chunkBytes = TEST_CHUNK,
        )
        check("fast wins over html + dead + slow", r2.winner == cFast, "${r2.winner?.label}")
        val r3 = StreamSpeedTest.pick(listOf(html, dead), windowMs = 450, chunkBytes = TEST_CHUNK)
        check("all bad -> null (caller falls back)", r3.winner == null, "${r3.winner?.label}")
        val r4 = StreamSpeedTest.pick(listOf(html, cSlow), windowMs = 1_500, chunkBytes = TEST_CHUNK)
        check("html is rejected, slow real file wins", r4.winner == cSlow, "${r4.winner?.label}")

        println("== pick(): no test when there is nothing to compare ==")
        val r5 = StreamSpeedTest.pick(listOf(cFast), chunkBytes = TEST_CHUNK)
        check("single link wins without sampling", r5.winner == cFast && r5.samples.isEmpty())
        val hls = cand("/hls", "hls", hls = true)
        val r6 = StreamSpeedTest.pick(listOf(hls), chunkBytes = TEST_CHUNK)
        check("only HLS -> first link, no sampling", r6.winner == hls && r6.samples.isEmpty())
        val r7 = StreamSpeedTest.pick(listOf(hls, cSlow, cFast), windowMs = 3_000, chunkBytes = TEST_CHUNK)
        check("HLS skipped, real fastest wins", r7.winner == cFast, "${r7.winner?.label}")

        println("   samples: " + r1.samples.joinToString { "${it.candidate.label} ok=${it.ok} ${it.bytes}b ${it.ms}ms" })
        println("   early exit took ${took}ms (slow link alone needs about ${4 * SLOW_BLOCK_MS}ms)")
    } finally {
        server.stop()
    }

    println()
    println(if (failures == 0) "PASS — $checks checks" else "FAIL — $failures of $checks checks")
    if (failures != 0) kotlin.system.exitProcess(1)
}
