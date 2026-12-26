package com.nuvioboost.core.proxy

import com.nuvioboost.core.addon.StremioAddonProxy
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.hls.HlsDashRewriter
import com.nuvioboost.core.hls.HlsSegmentCache
import com.nuvioboost.core.http.BoostedStreamProxy
import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.MobileDataBudget
import com.nuvioboost.core.torrent.BoostedTorrentEngine
import com.nuvioboost.core.torrent.TorrentMetadataParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local loopback HTTP/1.1 server on `127.0.0.1:<port>` that serves:
 * - `/manifest.json`, `/stream/{type}/{id}.json`, `/subtitles/{type}/{id}.json` (Stremio/Nuvio addon)
 * - `/boost?token=...&url=...&h=...` (HTTP byte-range striping + HLS/DASH manifest rewriting)
 * - `/hls-seg?token=...&url=...&h=...` (prefetched dual-network HLS/DASH segments)
 * - `/torrent?token=...&ih=...&file=...&tr=...&ws=...` (seekable dual-network BitTorrent/Magnet stream)
 * - `/api/status` & `/api/wrap` (live stats + optional Nuvio JS plugin integration)
 */
class LocalBoostServer(
    requestedPort: Int,
    private val network: DualNetworkProvider,
    private val budget: MobileDataBudget,
    private val registry: SocketCancelRegistry,
    private val torrentEngine: BoostedTorrentEngine,
    private val upstreamProvider: () -> List<UpstreamAddon>,
    private val prefsProvider: () -> BoostPrefs,
    private val boostStateProvider: () -> String,
    sessionToken: String? = null,
) : Closeable {
    private val json = Json { ignoreUnknownKeys = true }
    val token: String = sessionToken ?: randomToken()
    private val serverSocket: ServerSocket = bindWithFallback(requestedPort)
    val port: Int = serverSocket.localPort
    val baseUrl: String get() = "http://127.0.0.1:$port"
    val manifestUrl: String get() = "$baseUrl/manifest.json"
    val resumePositions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    val streamProxy = BoostedStreamProxy(network, budget, registry, prefsProvider)
    val hlsCache = HlsSegmentCache(network, budget, registry, prefsProvider)
    val addonProxy = StremioAddonProxy(
        httpClient = network.wifiHttpClient,
        upstreamProvider = upstreamProvider,
        prefsProvider = prefsProvider,
        baseUrlProvider = { baseUrl },
        sessionTokenProvider = { token },
    )

    private val running = AtomicBoolean(true)
    private val executor = java.util.concurrent.ThreadPoolExecutor(
        4,
        64,
        30L,
        java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(128),
        { r -> Thread(r, "nuvio-boost-http").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.DiscardPolicy(),
    )

    init {
        executor.execute { acceptLoop() }
    }

    private fun bindWithFallback(requestedPort: Int): ServerSocket {
        if (requestedPort == 0) {
            return ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64)
            }
        }
        var lastErr: IOException? = null
        for (candidate in requestedPort..(requestedPort + 10)) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate), 64)
                }
            } catch (e: IOException) {
                lastErr = e
            }
        }
        throw lastErr ?: IOException("No free loopback port near $requestedPort")
    }

    private fun acceptLoop() {
        while (running.get()) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            executor.execute {
                try {
                    handleConnection(client)
                } catch (e: Exception) {
                    val msg = e.message
                    if (!msg.isNullOrBlank()) {
                        com.nuvioboost.core.diagnostics.BoostLogBuffer.add("PROXY", msg)
                    }
                } finally {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = 30_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
        val out = BufferedOutputStream(socket.getOutputStream())

        val requestLine = reader.readLine() ?: return
        if (requestLine.length > 8192) return sendText(out, 414, "URI Too Long", "text/plain", "Request line too long")
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val rawTarget = parts[1]

        val reqHeaders = linkedMapOf<String, String>()
        var headerCount = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (++headerCount > 64 || line.length > 8192) {
                return sendText(out, 431, "Request Header Fields Too Large", "text/plain", "Too many headers")
            }
            val colon = line.indexOf(':')
            if (colon > 0) {
                reqHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }

        // Prevent DNS rebinding from external websites targeting 127.0.0.1.
        if (!isAllowedHostHeader(reqHeaders["host"])) {
            return sendText(out, 403, "Forbidden", "text/plain", "Invalid Host header")
        }

        val path = rawTarget.substringBefore('?')
        val query = parseQuery(rawTarget.substringAfter('?', ""))

        when {
            method == "OPTIONS" -> sendText(out, 204, "No Content", "text/plain", "")
            path == "/manifest.json" -> sendText(out, 200, "OK", "application/json", addonProxy.buildManifestJson())
            path.startsWith("/stream/") && path.endsWith(".json") -> handleAddonRoute(out, "stream", path)
            path.startsWith("/subtitles/") && path.endsWith(".json") -> handleAddonRoute(out, "subtitles", path)
            path.startsWith("/catalog/") && path.endsWith(".json") -> handleAddonRoute(out, "catalog", path)
            path.startsWith("/meta/") && path.endsWith(".json") -> handleAddonRoute(out, "meta", path)
            path == "/api/status" -> {
                if (!checkToken(query)) return sendText(out, 403, "Forbidden", "text/plain", "Invalid token")
                sendText(out, 200, "OK", "application/json", buildStatusJson())
            }
            path == "/api/wrap" -> {
                if (!checkToken(query)) return sendText(out, 403, "Forbidden", "text/plain", "Invalid token")
                handleWrap(out, query)
            }
            path == "/boost" || path.startsWith("/boost/") -> {
                if (!checkToken(query)) return sendText(out, 403, "Forbidden", "text/plain", "Invalid token")
                handleBoostStream(socket, out, method, reqHeaders, query)
            }
            path == "/hls-seg" || path.startsWith("/hls-seg/") -> {
                if (!checkToken(query)) return sendText(out, 403, "Forbidden", "text/plain", "Invalid token")
                handleHlsSegment(out, query)
            }
            path == "/torrent" || path.startsWith("/torrent/") -> {
                if (!checkToken(query)) return sendText(out, 403, "Forbidden", "text/plain", "Invalid token")
                handleTorrentStream(socket, out, method, reqHeaders, query)
            }
            else -> sendText(out, 404, "Not Found", "text/plain", "Unknown route: $path")
        }
    }

    private fun handleAddonRoute(out: OutputStream, resource: String, path: String) {
        val inner = path.removePrefix("/$resource/").removeSuffix(".json")
        val segments = inner.split('/').filter { it.isNotBlank() }
        val type = segments.getOrElse(0) { "" }
        val id = URLDecoder.decode(segments.getOrElse(1) { "" }, "UTF-8")
        val extra = if (segments.size >= 3) segments.drop(2).joinToString("/") else null
        val body = if (resource == "stream") {
            addonProxy.fetchAndRewriteStreams(type, id)
        } else {
            addonProxy.proxyPassthrough(resource, type, id, extra)
        }
        sendText(out, 200, "OK", "application/json", body)
    }

    private fun handleWrap(out: OutputStream, query: Map<String, List<String>>) {
        val rawUrl = query["url"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return sendText(out, 400, "Bad Request", "application/json", """{"error":"missing url"}""")
        val headers = decodeHeaders(query["h"]?.firstOrNull())
        val wrapped = if (rawUrl.startsWith("magnet:", ignoreCase = true)) {
            "$baseUrl/torrent?token=${enc(token)}&magnet=${enc(rawUrl)}"
        } else {
            addonProxy.buildHttpProxyUrl(baseUrl, token, rawUrl, headers)
        }
        sendText(
            out,
            200,
            "OK",
            "application/json",
            buildJsonObject { put("url", wrapped) }.toString(),
        )
    }

    private fun handleBoostStream(
        socket: Socket,
        out: OutputStream,
        method: String,
        reqHeaders: Map<String, String>,
        query: Map<String, List<String>>,
    ) {
        val targetUrl = query["url"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return sendText(out, 400, "Bad Request", "text/plain", "Missing url")
        if (!isAllowedProxyUrl(targetUrl)) {
            return sendText(out, 403, "Forbidden", "text/plain", "Blocked target URL")
        }
        val upstreamHeaders = decodeHeaders(query["h"]?.firstOrNull())

        if (HlsDashRewriter.isM3u8(targetUrl, null)) {
            val text = hlsCache.fetchText(targetUrl, upstreamHeaders)
            val (rewritten, segments) = HlsDashRewriter.rewriteM3u8(text, targetUrl) { segUrl ->
                if (HlsDashRewriter.isM3u8(segUrl, null)) {
                    addonProxy.buildHttpProxyUrl(baseUrl, token, segUrl, upstreamHeaders)
                } else {
                    buildHlsSegUrl(segUrl, upstreamHeaders)
                }
            }
            if (segments.isNotEmpty()) {
                hlsCache.prefetchAhead(segments, upstreamHeaders, count = 4)
            }
            return sendText(out, 200, "OK", "application/vnd.apple.mpegurl", rewritten)
        }

        if (HlsDashRewriter.isMpd(targetUrl, null)) {
            val text = hlsCache.fetchText(targetUrl, upstreamHeaders)
            val rewritten = HlsDashRewriter.rewriteMpd(text, targetUrl) { segUrl ->
                buildHlsSegUrl(segUrl, upstreamHeaders)
            }
            return sendText(out, 200, "OK", "application/dash+xml", rewritten)
        }

        val probe = streamProxy.probeCached(targetUrl, upstreamHeaders)
        if (!isAllowedProxyUrl(probe.finalUrl)) {
            return sendText(out, 403, "Forbidden", "text/plain", "Blocked redirect target")
        }
        if (HlsDashRewriter.isM3u8(probe.finalUrl, probe.contentType)) {
            val text = hlsCache.fetchText(probe.finalUrl, upstreamHeaders)
            val (rewritten, segments) = HlsDashRewriter.rewriteM3u8(text, probe.finalUrl) { segUrl ->
                buildHlsSegUrl(segUrl, upstreamHeaders)
            }
            if (segments.isNotEmpty()) hlsCache.prefetchAhead(segments, upstreamHeaders, count = 4)
            return sendText(out, 200, "OK", "application/vnd.apple.mpegurl", rewritten)
        }

        val total = probe.totalBytes
        val contentType = probe.contentType ?: "application/octet-stream"
        val rangeHeader = reqHeaders["range"]

        if (total != null && total > 0L) {
            val parsedRange = parseHttpRange(rangeHeader, total)
            if (rangeHeader != null && parsedRange == null) {
                return sendText(out, 416, "Range Not Satisfiable", "text/plain", "")
            }
            val start = parsedRange?.first ?: 0L
            val end = parsedRange?.second ?: (total - 1L)
            val len = end - start + 1L
            val isPartial = parsedRange != null
            if (start > 0L) resumePositions[probe.finalUrl] = start

            writeResponseHeaders(
                out = out,
                code = if (isPartial) 206 else 200,
                reason = if (isPartial) "Partial Content" else "OK",
                contentType = contentType,
                contentLength = len,
                acceptRanges = probe.acceptsRanges,
                contentRange = if (isPartial) "bytes $start-$end/$total" else null,
            )
            if (method == "HEAD") return
            streamProxy.streamRange(
                url = probe.finalUrl,
                headers = upstreamHeaders,
                start = start,
                endInclusive = end,
                output = out,
                probe = probe,
                isClientAlive = { running.get() && !socket.isClosed },
            )
        } else {
            // Unknown length fallback (direct sequential stream)
            writeResponseHeaders(out, 200, "OK", contentType, contentLength = null, acceptRanges = false, contentRange = null)
            if (method == "HEAD") return
            streamProxy.streamRange(
                url = probe.finalUrl,
                headers = upstreamHeaders,
                start = 0L,
                endInclusive = Long.MAX_VALUE / 2,
                output = out,
                probe = probe,
                isClientAlive = { running.get() && !socket.isClosed },
            )
        }
    }

    private fun handleHlsSegment(out: OutputStream, query: Map<String, List<String>>) {
        val segUrl = query["url"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return sendText(out, 400, "Bad Request", "text/plain", "Missing segment url")
        if (!isAllowedProxyUrl(segUrl)) {
            return sendText(out, 403, "Forbidden", "text/plain", "Blocked segment URL")
        }
        val headers = decodeHeaders(query["h"]?.firstOrNull())
        val seg = hlsCache.getOrFetch(segUrl, headers, preferMobile = network.isMobileBoostActive())
        writeResponseHeaders(
            out = out,
            code = 200,
            reason = "OK",
            contentType = seg.contentType ?: "video/mp2t",
            contentLength = seg.bytes.size.toLong(),
            acceptRanges = false,
            contentRange = null,
        )
        out.write(seg.bytes)
        out.flush()
    }

    private fun handleTorrentStream(
        socket: Socket,
        out: OutputStream,
        method: String,
        reqHeaders: Map<String, String>,
        query: Map<String, List<String>>,
    ) {
        runCatching { socket.soTimeout = 90_000 }
        val magnet = query["magnet"]?.firstOrNull()
        val ih = query["ih"]?.firstOrNull()
        val fileIdxParam = query["file"]?.firstOrNull()?.toIntOrNull()
        val trackers = query["tr"].orEmpty()
        val webSeeds = query["ws"].orEmpty()

        val session = when {
            !magnet.isNullOrBlank() -> torrentEngine.addMagnet(magnet)
            !ih.isNullOrBlank() -> torrentEngine.addInfoHash(ih, trackers = trackers, webSeeds = webSeeds)
            else -> return sendText(out, 400, "Bad Request", "text/plain", "Missing magnet or ih")
        }

        val meta = session.awaitMetadata(timeoutMs = 60_000L)
            ?: return sendText(out, 504, "Gateway Timeout", "text/plain", "Timed out fetching torrent metadata")

        val fileIdx = fileIdxParam?.takeIf { it in meta.files.indices } ?: session.pickDefaultVideoFileIndex()
        val file = meta.files[fileIdx]
        val contentType = guessVideoMime(file.path)
        val rangeHeader = reqHeaders["range"]
        val parsedRange = parseHttpRange(rangeHeader, file.length)
        if (rangeHeader != null && parsedRange == null) {
            return sendText(out, 416, "Range Not Satisfiable", "text/plain", "")
        }

        val start = parsedRange?.first ?: 0L
        val end = parsedRange?.second ?: (file.length - 1L).coerceAtLeast(0L)
        val len = (end - start + 1L).coerceAtLeast(0L)
        val isPartial = parsedRange != null
        if (start > 0L) resumePositions["torrent:${ih ?: magnet}:$fileIdx"] = start

        writeResponseHeaders(
            out = out,
            code = if (isPartial) 206 else 200,
            reason = if (isPartial) "Partial Content" else "OK",
            contentType = contentType,
            contentLength = len,
            acceptRanges = true,
            contentRange = if (isPartial) "bytes $start-$end/${file.length}" else null,
        )
        if (method == "HEAD") return

        session.readFileRange(
            fileIndex = fileIdx,
            start = start,
            endInclusive = end,
            out = out,
            isClientAlive = { running.get() && !socket.isClosed },
        )
    }

    private fun buildStatusJson(): String {
        val snap = budget.snapshot()
        return buildJsonObject {
            put("state", boostStateProvider())
            put("manifestUrl", manifestUrl)
            put("port", port)
            put("mobileActive", network.isMobileBoostActive())
            put("wifiBps", registry.wifiBps)
            put("mobileBps", registry.mobileBps)
            put("liveMobileConnections", registry.liveConnections())
            put("usedBytes", snap.usedBytes)
            put("limitBytes", snap.limitBytes)
            put("period", snap.period.wireName)
            put("capHit", snap.capHit)
            put(
                "torrents",
                buildJsonArray {
                    torrentEngine.listSnapshots().forEach { t ->
                        add(
                            buildJsonObject {
                                put("infoHash", t.infoHashHex)
                                put("name", t.name)
                                put("state", t.state)
                                put("progress", t.progress)
                                put("wifiPeers", t.wifiPeers)
                                put("mobilePeers", t.mobilePeers)
                                put("wifiBytes", t.wifiBytes)
                                put("mobileBytes", t.mobileBytes)
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    private fun buildHlsSegUrl(segUrl: String, headers: Map<String, String>): String = buildString {
        append(baseUrl).append("/hls-seg?token=").append(enc(token))
        append("&url=").append(enc(segUrl))
        if (headers.isNotEmpty()) {
            val hJson = buildJsonObject { headers.forEach { (k, v) -> put(k, v) } }.toString()
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(hJson.toByteArray(Charsets.UTF_8))
            append("&h=").append(enc(encoded))
        }
    }

    private fun isAllowedHostHeader(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return true // Direct HTTP/1.0 or loopback clients
        val host = hostHeader.trim().substringBefore(':').lowercase()
        return host == "127.0.0.1" || host == "localhost"
    }

    private fun isAllowedProxyUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return false
        val host = parsed.host
        if (host.isBlank()) return false
        // Relax loopback only when JVM tests explicitly allow loopback on the provider.
        val allowLoopback = runCatching {
            network.isAllowedMobileAddress(InetAddress.getLoopbackAddress())
        }.getOrDefault(false)
        if (allowLoopback && (host == "127.0.0.1" || host.equals("localhost", true))) return true
        val addrs = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return false
        if (addrs.isEmpty()) return false
        return addrs.all { addr ->
            !addr.isLoopbackAddress &&
                !addr.isLinkLocalAddress &&
                !addr.isSiteLocalAddress &&
                !addr.isAnyLocalAddress &&
                !addr.isMulticastAddress
        }
    }

    private fun checkToken(query: Map<String, List<String>>): Boolean =
        query["token"]?.firstOrNull() == token

    private fun sanitizeHeaderValue(value: String): String =
        value.replace("\r", "").replace("\n", "")

    private fun writeResponseHeaders(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        contentLength: Long?,
        acceptRanges: Boolean,
        contentRange: String?,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code ${sanitizeHeaderValue(reason)}\r\n")
        sb.append("Content-Type: ${sanitizeHeaderValue(contentType)}\r\n")
        if (contentLength != null) sb.append("Content-Length: $contentLength\r\n")
        if (acceptRanges) sb.append("Accept-Ranges: bytes\r\n")
        if (contentRange != null) sb.append("Content-Range: ${sanitizeHeaderValue(contentRange)}\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun sendText(out: OutputStream, code: Int, reason: String, contentType: String, body: String) {
        if (code >= 400) {
            com.nuvioboost.core.diagnostics.BoostLogBuffer.add("PROXY", "HTTP $code: $body")
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        writeResponseHeaders(
            out = out,
            code = code,
            reason = reason,
            contentType = "$contentType; charset=utf-8",
            contentLength = bytes.size.toLong(),
            acceptRanges = false,
            contentRange = null,
        )
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun parseQuery(rawQuery: String): Map<String, List<String>> {
        if (rawQuery.isBlank()) return emptyMap()
        val map = linkedMapOf<String, MutableList<String>>()
        rawQuery.split('&').forEach { part ->
            if (part.isBlank()) return@forEach
            val k = runCatching { URLDecoder.decode(part.substringBefore('='), "UTF-8") }.getOrElse { return@forEach }
            val v = runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrElse { return@forEach }
            map.getOrPut(k) { mutableListOf() }.add(v)
        }
        return map
    }

    private fun decodeHeaders(encoded: String?): Map<String, String> {
        if (encoded.isNullOrBlank()) return emptyMap()
        return runCatching {
            val bytes = Base64.getUrlDecoder().decode(encoded)
            val obj = json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
            obj.entries.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }.toMap()
        }.getOrElse { emptyMap() }
    }

    private fun parseHttpRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank() || total <= 0L) return null
        val match = Regex("bytes=(\\d*)-(\\d*)").find(header.trim()) ?: return null
        val startStr = match.groupValues[1]
        val endStr = match.groupValues[2]
        return when {
            startStr.isEmpty() && endStr.isEmpty() -> null
            startStr.isEmpty() -> {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = (total - suffix).coerceAtLeast(0L)
                start to (total - 1L)
            }
            else -> {
                val start = startStr.toLongOrNull() ?: return null
                val end = (endStr.toLongOrNull() ?: (total - 1L)).coerceAtMost(total - 1L)
                if (start > end || start >= total) null else start to end
            }
        }
    }

    private fun guessVideoMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts" -> "video/mp2t"
        else -> "application/octet-stream"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun randomToken(): String {
        val b = ByteArray(16)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }
        addonProxy.close()
        streamProxy.close()
        hlsCache.close()
        executor.shutdownNow()
    }
}
