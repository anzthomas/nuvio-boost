package com.nuvioboost.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.nuvioboost.app.service.BoostForegroundService
import com.nuvioboost.app.service.BoostUiSnapshot
import com.nuvioboost.core.companion.NuvioBackendConfig
import com.nuvioboost.core.policy.BoostPeriod
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostState

private val BgDark = Color(0xFF0B0E14)
private val CardDark = Color(0xFF141923)
private val AccentGreen = Color(0xFF4ADE80)
private val AccentBlue = Color(0xFF38BDF8)
private val TextMuted = Color(0xFF94A3B8)
private val WarnAmber = Color(0xFFF59E0B)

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
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BgDark,
                    surface = CardDark,
                    primary = AccentGreen,
                    secondary = AccentBlue,
                ),
            ) {
                NuvioBoostApp()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val url = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }?.trim().orEmpty()
        if (url.startsWith("http://", true) || url.startsWith("https://", true) || url.startsWith("magnet:", true)) {
            val svcIntent = Intent(this, BoostForegroundService::class.java).apply {
                action = BoostForegroundService.ACTION_ADD_DOWNLOAD
                putExtra(BoostForegroundService.EXTRA_URL, url)
                putExtra(BoostForegroundService.EXTRA_TITLE, intent?.getStringExtra("title").orEmpty())
            }
            startService(svcIntent)
            Toast.makeText(this, "Added to Nuvio Boost", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun NuvioBoostApp() {
    val snapshot by BoostForegroundService.status.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(containerColor = CardDark) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Bolt, contentDescription = "Boost") },
                    label = { Text("Boost", fontSize = 11.sp) },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Storefront, contentDescription = "Market") },
                    label = { Text("Market", fontSize = 11.sp) },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Sync, contentDescription = "Sync") },
                    label = { Text("Sync", fontSize = 11.sp) },
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.CloudDownload, contentDescription = "Downloads") },
                    label = { Text("Downloads", fontSize = 11.sp) },
                )
                NavigationBarItem(
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                    label = { Text("Settings", fontSize = 11.sp) },
                )
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                0 -> DashboardTab(snapshot)
                1 -> MarketplaceTab(snapshot)
                2 -> CompanionSyncTab(snapshot)
                3 -> DownloadsTab(snapshot)
                4 -> SettingsTab(snapshot)
            }
        }
    }
}

@Composable
private fun DashboardTab(s: BoostUiSnapshot) {
    val ctx = LocalContext.current
    val badgeColor = when (s.boostState) {
        BoostState.BOOSTING -> AccentGreen
        BoostState.WAITING, BoostState.IDLE -> AccentBlue
        BoostState.OFF -> TextMuted
        else -> WarnAmber
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Nuvio Boost", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(
                "Wi-Fi + mobile data bonding with live Nuvio Companion Sync",
                fontSize = 13.sp,
                color = TextMuted,
            )
        }

        item {
            Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Boost Mode", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        Spacer(Modifier.height(4.dp))
                        Text(s.boostState.label, color = badgeColor, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        if (s.routingActive) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Routing ${s.routedOriginalCount} Nuvio addon(s) through Boost",
                                color = AccentGreen,
                                fontSize = 12.sp,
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
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                SpeedCard("Wi-Fi Speed", BoostPolicy.formatSpeed(s.wifiBps), AccentBlue, Modifier.weight(1f))
                SpeedCard("Mobile Speed", BoostPolicy.formatSpeed(s.mobileBps), AccentGreen, Modifier.weight(1f))
            }
        }

        item {
            val frac = if (s.limitMobileBytes > 0L) {
                (s.usedMobileBytes.toFloat() / s.limitMobileBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val periodLabel = if (s.prefs.period == BoostPeriod.MONTH) "this month" else "today"
            Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Mobile Data Used ($periodLabel)", color = Color.White, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { BoostForegroundService.instance?.resetMobileBudget() }) {
                            Text("Reset")
                        }
                    }
                    val limitText = if (s.limitMobileBytes > 0L) BoostPolicy.formatSize(s.limitMobileBytes) else "Unlimited"
                    Text("${BoostPolicy.formatSize(s.usedMobileBytes)} / $limitText", color = TextMuted, fontSize = 14.sp)
                    if (s.limitMobileBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().height(8.dp),
                            color = if (frac >= 0.95f) Color(0xFFEF4444) else AccentGreen,
                            trackColor = Color(0xFF1F2937),
                        )
                    }
                }
            }
        }

        item {
            Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Local Nuvio Addon URL", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (s.nuvioSession != null && s.prefs.autoRouteNuvioAddons) {
                            "Auto-sync is active: this URL is pushed into your Nuvio account automatically when Boost turns ON and removed when Boost turns OFF."
                        } else {
                            "Paste in Nuvio → Addons → Add addon (or sign in on the Sync tab for automatic switching)."
                        },
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(BgDark, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            s.manifestUrl,
                            color = AccentGreen,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { copyText(ctx, s.manifestUrl, "Addon URL copied") }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Copy URL", tint = AccentGreen)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MarketplaceTab(s: BoostUiSnapshot) {
    var search by remember { mutableStateOf("") }
    var selectedType by remember { mutableStateOf("") }
    var customUrl by remember { mutableStateOf("") }

    val installedUrls = remember(s.upstreams) { s.upstreams.map { it.manifestUrl.lowercase() }.toSet() }
    val filtered = remember(s.marketAddons, search, selectedType) {
        val q = search.trim().lowercase()
        val rf = selectedType.lowercase()
        s.marketAddons.filter { a ->
            val okQ = q.isEmpty() || a.name.lowercase().contains(q) || a.description.lowercase().contains(q)
            val okT = rf.isEmpty() || a.resources.any { it.equals(rf, ignoreCase = true) }
            okQ && okT
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Marketplace", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        if (s.marketSource.isNotBlank()) "Source: ${s.marketSource}" else "Loading stremio-addons.net…",
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                }
                IconButton(onClick = { BoostForegroundService.instance?.loadMarketplace(page = 1, append = false) }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Reload", tint = AccentGreen)
                }
            }
        }

        item {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text("Search marketplace addons") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("" to "All", "stream" to "Stream", "catalog" to "Catalogue", "meta" to "Metadata", "subtitles" to "Subtitles").forEach { (key, label) ->
                    FilterChip(
                        selected = selectedType == key,
                        onClick = { selectedType = key },
                        label = { Text(label) },
                    )
                }
            }
        }

        item {
            Surface(color = CardDark, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = customUrl,
                        onValueChange = { customUrl = it },
                        label = { Text("Install by manifest URL") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    Button(
                        onClick = {
                            if (customUrl.isNotBlank()) {
                                BoostForegroundService.instance?.installCustomManifestUrl(customUrl.trim())
                                customUrl = ""
                            }
                        },
                    ) {
                        Text("Add")
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${filtered.size} addon(s) shown", color = TextMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { BoostForegroundService.instance?.installMarketplaceBatch(filtered) },
                        enabled = filtered.isNotEmpty(),
                    ) {
                        Text("Add all shown", fontSize = 12.sp)
                    }
                    TextButton(
                        onClick = { BoostForegroundService.instance?.loadMarketplace(page = s.marketPage + 1, append = true) },
                    ) {
                        Text("Load more", fontSize = 12.sp)
                    }
                }
            }
        }

        if (s.marketLoading) {
            item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
        }

        s.marketError?.let { err ->
            item { Text(err, color = WarnAmber, fontSize = 12.sp) }
        }

        items(filtered, key = { it.manifestUrl }) { addon ->
            val isInstalled = addon.manifestUrl.lowercase() in installedUrls
            Surface(color = CardDark, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(addon.name, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        if (addon.description.isNotBlank()) {
                            Text(addon.description, color = TextMuted, fontSize = 11.sp, maxLines = 2)
                        }
                        if (addon.resources.isNotEmpty()) {
                            Text(addon.resources.joinToString(" · "), color = AccentBlue, fontSize = 10.sp)
                        }
                    }
                    Button(
                        onClick = { BoostForegroundService.instance?.installMarketplaceAddon(addon) },
                        enabled = !isInstalled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(if (isInstalled) "Added" else "Install", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun CompanionSyncTab(s: BoostUiSnapshot) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showBackend by remember { mutableStateOf(false) }
    var apiBase by remember(s.backendConfig.apiBaseUrl) { mutableStateOf(s.backendConfig.apiBaseUrl) }
    var apiKey by remember(s.backendConfig.anonKey) { mutableStateOf(s.backendConfig.anonKey) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Nuvio Companion Sync", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(
                "Sign in to pull all your Nuvio addons, dynamically disable originals when Boost is ON, and restore them automatically when Boost turns OFF.",
                color = TextMuted,
                fontSize = 12.sp,
            )
        }

        s.syncMessage?.let { msg ->
            item {
                Surface(color = Color(0xFF1E293B), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(msg, color = AccentGreen, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
            }
        }

        if (s.nuvioSession == null) {
            item {
                Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Sign in to Nuvio Cloud", color = Color.White, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = email,
                            onValueChange = { email = it },
                            label = { Text("Email") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password (never stored)") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        Button(
                            onClick = { BoostForegroundService.instance?.signInNuvio(email, password) },
                            enabled = !s.syncBusy && email.isNotBlank() && password.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (s.syncBusy) "Signing in…" else "Sign in & Sync Addons")
                        }
                        TextButton(onClick = { showBackend = !showBackend }) {
                            Text(if (showBackend) "Hide self-hosted backend" else "Advanced: self-hosted backend")
                        }
                        if (showBackend) {
                            OutlinedTextField(
                                value = apiBase,
                                onValueChange = { apiBase = it },
                                label = { Text("API base URL") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                            )
                            OutlinedTextField(
                                value = apiKey,
                                onValueChange = { apiKey = it },
                                label = { Text("Publishable / anon key") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                            )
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
                }
            }
        } else {
            item {
                Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(s.nuvioSession.email, color = Color.White, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (s.routingActive) "Dynamic routing ACTIVE (${s.routedOriginalCount} paused in Nuvio)" else "Original addons active in Nuvio",
                                    color = if (s.routingActive) AccentGreen else TextMuted,
                                    fontSize = 12.sp,
                                )
                            }
                            TextButton(onClick = { BoostForegroundService.instance?.signOutNuvio() }) {
                                Text("Sign out", color = Color(0xFFEF4444))
                            }
                        }

                        if (s.nuvioProfiles.isNotEmpty()) {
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

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = { BoostForegroundService.instance?.syncAndRouteAddons() },
                                enabled = !s.syncBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Route via Boost", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { BoostForegroundService.instance?.restoreNuvioAddons() },
                                enabled = !s.syncBusy && s.routingActive,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Restore Originals", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        item {
            Text("Wrapped Upstream Addons (${s.upstreams.size})", color = Color.White, fontWeight = FontWeight.SemiBold)
        }

        items(s.upstreams, key = { it.id }) { addon ->
            Surface(color = CardDark, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(addon.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text(addon.manifestUrl, color = TextMuted, fontSize = 11.sp, maxLines = 1)
                    }
                    Switch(
                        checked = addon.enabled,
                        onCheckedChange = { checked ->
                            val updated = s.upstreams.map { if (it.id == addon.id) it.copy(enabled = checked) else it }
                            BoostForegroundService.instance?.updateUpstreams(updated)
                        },
                    )
                    IconButton(
                        onClick = {
                            BoostForegroundService.instance?.updateUpstreams(s.upstreams.filterNot { it.id == addon.id })
                        },
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = Color(0xFFEF4444))
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeedCard(title: String, speed: String, color: Color, modifier: Modifier) {
    Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, color = TextMuted, fontSize = 12.sp)
            Spacer(Modifier.height(4.dp))
            Text(speed, color = color, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun DownloadsTab(s: BoostUiSnapshot) {
    var input by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Boosted Downloads", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text("Paste any HTTP link, HLS `.m3u8` URL, or `magnet:` URI.", color = TextMuted, fontSize = 13.sp)
        }

        item {
            Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        label = { Text("https://... or magnet:?xt=...") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Button(
                        onClick = {
                            val clean = input.trim()
                            if (clean.isNotBlank()) {
                                BoostForegroundService.instance?.enqueueDownload(clean)
                                input = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Start Boosted Download")
                    }
                }
            }
        }

        items(s.downloads, key = { it.id }) { item ->
            Surface(color = CardDark, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(item.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text(
                        "${item.kind.uppercase()} · ${item.state} · Wi-Fi ${BoostPolicy.formatSize(item.wifiBytes)} · Mobile ${BoostPolicy.formatSize(item.mobileBytes)}",
                        color = TextMuted,
                        fontSize = 11.sp,
                    )
                    LinearProgressIndicator(
                        progress = { item.progress.toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                        color = AccentGreen,
                        trackColor = Color(0xFF1F2937),
                    )
                    item.message?.let { msg ->
                        Text(msg, color = WarnAmber, fontSize = 11.sp)
                    }
                }
            }
        }

        items(s.torrents, key = { it.infoHashHex }) { t ->
            Surface(color = CardDark, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(t.name, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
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
                    LinearProgressIndicator(
                        progress = { t.progress.toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                        color = AccentGreen,
                        trackColor = Color(0xFF1F2937),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(s: BoostUiSnapshot) {
    val prefs = s.prefs
    var limitInput by remember(prefs.limitMb) { mutableStateOf(prefs.limitMb.toString()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Boost Settings", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White) }

        item {
            Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Mobile Data Limit (MB, 0 = unlimited)", color = Color.White, fontWeight = FontWeight.SemiBold)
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
        }

        item {
            Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToggleRow(
                        "Auto-route Nuvio addons",
                        "Disable Nuvio addons when Boost is ON and route through Companion; restore when OFF",
                        prefs.autoRouteNuvioAddons,
                    ) {
                        BoostForegroundService.instance?.updatePrefs(prefs.copy(autoRouteNuvioAddons = it))
                    }
                    ToggleRow("Charging only", "Pause mobile Boost while on battery", prefs.chargingOnly) {
                        BoostForegroundService.instance?.updatePrefs(prefs.copy(chargingOnly = it))
                    }
                    ToggleRow("Pause on VPN", "Stop mobile sockets when VPN is active (60s grace)", prefs.respectVpn) {
                        BoostForegroundService.instance?.updatePrefs(prefs.copy(respectVpn = it))
                    }
                    ToggleRow(
                        "Boost authenticated / debrid links",
                        "Warning: using two IPs on debrid or signed links can cause HTTP 403 or account bans",
                        prefs.allowAuthenticatedOrDebrid,
                    ) {
                        BoostForegroundService.instance?.updatePrefs(prefs.copy(allowAuthenticatedOrDebrid = it))
                    }
                }
            }
        }

        item {
            Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Parallel HTTP Parts: ${prefs.httpParts}", color = Color.White)
                    Slider(
                        value = prefs.httpParts.toFloat(),
                        onValueChange = { BoostForegroundService.instance?.updatePrefs(prefs.copy(httpParts = it.toInt())) },
                        valueRange = 2f..16f,
                        steps = 13,
                    )
                    Text("Extra Mobile Torrent Peers: ${prefs.torrentMobileSlots}", color = Color.White)
                    Slider(
                        value = prefs.torrentMobileSlots.toFloat(),
                        onValueChange = { BoostForegroundService.instance?.updatePrefs(prefs.copy(torrentMobileSlots = it.toInt())) },
                        valueRange = 1f..8f,
                        steps = 6,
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
            Text(title, color = Color.White, fontWeight = FontWeight.Medium)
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
