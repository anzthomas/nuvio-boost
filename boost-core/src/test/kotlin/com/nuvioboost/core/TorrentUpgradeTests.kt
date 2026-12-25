package com.nuvioboost.core

import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.RelayUse
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.MobileDataBudget
import com.nuvioboost.core.torrent.BValue
import com.nuvioboost.core.torrent.Bencode
import com.nuvioboost.core.torrent.BoostedTorrentEngine
import com.nuvioboost.core.torrent.DhtClient
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.BitSet

class TorrentUpgradeTests {

    private class DummyNetworkProvider : DualNetworkProvider {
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
    fun dhtEncodesGetPeersQueryCorrectly() {
        val txId = byteArrayOf(0x12, 0x34)
        val nodeId = ByteArray(20) { 0x0A }
        val infoHash = ByteArray(20) { 0x0B }

        val encoded = DhtClient.encodeGetPeersQuery(txId, nodeId, infoHash)
        val decoded = Bencode.decodeAll(encoded) as BValue.BDict

        assertEquals("q", decoded.getString("y"))
        assertEquals("get_peers", decoded.getString("q"))
        assertTrue(txId.contentEquals(decoded.getBytes("t")!!))
        val args = decoded.getDict("a")!!
        assertTrue(nodeId.contentEquals(args.getBytes("id")!!))
        assertTrue(infoHash.contentEquals(args.getBytes("info_hash")!!))
    }

    @Test
    fun dhtParsesCompactPeersAndNodes() {
        // One compact IPv4 peer: 203.0.113.10:51413
        val peerBytes = byteArrayOf(203.toByte(), 0, 113, 10, (51413 shr 8).toByte(), (51413 and 0xFF).toByte())
        // One compact 26-byte node: 20-byte id + 198.51.100.7:6881
        val nodeBytes = ByteArray(26).apply {
            for (i in 0 until 20) this[i] = i.toByte()
            this[20] = 198.toByte()
            this[21] = 51
            this[22] = 100
            this[23] = 7
            this[24] = (6881 shr 8).toByte()
            this[25] = (6881 and 0xFF).toByte()
        }

        val resp = Bencode.encode(
            Bencode.dictOf(
                "t" to Bencode.bytes(byteArrayOf(1, 2)),
                "y" to Bencode.str("r"),
                "r" to Bencode.dictOf(
                    "values" to BValue.BList(listOf(Bencode.bytes(peerBytes))),
                    "nodes" to Bencode.bytes(nodeBytes),
                ),
            ),
        )

        val parsed = DhtClient.parseGetPeersResponse(resp)
        assertEquals(1, parsed.peers.size)
        assertEquals("203.0.113.10", parsed.peers[0].address.hostAddress)
        assertEquals(51413, parsed.peers[0].port)

        assertEquals(1, parsed.nodes.size)
        assertEquals("198.51.100.7", parsed.nodes[0].address.hostAddress)
        assertEquals(6881, parsed.nodes[0].port)
    }

    @Test
    fun enforceCacheCapEvictsOldestAndProtectsActive() {
        val tempRoot = Files.createTempDirectory("nuvio_cache_cap_test").toFile()
        val stateDir = Files.createTempDirectory("nuvio_cache_state_test").toFile()
        try {
            val oldest = File(tempRoot, "aaaa").apply { mkdirs() }
            File(oldest, "data.bin").writeBytes(ByteArray(1_000))
            File(oldest, ".last_access").apply {
                writeText("1000")
                setLastModified(1_000L)
            }

            val middle = File(tempRoot, "bbbb").apply { mkdirs() }
            File(middle, "data.bin").writeBytes(ByteArray(1_000))
            File(middle, ".last_access").apply {
                writeText("2000")
                setLastModified(2_000L)
            }

            val active = File(tempRoot, "cccc").apply { mkdirs() }
            File(active, "data.bin").writeBytes(ByteArray(1_000))
            File(active, ".last_access").apply {
                writeText("500") // Even older timestamp, but protected!
                setLastModified(500L)
            }

            val budget = MobileDataBudget(stateDir)
            val registry = SocketCancelRegistry(budget)
            val engine = BoostedTorrentEngine(
                downloadDir = tempRoot,
                network = DummyNetworkProvider(),
                budget = budget,
                registry = registry,
                prefsProvider = { BoostPrefs() },
            )
            try {
                // Cap at 2000 bytes while protecting "cccc" -> should evict "aaaa" only.
                val freed = engine.enforceCacheCap(maxBytes = 2_050L, protectHashHex = "cccc")
                assertTrue(freed >= 1_000L)
                assertFalse("Oldest unprotected folder should be evicted", oldest.exists())
                assertTrue("Newer folder should remain", middle.exists())
                assertTrue("Protected active folder should remain", active.exists())
            } finally {
                engine.close()
            }
        } finally {
            tempRoot.deleteRecursively()
            stateDir.deleteRecursively()
        }
    }

    @Test
    fun resumeBitfieldRoundTripAndPrefsCacheCap() {
        val tempFile = Files.createTempFile("resume_test", ".bits").toFile()
        try {
            val original = BitSet(64).apply {
                set(0)
                set(5)
                set(19)
                set(63)
            }
            tempFile.writeBytes(original.toByteArray())
            val restored = BitSet.valueOf(tempFile.readBytes())
            assertEquals(original, restored)
            assertEquals(5_000_000_000L, BoostPrefs(maxTorrentCacheGb = 5).maxTorrentCacheBytes)
            assertEquals(0L, BoostPrefs(maxTorrentCacheGb = 0).maxTorrentCacheBytes)
        } finally {
            tempFile.delete()
        }
    }
}
