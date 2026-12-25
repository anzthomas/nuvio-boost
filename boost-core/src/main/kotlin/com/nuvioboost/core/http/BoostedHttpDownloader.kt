package com.nuvioboost.core.http

import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.SkipHostRules
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.MobileDataBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class HttpProbeResult(
    val finalUrl: String,
    val totalBytes: Long?,
    val acceptsRanges: Boolean,
    val contentType: String?,
    val validator: String?,
    val suggestedFileName: String?,
)

data class HttpDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long?,
    val wifiBytes: Long,
    val mobileBytes: Long,
    val boostActive: Boolean,
    val boostDisabledReason: String? = null,
)

/**
 * Multi-part HTTP downloader that dynamically splits byte-range chunks across Wi-Fi and mobile data.
 *
 * Matches Maglev's safety semantics:
 * - Skips IP-locked hosts, authenticated headers, and debrid hosts unless user opted in.
 * - If mobile receives 401/403/404/416 (or validator mismatch), sets `boostOff` for this download
 *   without failing the transfer, letting Wi-Fi complete it cleanly.
 * - Accounts every mobile byte through [MobileDataBudget] before moving payload.
 */
class BoostedHttpDownloader(
    private val network: DualNetworkProvider,
    private val budget: MobileDataBudget,
    private val registry: SocketCancelRegistry,
    private val prefsProvider: () -> BoostPrefs,
) {
    companion object {
        const val MIN_SPLIT_SIZE = 2L * 1024L * 1024L
        const val DEFAULT_CHUNK_SIZE = 2L * 1024L * 1024L
        private val BOOST_KILL_CODES = setOf(401, 403, 404, 410, 416)
    }

    fun probe(url: String, headers: Map<String, String>): HttpProbeResult {
        val client = network.wifiHttpClient
        val req = Request.Builder().url(url).apply {
            applyHeaders(headers)
            header("Range", "bytes=0-0")
            header("Accept-Encoding", "identity")
        }.build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful && res.code != 206) {
                throw IOException("Probe failed: HTTP ${res.code}")
            }
            val contentRange = res.header("Content-Range")
            val totalFromRange = contentRange?.substringAfter('/')?.trim()?.takeIf { it != "*" }?.toLongOrNull()
            val acceptsRanges = res.code == 206 ||
                res.header("Accept-Ranges").equals("bytes", ignoreCase = true)
            val total = totalFromRange ?: res.header("Content-Length")?.toLongOrNull()
            val validator = res.header("ETag")?.takeUnless { it.startsWith("W/") }
                ?: res.header("Last-Modified")
            val disposition = res.header("Content-Disposition")
            val name = parseFilenameFromDisposition(disposition) ?: guessFilenameFromUrl(res.request.url.toString())
            return HttpProbeResult(
                finalUrl = res.request.url.toString(),
                totalBytes = total,
                acceptsRanges = acceptsRanges,
                contentType = res.header("Content-Type"),
                validator = validator,
                suggestedFileName = name,
            )
        }
    }

    suspend fun download(
        url: String,
        headers: Map<String, String>,
        outputFile: File,
        boostEnabledForTransfer: Boolean = true,
        onProgress: (HttpDownloadProgress) -> Unit = {},
    ): HttpDownloadProgress = withContext(Dispatchers.IO) {
        val prefs = prefsProvider()
        val probe = probe(url, headers)
        val total = probe.totalBytes
        val host = probe.finalUrl.toHttpUrlOrNull()?.host ?: ""
        val skipReason = if (!boostEnabledForTransfer) {
            "disabled for transfer"
        } else {
            SkipHostRules.skipReason(
                host = host,
                headers = headers,
                allowAuthenticatedOrDebrid = prefs.allowAuthenticatedOrDebrid,
                allowLoopback = network.isAllowedMobileAddress(java.net.InetAddress.getLoopbackAddress()),
            )
        }

        val wantedGuard = if (skipReason == null && prefs.enabled) registry.acquireWanted() else null
        try {
            if (!probe.acceptsRanges || total == null || total < MIN_SPLIT_SIZE) {
                return@withContext downloadSequential(probe.finalUrl, headers, outputFile, total, onProgress)
            }
            return@withContext downloadParallel(
                url = probe.finalUrl,
                headers = headers,
                outputFile = outputFile,
                totalBytes = total,
                validator = probe.validator,
                parts = prefs.httpParts.coerceIn(2, 16),
                initialSkipReason = skipReason,
                onProgress = onProgress,
            )
        } finally {
            wantedGuard?.close()
        }
    }

    private suspend fun downloadParallel(
        url: String,
        headers: Map<String, String>,
        outputFile: File,
        totalBytes: Long,
        validator: String?,
        parts: Int,
        initialSkipReason: String?,
        onProgress: (HttpDownloadProgress) -> Unit,
    ): HttpDownloadProgress = coroutineScope {
        outputFile.parentFile?.mkdirs()
        val partFile = File(outputFile.parentFile, "${outputFile.name}.part")
        RandomAccessFile(partFile, "rw").use { raf ->
            raf.setLength(totalBytes)
        }

        val chunkSize = maxOf(DEFAULT_CHUNK_SIZE, totalBytes / (parts * 4L)).coerceAtMost(8L * 1024L * 1024L)
        val queue = ConcurrentLinkedQueue<LongRange>()
        var offset = 0L
        while (offset < totalBytes) {
            val end = minOf(offset + chunkSize - 1L, totalBytes - 1L)
            queue.add(offset..end)
            offset = end + 1L
        }

        val downloaded = AtomicLong(0L)
        val wifiBytes = AtomicLong(0L)
        val mobileBytes = AtomicLong(0L)
        val boostOff = AtomicBoolean(initialSkipReason != null)
        val boostReason = java.util.concurrent.atomic.AtomicReference<String?>(initialSkipReason)
        val activeCalls = ConcurrentLinkedQueue<Call>()

        val report = {
            onProgress(
                HttpDownloadProgress(
                    downloadedBytes = downloaded.get(),
                    totalBytes = totalBytes,
                    wifiBytes = wifiBytes.get(),
                    mobileBytes = mobileBytes.get(),
                    boostActive = !boostOff.get() && network.isMobileBoostActive(),
                    boostDisabledReason = boostReason.get(),
                ),
            )
        }

        val workerCount = parts.coerceIn(2, 16)
        val wifiWorkers = maxOf(1, (workerCount + 1) / 2)
        val mobileWorkers = (workerCount - wifiWorkers).coerceAtLeast(1)

        try {
            val jobs = buildList {
                repeat(wifiWorkers) {
                    add(
                        async(Dispatchers.IO) {
                            workerLoop(
                                useMobile = false,
                                url = url,
                                headers = headers,
                                partFile = partFile,
                                validator = validator,
                                queue = queue,
                                boostOff = boostOff,
                                onBoostKilled = { reason -> boostReason.set(reason) },
                                downloaded = downloaded,
                                wifiBytes = wifiBytes,
                                mobileBytes = mobileBytes,
                                activeCalls = activeCalls,
                                report = report,
                            )
                        },
                    )
                }
                repeat(mobileWorkers) {
                    add(
                        async(Dispatchers.IO) {
                            workerLoop(
                                useMobile = true,
                                url = url,
                                headers = headers,
                                partFile = partFile,
                                validator = validator,
                                queue = queue,
                                boostOff = boostOff,
                                onBoostKilled = { reason -> boostReason.set(reason) },
                                downloaded = downloaded,
                                wifiBytes = wifiBytes,
                                mobileBytes = mobileBytes,
                                activeCalls = activeCalls,
                                report = report,
                            )
                        },
                    )
                }
            }
            jobs.awaitAll()
        } catch (e: Throwable) {
            activeCalls.forEach { runCatching { it.cancel() } }
            throw e
        }

        ensureActive()
        if (downloaded.get() != totalBytes) {
            throw IOException("Incomplete boosted download: ${downloaded.get()} / $totalBytes bytes")
        }
        if (outputFile.exists()) outputFile.delete()
        if (!partFile.renameTo(outputFile)) {
            partFile.copyTo(outputFile, overwrite = true)
            partFile.delete()
        }
        HttpDownloadProgress(
            downloadedBytes = downloaded.get(),
            totalBytes = totalBytes,
            wifiBytes = wifiBytes.get(),
            mobileBytes = mobileBytes.get(),
            boostActive = false,
            boostDisabledReason = boostReason.get(),
        ).also(onProgress)
    }

    private suspend fun workerLoop(
        useMobile: Boolean,
        url: String,
        headers: Map<String, String>,
        partFile: File,
        validator: String?,
        queue: ConcurrentLinkedQueue<LongRange>,
        boostOff: AtomicBoolean,
        onBoostKilled: (String) -> Unit,
        downloaded: AtomicLong,
        wifiBytes: AtomicLong,
        mobileBytes: AtomicLong,
        activeCalls: ConcurrentLinkedQueue<Call>,
        report: () -> Unit,
    ) {
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val range = queue.poll() ?: return
            val mobileClient = if (useMobile && !boostOff.get() && network.isMobileBoostActive()) {
                network.mobileHttpClientOrNull()
            } else {
                null
            }
            val actuallyMobile = mobileClient != null
            val client = mobileClient ?: network.wifiHttpClient

            var chunkWritten = 0L
            var attempt = 0
            var succeeded = false
            while (!succeeded && attempt < 3) {
                attempt += 1
                val start = range.first + chunkWritten
                if (start > range.last) {
                    succeeded = true
                    break
                }
                val ticket = if (actuallyMobile) registry.register() else null
                if (actuallyMobile && ticket == null) {
                    // Cap hit or cellular dropped: re-queue remaining range for Wi-Fi.
                    queue.add(start..range.last)
                    return
                }
                try {
                    val req = Request.Builder().url(url).apply {
                        applyHeaders(headers)
                        header("Accept-Encoding", "identity")
                        header("Range", "bytes=$start-${range.last}")
                        validator?.let { header("If-Range", it) }
                    }.build()
                    val call = client.newCall(req)
                    activeCalls.add(call)
                    ticket?.onCancel { runCatching { call.cancel() } }
                    try {
                        call.execute().use { res ->
                            if (actuallyMobile && res.code in BOOST_KILL_CODES) {
                                boostOff.set(true)
                                onBoostKilled("mobile returned HTTP ${res.code}")
                                queue.add(start..range.last)
                                return
                            }
                            if (res.code != 206) {
                                throw IOException("Expected HTTP 206, got ${res.code}")
                            }
                            val body = res.body ?: throw IOException("Empty response body")
                            RandomAccessFile(partFile, "rw").use { raf ->
                                raf.seek(start)
                                val buf = ByteArray(64 * 1024)
                                val stream = body.byteStream()
                                var remaining = range.last - start + 1L
                                while (remaining > 0L) {
                                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                    val want = minOf(buf.size.toLong(), remaining)
                                    val grant = if (actuallyMobile) budget.take(want) else null
                                    if (grant != null && grant.bytes <= 0L) {
                                        // Mobile cap exhausted mid-chunk: requeue rest for Wi-Fi
                                        queue.add((start + chunkWritten)..range.last)
                                        return
                                    }
                                    val toRead = (grant?.bytes ?: want).toInt()
                                    val n = try {
                                        stream.read(buf, 0, toRead)
                                    } catch (io: IOException) {
                                        if (grant != null) budget.giveBack(grant, 0L)
                                        throw io
                                    }
                                    if (n <= 0) {
                                        if (grant != null) budget.giveBack(grant, 0L)
                                        break
                                    }
                                    if (grant != null) budget.giveBack(grant, n.toLong())
                                    raf.write(buf, 0, n)
                                    chunkWritten += n
                                    remaining -= n
                                    downloaded.addAndGet(n.toLong())
                                    if (actuallyMobile) {
                                        mobileBytes.addAndGet(n.toLong())
                                        registry.recordMobileBytes(n.toLong(), countsAsDownstreamProof = true)
                                    } else {
                                        wifiBytes.addAndGet(n.toLong())
                                        registry.recordWifiBytes(n.toLong())
                                    }
                                    report()
                                }
                            }
                            if (range.first + chunkWritten <= range.last) {
                                throw IOException("Short read on range $start-${range.last}")
                            }
                            succeeded = true
                        }
                    } finally {
                        activeCalls.remove(call)
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (e: IOException) {
                    if (actuallyMobile) {
                        queue.add((range.first + chunkWritten)..range.last)
                        return
                    }
                    if (attempt >= 3) throw e
                } finally {
                    ticket?.close()
                }
            }
        }
    }

    private suspend fun downloadSequential(
        url: String,
        headers: Map<String, String>,
        outputFile: File,
        totalBytes: Long?,
        onProgress: (HttpDownloadProgress) -> Unit,
    ): HttpDownloadProgress = coroutineScope {
        outputFile.parentFile?.mkdirs()
        val req = Request.Builder().url(url).apply {
            applyHeaders(headers)
            header("Accept-Encoding", "identity")
        }.build()
        var written = 0L
        network.wifiHttpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("Download failed: HTTP ${res.code}")
            val body = res.body ?: throw IOException("Empty response body")
            val total = totalBytes ?: body.contentLength().takeIf { it >= 0L }
            outputFile.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                val input = body.byteStream()
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    written += n
                    registry.recordWifiBytes(n.toLong())
                    onProgress(
                        HttpDownloadProgress(
                            downloadedBytes = written,
                            totalBytes = total,
                            wifiBytes = written,
                            mobileBytes = 0L,
                            boostActive = false,
                            boostDisabledReason = "server does not support byte ranges",
                        ),
                    )
                }
            }
            HttpDownloadProgress(
                downloadedBytes = written,
                totalBytes = totalBytes ?: written,
                wifiBytes = written,
                mobileBytes = 0L,
                boostActive = false,
            )
        }
    }

    private fun Request.Builder.applyHeaders(headers: Map<String, String>) {
        headers.forEach { (k, v) ->
            if (!k.equals("Range", true) && !k.equals("If-Range", true) && !k.equals("Accept-Encoding", true)) {
                header(k, v)
            }
        }
    }

    private fun parseFilenameFromDisposition(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val match = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(value)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun guessFilenameFromUrl(url: String): String? {
        val seg = url.toHttpUrlOrNull()?.pathSegments?.lastOrNull { it.isNotBlank() } ?: return null
        return seg.replace(Regex("[^A-Za-z0-9._-]"), "_").takeIf { it.isNotBlank() }
    }
}
