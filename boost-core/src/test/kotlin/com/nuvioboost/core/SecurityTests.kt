package com.nuvioboost.core

import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.RelayUse
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.MobileDataBudget
import com.nuvioboost.core.proxy.LocalBoostServer
import com.nuvioboost.core.torrent.BoostedTorrentEngine
import com.nuvioboost.core.update.AppUpdateChecker
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.file.Files

class SecurityTests {

    private class DummyProvider : DualNetworkProvider {
        override val wifiHttpClient: OkHttpClient = OkHttpClient()
        override fun isMobileBoostActive(): Boolean = false
        override fun openWifiSocket(host: String, port: Int, connectTimeoutMs: Int): Socket =
            throw UnsupportedOperationException()
        override fun openMobileSocket(
            host: String,
            port: Int,
            connectTimeoutMs: Int,
            usage: RelayUse,
        ): Pair<Socket, SocketCancelRegistry.Ticket> = throw UnsupportedOperationException()
        override fun mobileHttpClientOrNull(): OkHttpClient? = null
    }

    @Test
    fun localBoostServerEnforcesTokenHostAndNoWildcardCors() {
        val stateDir = Files.createTempDirectory("nuvio_sec_state").toFile()
        val dlDir = Files.createTempDirectory("nuvio_sec_dl").toFile()
        val budget = MobileDataBudget(stateDir)
        val registry = SocketCancelRegistry(budget)
        val engine = BoostedTorrentEngine(dlDir, DummyProvider(), budget, registry, { BoostPrefs() })
        val server = LocalBoostServer(
            requestedPort = 0,
            network = DummyProvider(),
            budget = budget,
            registry = registry,
            torrentEngine = engine,
            upstreamProvider = { emptyList() },
            prefsProvider = { BoostPrefs() },
            boostStateProvider = { "off" },
            sessionToken = "secret-token",
        )
        try {
            // 1. /api/status without token -> 403
            val statusResp = rawHttp("127.0.0.1", server.port, "GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\n\r\n")
            assertTrue("Expected 403 on unauth /api/status, got: $statusResp", statusResp.startsWith("HTTP/1.1 403"))
            assertFalse("Must not send wildcard CORS", statusResp.contains("Access-Control-Allow-Origin: *", ignoreCase = true))

            // 2. /api/wrap without token -> 403
            val wrapResp = rawHttp("127.0.0.1", server.port, "GET /api/wrap?url=https://example.com HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\n\r\n")
            assertTrue("Expected 403 on unauth /api/wrap, got: $wrapResp", wrapResp.startsWith("HTTP/1.1 403"))

            // 3. DNS rebinding Host header -> 403
            val rebindResp = rawHttp("127.0.0.1", server.port, "GET /manifest.json HTTP/1.1\r\nHost: evil.example.com\r\n\r\n")
            assertTrue("Expected 403 on foreign Host header, got: $rebindResp", rebindResp.startsWith("HTTP/1.1 403"))

            // 4. Valid token on /api/status -> 200
            val okResp = rawHttp("127.0.0.1", server.port, "GET /api/status?token=secret-token HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\n\r\n")
            assertTrue("Expected 200 on auth /api/status, got: $okResp", okResp.startsWith("HTTP/1.1 200"))

            // 5. SSRF loopback blocked on /boost
            val ssrfResp = rawHttp(
                "127.0.0.1",
                server.port,
                "GET /boost?token=secret-token&url=http%3A%2F%2F127.0.0.1%3A22%2F HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\n\r\n",
            )
            assertTrue("Expected 403 on SSRF target, got: $ssrfResp", ssrfResp.startsWith("HTTP/1.1 403"))
        } finally {
            server.close()
            engine.close()
            stateDir.deleteRecursively()
            dlDir.deleteRecursively()
        }
    }

    @Test
    fun updateUrlAllowlistBlocksHttpAndForeignHosts() {
        assertTrue(AppUpdateChecker.isAllowedUpdateUrl("https://github.com/anzthomas/nuvio-boost/releases/download/v0.6.2/app.apk"))
        assertTrue(AppUpdateChecker.isAllowedUpdateUrl("https://objects.githubusercontent.com/abc/app.apk"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("http://github.com/anzthomas/nuvio-boost/app.apk"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("https://evil.example.com/app.apk"))
    }

    @Test
    fun torrentRemoveRejectsPathTraversal() {
        val parent = Files.createTempDirectory("nuvio_trav_parent").toFile()
        val dlDir = File(parent, "torrents").apply { mkdirs() }
        val victim = File(parent, "victim").apply { mkdirs() }
        File(victim, "keep.txt").writeText("safe")
        val stateDir = Files.createTempDirectory("nuvio_trav_state").toFile()
        val budget = MobileDataBudget(stateDir)
        val registry = SocketCancelRegistry(budget)
        val engine = BoostedTorrentEngine(dlDir, DummyProvider(), budget, registry, { BoostPrefs() })
        try {
            engine.remove("../victim")
            assertTrue("Victim folder must not be deleted", File(victim, "keep.txt").exists())
            assertEquals(0, engine.listSnapshots().size)
        } finally {
            engine.close()
            parent.deleteRecursively()
            stateDir.deleteRecursively()
        }
    }

    private fun rawHttp(host: String, port: Int, request: String): String {
        Socket(host, port).use { s ->
            s.soTimeout = 3_000
            s.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            s.getOutputStream().flush()
            return s.getInputStream().bufferedReader().readText()
        }
    }
}
