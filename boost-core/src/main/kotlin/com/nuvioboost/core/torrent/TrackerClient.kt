package com.nuvioboost.core.torrent

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Announces to HTTP/HTTPS trackers and UDP trackers (BEP-15) to discover peers.
 * Always runs over the default (Wi-Fi) network to avoid wasting mobile quota on tracker chatter.
 */
class TrackerClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    private val rng = SecureRandom()

    fun announceAll(
        trackers: List<String>,
        infoHash: ByteArray,
        peerId: ByteArray,
        port: Int,
        left: Long,
        isPrivate: Boolean,
    ): Set<InetSocketAddress> {
        val list = if (isPrivate) trackers.take(1) else trackers.ifEmpty { TorrentMetadataParser.DEFAULT_PUBLIC_TRACKERS }
        val peers = linkedSetOf<InetSocketAddress>()
        list.take(12).forEach { url ->
            val found = runCatching {
                when {
                    url.startsWith("http://", true) || url.startsWith("https://", true) ->
                        announceHttp(url, infoHash, peerId, port, left)
                    url.startsWith("udp://", true) ->
                        announceUdp(url, infoHash, peerId, port, left)
                    else -> emptyList()
                }
            }.getOrElse { emptyList() }
            peers.addAll(found)
        }
        return peers
    }

    private fun announceHttp(
        trackerUrl: String,
        infoHash: ByteArray,
        peerId: ByteArray,
        port: Int,
        left: Long,
    ): List<InetSocketAddress> {
        val sep = if (trackerUrl.contains('?')) "&" else "?"
        val url = buildString {
            append(trackerUrl)
            append(sep)
            append("info_hash=").append(percentEncodeRaw(infoHash))
            append("&peer_id=").append(percentEncodeRaw(peerId))
            append("&port=").append(port)
            append("&uploaded=0&downloaded=0&left=").append(left.coerceAtLeast(0L))
            append("&compact=1&numwant=50&event=started")
        }
        val req = Request.Builder().url(url).header("User-Agent", "NuvioBoost/0.1").build()
        httpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("Tracker HTTP ${res.code}")
            val bytes = res.body?.bytes() ?: return emptyList()
            val dict = Bencode.decodeAll(bytes) as? BValue.BDict ?: return emptyList()
            if (dict.getString("failure reason") != null) return emptyList()
            return parsePeersFromBencode(dict["peers"])
        }
    }

    private fun announceUdp(
        trackerUrl: String,
        infoHash: ByteArray,
        peerId: ByteArray,
        port: Int,
        left: Long,
    ): List<InetSocketAddress> {
        val uri = URI(trackerUrl)
        val host = uri.host ?: return emptyList()
        val trackerPort = if (uri.port > 0) uri.port else 80
        val addr = InetAddress.getByName(host)

        DatagramSocket().use { socket ->
            socket.soTimeout = 4000
            // 1. BEP-15 Connect
            val tx1 = rng.nextInt()
            val connectBuf = ByteBuffer.allocate(16)
                .putLong(0x41727101980L)
                .putInt(0) // action=connect
                .putInt(tx1)
            val connectBytes = connectBuf.array()
            socket.send(DatagramPacket(connectBytes, connectBytes.size, addr, trackerPort))

            val resp1 = ByteArray(64)
            val pkt1 = DatagramPacket(resp1, resp1.size)
            socket.receive(pkt1)
            if (pkt1.length < 16) return emptyList()
            val r1 = ByteBuffer.wrap(resp1, 0, pkt1.length)
            if (r1.int != 0 || r1.int != tx1) return emptyList()
            val connectionId = r1.long

            // 2. BEP-15 Announce
            val tx2 = rng.nextInt()
            val annBuf = ByteBuffer.allocate(98)
                .putLong(connectionId)
                .putInt(1) // action=announce
                .putInt(tx2)
                .put(infoHash)
                .put(peerId)
                .putLong(0L) // downloaded
                .putLong(left.coerceAtLeast(0L))
                .putLong(0L) // uploaded
                .putInt(2) // event=started
                .putInt(0) // ip=default
                .putInt(rng.nextInt()) // key
                .putInt(50) // num_want
                .putShort(port.toShort())
            val annBytes = annBuf.array()
            socket.send(DatagramPacket(annBytes, annBytes.size, addr, trackerPort))

            val resp2 = ByteArray(2048)
            val pkt2 = DatagramPacket(resp2, resp2.size)
            socket.receive(pkt2)
            if (pkt2.length < 20) return emptyList()
            val r2 = ByteBuffer.wrap(resp2, 0, pkt2.length)
            if (r2.int != 1 || r2.int != tx2) return emptyList()
            r2.int // interval
            r2.int // leechers
            r2.int // seeders

            val peerBytes = ByteArray(pkt2.length - 20)
            r2.get(peerBytes)
            return parseCompactIpv4Peers(peerBytes)
        }
    }

    companion object {
        fun parsePeersFromBencode(value: BValue?): List<InetSocketAddress> = when (value) {
            is BValue.BBytes -> parseCompactIpv4Peers(value.value)
            is BValue.BList -> value.items.mapNotNull { item ->
                val d = item as? BValue.BDict ?: return@mapNotNull null
                val ip = d.getString("ip") ?: return@mapNotNull null
                val p = d.getLong("port")?.toInt() ?: return@mapNotNull null
                runCatching { InetSocketAddress(InetAddress.getByName(ip), p) }.getOrNull()
            }
            else -> emptyList()
        }

        fun parseCompactIpv4Peers(bytes: ByteArray): List<InetSocketAddress> {
            val out = mutableListOf<InetSocketAddress>()
            var i = 0
            while (i + 6 <= bytes.size) {
                val ipBytes = bytes.copyOfRange(i, i + 4)
                val port = ((bytes[i + 4].toInt() and 0xFF) shl 8) or (bytes[i + 5].toInt() and 0xFF)
                if (port > 0) {
                    runCatching {
                        out.add(InetSocketAddress(InetAddress.getByAddress(ipBytes), port))
                    }
                }
                i += 6
            }
            return out
        }

        fun percentEncodeRaw(bytes: ByteArray): String = buildString(bytes.size * 3) {
            bytes.forEach { b ->
                val v = b.toInt() and 0xFF
                val c = v.toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~') {
                    append(c)
                } else {
                    append("%%%02X".format(v))
                }
            }
        }
    }
}
