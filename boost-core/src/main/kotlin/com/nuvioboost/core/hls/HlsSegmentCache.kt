package com.nuvioboost.core.hls

import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.SkipHostRules
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.MobileDataBudget
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Dual-network HLS/DASH segment prefetcher and bounded LRU memory cache.
 *
 * When a playlist (`.m3u8`) is fetched through the proxy, upcoming segments are prefetched
 * in parallel alternating between Wi-Fi and mobile data so playback stays smooth and downloads
 * complete faster without leaving Nuvio.
 */
class HlsSegmentCache(
    private val network: DualNetworkProvider,
    private val budget: MobileDataBudget,
    private val registry: SocketCancelRegistry,
    private val prefsProvider: () -> BoostPrefs,
    private val maxCachedBytes: Long = 32L * 1024L * 1024L,
) : Closeable {
    private val executor = Executors.newFixedThreadPool(6) { r ->
        Thread(r, "nuvio-boost-hls").apply { isDaemon = true }
    }
    private val lru = Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedSegment>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSegment>?): Boolean {
                var total = 0L
                values.forEach { total += it.bytes.size }
                return total > maxCachedBytes && size > 1
            }
        },
    )
    private val inFlight = ConcurrentHashMap<String, Future<CachedSegment>>()

    data class CachedSegment(
        val bytes: ByteArray,
        val contentType: String?,
        val fetchedOverMobile: Boolean,
    )

    fun prefetchAhead(segmentUrls: List<String>, headers: Map<String, String>, count: Int = 4) {
        val prefs = prefsProvider()
        if (!prefs.enabled) return
        segmentUrls.take(count).forEachIndexed { idx, url ->
            if (!lru.containsKey(url) && !inFlight.containsKey(url)) {
                val preferMobile = (idx % 2 == 1) && network.isMobileBoostActive()
                inFlight.computeIfAbsent(url) {
                    executor.submit(
                        Callable<CachedSegment> {
                            try {
                                fetchSegmentInternal(url, headers, preferMobile).also { lru[url] = it }
                            } finally {
                                inFlight.remove(url)
                            }
                        },
                    )
                }
            }
        }
    }

    fun getOrFetch(url: String, headers: Map<String, String>, preferMobile: Boolean): CachedSegment {
        lru[url]?.let { return it }
        inFlight[url]?.let { pending ->
            return runCatching { pending.get() }.getOrElse {
                fetchSegmentInternal(url, headers, preferMobile).also { lru[url] = it }
            }
        }
        return fetchSegmentInternal(url, headers, preferMobile).also { lru[url] = it }
    }

    /**
     * Download all segments of a non-live HLS media playlist sequentially into a single local file,
     * fetching segments in parallel across Wi-Fi and mobile data.
     */
    fun downloadHlsToFile(
        playlistUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        onProgress: (downloadedBytes: Long, doneSegs: Int, totalSegs: Int, wifiBytes: Long, mobileBytes: Long) -> Unit,
    ) {
        val prefs = prefsProvider()
        val wantedGuard = if (prefs.enabled) registry.acquireWanted() else null
        try {
            val playlistText = fetchText(playlistUrl, headers)
            val (_, segments) = HlsDashRewriter.rewriteM3u8(playlistText, playlistUrl) { it }
            if (segments.isEmpty()) throw IOException("HLS playlist contains no segments")

            val results = arrayOfNulls<Future<CachedSegment>>(segments.size)
            val batchSize = prefs.httpParts.coerceIn(2, 12)
            var nextToSubmit = 0
            var totalBytes = 0L
            var wifiBytes = 0L
            var mobileBytes = 0L

            outputFile.parentFile?.mkdirs()
            outputFile.outputStream().use { out ->
                for (i in segments.indices) {
                    while (nextToSubmit < segments.size && nextToSubmit < i + batchSize) {
                        val idx = nextToSubmit
                        val segUrl = segments[idx]
                        val useMobile = (idx % 2 == 1) && network.isMobileBoostActive()
                        results[idx] = executor.submit(
                            Callable<CachedSegment> { fetchSegmentInternal(segUrl, headers, useMobile) },
                        )
                        nextToSubmit += 1
                    }
                    val seg = results[i]!!.get()
                    results[i] = null
                    out.write(seg.bytes)
                    totalBytes += seg.bytes.size
                    if (seg.fetchedOverMobile) mobileBytes += seg.bytes.size else wifiBytes += seg.bytes.size
                    onProgress(totalBytes, i + 1, segments.size, wifiBytes, mobileBytes)
                }
            }
        } finally {
            wantedGuard?.close()
        }
    }

    fun fetchText(url: String, headers: Map<String, String>): String {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> if (!k.equals("Accept-Encoding", true)) header(k, v) }
        }.build()
        network.wifiHttpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code} fetching $url")
            val text = res.body?.string() ?: throw IOException("Empty response from $url")
            registry.recordWifiBytes(text.length.toLong())
            return text
        }
    }

    private fun fetchSegmentInternal(
        url: String,
        headers: Map<String, String>,
        preferMobile: Boolean,
    ): CachedSegment {
        val prefs = prefsProvider()
        val host = url.toHttpUrlOrNull()?.host ?: ""
        val skipReason = SkipHostRules.skipReason(host, headers, prefs.allowAuthenticatedOrDebrid)
        val mobileClient = if (preferMobile && skipReason == null && prefs.enabled && network.isMobileBoostActive()) {
            network.mobileHttpClientOrNull()
        } else {
            null
        }
        if (mobileClient != null) {
            val ticket = registry.register()
            if (ticket != null) {
                try {
                    return executeSegmentGet(mobileClient, url, headers, isMobile = true, ticket = ticket)
                } catch (_: IOException) {
                    // Fallback transparently to Wi-Fi
                } finally {
                    ticket.close()
                }
            }
        }
        return executeSegmentGet(network.wifiHttpClient, url, headers, isMobile = false, ticket = null)
    }

    private fun executeSegmentGet(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Map<String, String>,
        isMobile: Boolean,
        ticket: SocketCancelRegistry.Ticket?,
    ): CachedSegment {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> if (!k.equals("Accept-Encoding", true)) header(k, v) }
            header("Accept-Encoding", "identity")
        }.build()
        val call = client.newCall(req)
        ticket?.onCancel { runCatching { call.cancel() } }
        call.execute().use { res ->
            if (!res.isSuccessful) throw IOException("Segment HTTP ${res.code}")
            val body = res.body ?: throw IOException("Empty segment body")
            val ct = res.header("Content-Type")
            val buf = ByteArray(32 * 1024)
            val out = java.io.ByteArrayOutputStream()
            val input = body.byteStream()
            while (true) {
                val grant = if (isMobile) budget.take(buf.size.toLong()) else null
                if (grant != null && grant.bytes <= 0L) throw IOException("Mobile cap hit")
                val n = try {
                    input.read(buf, 0, (grant?.bytes ?: buf.size.toLong()).toInt())
                } catch (io: IOException) {
                    if (grant != null) budget.giveBack(grant, 0L)
                    throw io
                }
                if (n <= 0) {
                    if (grant != null) budget.giveBack(grant, 0L)
                    break
                }
                if (grant != null) budget.giveBack(grant, n.toLong())
                out.write(buf, 0, n)
                if (isMobile) {
                    registry.recordMobileBytes(n.toLong(), countsAsDownstreamProof = true)
                } else {
                    registry.recordWifiBytes(n.toLong())
                }
            }
            return CachedSegment(out.toByteArray(), ct, fetchedOverMobile = isMobile)
        }
    }

    override fun close() {
        inFlight.values.forEach { it.cancel(true) }
        inFlight.clear()
        lru.clear()
        executor.shutdownNow()
    }
}
