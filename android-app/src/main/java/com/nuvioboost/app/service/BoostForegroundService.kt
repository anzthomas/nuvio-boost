package com.nuvioboost.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.nuvioboost.app.data.BoostStore
import com.nuvioboost.app.network.AndroidBoostController
import com.nuvioboost.app.ui.MainActivity
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.http.BoostedHttpDownloader
import com.nuvioboost.core.net.LocalSocks5Relay
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.BoostState
import com.nuvioboost.core.policy.MobileDataBudget
import com.nuvioboost.core.proxy.LocalBoostServer
import com.nuvioboost.core.torrent.BoostedTorrentEngine
import com.nuvioboost.core.torrent.TorrentStatusSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

data class DownloadTaskItem(
    val id: String,
    val title: String,
    val source: String,
    val kind: String, // "http", "hls", "torrent"
    val progress: Double = 0.0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val wifiBytes: Long = 0L,
    val mobileBytes: Long = 0L,
    val state: String = "queued", // queued, downloading, completed, error
    val message: String? = null,
)

data class BoostUiSnapshot(
    val serviceRunning: Boolean = false,
    val prefs: BoostPrefs = BoostPrefs(),
    val boostState: BoostState = BoostState.OFF,
    val manifestUrl: String = "http://127.0.0.1:8765/manifest.json",
    val serverBaseUrl: String = "http://127.0.0.1:8765",
    val wifiBps: Long = 0L,
    val mobileBps: Long = 0L,
    val usedMobileBytes: Long = 0L,
    val limitMobileBytes: Long = 1_000_000_000L,
    val liveMobileConns: Int = 0,
    val upstreams: List<UpstreamAddon> = emptyList(),
    val downloads: List<DownloadTaskItem> = emptyList(),
    val torrents: List<TorrentStatusSnapshot> = emptyList(),
)

/**
 * Foreground service hosting:
 * - [AndroidBoostController] (cellular request + safety guards)
 * - [LocalSocks5Relay] (optional SOCKS5 endpoint for torrent peers/tools)
 * - [BoostedTorrentEngine] (dual-network BitTorrent + magnet + BEP-19 web seeds)
 * - [LocalBoostServer] (Stremio addon proxy + HTTP/HLS/DASH/Torrent streamer)
 * - Multi-part boosted downloads queue
 */
class BoostForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var store: BoostStore
    private lateinit var budget: MobileDataBudget
    private lateinit var registry: SocketCancelRegistry
    private lateinit var controller: AndroidBoostController
    private lateinit var socksRelay: LocalSocks5Relay
    private lateinit var torrentEngine: BoostedTorrentEngine
    private lateinit var httpDownloader: BoostedHttpDownloader
    private lateinit var server: LocalBoostServer

    private val downloadItems = mutableListOf<DownloadTaskItem>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = BoostStore(this)
        val initialPrefs = store.loadBoostPrefs()
        val initialUpstreams = store.loadUpstreamAddons()

        val stateDir = File(filesDir, "boost_state")
        val dlRoot = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(filesDir, "downloads")
        dlRoot.mkdirs()

        budget = MobileDataBudget(stateDir)
        budget.setLimit(initialPrefs.limitBytes, initialPrefs.period, initialPrefs.monthStartDay)
        registry = SocketCancelRegistry(budget)
        controller = AndroidBoostController(
            context = this,
            budget = budget,
            registry = registry,
            initialPrefs = initialPrefs,
            onStateChanged = { updateNotification() },
        )
        socksRelay = LocalSocks5Relay(controller, budget, registry)
        torrentEngine = BoostedTorrentEngine(
            downloadDir = File(dlRoot, "torrents"),
            network = controller,
            budget = budget,
            registry = registry,
            prefsProvider = { store.loadBoostPrefs() },
        )
        httpDownloader = BoostedHttpDownloader(
            network = controller,
            budget = budget,
            registry = registry,
            prefsProvider = { store.loadBoostPrefs() },
        )
        server = LocalBoostServer(
            requestedPort = initialPrefs.proxyPort,
            network = controller,
            budget = budget,
            registry = registry,
            torrentEngine = torrentEngine,
            upstreamProvider = { store.loadUpstreamAddons() },
            prefsProvider = { store.loadBoostPrefs() },
            boostStateProvider = { controller.state.wireName },
        )

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        controller.start()

        _status.value = _status.value.copy(
            serviceRunning = true,
            prefs = initialPrefs,
            upstreams = initialUpstreams,
            manifestUrl = server.manifestUrl,
            serverBaseUrl = server.baseUrl,
        )

        serviceScope.launch {
            while (isActive) {
                controller.poll()
                registry.refreshSpeeds()
                publishSnapshot()
                updateNotification()
                delay(1_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_BOOST -> controller.stopForCurrentTransfers()
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ADD_DOWNLOAD -> {
                val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                if (url.isNotBlank()) enqueueDownload(url, title)
            }
        }
        return START_STICKY
    }

    fun updatePrefs(newPrefs: BoostPrefs) {
        store.saveBoostPrefs(newPrefs)
        controller.updatePrefs(newPrefs)
        publishSnapshot()
        updateNotification()
    }

    fun updateUpstreams(list: List<UpstreamAddon>) {
        store.saveUpstreamAddons(list)
        publishSnapshot()
    }

    fun resetMobileBudget() {
        controller.resetBudget()
        publishSnapshot()
        updateNotification()
    }

    fun enqueueDownload(source: String, customTitle: String = "") {
        val trimmed = source.trim()
        if (trimmed.isBlank()) return
        val dlRoot = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(filesDir, "downloads")
        val id = UUID.randomUUID().toString()
        val kind = when {
            trimmed.startsWith("magnet:", true) -> "torrent"
            trimmed.substringBefore('?').lowercase().endsWith(".m3u8") -> "hls"
            else -> "http"
        }
        val title = customTitle.ifBlank {
            when (kind) {
                "torrent" -> "Magnet transfer"
                else -> trimmed.substringBefore('?').substringAfterLast('/').ifBlank { "download.bin" }
            }
        }
        updateDownloadItem(DownloadTaskItem(id, title, trimmed, kind, state = "downloading"))

        serviceScope.launch {
            try {
                when (kind) {
                    "torrent" -> {
                        val session = torrentEngine.addMagnet(trimmed)
                        updateDownloadItem(
                            DownloadTaskItem(id, session.snapshot().name, trimmed, "torrent", state = "downloading"),
                        )
                    }
                    "hls" -> {
                        val outFile = File(dlRoot, title.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".ts")
                        server.hlsCache.downloadHlsToFile(trimmed, emptyMap(), outFile) { bytes, done, total, wifi, mobile ->
                            updateDownloadItem(
                                DownloadTaskItem(
                                    id = id,
                                    title = outFile.name,
                                    source = trimmed,
                                    kind = "hls",
                                    progress = if (total > 0) done.toDouble() / total else 0.0,
                                    downloadedBytes = bytes,
                                    wifiBytes = wifi,
                                    mobileBytes = mobile,
                                    state = if (done >= total) "completed" else "downloading",
                                ),
                            )
                        }
                    }
                    else -> {
                        val safeName = title.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "download.bin" }
                        val outFile = File(dlRoot, safeName)
                        httpDownloader.download(trimmed, emptyMap(), outFile) { p ->
                            val frac = p.totalBytes?.takeIf { it > 0L }?.let { p.downloadedBytes.toDouble() / it } ?: 0.0
                            updateDownloadItem(
                                DownloadTaskItem(
                                    id = id,
                                    title = safeName,
                                    source = trimmed,
                                    kind = "http",
                                    progress = frac,
                                    downloadedBytes = p.downloadedBytes,
                                    totalBytes = p.totalBytes,
                                    wifiBytes = p.wifiBytes,
                                    mobileBytes = p.mobileBytes,
                                    state = if (p.totalBytes != null && p.downloadedBytes >= p.totalBytes!!) "completed" else "downloading",
                                    message = p.boostDisabledReason,
                                ),
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                updateDownloadItem(
                    DownloadTaskItem(id, title, trimmed, kind, state = "error", message = e.message),
                )
            }
        }
    }

    private fun updateDownloadItem(item: DownloadTaskItem) {
        synchronized(downloadItems) {
            val idx = downloadItems.indexOfFirst { it.id == item.id }
            if (idx >= 0) downloadItems[idx] = item else downloadItems.add(0, item)
        }
        publishSnapshot()
    }

    private fun publishSnapshot() {
        val snap = budget.snapshot()
        val prefs = store.loadBoostPrefs()
        val upstreams = store.loadUpstreamAddons()
        val dlCopy = synchronized(downloadItems) { downloadItems.toList() }
        _status.value = BoostUiSnapshot(
            serviceRunning = true,
            prefs = prefs,
            boostState = controller.state,
            manifestUrl = server.manifestUrl,
            serverBaseUrl = server.baseUrl,
            wifiBps = registry.wifiBps,
            mobileBps = registry.mobileBps,
            usedMobileBytes = snap.usedBytes,
            limitMobileBytes = snap.limitBytes,
            liveMobileConns = registry.liveConnections(),
            upstreams = upstreams,
            downloads = dlCopy,
            torrents = torrentEngine.listSnapshots(),
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Nuvio Boost Service",
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopBoostIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BoostForegroundService::class.java).setAction(ACTION_STOP_BOOST),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopServerIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, BoostForegroundService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val snap = budget.snapshot()
        val sub = BoostPolicy.subText(
            state = controller.state,
            active = registry.isWanted(),
            usedBytes = snap.usedBytes,
            limitBytes = snap.limitBytes,
            period = snap.period,
        ) ?: "Proxy running on ${server.baseUrl}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Nuvio Boost · ${controller.state.label}")
            .setContentText(sub)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Pause Boost", stopBoostIntent)
            .addAction(0, "Stop", stopServerIntent)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        instance = null
        serviceScope.cancel()
        runCatching { server.close() }
        runCatching { torrentEngine.close() }
        runCatching { socksRelay.close() }
        runCatching { controller.shutdown() }
        _status.value = _status.value.copy(serviceRunning = false, boostState = BoostState.OFF)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "nuvio_boost_service"
        const val NOTIFICATION_ID = 7001
        const val ACTION_STOP_BOOST = "com.nuvioboost.STOP_BOOST"
        const val ACTION_STOP_SERVICE = "com.nuvioboost.STOP_SERVICE"
        const val ACTION_ADD_DOWNLOAD = "com.nuvioboost.ADD_DOWNLOAD"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"

        @Volatile var instance: BoostForegroundService? = null
            private set

        private val _status = MutableStateFlow(BoostUiSnapshot())
        val status: StateFlow<BoostUiSnapshot> = _status.asStateFlow()

        fun ensureStarted(context: Context) {
            val intent = Intent(context, BoostForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
