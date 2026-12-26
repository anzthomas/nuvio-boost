package com.nuvioboost.core.torrent

import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.RelayUse
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.MobileDataBudget
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class TorrentStatusSnapshot(
    val infoHashHex: String,
    val name: String,
    val state: String, // metadata, downloading, finished, paused, error
    val progress: Double,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val wifiBytes: Long,
    val mobileBytes: Long,
    val wifiPeers: Int,
    val mobilePeers: Int,
    val webSeeds: Int,
    val isPrivate: Boolean,
    val files: List<TorrentFileEntry>,
    val error: String? = null,
)

/**
 * Dual-network BitTorrent engine supporting:
 * - BEP-03 peer wire protocol (handshake, bitfield, have, choke/unchoke, interested, request/piece)
 * - BEP-10 extension protocol + BEP-09 `ut_metadata` (magnet links & Stremio `infoHash` streams!)
 * - BEP-11 PEX peer discovery (disabled on BEP-27 private torrents)
 * - BEP-19 Web Seeds (`ws=` / `url-list`) split across Wi-Fi + mobile data
 * - BEP-27 private torrent guard (no DHT/PEX, no mobile boost, single tracker)
 * - Maglev mobile-line rules:
 *     1. Extra, never instead: mobile peers only fill extra slots when Wi-Fi slots are full
 *     2. Download-only on mobile: never unchoke, never answer piece/metadata requests, no PEX sent
 *     3. Seeds first: non-seed mobile peers choking us > 60 s are dropped
 * - Piece-priority streaming window with seekable [readFileRange] for live playback in Nuvio!
 */
class BoostedTorrentEngine(
    private val downloadDir: File,
    private val network: DualNetworkProvider,
    private val budget: MobileDataBudget,
    private val registry: SocketCancelRegistry,
    private val prefsProvider: () -> BoostPrefs,
    private val trackerClient: TrackerClient = TrackerClient(),
    private val dhtClient: DhtClient = DhtClient(),
) : Closeable {
    companion object {
        const val BLOCK_SIZE = 16 * 1024 // 16 KiB standard BitTorrent block
        const val METADATA_PIECE_SIZE = 16 * 1024
        const val EXT_UT_METADATA = 1
        const val EXT_UT_PEX = 2
        const val MOBILE_CHOKED_DROP_MS = 60_000L
        private const val MSG_CHOKE = 0
        private const val MSG_UNCHOKE = 1
        private const val MSG_INTERESTED = 2
        private const val MSG_NOT_INTERESTED = 3
        private const val MSG_HAVE = 4
        private const val MSG_BITFIELD = 5
        private const val MSG_REQUEST = 6
        private const val MSG_PIECE = 7
        private const val MSG_CANCEL = 8
        private const val MSG_EXTENDED = 20

        fun mobileSlotsFor(peerLimit: Int, configuredCap: Int): Int =
            (peerLimit / 4).coerceIn(1, 8).coerceAtMost(configuredCap.coerceIn(1, 8))
    }

    private val peerId = ByteArray(20).also { id ->
        val prefix = "-NB0010-".toByteArray(Charsets.US_ASCII)
        System.arraycopy(prefix, 0, id, 0, prefix.size)
        val rng = SecureRandom()
        val tail = ByteArray(20 - prefix.size)
        rng.nextBytes(tail)
        System.arraycopy(tail, 0, id, prefix.size, tail.size)
    }

    private val sessions = ConcurrentHashMap<String, TorrentSession>()
    private val sessionMobileLive = AtomicInteger(0)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "nuvio-boost-torrent").apply { isDaemon = true }
    }
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "nuvio-boost-torrent-sched").apply { isDaemon = true }
    }

    fun addMagnet(magnetUri: String, initialPeers: List<InetSocketAddress> = emptyList()): TorrentSession {
        val magnet = TorrentMetadataParser.parseMagnet(magnetUri)
        return addOrGet(
            infoHash = magnet.infoHash,
            displayName = magnet.displayName ?: magnet.infoHashHex,
            trackers = magnet.trackers,
            webSeeds = magnet.webSeeds,
            initialInfo = null,
            initialPeers = initialPeers,
        )
    }

    fun addInfoHash(
        infoHashHex: String,
        displayName: String? = null,
        trackers: List<String> = emptyList(),
        webSeeds: List<String> = emptyList(),
        initialPeers: List<InetSocketAddress> = emptyList(),
    ): TorrentSession {
        val hash = TorrentMetadataParser.decodeInfoHash(infoHashHex)
        return addOrGet(
            infoHash = hash,
            displayName = displayName ?: TorrentMetadataParser.infoHashHex(hash),
            trackers = trackers,
            webSeeds = webSeeds,
            initialInfo = null,
            initialPeers = initialPeers,
        )
    }

    fun addTorrentBytes(
        bytes: ByteArray,
        initialPeers: List<InetSocketAddress> = emptyList(),
    ): TorrentSession {
        val info = TorrentMetadataParser.parseTorrentFile(bytes)
        return addOrGet(
            infoHash = info.infoHash,
            displayName = info.name,
            trackers = info.trackers,
            webSeeds = info.webSeeds,
            initialInfo = info,
            initialPeers = initialPeers,
        )
    }

    fun get(infoHashHex: String): TorrentSession? = sessions[infoHashHex.lowercase()]

    fun listSnapshots(): List<TorrentStatusSnapshot> = sessions.values.map { it.snapshot() }

    /** Concise live diagnostics for the Boost tab when streaming a torrent. */
    fun streamDiagnostics(): String {
        val active = sessions.values.firstOrNull { !it.snapshot().state.equals("finished", ignoreCase = true) }
            ?: return ""
        return "${active.snapshot().name}: ${active.streamDiagnostics()}"
    }

    fun remove(infoHashHex: String) {
        val key = infoHashHex.lowercase()
        if (!key.matches(Regex("^[0-9a-f]{40}$"))) return
        sessions.remove(key)?.close()
        runCatching {
            val target = File(downloadDir, key).canonicalFile
            val root = downloadDir.canonicalFile
            if (target.parentFile == root && target.exists()) target.deleteRecursively()
        }
    }

    /** Total disk bytes currently occupied by cached torrent files. */
    fun cacheSizeBytes(): Long = runCatching {
        if (!downloadDir.exists()) return 0L
        downloadDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    /** Closes all active torrent sessions and deletes every cached torrent file from disk. */
    fun clearCache(): Long {
        val freed = cacheSizeBytes()
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        runCatching {
            if (downloadDir.exists()) {
                downloadDir.listFiles()?.forEach { it.deleteRecursively() }
            }
        }
        return freed
    }

    /**
     * Evicts the oldest cached torrent folders until total cache size <= [maxBytes].
     * Skips [protectHashHex] (the torrent currently being opened/streamed).
     */
    fun enforceCacheCap(maxBytes: Long, protectHashHex: String? = null): Long {
        if (maxBytes <= 0L || !downloadDir.exists()) return 0L
        var total = cacheSizeBytes()
        if (total <= maxBytes) return 0L

        val protected = protectHashHex?.lowercase()
        val folders = downloadDir.listFiles()
            ?.filter { it.isDirectory && it.name.lowercase() != protected }
            ?.sortedBy { dir ->
                val touchFile = File(dir, ".last_access")
                if (touchFile.isFile) touchFile.lastModified() else dir.lastModified()
            }
            .orEmpty()

        var freed = 0L
        for (dir in folders) {
            if (total <= maxBytes) break
            val dirSize = runCatching {
                dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }.getOrDefault(0L)
            sessions.remove(dir.name.lowercase())?.close()
            if (dir.deleteRecursively()) {
                total -= dirSize
                freed += dirSize
            }
        }
        return freed
    }

    private fun addOrGet(
        infoHash: ByteArray,
        displayName: String,
        trackers: List<String>,
        webSeeds: List<String>,
        initialInfo: TorrentInfo?,
        initialPeers: List<InetSocketAddress>,
    ): TorrentSession {
        val hex = TorrentMetadataParser.infoHashHex(infoHash).lowercase()
        val existing = sessions[hex]
        if (existing != null) {
            existing.addCandidatePeers(initialPeers)
            if (initialInfo != null) existing.installMetadata(initialInfo)
            return existing
        }
        val session = TorrentSession(
            infoHash = infoHash,
            displayName = displayName,
            initialTrackers = trackers,
            initialWebSeeds = webSeeds,
            initialInfo = initialInfo,
            outputRoot = File(downloadDir, hex),
        )
        val prev = sessions.putIfAbsent(hex, session)
        if (prev != null) {
            session.close()
            prev.addCandidatePeers(initialPeers)
            return prev
        }
        session.addCandidatePeers(initialPeers)
        session.start()
        return session
    }

    override fun close() {
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        scheduler.shutdownNow()
        executor.shutdownNow()
    }

    inner class TorrentSession internal constructor(
        val infoHash: ByteArray,
        private val displayName: String,
        initialTrackers: List<String>,
        initialWebSeeds: List<String>,
        initialInfo: TorrentInfo?,
        private val outputRoot: File,
    ) : Closeable {
        val infoHashHex: String = TorrentMetadataParser.infoHashHex(infoHash).lowercase()

        @Volatile var info: TorrentInfo? = initialInfo
            private set
        @Volatile private var paused = false
        @Volatile private var closed = false
        @Volatile private var lastError: String? = null

        private val trackers = initialTrackers.ifEmpty { TorrentMetadataParser.DEFAULT_PUBLIC_TRACKERS }
        private val webSeeds = initialWebSeeds.toMutableList()

        private val stateLock = ReentrantLock()
        private val pieceAvailable = stateLock.newCondition()
        private val havePieces = BitSet()
        private val inFlightPieces = ConcurrentHashMap<Int, Long>() // pieceIdx -> assignedAtMs
        private var pieceBuffers = ConcurrentHashMap<Int, PieceAssembly>()
        private val candidatePeers = ConcurrentLinkedQueue<InetSocketAddress>()
        private val knownPeerKeys = ConcurrentHashMap.newKeySet<String>()

        // Streaming cursor priority (concurrent active readers prevent ExoPlayer range probes from thrashing)
        @Volatile private var streamFileIdx: Int = -1
        @Volatile private var streamPriorityPiece: Int = 0
        private val activeReaders = ConcurrentHashMap<Long, Int>()
        private val readerIdSeq = AtomicLong(0L)

        private val wifiPeersLive = AtomicInteger(0)
        private val mobilePeersLive = AtomicInteger(0)
        private val wifiBytes = AtomicLong(0L)
        private val mobileBytes = AtomicLong(0L)
        private val downloadedVerifiedBytes = AtomicLong(0L)
        private val wifiPeerLimit = 24

        private var wantedGuard: Closeable? = null
        private var storageLock = Any()

        // Metadata assembly (BEP-09)
        private val metaLock = Any()
        private var metaSize: Int = -1
        private var metaPieces: Array<ByteArray?> = emptyArray()

        internal fun start() {
            outputRoot.mkdirs()
            val cur = info
            if (cur != null) {
                initStorageFor(cur)
                updateWantedGuard()
            } else {
                updateWantedGuard()
            }
            executor.execute { announceLoop() }
            executor.execute { dialLoop() }
            if (webSeeds.isNotEmpty() && cur != null) {
                spawnWebSeeds(cur)
            }
        }

        fun pause() {
            paused = true
            updateWantedGuard()
        }

        fun resume() {
            if (closed) return
            paused = false
            updateWantedGuard()
        }

        fun addCandidatePeers(peers: Collection<InetSocketAddress>) {
            peers.forEach { addr ->
                val key = "${addr.address?.hostAddress ?: addr.hostString}:${addr.port}"
                if (knownPeerKeys.add(key)) {
                    candidatePeers.add(addr)
                }
            }
        }

        internal fun installMetadata(newInfo: TorrentInfo) {
            synchronized(metaLock) {
                if (info != null) return
                info = newInfo
                newInfo.webSeeds.forEach { if (!webSeeds.contains(it)) webSeeds.add(it) }
                initStorageFor(newInfo)
                if (webSeeds.isNotEmpty()) spawnWebSeeds(newInfo)
                stateLock.withLock { pieceAvailable.signalAll() }
                updateWantedGuard()
            }
        }

        fun awaitMetadata(timeoutMs: Long = 45_000L): TorrentInfo? {
            val deadline = System.currentTimeMillis() + timeoutMs
            stateLock.withLock {
                while (info == null && !closed && System.currentTimeMillis() < deadline) {
                    val waitMs = (deadline - System.currentTimeMillis()).coerceAtMost(500L)
                    pieceAvailable.await(waitMs, TimeUnit.MILLISECONDS)
                }
                return info
            }
        }

        /**
         * Pick the largest video file in the torrent when no explicit file index is specified.
         */
        fun pickDefaultVideoFileIndex(): Int {
            val meta = info ?: return 0
            val videoExts = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "ts")
            val videoFiles = meta.files.filter { f ->
                val ext = f.path.substringAfterLast('.', "").lowercase()
                ext in videoExts
            }
            return (videoFiles.maxByOrNull { it.length } ?: meta.files.maxByOrNull { it.length })?.index ?: 0
        }

        /**
         * Reads `[start..endInclusive]` from file [fileIndex], prioritizing the needed pieces
         * over Wi-Fi + mobile data and blocking until each piece passes SHA-1 verification.
         */
        fun readFileRange(
            fileIndex: Int,
            start: Long,
            endInclusive: Long,
            out: java.io.OutputStream,
            isClientAlive: () -> Boolean,
        ) {
            val meta = awaitMetadata() ?: throw IOException("Timed out waiting for torrent metadata")
            val file = meta.files.getOrNull(fileIndex) ?: throw IOException("Invalid file index $fileIndex")
            val clampedEnd = endInclusive.coerceAtMost(file.length - 1L)
            if (start > clampedEnd || start < 0L) return

            streamFileIdx = fileIndex
            val readerId = readerIdSeq.incrementAndGet()
            try {
                var pos = start
                while (pos <= clampedEnd && !closed && isClientAlive()) {
                    val absPos = file.offset + pos
                    val pieceIdx = (absPos / meta.pieceLength).toInt()
                    val inPieceOffset = (absPos % meta.pieceLength).toInt()
                    val pieceLen = meta.pieceLengthOf(pieceIdx)
                    val toRead = minOf((pieceLen - inPieceOffset).toLong(), clampedEnd - pos + 1L).toInt()
                    streamPriorityPiece = pieceIdx
                    activeReaders[readerId] = pieceIdx

                    awaitPiece(pieceIdx, isClientAlive)
                    if (!isClientAlive() || closed) return

                    val buf = ByteArray(toRead)
                    synchronized(storageLock) {
                        readAbsoluteLocked(meta, absPos, buf)
                    }
                    out.write(buf)
                    out.flush()
                    pos += toRead
                }
            } finally {
                activeReaders.remove(readerId)
            }
        }

        fun streamDiagnostics(): String {
            val meta = info ?: return "Fetching metadata · Wi-Fi peers: ${wifiPeersLive.get()} · Mobile peers: ${mobilePeersLive.get()}"
            val waiting = activeReaders.values.distinct().sorted()
            val waitText = if (waiting.isNotEmpty()) "Waiting piece ${waiting.joinToString(",")}" else "Idle"
            return "$waitText / ${meta.pieceCount} · Wi-Fi: ${wifiPeersLive.get()} · Mobile: ${mobilePeersLive.get()}"
        }

        private fun awaitPiece(pieceIdx: Int, isClientAlive: () -> Boolean) {
            stateLock.withLock {
                while (!havePieces.get(pieceIdx) && !closed && isClientAlive()) {
                    pieceAvailable.await(250L, TimeUnit.MILLISECONDS)
                }
            }
        }

        fun snapshot(): TorrentStatusSnapshot {
            val meta = info
            val total = meta?.totalLength ?: 0L
            val done = downloadedVerifiedBytes.get().coerceAtMost(total)
            val progress = if (total > 0L) done.toDouble() / total.toDouble() else 0.0
            val state = when {
                lastError != null -> "error"
                paused -> "paused"
                meta == null -> "metadata"
                done >= total && total > 0L -> "finished"
                else -> "downloading"
            }
            return TorrentStatusSnapshot(
                infoHashHex = infoHashHex,
                name = meta?.name ?: displayName,
                state = state,
                progress = progress,
                downloadedBytes = done,
                totalBytes = total,
                wifiBytes = wifiBytes.get(),
                mobileBytes = mobileBytes.get(),
                wifiPeers = wifiPeersLive.get(),
                mobilePeers = mobilePeersLive.get(),
                webSeeds = webSeeds.size,
                isPrivate = meta?.isPrivate == true,
                files = meta?.files.orEmpty(),
                error = lastError,
            )
        }

        private fun isComplete(): Boolean {
            val meta = info ?: return false
            return synchronized(havePieces) { havePieces.cardinality() >= meta.pieceCount }
        }

        private fun updateWantedGuard() {
            val cur = info
            val wants = !closed && !paused && !isComplete() && cur?.isPrivate != true && prefsProvider().enabled
            if (wants && wantedGuard == null) {
                wantedGuard = registry.acquireWanted()
            } else if (!wants && wantedGuard != null) {
                wantedGuard?.close()
                wantedGuard = null
            }
        }

        private fun initStorageFor(meta: TorrentInfo) {
            synchronized(storageLock) {
                meta.files.forEach { f ->
                    val target = File(outputRoot, f.path)
                    target.parentFile?.mkdirs()
                    if (!target.exists() && f.length >= 0L) {
                        RandomAccessFile(target, "rw").use { it.setLength(f.length) }
                    }
                }
                touchLastAccessLocked()
                loadResumeBitfieldLocked(meta)
            }
        }

        private fun touchLastAccessLocked() {
            runCatching {
                File(outputRoot, ".last_access").writeText(System.currentTimeMillis().toString())
            }
        }

        private fun saveResumeBitfieldLocked() {
            runCatching {
                val bytes = synchronized(havePieces) { havePieces.toByteArray() }
                val tmp = File(outputRoot, ".resume.bits.tmp")
                val target = File(outputRoot, ".resume.bits")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
        }

        private fun loadResumeBitfieldLocked(meta: TorrentInfo) {
            val file = File(outputRoot, ".resume.bits")
            if (!file.isFile) return
            // Guard against stale resume bitfields if backing files were truncated or deleted.
            val filesValid = meta.files.all { entry ->
                val target = File(outputRoot, entry.path)
                target.isFile && target.length() == entry.length
            }
            if (!filesValid) {
                file.delete()
                return
            }
            val saved = runCatching { BitSet.valueOf(file.readBytes()) }.getOrNull() ?: return
            var restoredBytes = 0L
            synchronized(havePieces) {
                for (i in 0 until meta.pieceCount) {
                    if (saved.get(i)) {
                        havePieces.set(i)
                        restoredBytes += meta.pieceLengthOf(i).toLong()
                    }
                }
            }
            if (restoredBytes > 0L) {
                downloadedVerifiedBytes.set(restoredBytes)
            }
        }

        private fun announceLoop() {
            while (!closed) {
                if (!paused && !isComplete()) {
                    val isPriv = info?.isPrivate == true
                    val left = (info?.totalLength ?: 1L) - downloadedVerifiedBytes.get()

                    // Run BEP-05 DHT concurrently with trackers so slow/blocked trackers never delay DHT peers.
                    if (!isPriv) {
                        executor.execute {
                            val dhtPeers = runCatching { dhtClient.findPeers(infoHash, maxQueries = 16, timeoutMs = 4_000L) }
                                .getOrElse { emptySet() }
                            if (dhtPeers.isNotEmpty()) {
                                addCandidatePeers(dhtPeers)
                                com.nuvioboost.core.diagnostics.BoostLogBuffer.add("DHT", "Found ${dhtPeers.size} peer(s)")
                            }
                        }
                    }

                    trackerClient.announceAll(
                        trackers = trackers,
                        infoHash = infoHash,
                        peerId = peerId,
                        port = 6881,
                        left = left,
                        isPrivate = isPriv,
                        onPeersFound = { addCandidatePeers(it) },
                    )
                }
                try {
                    Thread.sleep(30_000L)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }

        private fun dialLoop() {
            while (!closed) {
                if (paused || isComplete()) {
                    try {
                        Thread.sleep(500L)
                    } catch (_: InterruptedException) {
                        return
                    }
                    continue
                }
                val addr = candidatePeers.poll()
                if (addr == null) {
                    try {
                        Thread.sleep(300L)
                    } catch (_: InterruptedException) {
                        return
                    }
                    continue
                }
                val prefs = prefsProvider()
                val cur = info
                val canWifi = wifiPeersLive.get() < wifiPeerLimit
                if (canWifi) {
                    wifiPeersLive.incrementAndGet()
                    executor.execute {
                        try {
                            runPeer(addr, useMobile = false)
                        } finally {
                            wifiPeersLive.decrementAndGet()
                        }
                    }
                } else {
                    // Extra, never instead: only use mobile data when Wi-Fi slots are full.
                    val torrentMobileCap = mobileSlotsFor(wifiPeerLimit, prefs.torrentMobileSlots)
                    val allowedOnMobile = cur?.isPrivate != true &&
                        prefs.enabled &&
                        network.isMobileBoostActive() &&
                        addr.address?.let { network.isAllowedMobileAddress(it) } != false &&
                        mobilePeersLive.get() < torrentMobileCap &&
                        sessionMobileLive.get() < prefs.torrentSessionMaxMobilePeers
                    if (allowedOnMobile) {
                        mobilePeersLive.incrementAndGet()
                        sessionMobileLive.incrementAndGet()
                        executor.execute {
                            try {
                                runPeer(addr, useMobile = true)
                            } finally {
                                mobilePeersLive.decrementAndGet()
                                sessionMobileLive.decrementAndGet()
                            }
                        }
                    }
                }
            }
        }

        private fun runPeer(addr: InetSocketAddress, useMobile: Boolean) {
            var ticket: SocketCancelRegistry.Ticket? = null
            val socket: Socket = try {
                if (useMobile) {
                    val host = addr.address?.hostAddress ?: addr.hostString
                    val (s, t) = network.openMobileSocket(host, addr.port, 8_000, RelayUse.PEERS)
                    ticket = t
                    s
                } else {
                    network.openWifiSocket(addr.address?.hostAddress ?: addr.hostString, addr.port, 8_000)
                }
            } catch (_: IOException) {
                return
            }

            try {
                socket.soTimeout = 30_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                // BEP-03 Handshake with BEP-10 extension bit (reserved[5] |= 0x10)
                val handshake = ByteArray(68)
                handshake[0] = 19
                System.arraycopy("BitTorrent protocol".toByteArray(Charsets.US_ASCII), 0, handshake, 1, 19)
                handshake[25] = 0x10 // BEP-10 extension protocol
                System.arraycopy(infoHash, 0, handshake, 28, 20)
                System.arraycopy(peerId, 0, handshake, 48, 20)
                output.write(handshake)
                output.flush()

                val reply = ByteArray(68)
                readFullyCounted(input, reply, useMobile)
                if (reply[0].toInt() != 19) return
                for (i in 0 until 20) {
                    if (reply[28 + i] != infoHash[i]) return
                }
                val supportsExt = (reply[25].toInt() and 0x10) != 0
                var peerUtMetadataId = 0
                var peerUtPexId = 0
                var peerMaxPipeline = 16 // Conservative default respected by libtorrent/qBittorrent/Transmission

                if (supportsExt) {
                    val extDict = mutableMapOf<String, BValue>(
                        "ut_metadata" to Bencode.int(EXT_UT_METADATA.toLong()),
                    )
                    // Never send PEX over mobile or for private torrents
                    if (!useMobile && info?.isPrivate != true) {
                        extDict["ut_pex"] = Bencode.int(EXT_UT_PEX.toLong())
                    }
                    val payload = Bencode.encode(
                        Bencode.dictOf(
                            "m" to BValue.BDict(LinkedHashMap(extDict)),
                            "v" to Bencode.str("NuvioBoost 0.6.3"),
                            "reqq" to Bencode.int(64L),
                        ),
                    )
                    sendExtended(output, 0, payload)
                }

                // Express interest so the peer unchokes us; NEVER unchoke mobile peers (download-only rule).
                sendSimple(output, MSG_INTERESTED)

                val peerPieces = BitSet()
                var peerChoking = true
                var chokedSinceMs = System.currentTimeMillis()
                var activePiece = -1
                val pendingOffsets = LinkedHashMap<Int, Long>() // blockOffset -> sentAtMs

                fun topUpPipeline(cur: TorrentInfo) {
                    if (peerChoking || activePiece < 0) return
                    val now = System.currentTimeMillis()
                    val pLen = cur.pieceLengthOf(activePiece)
                    val assembly = pieceBuffers.computeIfAbsent(activePiece) { PieceAssembly(pLen) }
                    if (assembly.isComplete()) {
                        finishPieceIfReady(cur, activePiece, assembly)
                        pendingOffsets.clear()
                        activePiece = -1
                        return
                    }
                    // Drop any block offset already fulfilled by another peer or timed out (> 6s).
                    val it = pendingOffsets.entries.iterator()
                    while (it.hasNext()) {
                        val (off, sentAt) = it.next()
                        if (assembly.hasBlock(off) || now - sentAt > 6_000L) {
                            it.remove()
                        }
                    }
                    // Fill sliding window up to peerMaxPipeline.
                    var off = 0
                    while (off < pLen && pendingOffsets.size < peerMaxPipeline) {
                        if (!assembly.hasBlock(off) && !pendingOffsets.containsKey(off)) {
                            val blkLen = minOf(BLOCK_SIZE, pLen - off)
                            sendRequest(output, activePiece, off, blkLen)
                            pendingOffsets[off] = now
                        }
                        off += BLOCK_SIZE
                    }
                }

                while (!closed && !paused && !isComplete()) {
                    if (useMobile && (ticket?.isCancelled() == true || !network.isMobileBoostActive())) return
                    // Seeds first: drop non-seed mobile peers keeping us choked > 60 s
                    if (useMobile && peerChoking && System.currentTimeMillis() - chokedSinceMs > MOBILE_CHOKED_DROP_MS) {
                        val cur = info
                        val isSeed = cur != null && peerPieces.cardinality() >= cur.pieceCount
                        if (!isSeed) return
                    }

                    // Pick a piece and keep the sliding window full when unchoked and metadata is ready.
                    val cur = info
                    if (!peerChoking && cur != null) {
                        if (activePiece < 0) {
                            activePiece = pickNextPiece(cur, peerPieces)
                            pendingOffsets.clear()
                        }
                        if (activePiece >= 0) {
                            topUpPipeline(cur)
                        }
                    }

                    val msgLen = try {
                        readIntCounted(input, useMobile)
                    } catch (_: IOException) {
                        return
                    }
                    if (msgLen == 0) continue // keep-alive
                    if (msgLen < 0 || msgLen > 4 * 1024 * 1024) return
                    val msgId = readUnsignedByteCounted(input, useMobile)
                    val bodyLen = msgLen - 1
                    val body = ByteArray(bodyLen)
                    if (bodyLen > 0) readFullyCounted(input, body, useMobile)

                    when (msgId) {
                        MSG_CHOKE -> {
                            peerChoking = true
                            chokedSinceMs = System.currentTimeMillis()
                            pendingOffsets.clear()
                            if (activePiece >= 0) {
                                inFlightPieces.remove(activePiece)
                                activePiece = -1
                            }
                        }
                        MSG_UNCHOKE -> {
                            peerChoking = false
                        }
                        MSG_HAVE -> if (body.size == 4) {
                            val idx = bytesToInt(body, 0)
                            if (idx >= 0) peerPieces.set(idx)
                        }
                        MSG_BITFIELD -> {
                            for (i in body.indices) {
                                val b = body[i].toInt() and 0xFF
                                for (bit in 0 until 8) {
                                    if ((b and (1 shl (7 - bit))) != 0) {
                                        peerPieces.set(i * 8 + bit)
                                    }
                                }
                            }
                        }
                        MSG_PIECE -> if (body.size >= 8 && cur != null) {
                            val pIdx = bytesToInt(body, 0)
                            val begin = bytesToInt(body, 4)
                            val block = body.copyOfRange(8, body.size)
                            val assembly = pieceBuffers[pIdx]
                            if (assembly != null) {
                                assembly.putBlock(begin, block)
                                if (pIdx == activePiece) pendingOffsets.remove(begin)
                                if (assembly.isComplete()) {
                                    finishPieceIfReady(cur, pIdx, assembly)
                                    if (pIdx == activePiece) {
                                        pendingOffsets.clear()
                                        activePiece = -1
                                    }
                                }
                            }
                        }
                        MSG_REQUEST, MSG_CANCEL -> {
                            // Download-only rule on mobile; we also act as a lightweight streaming leecher.
                        }
                        MSG_EXTENDED -> if (body.isNotEmpty()) {
                            val extId = body[0].toInt() and 0xFF
                            val extBody = body.copyOfRange(1, body.size)
                            when (extId) {
                                0 -> {
                                    val dict = runCatching { Bencode.decodeAll(extBody) as? BValue.BDict }.getOrNull()
                                    val m = dict?.getDict("m")
                                    peerUtMetadataId = m?.getLong("ut_metadata")?.toInt() ?: 0
                                    peerUtPexId = m?.getLong("ut_pex")?.toInt() ?: 0
                                    val remoteReqq = dict?.getLong("reqq")?.toInt() ?: 0
                                    if (remoteReqq > 0) {
                                        peerMaxPipeline = remoteReqq.coerceIn(4, 32)
                                    }
                                    val ms = dict?.getLong("metadata_size")?.toInt() ?: -1
                                    if (info == null && ms > 0 && peerUtMetadataId > 0) {
                                        initMetadataSize(ms)
                                        requestMissingMetadataPieces(output, peerUtMetadataId)
                                    }
                                }
                                EXT_UT_METADATA -> if (info == null) {
                                    handleUtMetadata(extBody, output, peerUtMetadataId)
                                }
                                EXT_UT_PEX -> if (info?.isPrivate != true) {
                                    val dict = runCatching { Bencode.decodeAll(extBody) as? BValue.BDict }.getOrNull()
                                    val added = dict?.getBytes("added")
                                    if (added != null) {
                                        addCandidatePeers(TrackerClient.parseCompactIpv4Peers(added))
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Normal peer churn
            } finally {
                runCatching { socket.close() }
                ticket?.close()
            }
        }

        private fun pickNextPiece(meta: TorrentInfo, peerPieces: BitSet): Int {
            val now = System.currentTimeMillis()
            val targetFile = if (streamFileIdx in meta.files.indices) streamFileIdx else pickDefaultVideoFileIndex()
            val fileRange = meta.pieceRangeForFile(targetFile)
            val cursor = streamPriorityPiece.coerceIn(fileRange.first, maxOf(fileRange.first, fileRange.last))
            val readerHeads = activeReaders.values.distinct().filter { it in 0 until meta.pieceCount }
            val urgentSet = readerHeads.toSet()

            val preferredOrder = sequence {
                // 1. All active ExoPlayer reader heads first (prevents concurrent range probes from thrashing).
                for (head in readerHeads) yield(head)
                // 2. Fast-start container header/footer pieces (first 4 + last 2 for MP4 moov / MKV Cues).
                if (fileRange.first <= fileRange.last) {
                    for (p in fileRange.first..minOf(fileRange.first + 3, fileRange.last)) yield(p)
                    for (p in maxOf(fileRange.first, fileRange.last - 1)..fileRange.last) yield(p)
                }
                // 3. Sliding prefetch windows ahead of every active reader + main cursor.
                for (head in readerHeads) {
                    for (p in (head + 1)..minOf(head + 8, fileRange.last)) yield(p)
                }
                for (p in cursor..minOf(cursor + 8, fileRange.last)) yield(p)
                // 4. Remaining file pieces, then rest of torrent.
                for (p in fileRange.first..fileRange.last) yield(p)
                for (p in 0 until meta.pieceCount) yield(p)
            }

            synchronized(havePieces) {
                for (idx in preferredOrder) {
                    if (idx < 0 || idx >= meta.pieceCount) continue
                    if (havePieces.get(idx) || !peerPieces.get(idx)) continue
                    val assigned = inFlightPieces[idx]
                    val staleTimeout = if (idx in urgentSet) 8_000L else 20_000L
                    if (assigned == null || now - assigned > staleTimeout) {
                        inFlightPieces[idx] = now
                        return idx
                    }
                }
            }
            return -1
        }

        private fun finishPieceIfReady(meta: TorrentInfo, pieceIdx: Int, assembly: PieceAssembly) {
            val data = assembly.toBytes()
            val hash = TorrentMetadataParser.sha1(data)
            pieceBuffers.remove(pieceIdx)
            inFlightPieces.remove(pieceIdx)
            if (!hash.contentEquals(meta.pieceHashes[pieceIdx])) {
                return
            }
            synchronized(storageLock) {
                writeAbsoluteLocked(meta, pieceIdx.toLong() * meta.pieceLength.toLong(), data)
            }
            val newlyAdded = synchronized(havePieces) {
                if (havePieces.get(pieceIdx)) {
                    false
                } else {
                    havePieces.set(pieceIdx)
                    true
                }
            }
            if (newlyAdded) {
                downloadedVerifiedBytes.addAndGet(data.size.toLong())
                synchronized(storageLock) {
                    saveResumeBitfieldLocked()
                    touchLastAccessLocked()
                }
                val cap = prefsProvider().maxTorrentCacheBytes
                if (cap > 0L) enforceCacheCap(cap, protectHashHex = infoHashHex)
                stateLock.withLock { pieceAvailable.signalAll() }
                if (isComplete()) updateWantedGuard()
            }
        }

        private fun spawnWebSeeds(meta: TorrentInfo) {
            webSeeds.take(4).forEach { seedUrl ->
                executor.execute {
                    runWebSeed(meta, seedUrl)
                }
            }
        }

        /**
         * BEP-19 Web Seed worker: downloads missing pieces over HTTP Range,
         * alternating across Wi-Fi and mobile data when Boost Mode is active!
         */
        private fun runWebSeed(meta: TorrentInfo, seedUrl: String) {
            var toggle = 0
            while (!closed && !paused && !isComplete()) {
                val allSet = BitSet(meta.pieceCount).apply { set(0, meta.pieceCount) }
                val pieceIdx = pickNextPiece(meta, allSet)
                if (pieceIdx < 0) return
                val absStart = pieceIdx.toLong() * meta.pieceLength.toLong()
                val pLen = meta.pieceLengthOf(pieceIdx)
                val absEnd = absStart + pLen - 1L
                val useMobile = (toggle++ % 2 == 1) && !meta.isPrivate && network.isMobileBoostActive()
                val client = if (useMobile) network.mobileHttpClientOrNull() ?: network.wifiHttpClient else network.wifiHttpClient
                val isActuallyMobile = useMobile && client !== network.wifiHttpClient
                val ticket = if (isActuallyMobile) registry.register() else null

                try {
                    val data = fetchWebSeedPiece(meta, seedUrl, absStart, absEnd, client, isActuallyMobile, ticket)
                    if (data != null && data.size == pLen) {
                        val assembly = PieceAssembly(pLen).apply { putBlock(0, data) }
                        finishPieceIfReady(meta, pieceIdx, assembly)
                    } else {
                        inFlightPieces.remove(pieceIdx)
                    }
                } catch (_: IOException) {
                    inFlightPieces.remove(pieceIdx)
                    try {
                        Thread.sleep(2_000L)
                    } catch (_: InterruptedException) {
                        return
                    }
                } finally {
                    ticket?.close()
                }
            }
        }

        private fun fetchWebSeedPiece(
            meta: TorrentInfo,
            seedUrl: String,
            absStart: Long,
            absEnd: Long,
            client: okhttp3.OkHttpClient,
            isMobile: Boolean,
            ticket: SocketCancelRegistry.Ticket?,
        ): ByteArray? {
            val out = ByteArrayOutputStream()
            for (f in meta.files) {
                val overlapStart = maxOf(absStart, f.offset)
                val overlapEnd = minOf(absEnd, f.endOffset - 1L)
                if (overlapStart > overlapEnd) continue
                val relStart = overlapStart - f.offset
                val relEnd = overlapEnd - f.offset
                val targetUrl = if (meta.files.size == 1 && !seedUrl.endsWith("/")) {
                    seedUrl
                } else {
                    val base = seedUrl.trimEnd('/')
                    "$base/${meta.name}/${f.path}"
                }
                val req = Request.Builder().url(targetUrl)
                    .header("Range", "bytes=$relStart-$relEnd")
                    .header("Accept-Encoding", "identity")
                    .build()
                val call = client.newCall(req)
                ticket?.onCancel { runCatching { call.cancel() } }
                call.execute().use { res ->
                    if (res.code != 206 && res.code != 200) return null
                    val input = res.body?.byteStream() ?: return null
                    val buf = ByteArray(32 * 1024)
                    var remaining = relEnd - relStart + 1L
                    while (remaining > 0L) {
                        val want = minOf(buf.size.toLong(), remaining)
                        val grant = if (isMobile) budget.take(want) else null
                        if (grant != null && grant.bytes <= 0L) throw IOException("cap hit")
                        val n = input.read(buf, 0, (grant?.bytes ?: want).toInt())
                        if (n <= 0) {
                            if (grant != null) budget.giveBack(grant, 0L)
                            break
                        }
                        if (grant != null) budget.giveBack(grant, n.toLong())
                        out.write(buf, 0, n)
                        remaining -= n
                        if (isMobile) {
                            mobileBytes.addAndGet(n.toLong())
                            registry.recordMobileBytes(n.toLong(), countsAsDownstreamProof = true)
                        } else {
                            wifiBytes.addAndGet(n.toLong())
                            registry.recordWifiBytes(n.toLong())
                        }
                    }
                }
            }
            return out.toByteArray()
        }

        private fun initMetadataSize(size: Int) {
            synchronized(metaLock) {
                if (metaSize > 0 || size <= 0 || size > 16 * 1024 * 1024) return
                metaSize = size
                val count = (size + METADATA_PIECE_SIZE - 1) / METADATA_PIECE_SIZE
                metaPieces = arrayOfNulls(count)
            }
        }

        private fun requestMissingMetadataPieces(output: DataOutputStream, peerUtMetaId: Int) {
            val missing = synchronized(metaLock) {
                metaPieces.indices.filter { metaPieces[it] == null }
            }
            missing.forEach { piece ->
                val payload = Bencode.encode(
                    Bencode.dictOf(
                        "msg_type" to Bencode.int(0),
                        "piece" to Bencode.int(piece.toLong()),
                    ),
                )
                sendExtended(output, peerUtMetaId, payload)
            }
        }

        private fun handleUtMetadata(extBody: ByteArray, output: DataOutputStream, peerUtMetaId: Int) {
            val (decoded, endPos) = runCatching { Bencode.decode(extBody, 0) }.getOrNull() ?: return
            val dict = decoded as? BValue.BDict ?: return
            val msgType = dict.getLong("msg_type")?.toInt() ?: return
            if (msgType != 1) return // Only accept data messages; never serve metadata over mobile/leecher.
            val pieceIdx = dict.getLong("piece")?.toInt() ?: return
            val totalSize = dict.getLong("total_size")?.toInt() ?: metaSize
            if (totalSize > 0 && metaSize <= 0) initMetadataSize(totalSize)
            val slice = extBody.copyOfRange(endPos, extBody.size)
            val assembled: ByteArray? = synchronized(metaLock) {
                if (pieceIdx !in metaPieces.indices) return
                metaPieces[pieceIdx] = slice
                if (metaPieces.all { it != null }) {
                    val out = ByteArrayOutputStream(metaSize)
                    metaPieces.forEach { out.write(it!!) }
                    out.toByteArray()
                } else {
                    null
                }
            }
            if (assembled != null) {
                runCatching {
                    val parsed = TorrentMetadataParser.parseInfoBytes(assembled, infoHash, trackers, webSeeds)
                    installMetadata(parsed)
                }.onFailure {
                    synchronized(metaLock) {
                        metaPieces.indices.forEach { metaPieces[it] = null }
                    }
                    if (peerUtMetaId > 0) requestMissingMetadataPieces(output, peerUtMetaId)
                }
            }
        }

        private fun writeAbsoluteLocked(meta: TorrentInfo, absStart: Long, data: ByteArray) {
            var remaining = data.size
            var dataPos = 0
            var absPos = absStart
            for (f in meta.files) {
                if (remaining <= 0) break
                if (absPos >= f.endOffset || absPos + remaining <= f.offset) continue
                val fileStart = (absPos - f.offset).coerceAtLeast(0L)
                val writable = minOf(remaining.toLong(), f.length - fileStart).toInt()
                if (writable <= 0) continue
                RandomAccessFile(File(outputRoot, f.path), "rw").use { raf ->
                    raf.seek(fileStart)
                    raf.write(data, dataPos, writable)
                }
                dataPos += writable
                absPos += writable
                remaining -= writable
            }
        }

        private fun readAbsoluteLocked(meta: TorrentInfo, absStart: Long, dest: ByteArray) {
            var remaining = dest.size
            var destPos = 0
            var absPos = absStart
            for (f in meta.files) {
                if (remaining <= 0) break
                if (absPos >= f.endOffset || absPos + remaining <= f.offset) continue
                val fileStart = (absPos - f.offset).coerceAtLeast(0L)
                val readable = minOf(remaining.toLong(), f.length - fileStart).toInt()
                if (readable <= 0) continue
                RandomAccessFile(File(outputRoot, f.path), "r").use { raf ->
                    raf.seek(fileStart)
                    raf.readFully(dest, destPos, readable)
                }
                destPos += readable
                absPos += readable
                remaining -= readable
            }
        }

        private fun readFullyCounted(input: DataInputStream, buf: ByteArray, isMobile: Boolean) {
            var off = 0
            while (off < buf.size) {
                val want = (buf.size - off).toLong()
                val grant = if (isMobile) budget.take(want) else null
                if (grant != null && grant.bytes <= 0L) throw IOException("Mobile cap hit")
                val toRead = (grant?.bytes ?: want).toInt()
                val n = try {
                    input.read(buf, off, toRead)
                } catch (io: IOException) {
                    if (grant != null) budget.giveBack(grant, 0L)
                    throw io
                }
                if (n <= 0) {
                    if (grant != null) budget.giveBack(grant, 0L)
                    throw IOException("Peer EOF")
                }
                if (grant != null) budget.giveBack(grant, n.toLong())
                off += n
                if (isMobile) {
                    mobileBytes.addAndGet(n.toLong())
                    registry.recordMobileBytes(n.toLong(), countsAsDownstreamProof = true)
                } else {
                    wifiBytes.addAndGet(n.toLong())
                    registry.recordWifiBytes(n.toLong())
                }
            }
        }

        private fun readIntCounted(input: DataInputStream, isMobile: Boolean): Int {
            val b = ByteArray(4)
            readFullyCounted(input, b, isMobile)
            return bytesToInt(b, 0)
        }

        private fun readUnsignedByteCounted(input: DataInputStream, isMobile: Boolean): Int {
            val b = ByteArray(1)
            readFullyCounted(input, b, isMobile)
            return b[0].toInt() and 0xFF
        }

        private fun sendSimple(out: DataOutputStream, msgId: Int) {
            out.writeInt(1)
            out.writeByte(msgId)
            out.flush()
        }

        private fun sendRequest(out: DataOutputStream, index: Int, begin: Int, length: Int) {
            out.writeInt(13)
            out.writeByte(MSG_REQUEST)
            out.writeInt(index)
            out.writeInt(begin)
            out.writeInt(length)
            out.flush()
        }

        private fun sendExtended(out: DataOutputStream, extId: Int, payload: ByteArray) {
            out.writeInt(2 + payload.size)
            out.writeByte(MSG_EXTENDED)
            out.writeByte(extId)
            out.write(payload)
            out.flush()
        }

        private fun bytesToInt(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

        override fun close() {
            closed = true
            wantedGuard?.close()
            wantedGuard = null
            stateLock.withLock { pieceAvailable.signalAll() }
        }
    }

    private class PieceAssembly(val totalLength: Int) {
        private val data = ByteArray(totalLength)
        private val blockCount = (totalLength + BLOCK_SIZE - 1) / BLOCK_SIZE
        private val received = BitSet(blockCount)

        @Synchronized
        fun putBlock(begin: Int, block: ByteArray) {
            if (begin < 0 || begin + block.size > totalLength) return
            System.arraycopy(block, 0, data, begin, block.size)
            received.set(begin / BLOCK_SIZE)
        }

        @Synchronized
        fun hasBlock(begin: Int): Boolean = received.get(begin / BLOCK_SIZE)

        @Synchronized
        fun isComplete(): Boolean = received.cardinality() >= blockCount

        @Synchronized
        fun toBytes(): ByteArray = data
    }
}
