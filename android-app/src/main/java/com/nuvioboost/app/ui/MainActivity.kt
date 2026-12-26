package com.nuvioboost.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.nuvioboost.app.BuildConfig
import com.nuvioboost.app.service.BoostForegroundService
import com.nuvioboost.app.service.BoostUiSnapshot
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.companion.NuvioBackendConfig
import com.nuvioboost.core.policy.BoostPeriod
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostState

private val BgDark = Color(0xFF090C12)
private val BgAmoled = Color(0xFF000000)
private val CardDark = Color(0xFF121722)
private val CardAmoled = Color(0xFF0A0A0D)
private val BorderSubtle = Color(0xFF1F2A3A)
private val AccentGreen = Color(0xFF34D399)
private val AccentBlue = Color(0xFF38BDF8)
private val TextPrimary = Color(0xFFF8FAFC)
private val TextMuted = Color(0xFF94A3B8)
private val WarnAmber = Color(0xFFF59E0B)
private val ErrorRed = Color(0xFFF87171)

class MainActivity : ComponentActivity() {
    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        BoostForegroundService.ensureStarted(this)
        handleIncomingIntent(intent)

        setContent {
            val snap by BoostForegroundService.status.collectAsState()
            val bg = if (snap.prefs.amoledTheme) BgAmoled else BgDark
            val card = if (snap.prefs.amoledTheme) CardAmoled else CardDark
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = bg,
                    surface = card,
                    primary = AccentGreen,
                    secondary = AccentBlue,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary,
                ),
            ) {
                pendingDownload.value?.let { (url, title) ->
                    AlertDialog(
                        onDismissRequest = { pendingDownload.value = null },
                        containerColor = MaterialTheme.colorScheme.surface,
                        title = { Text("Start Download?", color = TextPrimary, fontWeight = FontWeight.SemiBold) },
                        text = { Text(url, color = TextMuted, fontSize = 12.sp, maxLines = 4) },
                        confirmButton = {
                            Button(
                                onClick = {
                                    val svcIntent = Intent(this@MainActivity, BoostForegroundService::class.java).apply {
                                        action = BoostForegroundService.ACTION_ADD_DOWNLOAD
                                        putExtra(BoostForegroundService.EXTRA_URL, url)
                                        putExtra(BoostForegroundService.EXTRA_TITLE, title)
                                    }
                                    startService(svcIntent)
                                    Toast.makeText(this@MainActivity, "Added to Nuvio Boost", Toast.LENGTH_SHORT).show()
                                    pendingDownload.value = null
                                },
                            ) { Text("Download") }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingDownload.value = null }) { Text("Cancel") }
                        },
                    )
                }
                NuvioBoostApp(bg = bg, card = card, initialTab = tabForShortcut(intent))
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun tabForShortcut(intent: Intent?): Int = when (intent?.action) {
        "com.nuvioboost.SHORTCUT_CHECK_UPDATES" -> 3
        "com.nuvioboost.SHORTCUT_CLEAN_CACHE" -> 2
        else -> 0
    }

    private val pendingDownload = mutableStateOf<Pair<String, String>?>(null)

    private fun handleIncomingIntent(intent: Intent?) {
        when (intent?.action) {
            "com.nuvioboost.SHORTCUT_TOGGLE_BOOST" -> {
                startService(Intent(this, BoostForegroundService::class.java).setAction(BoostForegroundService.ACTION_TOGGLE_BOOST))
                Toast.makeText(this, "Toggled Nuvio Boost", Toast.LENGTH_SHORT).show()
                return
            }
            "com.nuvioboost.SHORTCUT_CHECK_UPDATES" -> {
                BoostForegroundService.instance?.checkForAppUpdate(silent = false)
                return
            }
            "com.nuvioboost.SHORTCUT_CLEAN_CACHE" -> {
                BoostForegroundService.instance?.clearTorrentCache()
                Toast.makeText(this, "Cleaning torrent cache…", Toast.LENGTH_SHORT).show()
                return
            }
        }
        val url = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }?.trim().orEmpty()
        if (url.startsWith("http://", true) || url.startsWith("https://", true) || url.startsWith("magnet:", true)) {
            pendingDownload.value = url to intent?.getStringExtra("title").orEmpty()
        }
    }
}

@Composable
private fun NuvioBoostApp(bg: Color = BgDark, card: Color = CardDark, initialTab: Int = 0) {
    val snapshot by BoostForegroundService.status.collectAsState()
    var selectedTab by remember { mutableIntStateOf(initialTab) }

    Scaffold(
        containerColor = bg,
        bottomBar = {
            NavigationBar(containerColor = card, tonalElevation = 0.dp) {
                val items = listOf(
                    Triple(0, Icons.Default.Bolt, "Boost"),
                    Triple(1, Icons.Default.Extension, "Addons"),
                    Triple(2, Icons.Default.CloudDownload, "Downloads"),
                    Triple(3, Icons.Default.Settings, "Settings"),
                )
                items.forEach { (idx, icon, label) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = {
                            if (idx == 3 && snapshot.updateAvailable) {
                                BadgedBox(badge = { Badge(containerColor = AccentGreen) }) {
                                    Icon(icon, contentDescription = label)
                                }
                            } else {
                                Icon(icon, contentDescription = label)
                            }
                        },
                        label = { Text(label, fontSize = 11.sp, maxLines = 1) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = AccentGreen,
                            selectedTextColor = AccentGreen,
                            indicatorColor = AccentGreen.copy(alpha = 0.14f),
                            unselectedIconColor = TextMuted,
                            unselectedTextColor = TextMuted,
                        ),
                    )
                }
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                0 -> DashboardTab(snapshot, onOpenUpdates = { selectedTab = 3 })
                1 -> AddonsAndSyncTab(snapshot)
                2 -> DownloadsTab(snapshot)
                3 -> SettingsTab(snapshot)
            }
        }
    }
}

@Composable
private fun BoostCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun DashboardTab(s: BoostUiSnapshot, onOpenUpdates: () -> Unit = {}) {
    val ctx = LocalContext.current
    val badgeColor = when (s.boostState) {
        BoostState.BOOSTING -> AccentGreen
        BoostState.WAITING, BoostState.IDLE -> WarnAmber
        BoostState.OFF -> TextMuted
        else -> WarnAmber
    }
    val combinedBps = s.wifiBps + s.mobileBps

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Nuvio Boost", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text(
                        "Wi-Fi + Mobile Data · v${BuildConfig.VERSION_NAME} · ${s.batteryLevelPct}%" +
                            if (s.isHot) " · Warm" else "",
                        fontSize = 12.sp,
                        color = if (s.isHot) WarnAmber else TextMuted,
                    )
                }
                StatusPill(s.boostState.label, badgeColor)
            }
        }

        if (s.updateAvailable && s.latestRelease != null) {
            item {
                Surface(
                    color = AccentGreen.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Update available: ${s.latestRelease.tagName}",
                            color = AccentGreen,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                        )
                        TextButton(onClick = onOpenUpdates) {
                            Text("Update", color = AccentGreen, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        if (s.streamDiagnostics.isNotBlank()) {
            item {
                BoostCard {
                    Text("Live Stream Diagnostics", color = AccentBlue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(2.dp))
                    Text(s.streamDiagnostics, color = TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }

        item {
            BoostCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Combined Throughput", color = TextMuted, fontSize = 12.sp)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            BoostPolicy.formatSpeed(combinedBps),
                            color = if (s.prefs.enabled) AccentGreen else TextPrimary,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        if (s.routingActive) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "● Routing stream addons via Boost (catalog/meta kept native)",
                                color = AccentGreen,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    Switch(
                        checked = s.prefs.enabled,
                        onCheckedChange = { enabled ->
                            BoostForegroundService.instance?.updatePrefs(s.prefs.copy(enabled = enabled))
                        },
                    )
                }

                Spacer(Modifier.height(14.dp))

                val wifiShare = if (combinedBps > 0L) s.wifiBps.toFloat() / combinedBps.toFloat() else 0.5f
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(BorderSubtle),
                ) {
                    if (combinedBps > 0L) {
                        if (wifiShare > 0f) {
                            Box(Modifier.weight(wifiShare.coerceAtLeast(0.02f)).fillMaxHeight().background(AccentBlue))
                        }
                        val cellShare = 1f - wifiShare
                        if (cellShare > 0f) {
                            Box(Modifier.weight(cellShare.coerceAtLeast(0.02f)).fillMaxHeight().background(AccentGreen))
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("Wi-Fi", color = TextMuted, fontSize = 11.sp)
                        Text(BoostPolicy.formatSpeed(s.wifiBps), color = AccentBlue, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Mobile Conns", color = TextMuted, fontSize = 11.sp)
                        Text("${s.liveMobileConns}", color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("Mobile Data", color = TextMuted, fontSize = 11.sp)
                        Text(BoostPolicy.formatSpeed(s.mobileBps), color = AccentGreen, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // 60s real-time stacked Wi-Fi + Mobile speed sparkline + one-tap dual network speed test
        item {
            BoostCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Throughput (60s)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    OutlinedButton(
                        onClick = { BoostForegroundService.instance?.runDualNetworkSpeedTest() },
                        enabled = !s.speedTestBusy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(if (s.speedTestBusy) "Testing…" else "Test Dual Network", fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(8.dp))
                val samples = s.speedHistory
                val maxBps = (samples.maxOfOrNull { it.first + it.second } ?: 0L).coerceAtLeast(1_000_000L)
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(BgDark),
                ) {
                    if (samples.isNotEmpty()) {
                        val barW = size.width / 60f
                        val startIdx = (60 - samples.size).coerceAtLeast(0)
                        samples.forEachIndexed { idx, (wifi, mob) ->
                            val x = (startIdx + idx) * barW
                            val wifiH = (wifi.toFloat() / maxBps.toFloat()) * size.height
                            val mobH = (mob.toFloat() / maxBps.toFloat()) * size.height
                            if (wifiH > 0f) {
                                drawRect(
                                    color = AccentBlue,
                                    topLeft = Offset(x, size.height - wifiH),
                                    size = Size((barW - 1f).coerceAtLeast(1f), wifiH),
                                )
                            }
                            if (mobH > 0f) {
                                drawRect(
                                    color = AccentGreen,
                                    topLeft = Offset(x, size.height - wifiH - mobH),
                                    size = Size((barW - 1f).coerceAtLeast(1f), mobH),
                                )
                            }
                        }
                    }
                }
                s.speedTestResult?.let { res ->
                    Spacer(Modifier.height(6.dp))
                    Text(res, color = AccentGreen, fontSize = 11.sp)
                }
            }
        }

        item {
            val frac = if (s.limitMobileBytes > 0L) {
                (s.usedMobileBytes.toFloat() / s.limitMobileBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val pct = (frac * 100f).toInt()
            val periodLabel = if (s.prefs.period == BoostPeriod.MONTH) "this month" else "today"
            val limitText = if (s.limitMobileBytes > 0L) BoostPolicy.formatSize(s.limitMobileBytes) else "Unlimited"

            BoostCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("Mobile Data Cap ($periodLabel)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(
                            "${BoostPolicy.formatSize(s.usedMobileBytes)} of $limitText" + if (s.limitMobileBytes > 0L) " ($pct%)" else "",
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                    }
                    TextButton(onClick = { BoostForegroundService.instance?.resetMobileBudget() }) {
                        Text("Reset", fontSize = 12.sp)
                    }
                }
                if (s.limitMobileBytes > 0L) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                        color = if (frac >= 0.9f) ErrorRed else AccentGreen,
                        trackColor = BorderSubtle,
                    )
                }
            }
        }

        item {
            BoostCard {
                Text("Local Nuvio Addon Proxy", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (s.nuvioSession != null && s.prefs.autoRouteNuvioAddons) {
                        "Auto-sync enabled: pushed into Nuvio automatically when Boost turns ON."
                    } else {
                        "Paste in Nuvio → Addons → Add addon, or sign in on the Addons tab for automatic routing."
                    },
                    color = TextMuted,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(BgDark)
                        .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                ) {
                    Text(
                        s.manifestUrl,
                        color = AccentGreen,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { copyText(ctx, s.manifestUrl, "Addon URL copied") }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy", tint = AccentGreen)
                    }
                    IconButton(onClick = { shareText(ctx, s.manifestUrl) }) {
                        Icon(Icons.Default.Share, contentDescription = "Share", tint = AccentBlue)
                    }
                }
            }
        }
    }
}

/** Unified Addons & Nuvio Cloud Sync page. */
@Composable
private fun AddonsAndSyncTab(s: BoostUiSnapshot) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showBackend by remember { mutableStateOf(false) }
    var apiBase by remember(s.backendConfig.apiBaseUrl) { mutableStateOf(s.backendConfig.apiBaseUrl) }
    var apiKey by remember(s.backendConfig.anonKey) { mutableStateOf(s.backendConfig.anonKey) }
    var nameInput by remember { mutableStateOf("") }
    var urlInput by remember { mutableStateOf("") }
    var editingAddon by remember { mutableStateOf<UpstreamAddon?>(null) }

    editingAddon?.let { target ->
        var editName by remember(target.id) { mutableStateOf(target.name) }
        var editUrl by remember(target.id) { mutableStateOf(target.manifestUrl) }
        AlertDialog(
            onDismissRequest = { editingAddon = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Update Addon", color = TextPrimary, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = editName,
                        onValueChange = { editName = it },
                        label = { Text("Name") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = editUrl,
                        onValueChange = { editUrl = it },
                        label = { Text("Manifest URL") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (editUrl.isNotBlank()) {
                            BoostForegroundService.instance?.updateAddon(target.id, editUrl.trim(), editName.trim())
                            editingAddon = null
                        }
                    },
                    enabled = editUrl.isNotBlank(),
                ) { Text("Update & Test") }
            },
            dismissButton = {
                TextButton(onClick = { editingAddon = null }) { Text("Cancel") }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Addons & Sync", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text("${s.upstreams.size} configured · Nuvio Cloud Sync + proxy routing", color = TextMuted, fontSize = 12.sp)
                }
                IconButton(onClick = { BoostForegroundService.instance?.testAllAddons() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Test all", tint = AccentGreen)
                }
            }
        }

        s.syncMessage?.let { msg ->
            item {
                Surface(
                    color = AccentGreen.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(msg, color = AccentGreen, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
            }
        }

        if (s.syncBusy) {
            item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp))) }
        }

        // Section 1: Nuvio Cloud Sync
        item {
            if (s.nuvioSession == null) {
                BoostCard {
                    Text("Nuvio Cloud Sync", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Sign in to sync your addons and auto-route stream addons through Boost.",
                        color = TextMuted,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        label = { Text("Email") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password (never stored)") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { BoostForegroundService.instance?.signInNuvio(email, password) },
                        enabled = !s.syncBusy && email.isNotBlank() && password.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (s.syncBusy) "Signing in…" else "Sign in & Sync Addons")
                    }
                    TextButton(onClick = { showBackend = !showBackend }) {
                        Text(if (showBackend) "Hide self-hosted backend" else "Advanced: self-hosted backend", fontSize = 12.sp)
                    }
                    if (showBackend) {
                        OutlinedTextField(
                            value = apiBase,
                            onValueChange = { apiBase = it },
                            label = { Text("API base URL") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("Publishable / anon key") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    BoostForegroundService.instance?.updateBackendConfig(NuvioBackendConfig(apiBase, apiKey))
                                },
                            ) { Text("Save backend") }
                            TextButton(
                                onClick = {
                                    val def = NuvioBackendConfig()
                                    apiBase = def.apiBaseUrl
                                    apiKey = def.anonKey
                                    BoostForegroundService.instance?.updateBackendConfig(def)
                                },
                            ) { Text("Reset") }
                        }
                    }
                }
            } else {
                BoostCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(s.nuvioSession.email, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Spacer(Modifier.height(4.dp))
                            StatusPill(
                                if (s.routingActive) "Routing ACTIVE (${s.routedOriginalCount} synced)" else "Originals active in Nuvio",
                                if (s.routingActive) AccentGreen else TextMuted,
                            )
                        }
                        TextButton(onClick = { BoostForegroundService.instance?.signOutNuvio() }) {
                            Text("Sign out", color = ErrorRed, fontSize = 12.sp)
                        }
                    }

                    if (s.nuvioProfiles.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            s.nuvioProfiles.forEach { p ->
                                FilterChip(
                                    selected = s.nuvioSession.profileId == p.profileIndex,
                                    onClick = { BoostForegroundService.instance?.selectNuvioProfile(p.profileIndex) },
                                    label = { Text(p.name) },
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { BoostForegroundService.instance?.syncAndRouteAddons() },
                            enabled = !s.syncBusy,
                            modifier = Modifier.weight(1f),
                        ) { Text("Route via Boost", fontSize = 12.sp) }
                        OutlinedButton(
                            onClick = { BoostForegroundService.instance?.restoreNuvioAddons() },
                            enabled = !s.syncBusy && s.routingActive,
                            modifier = Modifier.weight(1f),
                        ) { Text("Restore Originals", fontSize = 12.sp) }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { BoostForegroundService.instance?.pullLatestAddonsFromNuvio() },
                        enabled = !s.syncBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pull Addon Updates from Nuvio", fontSize = 12.sp)
                    }
                }
            }
        }

        // Section 2: Add manual addon
        item {
            BoostCard {
                Text("Add Addon Manually", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("Name (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text("https://.../manifest.json") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            if (urlInput.isNotBlank()) {
                                BoostForegroundService.instance?.addCustomAddon(urlInput.trim(), nameInput.trim())
                                urlInput = ""
                                nameInput = ""
                            }
                        },
                        enabled = !s.syncBusy && urlInput.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) { Text("Add & Test") }
                    OutlinedButton(
                        onClick = { BoostForegroundService.instance?.testAllAddons() },
                        enabled = !s.syncBusy && s.upstreams.isNotEmpty(),
                    ) { Text("Test All") }
                }
            }
        }

        // Section 3: Configured addons list
        item {
            Text("Configured Addons (${s.upstreams.size})", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        }

        items(s.upstreams, key = { it.id }) { addon ->
            val health = s.addonHealth[addon.manifestUrl]
            val dotColor = when {
                health == null -> TextMuted
                health.ok -> AccentGreen
                else -> ErrorRed
            }
            BoostCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(9.dp).clip(CircleShape).background(dotColor))
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(addon.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(addon.manifestUrl, color = TextMuted, fontSize = 11.sp, maxLines = 1)
                        val roleText = when {
                            addon.resources.isEmpty() -> "Routed via Boost"
                            addon.providesStreams -> "Stream · ${addon.resources.joinToString(", ")}"
                            else -> "Native in Nuvio · ${addon.resources.joinToString(", ")}"
                        }
                        Text(roleText, color = AccentBlue, fontSize = 10.sp)
                        health?.let {
                            Text(it.message, color = if (it.ok) AccentGreen else ErrorRed, fontSize = 11.sp)
                        }
                    }
                    Switch(
                        checked = addon.enabled,
                        onCheckedChange = { checked ->
                            val updated = s.upstreams.map { if (it.id == addon.id) it.copy(enabled = checked) else it }
                            BoostForegroundService.instance?.updateUpstreams(updated)
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { BoostForegroundService.instance?.refreshAddon(addon.id) },
                        enabled = !s.syncBusy,
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Refresh", fontSize = 11.sp)
                    }
                    TextButton(
                        onClick = { editingAddon = addon },
                        enabled = !s.syncBusy,
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = "Edit", modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Update", fontSize = 11.sp)
                    }
                    IconButton(
                        onClick = {
                            BoostForegroundService.instance?.updateUpstreams(s.upstreams.filterNot { it.id == addon.id })
                        },
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = ErrorRed, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadsTab(s: BoostUiSnapshot) {
    var input by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Downloads", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
            Text("HTTP, HLS `.m3u8`, DASH `.mpd`, or `magnet:` URI", color = TextMuted, fontSize = 12.sp)
        }

        // Torrent Cache cleanup card
        item {
            BoostCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Streamed Torrent Cache", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        val capText = if (s.prefs.maxTorrentCacheGb <= 0) "Unlimited" else "${s.prefs.maxTorrentCacheGb} GB"
                        Text(
                            "${BoostPolicy.formatSize(s.torrentCacheBytes)} / $capText stored locally in Nuvio Boost",
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                    }
                    OutlinedButton(
                        onClick = { BoostForegroundService.instance?.clearTorrentCache() },
                        enabled = s.torrentCacheBytes > 0L || s.torrents.isNotEmpty(),
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Clean", fontSize = 12.sp)
                    }
                }
            }
        }

        item {
            BoostCard {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("https://... or magnet:?xt=...") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        val clean = input.trim()
                        if (clean.isNotBlank()) {
                            BoostForegroundService.instance?.enqueueDownload(clean)
                            input = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Start Boosted Download") }
            }
        }

        items(s.downloads, key = { it.id }) { item ->
            BoostCard {
                Text(item.title, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${item.kind.uppercase()} · ${item.state} · Wi-Fi ${BoostPolicy.formatSize(item.wifiBytes)} · Mobile ${BoostPolicy.formatSize(item.mobileBytes)}",
                    color = TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { item.progress.toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = AccentGreen,
                    trackColor = BorderSubtle,
                )
                item.message?.let { msg ->
                    Spacer(Modifier.height(4.dp))
                    Text(msg, color = WarnAmber, fontSize = 11.sp)
                }
            }
        }

        items(s.torrents, key = { it.infoHashHex }) { t ->
            BoostCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(t.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "P2P · ${t.state} · Wi-Fi peers: ${t.wifiPeers} · Mobile peers: ${t.mobilePeers} · Web seeds: ${t.webSeeds}",
                            color = TextMuted,
                            fontSize = 11.sp,
                        )
                        Text(
                            "Wi-Fi ${BoostPolicy.formatSize(t.wifiBytes)} · Mobile ${BoostPolicy.formatSize(t.mobileBytes)}",
                            color = AccentGreen,
                            fontSize = 11.sp,
                        )
                    }
                    IconButton(onClick = { BoostForegroundService.instance?.removeTorrent(t.infoHashHex) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Remove torrent", tint = ErrorRed)
                    }
                }
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { t.progress.toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = AccentGreen,
                    trackColor = BorderSubtle,
                )
            }
        }
    }
}

@Composable
private fun SettingsTab(s: BoostUiSnapshot) {
    val ctx = LocalContext.current
    val prefs = s.prefs
    var limitInput by remember(prefs.limitMb) { mutableStateOf(prefs.limitMb.toString()) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var showLogs by remember { mutableStateOf(false) }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Restore Config JSON", color = TextPrimary, fontWeight = FontWeight.SemiBold) },
            text = {
                OutlinedTextField(
                    value = importText,
                    onValueChange = { importText = it },
                    label = { Text("Paste exported JSON") },
                    modifier = Modifier.fillMaxWidth().height(160.dp),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val ok = BoostForegroundService.instance?.importConfigJson(importText.trim()) == true
                        Toast.makeText(ctx, if (ok) "Config restored" else "Invalid JSON", Toast.LENGTH_SHORT).show()
                        if (ok) {
                            showImportDialog = false
                            importText = ""
                        }
                    },
                    enabled = importText.isNotBlank(),
                ) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("Cancel") }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TextPrimary) }

        // App Self-Updater (Check -> Download -> SHA-256 Verify -> Install + Rollback + Channel)
        item {
            BoostCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("App Updates", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text("Installed: v${BuildConfig.VERSION_NAME}", color = TextMuted, fontSize = 12.sp)
                    }
                    if (s.updateAvailable) {
                        StatusPill("Update!", AccentGreen)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("stable" to "Stable", "beta" to "Beta").forEach { (ch, label) ->
                        FilterChip(
                            selected = prefs.updateChannel == ch,
                            onClick = { BoostForegroundService.instance?.updatePrefs(prefs.copy(updateChannel = ch)) },
                            label = { Text(label) },
                        )
                    }
                }
                s.updateStatus?.let { msg ->
                    Spacer(Modifier.height(6.dp))
                    Text(msg, color = if (s.updateAvailable) AccentGreen else TextMuted, fontSize = 12.sp)
                }
                s.updateDownloadProgress?.let { p ->
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { p },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                        color = AccentGreen,
                        trackColor = BorderSubtle,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { BoostForegroundService.instance?.checkForAppUpdate(silent = false) },
                        enabled = !s.updateBusy,
                        modifier = Modifier.weight(1f),
                    ) { Text(if (s.updateBusy) "Checking…" else "Check Updates", fontSize = 12.sp) }

                    val latest = s.latestRelease
                    if (s.downloadedUpdatePath != null) {
                        Button(
                            onClick = {
                                val ok = BoostForegroundService.instance?.installDownloadedUpdate(ctx) == true
                                if (!ok && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    runCatching {
                                        ctx.startActivity(
                                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")),
                                        )
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Install APK", fontSize = 12.sp) }
                    } else if (latest != null && s.updateAvailable) {
                        Button(
                            onClick = { BoostForegroundService.instance?.downloadAppUpdate(latest) },
                            enabled = !s.updateBusy,
                            modifier = Modifier.weight(1f),
                        ) { Text("Download ${latest.tagName}", fontSize = 12.sp) }
                    }
                }
                s.previousRelease?.let { prev ->
                    Spacer(Modifier.height(4.dp))
                    TextButton(
                        onClick = { BoostForegroundService.instance?.downloadAppUpdate(prev) },
                        enabled = !s.updateBusy,
                    ) {
                        Text("Rollback to ${prev.tagName}", fontSize = 11.sp, color = TextMuted)
                    }
                }
                s.latestRelease?.htmlUrl?.takeIf { it.startsWith("https://") }?.let { pageUrl ->
                    TextButton(
                        onClick = {
                            runCatching {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pageUrl)))
                            }
                        },
                    ) {
                        Text("Download via Browser (GitHub)", fontSize = 11.sp, color = AccentBlue)
                    }
                }
            }
        }

        // Data Limit & Quota
        item {
            BoostCard {
                Text("Mobile Data Limit (MB, 0 = unlimited)", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = limitInput,
                        onValueChange = { limitInput = it.filter(Char::isDigit) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    Button(
                        onClick = {
                            val mb = limitInput.toIntOrNull() ?: prefs.limitMb
                            BoostForegroundService.instance?.updatePrefs(prefs.copy(limitMb = mb))
                        },
                    ) { Text("Save") }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = prefs.period == BoostPeriod.DAY,
                        onClick = { BoostForegroundService.instance?.updatePrefs(prefs.copy(period = BoostPeriod.DAY)) },
                        label = { Text("Daily") },
                    )
                    FilterChip(
                        selected = prefs.period == BoostPeriod.MONTH,
                        onClick = { BoostForegroundService.instance?.updatePrefs(prefs.copy(period = BoostPeriod.MONTH)) },
                        label = { Text("Monthly") },
                    )
                }
            }
        }

        // Battery Optimization Exemption
        item {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val ignoring = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
            BoostCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Background Reliability", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (ignoring) "Battery optimization disabled (recommended)"
                            else "Allow unrestricted background running so Boost isn't killed mid-stream",
                            color = if (ignoring) AccentGreen else TextMuted,
                            fontSize = 11.sp,
                        )
                    }
                    if (!ignoring) {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${ctx.packageName}"),
                                        ),
                                    )
                                }
                            },
                        ) { Text("Allow", fontSize = 12.sp) }
                    }
                }
            }
        }

        // Dynamic Split Ratio & DoH
        item {
            BoostCard {
                Text("Mobile Split Ratio: ${prefs.mobileSplitRatio}%", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(25 to "25% Save", 50 to "50% Balanced", 75 to "75% Fast").forEach { (ratio, label) ->
                        FilterChip(
                            selected = prefs.mobileSplitRatio == ratio,
                            onClick = { BoostForegroundService.instance?.updatePrefs(prefs.copy(mobileSplitRatio = ratio)) },
                            label = { Text(label, fontSize = 11.sp) },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("DNS-over-HTTPS (Addon Requests)", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("off" to "System", "cloudflare" to "Cloudflare", "quad9" to "Quad9").forEach { (id, label) ->
                        FilterChip(
                            selected = prefs.dohProvider == id,
                            onClick = { BoostForegroundService.instance?.updatePrefs(prefs.copy(dohProvider = id)) },
                            label = { Text(label, fontSize = 11.sp) },
                        )
                    }
                }
            }
        }

        // Night Owl Schedule
        item {
            BoostCard {
                ToggleRow(
                    "Night Owl schedule window",
                    "Only allow mobile Boost between ${prefs.scheduleStartHour}:00 and ${prefs.scheduleEndHour}:00",
                    prefs.scheduleEnabled,
                ) {
                    BoostForegroundService.instance?.updatePrefs(prefs.copy(scheduleEnabled = it))
                }
                if (prefs.scheduleEnabled) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(Triple(0, 6, "00–06"), Triple(23, 7, "23–07"), Triple(1, 8, "01–08")).forEach { (st, en, label) ->
                            FilterChip(
                                selected = prefs.scheduleStartHour == st && prefs.scheduleEndHour == en,
                                onClick = {
                                    BoostForegroundService.instance?.updatePrefs(
                                        prefs.copy(scheduleStartHour = st, scheduleEndHour = en),
                                    )
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        }

        // Safety & UI Toggles
        item {
            BoostCard {
                ToggleRow(
                    "Auto-route Nuvio addons",
                    "Pause stream addons in Nuvio when Boost is ON (keeping catalogs/meta active) and restore when OFF",
                    prefs.autoRouteNuvioAddons,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(autoRouteNuvioAddons = it)) }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow(
                    "Auto-clean torrent cache on stop",
                    "Delete temporary streamed torrent files when service stops",
                    prefs.autoCleanTorrentCache,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(autoCleanTorrentCache = it)) }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow(
                    "Compact notification mode",
                    "Use a slim one-line notification instead of the expanded view",
                    prefs.compactNotification,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(compactNotification = it)) }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow(
                    "AMOLED pure black theme",
                    "Use #000000 background for OLED battery savings",
                    prefs.amoledTheme,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(amoledTheme = it)) }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow(
                    "Auto-pause on low battery (<15%)",
                    "Pause mobile radio when battery drops below 15% and not charging",
                    prefs.autoPauseLowBattery,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(autoPauseLowBattery = it)) }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow(
                    "Auto-pause when screen off (idle)",
                    "Drop cellular when screen is off and no transfer is active",
                    prefs.autoPauseScreenOff,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(autoPauseScreenOff = it)) }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow(
                    "Quota alerts (80% / 100%)",
                    "Show a warning notification before hitting your mobile cap",
                    prefs.quotaAlert80Enabled,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(quotaAlert80Enabled = it)) }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow("Charging only", "Pause mobile Boost while on battery", prefs.chargingOnly) {
                    BoostForegroundService.instance?.updatePrefs(prefs.copy(chargingOnly = it))
                }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow("Pause on VPN", "Stop mobile sockets when VPN is active (60s grace)", prefs.respectVpn) {
                    BoostForegroundService.instance?.updatePrefs(prefs.copy(respectVpn = it))
                }
                HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                ToggleRow(
                    "Boost authenticated / debrid links",
                    "Warning: dual IPs on debrid or signed links can cause HTTP 403 or account bans",
                    prefs.allowAuthenticatedOrDebrid,
                ) { BoostForegroundService.instance?.updatePrefs(prefs.copy(allowAuthenticatedOrDebrid = it)) }
            }
        }

        // Tuning Sliders
        item {
            BoostCard {
                Text("Parallel HTTP Parts: ${prefs.httpParts}", color = TextPrimary, fontWeight = FontWeight.Medium)
                Slider(
                    value = prefs.httpParts.toFloat(),
                    onValueChange = { BoostForegroundService.instance?.updatePrefs(prefs.copy(httpParts = it.toInt())) },
                    valueRange = 2f..16f,
                    steps = 13,
                )
                Spacer(Modifier.height(6.dp))
                Text("Extra Mobile Torrent Peers: ${prefs.torrentMobileSlots}", color = TextPrimary, fontWeight = FontWeight.Medium)
                Slider(
                    value = prefs.torrentMobileSlots.toFloat(),
                    onValueChange = { BoostForegroundService.instance?.updatePrefs(prefs.copy(torrentMobileSlots = it.toInt())) },
                    valueRange = 1f..8f,
                    steps = 6,
                )
            }
        }

        // Torrent Cache Limit
        item {
            BoostCard {
                Text("Torrent Cache Limit (LRU auto-evict)", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Oldest streamed torrent folders are automatically removed when cache exceeds this limit.",
                    color = TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(2 to "2 GB", 5 to "5 GB", 10 to "10 GB", 0 to "Unlimited").forEach { (gb, label) ->
                        FilterChip(
                            selected = prefs.maxTorrentCacheGb == gb,
                            onClick = { BoostForegroundService.instance?.updatePrefs(prefs.copy(maxTorrentCacheGb = gb)) },
                            label = { Text(label) },
                        )
                    }
                }
            }
        }

        // Backup & Restore + Debug Logs
        item {
            BoostCard {
                Text("Backup & Diagnostics", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            val json = BoostForegroundService.instance?.exportConfigJson().orEmpty()
                            if (json.isNotBlank()) copyText(ctx, json, "Config JSON copied")
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Export JSON", fontSize = 12.sp) }
                    OutlinedButton(
                        onClick = { showImportDialog = true },
                        modifier = Modifier.weight(1f),
                    ) { Text("Import JSON", fontSize = 12.sp) }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            val report = BoostForegroundService.instance?.exportSanitizedDebugReport().orEmpty()
                            if (report.isNotBlank()) copyText(ctx, report, "Sanitized debug report copied")
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Copy Debug Log", fontSize = 12.sp) }
                    TextButton(onClick = { showLogs = !showLogs }) {
                        Text(if (showLogs) "Hide Logs" else "View Logs", fontSize = 12.sp)
                    }
                }
                if (showLogs) {
                    Spacer(Modifier.height(6.dp))
                    val text = s.debugLogs.takeLast(25).joinToString("\n").ifBlank { "No logs yet." }
                    Text(
                        text,
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(BgDark)
                            .padding(8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = TextPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(subtitle, color = TextMuted, fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun copyText(context: Context, text: String, toast: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Nuvio Boost", text))
    Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
}

private fun shareText(context: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "Share Nuvio Boost URL"))
}
