package com.nuvioboost.core.http

import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.SkipHostRules
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.MobileDataBudget
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-network HTTP byte-range striping streamer used by the local loopback proxy.
 *
 * ExoPlayer, mpv, or Nuvio's sequential downloader opens a single HTTP GET (with optional Range)
 * on `http://127.0.0.1:<port>/boost`. This class fetches upcoming chunks in parallel over
 * BOTH Wi-Fi and mobile data and writes them out strictly in order with minimal latency.
 */
class BoostedStreamProxy(
    private val network: DualNetworkProvider,
    private val budget: MobileDataBudget,
    private val registry: SocketCancelRegistry,
    private val prefsProvider: () -> BoostPrefs,
) : Closeable {
    companion object {
        const val STRIPE_CHUNK_SIZE: Long = 1024L * 1024L // 1 MiB per parallel stripe
        const val DEFAULT_PREFETCH_DEPTH = 4
        private val BOOST_KILL_CODES = setOf(401, 403, 404, 410, 416)
    }

    private val probeCache = ConcurrentHashMap<String, HttpProbeResult>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "nuvio-boost-stripe").apply { isDaemon = true }
    }

    fun probeCached(url: String, headers: Map<String, String>): HttpProbeResult {
        probeCache[url]?.let { return it }
        val downloader = BoostedHttpDownloader(network, budget, registry, prefsProvider)
        return downloader.probe(url, headers).also {
            if (probeCache.size > 128) probeCache.clear()
            probeCache[url] = it
        }
    }

    /**
     * Streams `[start..endInclusive]` from [url] to [output], striping chunks across Wi-Fi and mobile data
     * when the server supports HTTP 206 byte ranges and policy permits Boost.
     */
    fun streamRange(
        url: String,
        headers: Map<String, String>,
        start: Long,
        endInclusive: Long,
        output: OutputStream,
        probe: HttpProbeResult,
        isClientAlive: () -> Boolean,
    ) {
        val prefs = prefsProvider()
        val host = probe.finalUrl.toHttpUrlOrNull()?.host ?: ""
        val skipReason = SkipHostRules.skipReason(
            host = host,
            headers = headers,
            allowAuthenticatedOrDebrid = prefs.allowAuthenticatedOrDebrid,
            allowLoopback = network.isAllowedMobileAddress(java.net.InetAddress.getLoopbackAddress()),
        )
        val totalToSend = endInclusive - start + 1L

        val canBoost = probe.acceptsRanges &&
            skipReason == null &&
            prefs.enabled &&
            totalToSend >= STRIPE_CHUNK_SIZE / 2L

        if (!canBoost) {
            streamDirectSingle(probe.finalUrl, headers, start, endInclusive, output, useRange = probe.acceptsRanges)
            return
        }

        val wantedGuard = registry.acquireWanted()
        val boostOff = AtomicBoolean(false)
        val depth = prefs.httpParts.coerceIn(2, 8).coerceAtMost(DEFAULT_PREFETCH_DEPTH * 2)
        val inFlight = ArrayDeque<Pair<LongRange, Future<ByteArray>>>()
        var nextOffset = start
        var chunkIndex = 0L

        fun scheduleNext() {
            while (inFlight.size < depth && nextOffset <= endInclusive && isClientAlive()) {
                val cEnd = minOf(nextOffset + STRIPE_CHUNK_SIZE - 1L, endInclusive)
                val range = nextOffset..cEnd
                val preferMobile = (chunkIndex % 2L == 1L) && !boostOff.get() && network.isMobileBoostActive()
                chunkIndex += 1L
                val future = executor.submit(
                    Callable<ByteArray> {
                        fetchChunk(probe.finalUrl, headers, range, preferMobile, boostOff)
                    },
                )
                inFlight.addLast(range to future)
                nextOffset = cEnd + 1L
            }
        }

        try {
            scheduleNext()
            while (inFlight.isNotEmpty() && isClientAlive()) {
                val (_, future) = inFlight.removeFirst()
                val bytes = future.get()
                output.write(bytes)
                output.flush()
                scheduleNext()
            }
        } finally {
            inFlight.forEach { (_, f) -> f.cancel(true) }
            wantedGuard.close()
        }
    }

    private fun fetchChunk(
        url: String,
        headers: Map<String, String>,
        range: LongRange,
        preferMobile: Boolean,
        boostOff: AtomicBoolean,
    ): ByteArray {
        val mobileClient = if (preferMobile && !boostOff.get() && network.isMobileBoostActive()) {
            network.mobileHttpClientOrNull()
        } else {
            null
        }
        val expected = (range.last - range.first + 1L).toInt()

        if (mobileClient != null) {
            val ticket = registry.register()
            if (ticket != null) {
                try {
                    val data = executeRangeFetch(mobileClient, url, headers, range, isMobile = true, ticket = ticket)
                    return data
                } catch (e: MobileBoostAbortException) {
                    if (e.killForStream) boostOff.set(true)
                    // Seamlessly fall back to Wi-Fi for this stripe
                } catch (_: IOException) {
                    // Seamlessly fall back to Wi-Fi
                } finally {
                    ticket.close()
                }
            }
        }

        return executeRangeFetch(network.wifiHttpClient, url, headers, range, isMobile = false, ticket = null)
            .also { check(it.size == expected || it.isNotEmpty()) }
    }

    private class MobileBoostAbortException(val killForStream: Boolean) : IOException()

    private fun executeRangeFetch(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Map<String, String>,
        range: LongRange,
        isMobile: Boolean,
        ticket: SocketCancelRegistry.Ticket?,
    ): ByteArray {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) ->
                if (!k.equals("Range", true) && !k.equals("Accept-Encoding", true)) header(k, v)
            }
            header("Accept-Encoding", "identity")
            header("Range", "bytes=${range.first}-${range.last}")
        }.build()
        val call = client.newCall(req)
        ticket?.onCancel { runCatching { call.cancel() } }
        call.execute().use { res ->
            if (isMobile && res.code in BOOST_KILL_CODES) {
                throw MobileBoostAbortException(killForStream = true)
            }
            if (res.code != 206 && res.code != 200) {
                throw IOException("Range request failed: HTTP ${res.code}")
            }
            val body = res.body ?: throw IOException("Empty range body")
            val expectedSize = (range.last - range.first + 1L).toInt()
            val out = ByteArray(expectedSize)
            var pos = 0
            val input = body.byteStream()
            val buf = ByteArray(32 * 1024)
            while (pos < expectedSize) {
                val want = minOf(buf.size, expectedSize - pos).toLong()
                val grant = if (isMobile) budget.take(want) else null
                if (grant != null && grant.bytes <= 0L) {
                    throw MobileBoostAbortException(killForStream = false)
                }
                val n = try {
                    input.read(buf, 0, (grant?.bytes ?: want).toInt())
                } catch (io: IOException) {
                    if (grant != null) budget.giveBack(grant, 0L)
                    throw io
                }
                if (n <= 0) {
                    if (grant != null) budget.giveBack(grant, 0L)
                    break
                }
                if (grant != null) budget.giveBack(grant, n.toLong())
                System.arraycopy(buf, 0, out, pos, n)
                pos += n
                if (isMobile) {
                    registry.recordMobileBytes(n.toLong(), countsAsDownstreamProof = true)
                } else {
                    registry.recordWifiBytes(n.toLong())
                }
            }
            return if (pos == expectedSize) out else out.copyOf(pos)
        }
    }

    private fun streamDirectSingle(
        url: String,
        headers: Map<String, String>,
        start: Long,
        endInclusive: Long,
        output: OutputStream,
        useRange: Boolean,
    ) {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) ->
                if (!k.equals("Range", true) && !k.equals("Accept-Encoding", true)) header(k, v)
            }
            header("Accept-Encoding", "identity")
            if (useRange) header("Range", "bytes=$start-$endInclusive")
        }.build()
        network.wifiHttpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful && res.code != 206) throw IOException("Upstream HTTP ${res.code}")
            val input = res.body?.byteStream() ?: throw IOException("Empty upstream body")
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                registry.recordWifiBytes(n.toLong())
            }
            output.flush()
        }
    }

    override fun close() {
        executor.shutdownNow()
    }
}
