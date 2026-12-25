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
import com.nuvioboost.core.companion.DynamicAddonRouter
import com.nuvioboost.core.companion.MarketplaceAddon
import com.nuvioboost.core.companion.MarketplaceClient
import com.nuvioboost.core.companion.NuvioBackendConfig
import com.nuvioboost.core.companion.NuvioCloudSyncClient
import com.nuvioboost.core.companion.NuvioProfileInfo
import com.nuvioboost.core.companion.NuvioRemoteAddon
import com.nuvioboost.core.companion.NuvioSession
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
    val kind: String,
    val progress: Double = 0.0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val wifiBytes: Long = 0L,
    val mobileBytes: Long = 0L,
    val state: String = "queued",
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
    // Companion Sync state
    val backendConfig: NuvioBackendConfig = NuvioBackendConfig(),
    val nuvioSession: NuvioSession? = null,
    val nuvioProfiles: List<NuvioProfileInfo> = emptyList(),
    val routingActive: Boolean = false,
    val routedOriginalCount: Int = 0,
    val syncBusy: Boolean = false,
    val syncMessage: String? = null,
    // Marketplace state
    val marketAddons: List<MarketplaceAddon> = emptyList(),
    val marketSource: String = "",
    val marketPage: Int = 1,
    val marketLoading: Boolean = false,
    val marketError: String? = null,
)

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
    private lateinit var syncClient: NuvioCloudSyncClient
    private lateinit var marketClient: MarketplaceClient

    private val downloadItems = mutableListOf<DownloadTaskItem>()
    @Volatile private var nuvioProfiles: List<NuvioProfileInfo> = emptyList()
    @Volatile private var syncBusy = false
    @Volatile private var syncMessage: String? = null
    @Volatile private var marketAddons: List<MarketplaceAddon> = emptyList()
    @Volatile private var marketSource = ""
    @Volatile private var marketPage = 1
    @Volatile private var marketLoading = false
    @Volatile private var marketError: String? = null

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
        syncClient = NuvioCloudSyncClient(controller.wifiHttpClient)
        marketClient = MarketplaceClient(controller.wifiHttpClient)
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
            backendConfig = store.loadBackendConfig(),
            nuvioSession = store.loadNuvioSession(),
        )

        // Silently refresh saved Nuvio session and auto-route if Boost is ON.
        serviceScope.launch {
            if (store.loadNuvioSession() != null) {
                runCatching {
                    val refreshed = ensureValidSession()
                    nuvioProfiles = syncClient.pullProfiles(store.loadBackendConfig(), refreshed)
                    if (store.loadBoostPrefs().enabled && store.loadBoostPrefs().autoRouteNuvioAddons) {
                        syncAndRouteAddonsInternal()
                    } else {
                        publishSnapshot()
                    }
                }.onFailure { err ->
                    syncMessage = "Sync check: ${err.message}"
                    publishSnapshot()
                }
            }
            loadMarketplace(page = 1, append = false)
        }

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
            ACTION_STOP_BOOST -> {
                controller.stopForCurrentTransfers()
                if (store.loadRoutingBackup()?.routingActive == true && store.loadNuvioSession() != null) {
                    restoreNuvioAddons()
                }
            }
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
        val oldPrefs = store.loadBoostPrefs()
        store.saveBoostPrefs(newPrefs)
        controller.updatePrefs(newPrefs)

        // Dynamically toggle Nuvio addons when Boost Mode flips ON/OFF!
        if (store.loadNuvioSession() != null && newPrefs.autoRouteNuvioAddons) {
            if (!oldPrefs.enabled && newPrefs.enabled) {
                syncAndRouteAddons()
            } else if (oldPrefs.enabled && !newPrefs.enabled) {
                restoreNuvioAddons()
            }
        }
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

    // region Nuvio Companion Sync & Dynamic Addon Routing

    fun updateBackendConfig(config: NuvioBackendConfig) {
        store.saveBackendConfig(config)
        syncMessage = "Saved backend: ${config.normalizedBaseUrl}"
        publishSnapshot()
    }

    fun signInNuvio(email: String, password: String) {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Signing in to Nuvio…"
            publishSnapshot()
            runCatching {
                val cfg = store.loadBackendConfig()
                val session = syncClient.signIn(cfg, email, password)
                val profiles = syncClient.pullProfiles(cfg, session)
                val activeProfile = profiles.firstOrNull()?.profileIndex ?: 1
                val savedSession = session.copy(profileId = activeProfile)
                store.saveNuvioSession(savedSession)
                nuvioProfiles = profiles
                syncMessage = "Signed in as ${savedSession.email}"
                if (store.loadBoostPrefs().enabled && store.loadBoostPrefs().autoRouteNuvioAddons) {
                    syncAndRouteAddonsInternal()
                } else {
                    // Pull addons into local upstream list without disabling yet.
                    val remote = syncClient.pullAddons(cfg, savedSession, activeProfile)
                    val imported = remote
                        .filterNot { NuvioCloudSyncClient.isLocalBoostUrl(it.url) }
                        .map { UpstreamAddon(it.url, it.name.ifBlank { it.url.substringAfter("://").substringBefore('/') }, it.url, it.enabled) }
                    store.saveUpstreamAddons(imported)
                    syncMessage = "Synced ${imported.size} addon(s) from Nuvio"
                }
            }.onFailure { e ->
                syncMessage = "Sign-in failed: ${e.message}"
            }
            syncBusy = false
            publishSnapshot()
        }
    }

    fun signOutNuvio() {
        serviceScope.launch {
            syncBusy = true
            publishSnapshot()
            val backup = store.loadRoutingBackup()
            if (backup?.routingActive == true) {
                runCatching { restoreNuvioAddonsInternal() }
            }
            val session = store.loadNuvioSession()
            if (session != null) {
                runCatching { syncClient.signOut(store.loadBackendConfig(), session) }
            }
            store.saveNuvioSession(null)
            nuvioProfiles = emptyList()
            syncMessage = "Signed out"
            syncBusy = false
            publishSnapshot()
        }
    }

    fun selectNuvioProfile(profileId: Int) {
        val current = store.loadNuvioSession() ?: return
        store.saveNuvioSession(current.copy(profileId = profileId))
        if (store.loadBoostPrefs().enabled && store.loadBoostPrefs().autoRouteNuvioAddons) {
            syncAndRouteAddons()
        } else {
            publishSnapshot()
        }
    }

    fun syncAndRouteAddons() {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Syncing & routing Nuvio addons…"
            publishSnapshot()
            runCatching { syncAndRouteAddonsInternal() }
                .onFailure { e -> syncMessage = "Sync error: ${e.message}" }
            syncBusy = false
            publishSnapshot()
        }
    }

    private fun syncAndRouteAddonsInternal() {
        val cfg = store.loadBackendConfig()
        val session = ensureValidSession()
        val remote = syncClient.pullAddons(cfg, session, session.profileId)
        val result = DynamicAddonRouter.activateRouting(
            profileId = session.profileId,
            currentRemoteAddons = remote,
            existingBackup = store.loadRoutingBackup(),
            localManifestUrl = server.manifestUrl,
        )
        store.saveRoutingBackup(result.backupToSave)
        store.saveUpstreamAddons(result.upstreamsToProxy)
        syncClient.pushAddons(cfg, session, result.addonsToPushToNuvio, session.profileId)
        syncMessage = "Routing ${result.upstreamsToProxy.size} Nuvio addon(s) through Boost (originals paused in Nuvio)"
    }

    fun restoreNuvioAddons() {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Restoring original Nuvio addons…"
            publishSnapshot()
            runCatching { restoreNuvioAddonsInternal() }
                .onFailure { e -> syncMessage = "Restore error: ${e.message}" }
            syncBusy = false
            publishSnapshot()
        }
    }

    private fun restoreNuvioAddonsInternal() {
        val backup = store.loadRoutingBackup() ?: run {
            syncMessage = "No backup snapshot to restore"
            return
        }
        val cfg = store.loadBackendConfig()
        val session = ensureValidSession()
        val current = syncClient.pullAddons(cfg, session, backup.profileId)
        val restored = DynamicAddonRouter.restoreOriginals(current, backup)
        syncClient.pushAddons(cfg, session, restored, backup.profileId)
        store.saveRoutingBackup(backup.copy(routingActive = false))
        syncMessage = "Restored ${restored.size} original addon(s) in Nuvio"
    }

    private fun ensureValidSession(): NuvioSession {
        val existing = store.loadNuvioSession() ?: throw IllegalStateException("Not signed in to Nuvio")
        val nowSec = System.currentTimeMillis() / 1000L
        return if (existing.expiresAtEpochSec > nowSec + 120L) {
            existing
        } else {
            val refreshed = syncClient.refreshSession(store.loadBackendConfig(), existing)
            store.saveNuvioSession(refreshed)
            refreshed
        }
    }

    // endregion

    // region Marketplace (stremio-addons.net + fallbacks)

    fun loadMarketplace(page: Int = 1, append: Boolean = false) {
        serviceScope.launch {
            marketLoading = true
            marketError = null
            publishSnapshot()
            val result = marketClient.fetchAddons(page)
            marketAddons = if (append) {
                (marketAddons + result.addons).distinctBy { it.manifestUrl }
            } else {
                result.addons
            }
            marketSource = result.sourceUsed
            marketPage = page
            marketError = result.error
            marketLoading = false
            publishSnapshot()
        }
    }

    fun installMarketplaceAddon(addon: MarketplaceAddon) {
        serviceScope.launch {
            installAddonsBatch(listOf(addon))
        }
    }

    fun installMarketplaceBatch(addons: List<MarketplaceAddon>) {
        serviceScope.launch {
            installAddonsBatch(addons)
        }
    }

    fun installCustomManifestUrl(rawUrl: String, label: String = "") {
        val normalized = NuvioCloudSyncClient.ensureManifestSuffix(rawUrl)
        val name = label.trim().ifBlank { normalized.substringAfter("://").substringBefore('/') }
        installMarketplaceAddon(
            MarketplaceAddon(
                id = normalized,
                name = name,
                description = "Custom manifest URL",
                manifestUrl = normalized,
                source = "custom",
            ),
        )
    }

    private fun installAddonsBatch(addons: List<MarketplaceAddon>) {
        if (addons.isEmpty()) return
        val existing = store.loadUpstreamAddons().toMutableList()
        val existingUrls = existing.map { NuvioCloudSyncClient.ensureManifestSuffix(it.manifestUrl) }.toMutableSet()
        var added = 0
        addons.forEach { m ->
            val key = NuvioCloudSyncClient.ensureManifestSuffix(m.manifestUrl)
            if (existingUrls.add(key)) {
                existing.add(
                    UpstreamAddon(
                        id = key,
                        name = m.name,
                        manifestUrl = key,
                        enabled = true,
                    ),
                )
                added += 1
            }
        }
        store.saveUpstreamAddons(existing)

        // If signed in to Nuvio, also link these addons into the user's Nuvio account!
        if (store.loadNuvioSession() != null) {
            runCatching {
                val cfg = store.loadBackendConfig()
                val session = ensureValidSession()
                val currentRemote = syncClient.pullAddons(cfg, session, session.profileId).toMutableList()
                val remoteUrls = currentRemote.map { NuvioCloudSyncClient.ensureManifestSuffix(it.url) }.toMutableSet()
                val routingActive = store.loadRoutingBackup()?.routingActive == true
                addons.forEach { m ->
                    val key = NuvioCloudSyncClient.ensureManifestSuffix(m.manifestUrl)
                    if (remoteUrls.add(key)) {
                        currentRemote.add(
                            NuvioRemoteAddon(
                                url = key,
                                name = m.name,
                                // Keep disabled in Nuvio while Boost routing is active so it routes through Boost!
                                enabled = !routingActive,
                                sortOrder = currentRemote.size,
                            ),
                        )
                    }
                }
                if (routingActive) {
                    val backup = store.loadRoutingBackup()!!
                    val updatedBackupOriginals = backup.originalAddons.toMutableList()
                    val bUrls = updatedBackupOriginals.map { it.url }.toMutableSet()
                    addons.forEach { m ->
                        val key = NuvioCloudSyncClient.ensureManifestSuffix(m.manifestUrl)
                        if (bUrls.add(key)) {
                            updatedBackupOriginals.add(NuvioRemoteAddon(key, m.name, true, updatedBackupOriginals.size))
                        }
                    }
                    store.saveRoutingBackup(backup.copy(originalAddons = updatedBackupOriginals))
                }
                syncClient.pushAddons(cfg, session, currentRemote, session.profileId)
                syncMessage = "Added $added addon(s) to Boost & linked with Nuvio"
            }.onFailure { e ->
                syncMessage = "Added to Boost locally (Nuvio push failed: ${e.message})"
            }
        } else {
            syncMessage = "Added $added addon(s) to Boost"
        }
        publishSnapshot()
    }

    // endregion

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
        val backup = store.loadRoutingBackup()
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
            backendConfig = store.loadBackendConfig(),
            nuvioSession = store.loadNuvioSession(),
            nuvioProfiles = nuvioProfiles,
            routingActive = backup?.routingActive == true,
            routedOriginalCount = backup?.originalAddons?.size ?: 0,
            syncBusy = syncBusy,
            syncMessage = syncMessage,
            marketAddons = marketAddons,
            marketSource = marketSource,
            marketPage = marketPage,
            marketLoading = marketLoading,
            marketError = marketError,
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
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stopBoostIntent = PendingIntent.getService(
            this, 1, Intent(this, BoostForegroundService::class.java).setAction(ACTION_STOP_BOOST), PendingIntent.FLAG_IMMUTABLE,
        )
        val stopServerIntent = PendingIntent.getService(
            this, 2, Intent(this, BoostForegroundService::class.java).setAction(ACTION_STOP_SERVICE), PendingIntent.FLAG_IMMUTABLE,
        )
        val snap = budget.snapshot()
        val sub = BoostPolicy.subText(
            state = controller.state,
            active = registry.isWanted(),
            usedBytes = snap.usedBytes,
            limitBytes = snap.limitBytes,
            period = snap.period,
        ) ?: if (store.loadRoutingBackup()?.routingActive == true) {
            "Routing Nuvio addons through Boost"
        } else {
            "Proxy running on ${server.baseUrl}"
        }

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
        // Best-effort restore original Nuvio addons so Nuvio keeps working when Companion stops!
        if (store.loadRoutingBackup()?.routingActive == true && store.loadNuvioSession() != null) {
            val t = Thread { runCatching { restoreNuvioAddonsInternal() } }
            t.start()
            runCatching { t.join(3_500L) }
        }
        instance = null
        serviceScope.cancel()
        runCatching { server.close() }
        runCatching { torrentEngine.close() }
        runCatching { socksRelay.close() }
        runCatching { controller.shutdown() }
        _status.value = _status.value.copy(serviceRunning = false, boostState = BoostState.OFF, routingActive = false)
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
