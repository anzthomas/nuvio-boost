package com.nuvioboost.core

import com.nuvioboost.core.addon.StremioAddonProxy
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.hls.HlsDashRewriter
import com.nuvioboost.core.http.BoostedHttpDownloader
import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.HttpClientFactory
import com.nuvioboost.core.net.LocalSocks5Relay
import com.nuvioboost.core.net.PublicAddressFilter
import com.nuvioboost.core.net.RelayUse
import com.nuvioboost.core.net.SkipHostRules
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostInputs
import com.nuvioboost.core.policy.BoostPeriod
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.BoostState
import com.nuvioboost.core.policy.MobileDataBudget
import com.nuvioboost.core.proxy.LocalBoostServer
import com.nuvioboost.core.torrent.Bencode
import com.nuvioboost.core.torrent.BoostedTorrentEngine
import com.nuvioboost.core.torrent.TorrentMetadataParser
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BoostCoreTests {

    @Test
    fun policyBlockerPrecedenceAndThermalHysteresis() {
        val base = BoostInputs(enabled = true, wanted = true, onWifi = true)
        assertNull(BoostPolicy.blocker(base))
        assertTrue(BoostPolicy.wantsCellular(base))
        assertEquals(BoostState.BOOSTING, BoostPolicy.state(base, handleSet = true, unavailable = false))
        assertEquals(BoostState.WAITING, BoostPolicy.state(base, handleSet = false, unavailable = false))
        assertEquals(BoostState.MOBILE_FAILING, BoostPolicy.state(base, handleSet = true, unavailable = false, mobileFailing = true))

        assertEquals(BoostState.OFF, BoostPolicy.blocker(base.copy(enabled = false)))
        assertEquals(BoostState.VPN, BoostPolicy.blocker(base.copy(vpn = true, roaming = true)))
        assertEquals(BoostState.ROAMING, BoostPolicy.blocker(base.copy(roaming = true, dataSaver = true)))
        assertEquals(BoostState.DATA_SAVER, BoostPolicy.blocker(base.copy(dataSaver = true, batterySaver = true)))
        assertEquals(BoostState.BATTERY_SAVER, BoostPolicy.blocker(base.copy(batterySaver = true, hot = true)))
        assertEquals(BoostState.HOT, BoostPolicy.blocker(base.copy(hot = true, capHit = true)))
        assertEquals(BoostState.LIMIT, BoostPolicy.blocker(base.copy(capHit = true)))
        assertEquals(BoostState.CHARGING, BoostPolicy.blocker(base.copy(chargingOnly = true, charging = false)))

        // Thermal hysteresis: trip >= 3, stay true at 2, clear < 2
        assertFalse(BoostPolicy.isHot(false, 2))
        assertTrue(BoostPolicy.isHot(false, 3))
        assertTrue(BoostPolicy.isHot(true, 2))
        assertFalse(BoostPolicy.isHot(true, 1))
    }

    @Test
    fun budgetPersistsLeaseResistsClockRollbackAndRespectsEpoch() {
        val dir = Files.createTempDirectory("boost-budget").toFile()
        try {
            var today = LocalDate.of(2026, 12, 25)
            val b1 = MobileDataBudget(dir) { today }
            b1.setLimit(5_000_000L, BoostPeriod.DAY, 1)

            val g1 = b1.take(1_000_000L)
            assertEquals(1_000_000L, g1.bytes)
            assertTrue(b1.snapshot().usedBytes >= 1_030_000L)

            // Reload from disk simulates restart
            val b2 = MobileDataBudget(dir) { today }
            b2.setLimit(5_000_000L, BoostPeriod.DAY, 1)
            assertEquals(5_000_000L, b2.snapshot().usedBytes) // entire 5MB lease saved durably

            // Next day starts fresh at 0
            today = LocalDate.of(2026, 12, 26)
            val b3 = MobileDataBudget(dir) { today }
            b3.setLimit(5_000_000L, BoostPeriod.DAY, 1)
            assertEquals(0L, b3.snapshot().usedBytes)

            // Rolling clock back restores previous day's count
            today = LocalDate.of(2026, 12, 25)
            assertEquals(5_000_000L, b3.snapshot().usedBytes)

            // Stale grant from before reset cannot refund into reset period
            b3.reset()
            assertEquals(0L, b3.snapshot().usedBytes)
            b3.giveBack(g1, 0L)
            assertEquals(0L, b3.snapshot().usedBytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun publicIpAndSkipHostRulesMatchMaglev() {
        assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("127.0.0.1")))
        assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("10.0.0.5")))
        assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("192.168.1.2")))
        assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("100.64.1.1")))
        assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("172.16.0.1")))
        assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("::ffff:192.168.0.1")))
        assertTrue(PublicAddressFilter.isPublic(InetAddress.getByName("1.1.1.1")))
        assertTrue(PublicAddressFilter.isPublic(InetAddress.getByName("8.8.8.8")))

        assertNotNull(SkipHostRules.skipReason("rr1---sn.googlevideo.com"))
        assertNotNull(SkipHostRules.skipReason("download.real-debrid.com"))
        assertNull(SkipHostRules.skipReason("download.real-debrid.com", allowAuthenticatedOrDebrid = true))
        assertNotNull(SkipHostRules.skipReason("cdn.example.com", mapOf("Cookie" to "a=b")))
        assertNull(SkipHostRules.skipReason("cdn.example.com"))
    }

    @Test
    fun socketRegistryCancelsOnHandleClearAndSeparatesPeerFailures() {
        val dir = Files.createTempDirectory("boost-reg").toFile()
        try {
            val budget = MobileDataBudget(dir)
            val reg = SocketCancelRegistry(budget)
            reg.setNetworkHandle(101L)
            val t = reg.register()!!
            val cancelled = AtomicBoolean(false)
            t.onCancel { cancelled.set(true) }

            // Peer failures must NOT trip mobileFailing
            repeat(5) { reg.recordConnectFailure(101L, RelayUse.PEERS) }
            assertFalse(reg.isMobileFailing())

            // Download failures DO trip mobileFailing
            repeat(3) { reg.recordConnectFailure(101L, RelayUse.DOWNLOADS) }
            assertTrue(reg.isMobileFailing())

            // Clearing handle cancels active tickets immediately
            reg.setNetworkHandle(0L)
            assertTrue(cancelled.get())
            t.close()

            // 3 bind failures drop handle automatically
            reg.setNetworkHandle(202L)
            reg.recordBindResult(202L, false, errno = 13)
            reg.recordBindResult(202L, false, errno = 13)
            assertTrue(reg.isNetworkOn())
            reg.recordBindResult(202L, false, errno = 13)
            assertFalse(reg.isNetworkOn())
            assertTrue(reg.isBindFailed())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hlsAndDashRewriterProxiesSegmentsAndKeys() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXT-X-MAP:URI="init.mp4"
            seg0.ts
            https://cdn.other.test/seg1.ts
        """.trimIndent()
        val (rewritten, segs) = HlsDashRewriter.rewriteM3u8(m3u8, "https://video.test/live/index.m3u8") { u ->
            "http://127.0.0.1:8765/hls-seg?url=$u"
        }
        assertEquals(listOf("https://video.test/live/seg0.ts", "https://cdn.other.test/seg1.ts"), segs)
        assertTrue(rewritten.contains("""URI="http://127.0.0.1:8765/hls-seg?url=https://video.test/live/key.bin""""))
        assertTrue(rewritten.contains("""URI="http://127.0.0.1:8765/hls-seg?url=https://video.test/live/init.mp4""""))

        val mpd = """<MPD><BaseURL>https://cdn.test/v1/</BaseURL><SegmentURL media="seg1.m4s"/></MPD>"""
        val outMpd = HlsDashRewriter.rewriteMpd(mpd, "https://cdn.test/v1/manifest.mpd") { "http://127.0.0.1:8765/seg?u=$it" }
        assertTrue(outMpd.contains("<BaseURL>http://127.0.0.1:8765/seg?u=https://cdn.test/v1/</BaseURL>"))
        assertTrue(outMpd.contains("""media="http://127.0.0.1:8765/seg?u=https://cdn.test/v1/seg1.m4s""""))
    }

    @Test
    fun bencodeTorrentAndMagnetParsing() {
        val sample = ByteArray(40 * 1024) { (it * 31).toByte() }
        val torrentBytes = makeSingleFileTorrent("demo.mp4", sample, 16 * 1024, isPrivate = true, webSeed = "https://mirror.test/demo.mp4")
        val parsed = TorrentMetadataParser.parseTorrentFile(torrentBytes)
        assertEquals("demo.mp4", parsed.name)
        assertEquals(sample.size.toLong(), parsed.totalLength)
        assertTrue(parsed.isPrivate)
        assertEquals(3, parsed.pieceCount)
        assertEquals(listOf("https://mirror.test/demo.mp4"), parsed.webSeeds)

        val magnet = TorrentMetadataParser.parseMagnet(
            "magnet:?xt=urn:btih:${parsed.infoHashHex}&dn=Demo+Movie&tr=udp%3A%2F%2Ftracker.test%3A80&ws=https%3A%2F%2Fseed.test%2Fdemo.mp4&so=0,2",
        )
        assertEquals(parsed.infoHashHex, magnet.infoHashHex)
        assertEquals("Demo Movie", magnet.displayName)
        assertEquals(listOf("udp://tracker.test:80"), magnet.trackers)
        assertEquals(listOf("https://seed.test/demo.mp4"), magnet.webSeeds)
        assertEquals(listOf(0, 2), magnet.selectOnly)
    }

    @Test
    fun stremioAddonProxyRewritesHttpDebridAndTorrentStreams() {
        val proxy = StremioAddonProxy(
            httpClient = OkHttpClient(),
            upstreamProvider = { listOf(UpstreamAddon("1", "TestAddon", "http://example.test/manifest.json")) },
            prefsProvider = { BoostPrefs(enabled = true) },
            baseUrlProvider = { "http://127.0.0.1:8765" },
            sessionTokenProvider = { "tok123" },
        )
        val json = Json
        val direct = json.parseToJsonElement("""{"name":"Direct","title":"1080p","url":"https://cdn.example.org/movie.mp4","externalUrl":"https://cdn.example.org/movie.mp4","behaviorHints":{"notWebReady":true,"proxyHeaders":{"request":{"Referer":"https://cdn.example.org/"}}}}""").jsonObject
        val outDirect = proxy.rewriteStreamObject(direct, "Test", BoostPrefs(enabled = true), "http://127.0.0.1:8765", "tok123")
        assertTrue(outDirect["url"]!!.jsonPrimitive.content.startsWith("http://127.0.0.1:8765/boost/stream.mp4?token=tok123"))
        assertTrue(outDirect["name"]!!.jsonPrimitive.content.contains("Boost"))
        assertNull(outDirect["externalUrl"])
        val hints = outDirect["behaviorHints"]!!.jsonObject
        assertEquals("false", hints["notWebReady"]!!.jsonPrimitive.content)
        assertNull(hints["proxyHeaders"])

        val debrid = json.parseToJsonElement("""{"name":"RD","url":"https://download.real-debrid.com/d/abc/file.mkv"}""").jsonObject
        val outDebrid = proxy.rewriteStreamObject(debrid, "Test", BoostPrefs(enabled = true), "http://127.0.0.1:8765", "tok123")
        assertTrue(outDebrid["name"]!!.jsonPrimitive.content.contains("Wi-Fi Only"))

        val torrent = json.parseToJsonElement("""{"name":"P2P","title":"4K","infoHash":"0123456789abcdef0123456789abcdef01234567","fileIdx":1,"sources":["tracker:udp://t.test:80"]}""").jsonObject
        val outTorrent = proxy.rewriteStreamObject(torrent, "Test", BoostPrefs(enabled = true), "http://127.0.0.1:8765", "tok123")
        assertTrue(outTorrent["url"]!!.jsonPrimitive.content.startsWith("http://127.0.0.1:8765/torrent/video.mkv?token=tok123"))
        assertNull(outTorrent["infoHash"])
    }

    @Test
    fun boostedHttpDownloaderAndLocalProxyStreamAcrossWifiAndMobile() = runBlocking {
        val dir = Files.createTempDirectory("boost-http-e2e").toFile()
        val payload = ByteArray(5 * 1024 * 1024 + 1337) { i -> ((i * 37) xor (i shr 5)).toByte() }
        val server = RangeTestServer(payload)
        try {
            val budget = MobileDataBudget(dir)
            budget.setLimit(100_000_000L, BoostPeriod.DAY, 1)
            val registry = SocketCancelRegistry(budget).apply { setNetworkHandle(1L) }
            val mobileCalls = AtomicInteger(0)
            val dual = TestDualNetworkProvider(registry, mobileCalls)
            val prefs = BoostPrefs(enabled = true, httpParts = 4)

            // 1. Multi-part boosted download
            val downloader = BoostedHttpDownloader(dual, budget, registry) { prefs }
            val outFile = File(dir, "video.bin")
            val progress = downloader.download(server.url("/video.bin"), emptyMap(), outFile)
            assertEquals(payload.size.toLong(), progress.downloadedBytes)
            assertTrue("Expected mobile bytes > 0, got ${progress.mobileBytes}", progress.mobileBytes > 0L)
            assertTrue("Expected wifi bytes > 0, got ${progress.wifiBytes}", progress.wifiBytes > 0L)
            assertArrayEquals(sha256(payload), sha256(outFile.readBytes()))

            // 2. LocalBoostServer live streaming HTTP 206 proxy
            val torrentEngine = BoostedTorrentEngine(File(dir, "torrents"), dual, budget, registry, { prefs })
            val boostServer = LocalBoostServer(
                requestedPort = 0,
                network = dual,
                budget = budget,
                registry = registry,
                torrentEngine = torrentEngine,
                upstreamProvider = { emptyList() },
                prefsProvider = { prefs },
                boostStateProvider = { "boosting" },
                sessionToken = "secret",
            )
            boostServer.use { bs ->
                val proxyUrl = bs.addonProxy.buildHttpProxyUrl(bs.baseUrl, "secret", server.url("/video.bin"))
                val req = Request.Builder().url(proxyUrl).header("Range", "bytes=0-3145727").build()
                OkHttpClient().newCall(req).execute().use { res ->
                    assertEquals(206, res.code)
                    val got = res.body!!.bytes()
                    assertArrayEquals(payload.copyOfRange(0, 3_145_728), got)
                }

                // 3. End-to-end torrent streaming via BEP-19 web seed across Wi-Fi + mobile!
                val tBytes = makeSingleFileTorrent("stream.mp4", payload.copyOfRange(0, 256 * 1024), 64 * 1024, isPrivate = false, webSeed = server.url("/seed.mp4"))
                val tSession = torrentEngine.addTorrentBytes(tBytes)
                val tUrl = bs.addonProxy.buildTorrentProxyUrl(bs.baseUrl, "secret", tSession.infoHashHex, fileIdx = 0)
                val tReq = Request.Builder().url(tUrl).header("Range", "bytes=0-131071").build()
                OkHttpClient().newCall(tReq).execute().use { res ->
                    assertEquals(206, res.code)
                    val got = res.body!!.bytes()
                    assertArrayEquals(payload.copyOfRange(0, 131_072), got)
                }
            }
            torrentEngine.close()
        } finally {
            server.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun socks5RelayAuthenticatesAndCountsBytes() {
        val dir = Files.createTempDirectory("boost-socks5").toFile()
        val echoData = "hello-over-boost-mobile-relay".toByteArray()
        val echoServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val echoThread = Thread {
            runCatching {
                echoServer.accept().use { s ->
                    s.getOutputStream().write(echoData)
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val budget = MobileDataBudget(dir)
            budget.setLimit(10_000_000L, BoostPeriod.DAY, 1)
            val registry = SocketCancelRegistry(budget).apply { setNetworkHandle(9L) }
            val dual = TestDualNetworkProvider(registry, AtomicInteger(0))
            LocalSocks5Relay(dual, budget, registry).use { relay ->
                Socket("127.0.0.1", relay.port).use { s ->
                    val out = s.getOutputStream()
                    val inp = s.getInputStream()
                    out.write(byteArrayOf(5, 1, 2)); out.flush()
                    assertEquals(5, inp.read()); assertEquals(2, inp.read())

                    val u = relay.peersUser.toByteArray()
                    val p = relay.password.toByteArray()
                    out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
                    assertEquals(1, inp.read()); assertEquals(0, inp.read())

                    val port = echoServer.localPort
                    out.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, (port shr 8).toByte(), (port and 0xFF).toByte()))
                    out.flush()
                    val reply = ByteArray(10)
                    inp.read(reply)
                    assertEquals(0, reply[1].toInt())

                    val got = ByteArray(echoData.size)
                    inp.read(got)
                    assertArrayEquals(echoData, got)
                    assertTrue(registry.totalMobileBytes() >= echoData.size.toLong())
                }
            }
        } finally {
            echoServer.close()
            echoThread.join(1000)
            dir.deleteRecursively()
        }
    }

    private class TestDualNetworkProvider(
        private val registry: SocketCancelRegistry,
        private val mobileCounter: AtomicInteger,
    ) : DualNetworkProvider {
        override val wifiHttpClient: OkHttpClient = HttpClientFactory.buildClient()
        private val mobileClient: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                mobileCounter.incrementAndGet()
                chain.proceed(chain.request())
            }
            .build()

        override fun isMobileBoostActive(): Boolean = registry.isNetworkOn()
        override fun mobileHttpClientOrNull(): OkHttpClient? = if (registry.isNetworkOn()) mobileClient else null
        override fun isAllowedMobileAddress(addr: InetAddress): Boolean = true

        override fun openWifiSocket(host: String, port: Int, connectTimeoutMs: Int): Socket =
            Socket(host, port).apply { tcpNoDelay = true }

        override fun openMobileSocket(
            host: String,
            port: Int,
            connectTimeoutMs: Int,
            usage: RelayUse,
        ): Pair<Socket, SocketCancelRegistry.Ticket> {
            val ticket = registry.register() ?: throw java.io.IOException("no handle")
            val sock = Socket(host, port).apply { tcpNoDelay = true }
            ticket.attach(sock)
            return sock to ticket
        }
    }

    private class RangeTestServer(private val payload: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        private val running = AtomicBoolean(true)
        private val thread = Thread {
            while (running.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        client.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            val path = reqLine.split(' ').getOrNull(1) ?: "/"
                            val data = if (path.startsWith("/seed")) payload.copyOfRange(0, 256 * 1024) else payload
                            var range: String? = null
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
                            }
                            val out = BufferedOutputStream(s.getOutputStream())
                            if (range != null) {
                                val m = Regex("bytes=(\\d+)-(\\d*)").find(range)!!
                                val start = m.groupValues[1].toInt()
                                val end = m.groupValues[2].toIntOrNull()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
                                val slice = data.copyOfRange(start, end + 1)
                                val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Type: video/mp4\r\n" +
                                    "Accept-Ranges: bytes\r\n" +
                                    "Content-Range: bytes $start-$end/${data.size}\r\n" +
                                    "Content-Length: ${slice.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                out.write(hdr.toByteArray())
                                out.write(slice)
                            } else {
                                val hdr = "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: video/mp4\r\n" +
                                    "Accept-Ranges: bytes\r\n" +
                                    "Content-Length: ${data.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                out.write(hdr.toByteArray())
                                out.write(data)
                            }
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        fun url(path: String): String = "http://127.0.0.1:$port$path"

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            thread.join(1000)
        }
    }

    private fun makeSingleFileTorrent(
        name: String,
        content: ByteArray,
        pieceLength: Int,
        isPrivate: Boolean,
        webSeed: String,
    ): ByteArray {
        val hashes = ByteArrayOutputStream()
        var pos = 0
        while (pos < content.size) {
            val end = minOf(pos + pieceLength, content.size)
            hashes.write(TorrentMetadataParser.sha1(content.copyOfRange(pos, end)))
            pos = end
        }
        val infoEntries = linkedMapOf(
            "length" to Bencode.int(content.size.toLong()),
            "name" to Bencode.str(name),
            "piece length" to Bencode.int(pieceLength.toLong()),
            "pieces" to Bencode.bytes(hashes.toByteArray()),
        )
        if (isPrivate) infoEntries["private"] = Bencode.int(1L)
        val root = Bencode.dictOf(
            "info" to com.nuvioboost.core.torrent.BValue.BDict(infoEntries),
            "url-list" to Bencode.list(listOf(Bencode.str(webSeed))),
        )
        return Bencode.encode(root)
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
