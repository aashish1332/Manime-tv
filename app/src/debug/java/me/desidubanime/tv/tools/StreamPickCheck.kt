package me.desidubanime.tv.tools

import kotlinx.coroutines.runBlocking
import me.desidubanime.tv.data.model.ServerGroup
import me.desidubanime.tv.data.model.StreamCandidate
import me.desidubanime.tv.player.PlayOption
import me.desidubanime.tv.player.PlaybackFallback
import me.desidubanime.tv.player.RebufferGuard
import me.desidubanime.tv.player.StreamDns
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

        println("== PlaybackFallback: next same-source quality ==")
        fun opt(label: String, url: String, src: String?) =
            PlayOption(label, ServerGroup.DUB, url, true, true, "HubCloud", src)
        val q1080 = opt("ADH - HubCloud - 1080p", "https://hubcloud.mov/drive/a", "ADH")
        val q720 = opt("ADH - HubCloud - 720p", "https://hubcloud.mov/drive/b", "ADH")
        val q480 = opt("ADH - HubCloud - 480p", "https://hubcloud.mov/drive/c", "ADH")
        val tw = PlayOption("TW - HubCloud - 720p", ServerGroup.DUB, "https://x/redirect/token", true, true, "HubCloud", "TW")
        val menu = listOf(q1080, q720, q480, tw)
        check(
            "failed 1080p falls to 720p",
            PlaybackFallback.nextSameSource(menu, setOf(PlaybackFallback.key(q1080)), q1080) == q720,
        )
        check(
            "failed 1080p+720p falls to 480p",
            PlaybackFallback.nextSameSource(
                menu,
                setOf(PlaybackFallback.key(q1080), PlaybackFallback.key(q720)),
                q720,
            ) == q480,
        )
        check(
            "no lower row left -> null",
            PlaybackFallback.nextSameSource(
                menu,
                setOf(PlaybackFallback.key(q1080), PlaybackFallback.key(q720), PlaybackFallback.key(q480)),
                q480,
            ) == null,
        )
        check(
            "another source is never picked",
            PlaybackFallback.nextSameSource(menu, emptySet(), tw) == null,
        )
        check(
            "current row is skipped",
            PlaybackFallback.nextSameSource(menu, emptySet(), q720) == q480,
        )

        println("== RebufferGuard: seeks never lower quality ==")
        val g = RebufferGuard()
        check(
            "initial buffering before first READY is ignored",
            !g.onState(RebufferGuard.PlayState.BUFFERING, 0, true) &&
                !g.onState(RebufferGuard.PlayState.READY, 60_000, true),
        )
        check(
            "one 8 s stall is not enough",
            !g.onState(RebufferGuard.PlayState.BUFFERING, 61_000, true) &&
                !g.onState(RebufferGuard.PlayState.READY, 69_000, true),
        )
        check(
            "second 8 s stall triggers the lower quality once",
            !g.onState(RebufferGuard.PlayState.BUFFERING, 70_000, true) &&
                g.onState(RebufferGuard.PlayState.READY, 78_000, true) &&
                !g.onState(RebufferGuard.PlayState.BUFFERING, 80_000, true) &&
                !g.onState(RebufferGuard.PlayState.READY, 120_000, true),
        )
        val s = RebufferGuard()
        check("seek test starts playing", !s.onState(RebufferGuard.PlayState.READY, 0, true))
        s.onSeek()
        check(
            "buffering after a seek is ignored (20 s)",
            !s.onState(RebufferGuard.PlayState.BUFFERING, 1_000, true) &&
                !s.onState(RebufferGuard.PlayState.READY, 21_000, true),
        )
        check("buffering starts before the seek event", !s.onState(RebufferGuard.PlayState.BUFFERING, 22_000, true))
        s.onSeek()
        check("seek event mid-buffer still ignores it", !s.onState(RebufferGuard.PlayState.READY, 45_000, true))
        s.onSeek()
        check(
            "another 25 s seek buffer is ignored too",
            !s.onState(RebufferGuard.PlayState.BUFFERING, 46_000, true) &&
                !s.onState(RebufferGuard.PlayState.READY, 71_000, true),
        )
        check(
            "real stalls after the seek still count",
            !s.onState(RebufferGuard.PlayState.BUFFERING, 72_000, true) &&
                !s.onState(RebufferGuard.PlayState.READY, 80_000, true) &&
                !s.onState(RebufferGuard.PlayState.BUFFERING, 81_000, true) &&
                s.onState(RebufferGuard.PlayState.READY, 89_000, true),
        )
        val once = RebufferGuard()
        check("one 30 s stall triggers on its own", !once.onState(RebufferGuard.PlayState.READY, 0, true))
        check(
            "long single stall fires",
            !once.onState(RebufferGuard.PlayState.BUFFERING, 1_000, true) &&
                once.onState(RebufferGuard.PlayState.READY, 31_000, true),
        )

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
