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
import androidx.core.content.FileProvider
import com.nuvioboost.app.BuildConfig
import com.nuvioboost.app.R
import com.nuvioboost.app.data.BoostStore
import com.nuvioboost.app.network.AndroidBoostController
import com.nuvioboost.app.ui.MainActivity
import com.nuvioboost.core.addon.AddonHealthStatus
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.companion.AddonRoutingBackup
import com.nuvioboost.core.companion.DynamicAddonRouter
import com.nuvioboost.core.companion.NuvioBackendConfig
import com.nuvioboost.core.companion.NuvioCloudSyncClient
import com.nuvioboost.core.companion.NuvioProfileInfo
import com.nuvioboost.core.companion.NuvioSession
import com.nuvioboost.core.diagnostics.BoostLogBuffer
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
import com.nuvioboost.core.update.AppUpdateChecker
import com.nuvioboost.core.update.ReleaseInfo
import com.nuvioboost.core.update.UpdateChannel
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
import okhttp3.Request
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
    val speedHistory: List<Pair<Long, Long>> = emptyList(),
    val usedMobileBytes: Long = 0L,
    val limitMobileBytes: Long = 1_000_000_000L,
    val liveMobileConns: Int = 0,
    val batteryLevelPct: Int = 100,
    val isHot: Boolean = false,
    val streamDiagnostics: String = "",
    val upstreams: List<UpstreamAddon> = emptyList(),
    val addonHealth: Map<String, AddonHealthStatus> = emptyMap(),
    val downloads: List<DownloadTaskItem> = emptyList(),
    val torrents: List<TorrentStatusSnapshot> = emptyList(),
    val torrentCacheBytes: Long = 0L,
    val sourceUsage: Map<String, BoostStore.SourceUsageEntry> = emptyMap(),
    val backendConfig: NuvioBackendConfig = NuvioBackendConfig(),
    val nuvioSession: NuvioSession? = null,
    val nuvioProfiles: List<NuvioProfileInfo> = emptyList(),
    val routingActive: Boolean = false,
    val routedOriginalCount: Int = 0,
    val syncBusy: Boolean = false,
    val syncMessage: String? = null,
    val updateBusy: Boolean = false,
    val updateAvailable: Boolean = false,
    val updateStatus: String? = null,
    val latestRelease: ReleaseInfo? = null,
    val previousRelease: ReleaseInfo? = null,
    val updateDownloadProgress: Float? = null,
    val downloadedUpdatePath: String? = null,
    val speedTestBusy: Boolean = false,
    val speedTestResult: String? = null,
    val debugLogs: List<String> = emptyList(),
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
    private lateinit var updateChecker: AppUpdateChecker

    // In-memory mirrors eliminate repeated SharedPreferences JSON parsing on hot paths.
    @Volatile private var cachedPrefs: BoostPrefs = BoostPrefs()
    @Volatile private var cachedUpstreams: List<UpstreamAddon> = emptyList()
    @Volatile private var cachedBackend: NuvioBackendConfig = NuvioBackendConfig()
    @Volatile private var cachedSession: NuvioSession? = null
    @Volatile private var cachedBackup: AddonRoutingBackup? = null
    @Volatile private var cachedSourceUsage: Map<String, BoostStore.SourceUsageEntry> = emptyMap()

    private val downloadItems = mutableListOf<DownloadTaskItem>()
    private val speedHistory = ArrayDeque<Pair<Long, Long>>(60)
    @Volatile private var nuvioProfiles: List<NuvioProfileInfo> = emptyList()
    @Volatile private var syncBusy = false
    @Volatile private var syncMessage: String? = null

    @Volatile private var updateBusy = false
    @Volatile private var updateAvailable = false
    @Volatile private var updateStatus: String? = null
    @Volatile private var latestRelease: ReleaseInfo? = null
    @Volatile private var previousRelease: ReleaseInfo? = null
    @Volatile private var updateDownloadProgress: Float? = null
    @Volatile private var downloadedUpdatePath: String? = null
    @Volatile private var speedTestBusy = false
    @Volatile private var speedTestResult: String? = null
    @Volatile private var quotaAlert80Sent = false
    @Volatile private var quotaAlert100Sent = false

    // Notification deduplication to save battery and prevent flicker.
    @Volatile private var lastNotifFingerprint: String = ""

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = BoostStore(this)
        cachedPrefs = store.loadBoostPrefs()
        cachedUpstreams = store.loadUpstreamAddons()
        cachedBackend = store.loadBackendConfig()
        cachedSession = store.loadNuvioSession()
        cachedBackup = store.loadRoutingBackup()
        cachedSourceUsage = store.loadSourceUsage()

        val stateDir = File(filesDir, "boost_state")
        val dlRoot = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(filesDir, "downloads")
        dlRoot.mkdirs()

        // Auto-clean previously downloaded update APKs after upgrading.
        runCatching { AppUpdateChecker.cleanupOldApks(File(dlRoot, "updates")) }

        budget = MobileDataBudget(stateDir)
        budget.setLimit(cachedPrefs.limitBytes, cachedPrefs.period, cachedPrefs.monthStartDay)
        registry = SocketCancelRegistry(budget)
        controller = AndroidBoostController(
            context = this,
            budget = budget,
            registry = registry,
            initialPrefs = cachedPrefs,
            onStateChanged = {
                publishSnapshot()
                updateNotification(force = true)
                BoostTileService.requestUpdate(this)
                BoostWidgetProvider.updateAll(this)
            },
        )
        socksRelay = LocalSocks5Relay(controller, budget, registry)
        torrentEngine = BoostedTorrentEngine(
            downloadDir = File(dlRoot, "torrents"),
            network = controller,
            budget = budget,
            registry = registry,
            prefsProvider = { cachedPrefs },
        )
        httpDownloader = BoostedHttpDownloader(
            network = controller,
            budget = budget,
            registry = registry,
            prefsProvider = { cachedPrefs },
        )
        syncClient = NuvioCloudSyncClient(controller.wifiHttpClient)
        updateChecker = AppUpdateChecker(controller.wifiHttpClient)
        server = LocalBoostServer(
            requestedPort = cachedPrefs.proxyPort,
            network = controller,
            budget = budget,
            registry = registry,
            torrentEngine = torrentEngine,
            upstreamProvider = { cachedUpstreams },
            prefsProvider = { cachedPrefs },
            boostStateProvider = { controller.state.wireName },
            sessionToken = store.getOrCreateProxyToken(),
        )
        BoostLogBuffer.add("SVC", "Started v${BuildConfig.VERSION_NAME} on ${server.baseUrl}")

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        controller.start()
        publishSnapshot()

        // Silently refresh saved Nuvio session and auto-route if Boost is ON.
        serviceScope.launch {
            if (cachedSession != null) {
                runCatching {
                    val refreshed = ensureValidSession()
                    nuvioProfiles = syncClient.pullProfiles(cachedBackend, refreshed)
                    if (cachedPrefs.enabled && cachedPrefs.autoRouteNuvioAddons) {
                        syncAndRouteAddonsInternal()
                    } else {
                        publishSnapshot()
                    }
                }.onFailure { err ->
                    syncMessage = "Sync check: ${err.message}"
                    publishSnapshot()
                }
            } else if (cachedUpstreams.isNotEmpty()) {
                probeAllAddonsInternal()
            }

            // Silent 24h update check on launch (Wi-Fi client).
            val dayMs = 24L * 60L * 60L * 1000L
            if (System.currentTimeMillis() - cachedPrefs.lastUpdateCheckMs >= dayMs) {
                checkForAppUpdateInternal(silent = true)
            }
        }

        serviceScope.launch {
            while (isActive) {
                val active = registry.isWanted() || registry.liveConnections() > 0 || downloadItems.any { it.state == "downloading" }
                controller.poll()
                registry.refreshSpeeds()
                synchronized(speedHistory) {
                    if (speedHistory.size >= 60) speedHistory.removeFirst()
                    speedHistory.addLast(registry.wifiBps to registry.mobileBps)
                }
                checkQuotaAlerts()
                publishSnapshot()
                updateNotification(force = false)
                BoostWidgetProvider.updateAll(this@BoostForegroundService)
                delay(if (active) 1_000L else 3_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_BOOST -> {
                updatePrefs(cachedPrefs.copy(enabled = !cachedPrefs.enabled))
            }
            ACTION_STOP_BOOST -> {
                controller.stopForCurrentTransfers()
                if (cachedBackup?.routingActive == true && cachedSession != null) {
                    restoreNuvioAddons()
                }
                updateNotification(force = true)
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
        val oldPrefs = cachedPrefs
        cachedPrefs = newPrefs
        store.saveBoostPrefs(newPrefs)
        controller.updatePrefs(newPrefs)
        server.addonProxy.clearStreamCache()

        if (cachedSession != null && newPrefs.autoRouteNuvioAddons) {
            if (!oldPrefs.enabled && newPrefs.enabled) {
                syncAndRouteAddons()
            } else if (oldPrefs.enabled && !newPrefs.enabled) {
                restoreNuvioAddons()
            }
        }
        publishSnapshot()
        updateNotification(force = true)
        BoostTileService.requestUpdate(this)
        BoostWidgetProvider.updateAll(this)
    }

    fun updateUpstreams(list: List<UpstreamAddon>) {
        cachedUpstreams = list
        store.saveUpstreamAddons(list)
        server.addonProxy.clearStreamCache()
        publishSnapshot()
    }

    fun resetMobileBudget() {
        controller.resetBudget()
        publishSnapshot()
        updateNotification(force = true)
    }

    fun clearTorrentCache() {
        serviceScope.launch {
            val freed = torrentEngine.clearCache()
            syncMessage = "Cleared torrent cache (${BoostPolicy.formatSize(freed)} freed)"
            publishSnapshot()
        }
    }

    fun removeTorrent(infoHashHex: String) {
        serviceScope.launch {
            torrentEngine.remove(infoHashHex)
            publishSnapshot()
        }
    }

    // region Addon Management & Probing

    fun addCustomAddon(rawUrl: String, label: String = "") {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Checking addon manifest…"
            publishSnapshot()
            val normalized = NuvioCloudSyncClient.ensureManifestSuffix(rawUrl)
            val probe = server.addonProxy.probeManifest(normalized)
            val name = label.trim()
                .ifBlank { probe.name.orEmpty() }
                .ifBlank { normalized.substringAfter("://").substringBefore('/') }

            val existing = cachedUpstreams.toMutableList()
            val idx = existing.indexOfFirst { NuvioCloudSyncClient.ensureManifestSuffix(it.manifestUrl) == normalized }
            val updatedItem = UpstreamAddon(
                id = normalized,
                name = name,
                manifestUrl = normalized,
                enabled = true,
                resources = probe.resources,
            )
            if (idx >= 0) existing[idx] = updatedItem else existing.add(updatedItem)
            cachedUpstreams = existing
            store.saveUpstreamAddons(existing)
            server.addonProxy.clearStreamCache()

            if (cachedSession != null && cachedPrefs.enabled && cachedPrefs.autoRouteNuvioAddons) {
                runCatching { syncAndRouteAddonsInternal() }
                    .onFailure { e -> syncMessage = "Added locally (Nuvio sync failed: ${e.message})" }
            } else {
                syncMessage = if (probe.ok) {
                    "Added $name (${probe.resources.ifEmpty { listOf("unknown") }.joinToString(", ")})"
                } else {
                    "Added $name (warning: ${probe.error})"
                }
            }
            syncBusy = false
            publishSnapshot()
        }
    }

    fun updateAddon(oldId: String, newRawUrl: String, newLabel: String) {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Updating addon manifest…"
            publishSnapshot()
            val normalized = NuvioCloudSyncClient.ensureManifestSuffix(newRawUrl)
            val probe = server.addonProxy.probeManifest(normalized)
            val existing = cachedUpstreams.toMutableList()
            val idx = existing.indexOfFirst { it.id == oldId }
            val previous = if (idx >= 0) existing[idx] else null
            val name = newLabel.trim()
                .ifBlank { probe.name.orEmpty() }
                .ifBlank { previous?.name.orEmpty() }
                .ifBlank { normalized.substringAfter("://").substringBefore('/') }

            val updatedItem = UpstreamAddon(
                id = normalized,
                name = name,
                manifestUrl = normalized,
                enabled = previous?.enabled ?: true,
                resources = probe.resources.ifEmpty { previous?.resources.orEmpty() },
            )
            if (idx >= 0) existing[idx] = updatedItem else existing.add(updatedItem)
            cachedUpstreams = existing.distinctBy { it.id }
            store.saveUpstreamAddons(cachedUpstreams)
            server.addonProxy.clearStreamCache()

            if (cachedSession != null && cachedPrefs.enabled && cachedPrefs.autoRouteNuvioAddons) {
                runCatching { syncAndRouteAddonsInternal() }
                    .onFailure { e -> syncMessage = "Updated $name locally (Nuvio sync failed: ${e.message})" }
            } else {
                syncMessage = if (probe.ok) {
                    "Updated $name (${probe.resources.ifEmpty { listOf("unknown") }.joinToString(", ")})"
                } else {
                    "Updated $name (warning: ${probe.error})"
                }
            }
            syncBusy = false
            publishSnapshot()
        }
    }

    fun refreshAddon(addonId: String) {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Refreshing addon manifest…"
            publishSnapshot()
            val current = cachedUpstreams
            val target = current.firstOrNull { it.id == addonId }
            if (target != null) {
                val probe = server.addonProxy.probeManifest(target.manifestUrl)
                val updated = current.map { addon ->
                    if (addon.id == addonId && probe.ok) {
                        addon.copy(
                            name = probe.name?.takeIf { it.isNotBlank() } ?: addon.name,
                            resources = probe.resources.ifEmpty { addon.resources },
                        )
                    } else {
                        addon
                    }
                }
                cachedUpstreams = updated
                store.saveUpstreamAddons(updated)
                server.addonProxy.clearStreamCache()
                syncMessage = if (probe.ok) {
                    "Updated ${probe.name ?: target.name}: OK"
                } else {
                    "${target.name}: ${probe.error ?: "unreachable"}"
                }
            }
            syncBusy = false
            publishSnapshot()
        }
    }

    fun pullLatestAddonsFromNuvio() {
        val session = cachedSession ?: return
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Checking Nuvio Cloud for addon updates…"
            publishSnapshot()
            runCatching {
                val refreshed = ensureValidSession()
                val cfg = cachedBackend
                val remote = syncClient.pullAddons(cfg, refreshed, refreshed.profileId)
                    .filterNot { NuvioCloudSyncClient.isLocalBoostUrl(it.url) }
                val updated = remote.map { addon ->
                    val norm = NuvioCloudSyncClient.ensureManifestSuffix(addon.url)
                    val probe = server.addonProxy.probeManifest(norm)
                    UpstreamAddon(
                        id = norm,
                        name = addon.name.ifBlank { probe.name ?: norm.substringAfter("://").substringBefore('/') },
                        manifestUrl = norm,
                        enabled = addon.enabled,
                        resources = probe.resources,
                    )
                }
                cachedUpstreams = updated
                store.saveUpstreamAddons(updated)
                server.addonProxy.clearStreamCache()
                if (cachedPrefs.enabled && cachedPrefs.autoRouteNuvioAddons) {
                    syncAndRouteAddonsInternal()
                } else {
                    syncMessage = "Pulled ${updated.size} addon(s) from Nuvio"
                }
            }.onFailure { e ->
                syncMessage = "Pull updates failed: ${e.message}"
            }
            syncBusy = false
            publishSnapshot()
        }
    }

    fun testAllAddons() {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Testing addon manifests…"
            publishSnapshot()
            probeAllAddonsInternal()
            syncBusy = false
            publishSnapshot()
        }
    }

    private fun probeAllAddonsInternal() {
        val current = cachedUpstreams
        var okCount = 0
        val updated = current.map { addon ->
            val probe = server.addonProxy.probeManifest(addon.manifestUrl)
            if (probe.ok) {
                okCount += 1
                addon.copy(
                    name = addon.name.ifBlank { probe.name ?: addon.name },
                    resources = probe.resources.ifEmpty { addon.resources },
                )
            } else {
                addon
            }
        }
        cachedUpstreams = updated
        store.saveUpstreamAddons(updated)
        syncMessage = "Tested ${current.size} addon(s): $okCount reachable"
    }

    // endregion

    // region Nuvio Companion Sync & Dynamic Addon Routing

    fun updateBackendConfig(config: NuvioBackendConfig) {
        cachedBackend = config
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
                val cfg = cachedBackend
                val session = syncClient.signIn(cfg, email, password)
                val profiles = syncClient.pullProfiles(cfg, session)
                val activeProfile = profiles.firstOrNull()?.profileIndex ?: 1
                val savedSession = session.copy(profileId = activeProfile)
                cachedSession = savedSession
                store.saveNuvioSession(savedSession)
                nuvioProfiles = profiles
                syncMessage = "Signed in as ${savedSession.email}"
                if (cachedPrefs.enabled && cachedPrefs.autoRouteNuvioAddons) {
                    syncAndRouteAddonsInternal()
                } else {
                    val remote = syncClient.pullAddons(cfg, savedSession, activeProfile)
                    val imported = remote
                        .filterNot { NuvioCloudSyncClient.isLocalBoostUrl(it.url) }
                        .map { addon ->
                            val probe = server.addonProxy.probeManifest(addon.url)
                            UpstreamAddon(
                                id = addon.url,
                                name = addon.name.ifBlank { probe.name ?: addon.url.substringAfter("://").substringBefore('/') },
                                manifestUrl = addon.url,
                                enabled = addon.enabled,
                                resources = probe.resources,
                            )
                        }
                    cachedUpstreams = imported
                    store.saveUpstreamAddons(imported)
                    server.addonProxy.clearStreamCache()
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
            if (cachedBackup?.routingActive == true) {
                runCatching { restoreNuvioAddonsInternal() }
            }
            cachedSession?.let { s ->
                runCatching { syncClient.signOut(cachedBackend, s) }
            }
            cachedSession = null
            store.saveNuvioSession(null)
            nuvioProfiles = emptyList()
            syncMessage = "Signed out"
            syncBusy = false
            publishSnapshot()
        }
    }

    fun selectNuvioProfile(profileId: Int) {
        val current = cachedSession ?: return
        val updated = current.copy(profileId = profileId)
        cachedSession = updated
        store.saveNuvioSession(updated)
        if (cachedPrefs.enabled && cachedPrefs.autoRouteNuvioAddons) {
            syncAndRouteAddons()
        } else {
            publishSnapshot()
        }
    }

    fun syncAndRouteAddons() {
        serviceScope.launch {
            syncBusy = true
            syncMessage = "Syncing & probing Nuvio addons…"
            publishSnapshot()
            runCatching { syncAndRouteAddonsInternal() }
                .onFailure { e -> syncMessage = "Sync error: ${e.message}" }
            syncBusy = false
            publishSnapshot()
            updateNotification(force = true)
        }
    }

    private fun syncAndRouteAddonsInternal() {
        val cfg = cachedBackend
        val session = ensureValidSession()
        val remote = syncClient.pullAddons(cfg, session, session.profileId)

        val discoveredResources = mutableMapOf<String, List<String>>()
        remote.filterNot { NuvioCloudSyncClient.isLocalBoostUrl(it.url) }.forEach { addon ->
            val key = NuvioCloudSyncClient.ensureManifestSuffix(addon.url)
            val probe = server.addonProxy.probeManifest(key)
            if (probe.ok && probe.resources.isNotEmpty()) {
                discoveredResources[key] = probe.resources
            }
        }

        val result = DynamicAddonRouter.activateRouting(
            profileId = session.profileId,
            currentRemoteAddons = remote,
            existingBackup = cachedBackup,
            localManifestUrl = server.manifestUrl,
            discoveredResources = discoveredResources,
        )
        cachedBackup = result.backupToSave
        cachedUpstreams = result.upstreamsToProxy
        store.saveRoutingBackup(result.backupToSave)
        store.saveUpstreamAddons(result.upstreamsToProxy)
        server.addonProxy.clearStreamCache()
        syncClient.pushAddons(cfg, session, result.addonsToPushToNuvio, session.profileId)
        syncMessage = "Routed ${result.pausedCount} stream addon(s) via Boost · kept ${result.keptEnabledCount} catalog/meta addon(s) active"
    }

    private val restoreLock = Any()

    fun stopBoostAndService() {
        val disabled = cachedPrefs.copy(enabled = false)
        cachedPrefs = disabled
        store.saveBoostPrefs(disabled)
        controller.updatePrefs(disabled)
        stopSelf()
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
            updateNotification(force = true)
        }
    }

    private fun restoreNuvioAddonsInternal() = synchronized(restoreLock) {
        val backup = cachedBackup ?: run {
            syncMessage = "No backup snapshot to restore"
            return@synchronized
        }
        if (!backup.routingActive) return@synchronized
        val cfg = cachedBackend
        val session = ensureValidSession()
        val current = syncClient.pullAddons(cfg, session, backup.profileId)
        val restored = DynamicAddonRouter.restoreOriginals(current, backup)
        syncClient.pushAddons(cfg, session, restored, backup.profileId)
        val updatedBackup = backup.copy(routingActive = false)
        cachedBackup = updatedBackup
        store.saveRoutingBackup(updatedBackup)
        syncMessage = "Restored ${restored.size} original addon(s) in Nuvio"
    }

    private fun ensureValidSession(): NuvioSession {
        val existing = cachedSession ?: throw IllegalStateException("Not signed in to Nuvio")
        val nowSec = System.currentTimeMillis() / 1000L
        return if (existing.expiresAtEpochSec > nowSec + 120L) {
            existing
        } else {
            val refreshed = syncClient.refreshSession(cachedBackend, existing)
            cachedSession = refreshed
            store.saveNuvioSession(refreshed)
            refreshed
        }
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
        val usageMap = cachedSourceUsage.toMutableMap()
        usageMap[item.kind.uppercase()] = BoostStore.SourceUsageEntry(
            wifiBytes = item.wifiBytes,
            mobileBytes = item.mobileBytes,
        )
        cachedSourceUsage = usageMap
        store.saveSourceUsage(usageMap)
        publishSnapshot()
    }

    // region In-App Self-Updater (Check -> Download -> Verify SHA-256 -> Install)

    fun checkForAppUpdate(silent: Boolean = false) {
        serviceScope.launch { checkForAppUpdateInternal(silent) }
    }

    private fun checkForAppUpdateInternal(silent: Boolean) {
        if (updateBusy) return
        updateBusy = true
        if (!silent) {
            updateStatus = "Checking GitHub Releases…"
            publishSnapshot()
        }
        runCatching {
            val channel = if (cachedPrefs.updateChannel == "beta") UpdateChannel.BETA else UpdateChannel.STABLE
            val res = updateChecker.checkForUpdate(BuildConfig.VERSION_NAME, channel)
            latestRelease = res.latest
            previousRelease = res.previous
            updateAvailable = res.updateAvailable
            val nextPrefs = cachedPrefs.copy(lastUpdateCheckMs = System.currentTimeMillis())
            cachedPrefs = nextPrefs
            store.saveBoostPrefs(nextPrefs)
            updateStatus = when {
                res.updateAvailable && res.latest != null ->
                    "Update available: ${res.latest!!.tagName}"
                res.latest != null ->
                    "Up to date (${BuildConfig.VERSION_NAME})"
                else -> "No releases found"
            }
            BoostLogBuffer.add("UPDATE", updateStatus.orEmpty())
        }.onFailure { err ->
            if (!silent) updateStatus = "Update check failed: ${err.message}"
            BoostLogBuffer.add("UPDATE", "Check failed: ${err.message}")
        }
        updateBusy = false
        publishSnapshot()
    }

    fun downloadAppUpdate(release: ReleaseInfo) {
        if (updateBusy) return
        serviceScope.launch {
            updateBusy = true
            updateDownloadProgress = 0f
            downloadedUpdatePath = null
            updateStatus = "Downloading ${release.apkName}…"
            publishSnapshot()
            runCatching {
                val dlRoot = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(filesDir, "downloads")
                val updatesDir = File(dlRoot, "updates")
                val apkFile = updateChecker.downloadApk(release, updatesDir) { done, total ->
                    updateDownloadProgress = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                    publishSnapshot()
                }
                downloadedUpdatePath = apkFile.absolutePath
                updateDownloadProgress = 1f
                val shaNote = if (release.expectedSha256 != null) " (SHA-256 verified)" else ""
                updateStatus = "Ready to install ${release.tagName}$shaNote"
                BoostLogBuffer.add("UPDATE", "Downloaded ${apkFile.name}$shaNote")
            }.onFailure { err ->
                updateDownloadProgress = null
                updateStatus = "Download failed: ${err.message}"
                BoostLogBuffer.add("UPDATE", "Download failed: ${err.message}")
            }
            updateBusy = false
            publishSnapshot()
        }
    }

    fun installDownloadedUpdate(context: Context): Boolean {
        val path = downloadedUpdatePath ?: return false
        val file = File(path)
        if (!file.isFile) {
            updateStatus = "Downloaded APK not found"
            publishSnapshot()
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            updateStatus = "Allow \"Install unknown apps\" for Nuvio Boost, then tap Install APK again"
            publishSnapshot()
            return false
        }
        val archiveInfo = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }.getOrNull()
        if (archiveInfo == null || archiveInfo.packageName != context.packageName) {
            updateStatus = "APK failed validation (corrupt or wrong package) — try Browser download"
            publishSnapshot()
            return false
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        }.onFailure { err ->
            updateStatus = "Install prompt failed: ${err.message}"
            publishSnapshot()
        }.getOrDefault(false)
    }

    // endregion

    // region Diagnostics, Speed Test, and Backup/Restore

    fun runDualNetworkSpeedTest() {
        if (speedTestBusy) return
        serviceScope.launch {
            speedTestBusy = true
            speedTestResult = "Testing Wi-Fi & mobile…"
            publishSnapshot()
            val probeUrl = "https://speed.cloudflare.com/__down?bytes=2000000"
            val wifiBps = measureSpeedBps(controller.wifiHttpClient, probeUrl)
            val mobileClient = controller.mobileHttpClientOrNull()
            val mobileBps = if (mobileClient != null) measureSpeedBps(mobileClient, probeUrl) else -1L
            speedTestResult = buildString {
                append("Wi-Fi: ${if (wifiBps >= 0L) BoostPolicy.formatSpeed(wifiBps) else "failed"}")
                append(" · Mobile: ")
                append(
                    when {
                        mobileClient == null -> "inactive"
                        mobileBps >= 0L -> BoostPolicy.formatSpeed(mobileBps)
                        else -> "failed"
                    },
                )
                if (wifiBps >= 0L && mobileBps >= 0L) {
                    append(" · Combined: ~${BoostPolicy.formatSpeed(wifiBps + mobileBps)}")
                }
            }
            BoostLogBuffer.add("SPEEDTEST", speedTestResult.orEmpty())
            speedTestBusy = false
            publishSnapshot()
        }
    }

    private fun measureSpeedBps(client: okhttp3.OkHttpClient, url: String): Long = runCatching {
        val startNs = System.nanoTime()
        val req = Request.Builder().url(url).build()
        var total = 0L
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return -1L
            val buf = ByteArray(16 * 1024)
            val stream = resp.body?.byteStream() ?: return -1L
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
            }
        }
        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
        (total / elapsedSec).toLong()
    }.getOrDefault(-1L)

    fun exportConfigJson(): String = store.exportBackupJson()

    fun importConfigJson(rawJson: String): Boolean = runCatching {
        val bundle = store.importBackupJson(rawJson)
        cachedPrefs = bundle.prefs
        cachedUpstreams = bundle.addons
        cachedBackend = bundle.backend
        controller.updatePrefs(bundle.prefs)
        server.addonProxy.clearStreamCache()
        syncMessage = "Restored ${bundle.addons.size} addon(s) and settings"
        publishSnapshot()
        true
    }.onFailure { err ->
        syncMessage = "Import failed: ${err.message}"
        publishSnapshot()
    }.getOrDefault(false)

    fun exportSanitizedDebugReport(): String {
        val snap = budget.snapshot()
        val header = buildString {
            appendLine("Nuvio Boost v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("State: ${controller.state.wireName} | Enabled: ${cachedPrefs.enabled}")
            appendLine("Proxy: ${server.baseUrl} | Addons: ${cachedUpstreams.size}")
            appendLine("Usage: ${BoostPolicy.formatSize(snap.usedBytes)} / ${BoostPolicy.formatSize(snap.limitBytes)}")
            appendLine("Battery: ${controller.batteryLevelPct}% | Hot: ${controller.isHotNow}")
            val diag = torrentEngine.streamDiagnostics()
            if (diag.isNotBlank()) appendLine("Stream: $diag")
        }
        return BoostLogBuffer.exportSanitized(header)
    }

    // endregion

    private fun checkQuotaAlerts() {
        val snap = budget.snapshot()
        if (snap.limitBytes <= 0L) {
            quotaAlert80Sent = false
            quotaAlert100Sent = false
            return
        }
        val pct = (snap.usedBytes * 100L) / snap.limitBytes
        if (pct < 80L) {
            quotaAlert80Sent = false
            quotaAlert100Sent = false
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (pct >= 100L && !quotaAlert100Sent) {
            quotaAlert100Sent = true
            val n = NotificationCompat.Builder(this, ALERTS_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_boost_off)
                .setContentTitle("Nuvio Boost data limit reached")
                .setContentText("Mobile Boost paused at ${BoostPolicy.formatSize(snap.usedBytes)}.")
                .setColor(0xFFEF4444.toInt())
                .setAutoCancel(true)
                .build()
            nm.notify(ALERT_NOTIFICATION_ID, n)
        } else if (cachedPrefs.quotaAlert80Enabled && pct >= 80L && !quotaAlert80Sent) {
            quotaAlert80Sent = true
            val n = NotificationCompat.Builder(this, ALERTS_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_boost_connecting)
                .setContentTitle("Nuvio Boost at $pct% of mobile quota")
                .setContentText("${BoostPolicy.formatSize(snap.usedBytes)} of ${BoostPolicy.formatSize(snap.limitBytes)} used.")
                .setColor(0xFFF59E0B.toInt())
                .setAutoCancel(true)
                .build()
            nm.notify(ALERT_NOTIFICATION_ID, n)
        }
    }

    private fun publishSnapshot() {
        val snap = budget.snapshot()
        val dlCopy = synchronized(downloadItems) { downloadItems.toList() }
        val histCopy = synchronized(speedHistory) { speedHistory.toList() }
        _status.value = BoostUiSnapshot(
            serviceRunning = true,
            prefs = cachedPrefs,
            boostState = controller.state,
            manifestUrl = server.manifestUrl,
            serverBaseUrl = server.baseUrl,
            wifiBps = registry.wifiBps,
            mobileBps = registry.mobileBps,
            speedHistory = histCopy,
            usedMobileBytes = snap.usedBytes,
            limitMobileBytes = snap.limitBytes,
            liveMobileConns = registry.liveConnections(),
            batteryLevelPct = controller.batteryLevelPct,
            isHot = controller.isHotNow,
            streamDiagnostics = torrentEngine.streamDiagnostics(),
            upstreams = cachedUpstreams,
            addonHealth = server.addonProxy.getHealthStatuses(),
            downloads = dlCopy,
            torrents = torrentEngine.listSnapshots(),
            torrentCacheBytes = torrentEngine.cacheSizeBytes(),
            sourceUsage = cachedSourceUsage,
            backendConfig = cachedBackend,
            nuvioSession = cachedSession,
            nuvioProfiles = nuvioProfiles,
            routingActive = cachedBackup?.routingActive == true,
            routedOriginalCount = cachedBackup?.originalAddons?.size ?: 0,
            syncBusy = syncBusy,
            syncMessage = syncMessage,
            updateBusy = updateBusy,
            updateAvailable = updateAvailable,
            updateStatus = updateStatus,
            latestRelease = latestRelease,
            previousRelease = previousRelease,
            updateDownloadProgress = updateDownloadProgress,
            downloadedUpdatePath = downloadedUpdatePath,
            speedTestBusy = speedTestBusy,
            speedTestResult = speedTestResult,
            debugLogs = BoostLogBuffer.snapshot(),
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Nuvio Boost Service",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Live Wi-Fi + mobile data speed and proxy status"
                    setShowBadge(false)
                },
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    ALERTS_CHANNEL_ID,
                    "Quota & Status Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "80% / 100% mobile data cap warnings"
                    setShowBadge(true)
                },
            )
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleIntent = PendingIntent.getService(
            this, 1, Intent(this, BoostForegroundService::class.java).setAction(ACTION_TOGGLE_BOOST), PendingIntent.FLAG_IMMUTABLE,
        )
        val stopServerIntent = PendingIntent.getService(
            this, 2, Intent(this, BoostForegroundService::class.java).setAction(ACTION_STOP_SERVICE), PendingIntent.FLAG_IMMUTABLE,
        )
        val snap = budget.snapshot()
        val combinedBps = registry.wifiBps + registry.mobileBps
        val isActive = combinedBps > 0L || registry.isWanted()
        val state = controller.state

        val (iconRes, accentColor) = when {
            !cachedPrefs.enabled || state == BoostState.OFF || state == BoostState.STOPPED ->
                R.drawable.ic_stat_boost_off to 0xFF94A3B8.toInt()
            state == BoostState.BOOSTING ->
                R.drawable.ic_stat_boost_connected to 0xFF34D399.toInt()
            state == BoostState.WAITING || state == BoostState.UNAVAILABLE || state == BoostState.IDLE ->
                R.drawable.ic_stat_boost_connecting to 0xFFF59E0B.toInt()
            else ->
                R.drawable.ic_stat_boost_off to 0xFFEF4444.toInt()
        }

        val title = if (isActive) {
            "⚡ ${BoostPolicy.formatSpeed(combinedBps)} · ${state.label}"
        } else {
            "Nuvio Boost · ${state.label}"
        }
        val line1 = if (isActive) {
            "Wi-Fi ${BoostPolicy.formatSpeed(registry.wifiBps)} · Mobile ${BoostPolicy.formatSpeed(registry.mobileBps)}"
        } else if (cachedBackup?.routingActive == true) {
            "Routing Nuvio stream addons through Boost"
        } else {
            "Ready on ${server.baseUrl}"
        }
        val span = if (snap.period.wireName == "month") "mo" else "today"
        val limitText = if (snap.limitBytes > 0L) BoostPolicy.formatSize(snap.limitBytes) else "∞"
        val usageLine = "Mobile data: ${BoostPolicy.formatSize(snap.usedBytes)} / $limitText $span"
        val toggleLabel = if (cachedPrefs.enabled) "Pause Boost" else "Resume Boost"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setSmallIcon(iconRes)
            .setColor(accentColor)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, toggleLabel, toggleIntent)
            .addAction(0, "Stop", stopServerIntent)

        if (cachedPrefs.compactNotification) {
            builder.setContentText(if (isActive) line1 else usageLine)
        } else {
            builder
                .setContentText(line1)
                .setSubText(usageLine)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$line1\n$usageLine"))
            if (snap.limitBytes > 0L && (isActive || snap.usedBytes > 0L)) {
                val pct = ((snap.usedBytes * 100L) / snap.limitBytes).toInt().coerceIn(0, 100)
                builder.setProgress(100, pct, false)
            }
        }
        return builder.build()
    }

    private fun updateNotification(force: Boolean) {
        val snap = budget.snapshot()
        val fp = "${controller.state.wireName}|${cachedPrefs.enabled}|${cachedPrefs.compactNotification}|${registry.wifiBps / 1024}|${registry.mobileBps / 1024}|${snap.usedBytes / 100_000}|${cachedBackup?.routingActive == true}"
        if (!force && fp == lastNotifFingerprint) return
        lastNotifFingerprint = fp
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        if (cachedBackup?.routingActive == true && cachedSession != null) {
            val t = Thread { runCatching { restoreNuvioAddonsInternal() } }
            t.start()
            runCatching { t.join(3_500L) }
        }
        instance = null
        serviceScope.cancel()
        runCatching { server.close() }
        if (cachedPrefs.autoCleanTorrentCache) {
            runCatching { torrentEngine.clearCache() }
        }
        runCatching { torrentEngine.close() }
        runCatching { socksRelay.close() }
        runCatching { controller.shutdown() }
        _status.value = _status.value.copy(
            serviceRunning = false,
            boostState = BoostState.OFF,
            routingActive = false,
            prefs = _status.value.prefs.copy(enabled = false),
        )
        BoostTileService.clearTransitionGuard()
        BoostTileService.requestUpdate(this)
        BoostWidgetProvider.updateAll(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "nuvio_boost_service"
        const val ALERTS_CHANNEL_ID = "nuvio_boost_alerts"
        const val NOTIFICATION_ID = 7001
        const val ALERT_NOTIFICATION_ID = 7002
        const val ACTION_TOGGLE_BOOST = "com.nuvioboost.TOGGLE_BOOST"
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
