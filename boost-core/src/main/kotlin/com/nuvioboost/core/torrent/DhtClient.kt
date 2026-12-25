package com.nuvioboost.core.torrent

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight BEP-05 BitTorrent DHT client (KRPC `get_peers` over UDP) for trackerless magnet links.
 *
 * Uses [Bencode] directly so there are no native dependencies or NDK requirements.
 * Always runs on the default (Wi-Fi) network and is automatically skipped for BEP-27 private torrents.
 */
class DhtClient(
    private val bootstrapNodes: List<Pair<String, Int>> = DEFAULT_BOOTSTRAP_NODES,
) {
    private val rng = SecureRandom()
    private val nodeId: ByteArray = ByteArray(20).also { rng.nextBytes(it) }

    fun findPeers(
        infoHash: ByteArray,
        maxQueries: Int = 24,
        timeoutMs: Long = 5_000L,
    ): Set<InetSocketAddress> {
        val foundPeers = linkedSetOf<InetSocketAddress>()
        val visited = ConcurrentHashMap.newKeySet<String>()
        val queue = ArrayDeque<InetSocketAddress>()

        bootstrapNodes.forEach { (host, port) ->
            runCatching {
                val addr = InetAddress.getByName(host)
                val sockAddr = InetSocketAddress(addr, port)
                if (visited.add("${addr.hostAddress}:$port")) queue.addLast(sockAddr)
            }
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var queried = 0

        DatagramSocket().use { socket ->
            socket.soTimeout = 700
            val txIdBytes = ByteArray(2)

            while (queue.isNotEmpty() && queried < maxQueries && System.currentTimeMillis() < deadline) {
                val target = queue.removeFirst()
                rng.nextBytes(txIdBytes)
                val query = encodeGetPeersQuery(txIdBytes, nodeId, infoHash)
                runCatching {
                    socket.send(DatagramPacket(query, query.size, target))
                    queried += 1
                }

                // Drain any replies currently arriving on the socket without blocking long.
                val respBuf = ByteArray(2048)
                val pkt = DatagramPacket(respBuf, respBuf.size)
                val drainUntil = minOf(deadline, System.currentTimeMillis() + 300L)
                while (System.currentTimeMillis() < drainUntil) {
                    val got = runCatching {
                        socket.receive(pkt)
                        respBuf.copyOf(pkt.length)
                    }.getOrNull() ?: break
                    val parsed = parseGetPeersResponse(got)
                    foundPeers.addAll(parsed.peers)
                    parsed.nodes.forEach { node ->
                        val key = "${node.address?.hostAddress}:${node.port}"
                        if (visited.size < 128 && visited.add(key)) {
                            queue.addLast(node)
                        }
                    }
                    if (foundPeers.size >= 40) return foundPeers
                }
            }
        }
        return foundPeers
    }

    data class DhtResponse(
        val peers: List<InetSocketAddress> = emptyList(),
        val nodes: List<InetSocketAddress> = emptyList(),
    )

    companion object {
        val DEFAULT_BOOTSTRAP_NODES = listOf(
            "router.bittorrent.com" to 6881,
            "dht.transmissionbt.com" to 6881,
            "router.utorrent.com" to 6881,
            "dht.libtorrent.org" to 25401,
        )

        fun encodeGetPeersQuery(txId: ByteArray, nodeId: ByteArray, infoHash: ByteArray): ByteArray {
            val args = Bencode.dictOf(
                "id" to Bencode.bytes(nodeId),
                "info_hash" to Bencode.bytes(infoHash),
            )
            return Bencode.encode(
                Bencode.dictOf(
                    "t" to Bencode.bytes(txId),
                    "y" to Bencode.str("q"),
                    "q" to Bencode.str("get_peers"),
                    "a" to args,
                ),
            )
        }

        fun parseGetPeersResponse(bytes: ByteArray): DhtResponse {
            val root = runCatching { Bencode.decodeAll(bytes) as? BValue.BDict }.getOrNull()
                ?: return DhtResponse()
            val r = root.getDict("r") ?: return DhtResponse()

            val peers = mutableListOf<InetSocketAddress>()
            r.getList("values")?.forEach { item ->
                val compact = (item as? BValue.BBytes)?.value ?: return@forEach
                peers.addAll(TrackerClient.parseCompactIpv4Peers(compact))
            }

            val nodes = r.getBytes("nodes")?.let(::parseCompactNodes).orEmpty()
            return DhtResponse(peers = peers, nodes = nodes)
        }

        /** Parse BEP-05 compact IPv4 node info: repeated 26-byte `(20-byte id, 4-byte ip, 2-byte port)`. */
        fun parseCompactNodes(bytes: ByteArray): List<InetSocketAddress> {
            val out = mutableListOf<InetSocketAddress>()
            var i = 0
            while (i + 26 <= bytes.size) {
                val ipBytes = bytes.copyOfRange(i + 20, i + 24)
                val port = ((bytes[i + 24].toInt() and 0xFF) shl 8) or (bytes[i + 25].toInt() and 0xFF)
                if (port in 1..65535) {
                    runCatching {
                        out.add(InetSocketAddress(InetAddress.getByAddress(ipBytes), port))
                    }
                }
                i += 26
            }
            return out
        }
    }
}
