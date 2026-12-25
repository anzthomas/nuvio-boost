package com.nuvioboost.core.torrent

import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest

data class TorrentFileEntry(
    val index: Int,
    val path: String,
    val length: Long,
    val offset: Long,
) {
    val endOffset: Long get() = offset + length
}

data class TorrentInfo(
    val infoHash: ByteArray,
    val name: String,
    val pieceLength: Int,
    val pieceHashes: List<ByteArray>,
    val files: List<TorrentFileEntry>,
    val totalLength: Long,
    val isPrivate: Boolean,
    val rawInfoBytes: ByteArray,
    val trackers: List<String>,
    val webSeeds: List<String>,
) {
    val infoHashHex: String get() = infoHash.joinToString("") { "%02x".format(it) }
    val pieceCount: Int get() = pieceHashes.size

    fun pieceLengthOf(index: Int): Int {
        if (index < 0 || index >= pieceCount) return 0
        if (index == pieceCount - 1) {
            val rem = totalLength - index.toLong() * pieceLength.toLong()
            return rem.toInt()
        }
        return pieceLength
    }

    fun pieceRangeForFile(fileIndex: Int): IntRange {
        val f = files[fileIndex]
        if (f.length == 0L) return 0..-1
        val first = (f.offset / pieceLength.toLong()).toInt()
        val last = ((f.endOffset - 1L) / pieceLength.toLong()).toInt()
        return first..last
    }

    override fun equals(other: Any?): Boolean = other is TorrentInfo && infoHash.contentEquals(other.infoHash)
    override fun hashCode(): Int = infoHash.contentHashCode()
}

data class MagnetUri(
    val infoHash: ByteArray,
    val displayName: String?,
    val trackers: List<String>,
    val webSeeds: List<String>,
    val selectOnly: List<Int>?,
) {
    val infoHashHex: String get() = infoHash.joinToString("") { "%02x".format(it) }
    override fun equals(other: Any?): Boolean = other is MagnetUri && infoHash.contentEquals(other.infoHash)
    override fun hashCode(): Int = infoHash.contentHashCode()
}

object TorrentMetadataParser {
    val DEFAULT_PUBLIC_TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://explodie.org:6969/announce",
        "http://tracker.opentrackr.org:1337/announce",
    )

    fun parseTorrentFile(data: ByteArray): TorrentInfo {
        val root = Bencode.decodeAll(data) as? BValue.BDict
            ?: throw IOException("Invalid .torrent root dictionary")
        val infoDict = root.getDict("info") ?: throw IOException("Missing info dictionary in .torrent")
        val rawRange = infoDict.rawRange ?: throw IOException("Missing raw info range")
        val rawInfo = data.copyOfRange(rawRange.first, rawRange.last + 1)
        val infoHash = sha1(rawInfo)

        val trackers = linkedSetOf<String>()
        root.getString("announce")?.takeIf { it.isNotBlank() }?.let { trackers.add(it) }
        root.getList("announce-list")?.forEach { tier ->
            (tier as? BValue.BList)?.items?.forEach { entry ->
                (entry as? BValue.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }?.let { trackers.add(it) }
            }
        }

        val webSeeds = linkedSetOf<String>()
        when (val ul = root["url-list"]) {
            is BValue.BBytes -> ul.asUtf8().trim().takeIf { isValidWebSeed(it) }?.let { webSeeds.add(it) }
            is BValue.BList -> ul.items.forEach { item ->
                (item as? BValue.BBytes)?.asUtf8()?.trim()?.takeIf { isValidWebSeed(it) }?.let { webSeeds.add(it) }
            }
            else -> Unit
        }

        return parseInfoDict(
            infoDict = infoDict,
            rawInfo = rawInfo,
            infoHash = infoHash,
            trackers = trackers.toList(),
            webSeeds = webSeeds.toList(),
        )
    }

    fun parseInfoBytes(
        rawInfo: ByteArray,
        expectedInfoHash: ByteArray?,
        trackers: List<String>,
        webSeeds: List<String>,
    ): TorrentInfo {
        val hash = sha1(rawInfo)
        if (expectedInfoHash != null && !hash.contentEquals(expectedInfoHash)) {
            throw IOException("Metadata SHA-1 mismatch")
        }
        val infoDict = Bencode.decodeAll(rawInfo) as? BValue.BDict
            ?: throw IOException("Invalid info dictionary")
        return parseInfoDict(infoDict, rawInfo, hash, trackers, webSeeds)
    }

    private fun parseInfoDict(
        infoDict: BValue.BDict,
        rawInfo: ByteArray,
        infoHash: ByteArray,
        trackers: List<String>,
        webSeeds: List<String>,
    ): TorrentInfo {
        val name = infoDict.getString("name.utf-8") ?: infoDict.getString("name") ?: infoHashHex(infoHash)
        val pieceLength = infoDict.getLong("piece length")?.toInt()
            ?: throw IOException("Missing piece length")
        if (pieceLength <= 0) throw IOException("Invalid piece length: $pieceLength")

        val piecesBytes = infoDict.getBytes("pieces") ?: throw IOException("Missing pieces field")
        if (piecesBytes.size % 20 != 0) throw IOException("Corrupt pieces length: ${piecesBytes.size}")
        val pieceHashes = (0 until piecesBytes.size step 20).map { i ->
            piecesBytes.copyOfRange(i, i + 20)
        }

        val isPrivate = (infoDict.getLong("private") ?: 0L) == 1L
        val files = mutableListOf<TorrentFileEntry>()
        var offset = 0L

        val fileList = infoDict.getList("files")
        if (fileList != null) {
            fileList.forEachIndexed { idx, entry ->
                val fd = entry as? BValue.BDict ?: throw IOException("Invalid file entry $idx")
                val length = fd.getLong("length") ?: throw IOException("Missing file length $idx")
                val parts = (fd.getList("path.utf-8") ?: fd.getList("path"))
                    ?.mapNotNull { (it as? BValue.BBytes)?.asUtf8() }
                    ?: listOf("file_$idx")
                val safePath = parts.joinToString("/") { sanitizeSegment(it) }
                files.add(TorrentFileEntry(idx, safePath, length, offset))
                offset += length
            }
        } else {
            val length = infoDict.getLong("length") ?: throw IOException("Missing single-file length")
            files.add(TorrentFileEntry(0, sanitizeSegment(name), length, 0L))
            offset = length
        }

        return TorrentInfo(
            infoHash = infoHash,
            name = name,
            pieceLength = pieceLength,
            pieceHashes = pieceHashes,
            files = files,
            totalLength = offset,
            isPrivate = isPrivate,
            rawInfoBytes = rawInfo,
            trackers = trackers,
            webSeeds = webSeeds,
        )
    }

    fun parseMagnet(uri: String): MagnetUri {
        val trimmed = uri.trim()
        if (!trimmed.startsWith("magnet:?", ignoreCase = true)) {
            throw IOException("Not a magnet URI")
        }
        val query = trimmed.substringAfter('?')
        var infoHash: ByteArray? = null
        var dn: String? = null
        val trackers = linkedSetOf<String>()
        val webSeeds = linkedSetOf<String>()
        var selectOnly: List<Int>? = null

        query.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8").lowercase()
            val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            when (key) {
                "xt" -> {
                    val btih = Regex("urn:btih:([A-Za-z0-9]+)", RegexOption.IGNORE_CASE).find(value)
                        ?.groupValues?.getOrNull(1)
                    if (btih != null) {
                        infoHash = decodeInfoHash(btih)
                    }
                }
                "dn" -> if (value.isNotBlank()) dn = value
                "tr" -> if (value.isNotBlank()) trackers.add(value)
                "ws" -> if (isValidWebSeed(value)) webSeeds.add(value)
                "so" -> selectOnly = parseSelectOnly(value)
            }
        }

        val hash = infoHash ?: throw IOException("Magnet URI missing valid btih info hash")
        return MagnetUri(
            infoHash = hash,
            displayName = dn,
            trackers = trackers.toList(),
            webSeeds = webSeeds.toList(),
            selectOnly = selectOnly,
        )
    }

    fun decodeInfoHash(raw: String): ByteArray {
        val clean = raw.trim()
        return when (clean.length) {
            40 -> hexToBytes(clean)
            32 -> base32Decode(clean)
            else -> throw IOException("Unsupported info hash length: ${clean.length}")
        }
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd hex length" }
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun infoHashHex(hash: ByteArray): String = hash.joinToString("") { "%02x".format(it) }

    fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)

    private fun isValidWebSeed(url: String): Boolean =
        url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun sanitizeSegment(s: String): String =
        s.replace("/", "_").replace("\\", "_").replace("..", "_").ifBlank { "file" }

    private fun parseSelectOnly(value: String): List<Int> {
        val out = mutableListOf<Int>()
        value.split(',').forEach { token ->
            if (token.contains('-')) {
                val parts = token.split('-')
                val a = parts.getOrNull(0)?.toIntOrNull()
                val b = parts.getOrNull(1)?.toIntOrNull()
                if (a != null && b != null && a <= b && b - a <= 10_000) {
                    for (i in a..b) out.add(i)
                }
            } else {
                token.toIntOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    private fun base32Decode(input: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val upper = input.uppercase().trimEnd('=')
        val out = mutableListOf<Byte>()
        var buffer = 0
        var bitsLeft = 0
        for (ch in upper) {
            val idx = alphabet.indexOf(ch)
            if (idx < 0) throw IOException("Invalid base32 char '$ch'")
            buffer = (buffer shl 5) or idx
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}
