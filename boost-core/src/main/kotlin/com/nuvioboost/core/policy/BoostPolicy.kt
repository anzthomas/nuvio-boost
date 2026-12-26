package com.nuvioboost.core.policy

import kotlinx.serialization.Serializable

/**
 * User preferences for Boost Mode (mirrors Maglev's BoostPrefs).
 */
@Serializable
data class BoostPrefs(
    val enabled: Boolean = false,
    /** Daily/monthly mobile data cap in decimal MB. 0 = unlimited. */
    val limitMb: Int = 1000,
    /** "day" or "month". */
    val period: BoostPeriod = BoostPeriod.DAY,
    /** Day of month (1..31) on which the monthly count restarts. */
    val monthStartDay: Int = 1,
    val chargingOnly: Boolean = false,
    /** A system HTTP proxy is configured; mobile sockets would bypass it. */
    val proxySet: Boolean = false,
    /** Parallel HTTP byte-range parts across Wi-Fi + mobile. */
    val httpParts: Int = 8,
    /** Max simultaneous extra mobile peer slots per torrent (1..8). */
    val torrentMobileSlots: Int = 4,
    /** Max simultaneous mobile peer slots across all torrents. */
    val torrentSessionMaxMobilePeers: Int = 20,
    /** Allow boosting links with Cookie/Authorization headers or known debrid hosts. */
    val allowAuthenticatedOrDebrid: Boolean = false,
    /** Local loopback server port for addon + stream proxy. */
    val proxyPort: Int = 8765,
    /** Skip mobile boost when user enables Wi-Fi only mode. */
    val wifiOnly: Boolean = false,
    /** Pause mobile boost while a VPN is active (or was active within 60 s). */
    val respectVpn: Boolean = true,
    /** When signed into Nuvio, automatically disable Nuvio addons and route through Boost when ON, restoring when OFF. */
    val autoRouteNuvioAddons: Boolean = true,
    /** Automatically delete temporary streamed torrent cache files when the service stops. */
    val autoCleanTorrentCache: Boolean = true,
    /** Size cap for streamed torrent cache in decimal GB (0 = unlimited). */
    val maxTorrentCacheGb: Int = 5,
    /** Mobile aggressiveness percentage (25 = Conservative, 50 = Balanced, 75 = Aggressive). */
    val mobileSplitRatio: Int = 50,
    /** Use slim one-line ongoing notification instead of detailed speed/progress layout. */
    val compactNotification: Boolean = false,
    /** Use pure black (#000000) AMOLED background instead of dark slate. */
    val amoledTheme: Boolean = false,
    /** Pause mobile boost when battery drops below [lowBatteryThresholdPct]%. */
    val autoPauseLowBattery: Boolean = true,
    val lowBatteryThresholdPct: Int = 15,
    /** Pause mobile boost when screen is off and no transfer is active. */
    val autoPauseScreenOff: Boolean = false,
    /** Night Owl schedule window (off-peak / unlimited data hours). */
    val scheduleEnabled: Boolean = false,
    val scheduleStartHour: Int = 0,
    val scheduleEndHour: Int = 6,
    /** Optional DNS-over-HTTPS provider for addon requests ("off", "cloudflare", "quad9"). */
    val dohProvider: String = "off",
    /** Self-updater release channel ("stable" or "beta"). */
    val updateChannel: String = "stable",
    /** Fire a separate visible notification alert at 80% / 100% of mobile data quota. */
    val quotaAlert80Enabled: Boolean = true,
    /** Pre-warm tracker/DHT metadata on Wi-Fi for top torrent streams returned by addons. */
    val prewarmTorrentMetadata: Boolean = true,
    /** Last time silent 24h update check completed (epoch ms). */
    val lastUpdateCheckMs: Long = 0L,
) {
    /** Decimal bytes limit; 0 means unlimited. */
    val limitBytes: Long get() = if (limitMb <= 0) 0L else limitMb.toLong() * 1_000_000L
    /** Decimal bytes torrent cache cap; 0 means unlimited. */
    val maxTorrentCacheBytes: Long get() = if (maxTorrentCacheGb <= 0) 0L else maxTorrentCacheGb.toLong() * 1_000_000_000L
}

@Serializable
enum class BoostPeriod(val wireName: String) {
    DAY("day"),
    MONTH("month"),
}

/**
 * Snapshot of all environmental inputs consumed by [BoostPolicy].
 * Kept plain and Android-free so every precedence rule is unit-testable on the JVM.
 */
data class BoostInputs(
    val enabled: Boolean = false,
    val wifiOnly: Boolean = false,
    val proxySet: Boolean = false,
    val respectVpn: Boolean = true,
    /** A VPN is default now, or was seen within the last 60 seconds. */
    val vpn: Boolean = false,
    val roaming: Boolean = false,
    val dataSaver: Boolean = false,
    val batterySaver: Boolean = false,
    val hot: Boolean = false,
    val chargingOnly: Boolean = false,
    val charging: Boolean = true,
    val lowBattery: Boolean = false,
    val screenOffIdle: Boolean = false,
    val outsideSchedule: Boolean = false,
    val capHit: Boolean = false,
    val userStopped: Boolean = false,
    val engineUp: Boolean = true,
    /** At least one HTTP/HLS/torrent transfer currently wants Boost (held through 30 s idle grace). */
    val wanted: Boolean = false,
    /** Default network is Wi-Fi or Ethernet (and not VPN). */
    val onWifi: Boolean = false,
)

enum class BoostState(val wireName: String, val label: String) {
    OFF("off", "Off"),
    IDLE("idle", "Ready"),
    WAITING("waiting", "Waiting for mobile data"),
    UNAVAILABLE("unavailable", "Mobile data unavailable"),
    BOOSTING("boosting", "Boosting"),
    MOBILE_FAILING("mobileFailing", "Mobile data unreachable"),
    LIMIT("limit", "Data limit reached"),
    VPN("vpn", "Paused (VPN active)"),
    ROAMING("roaming", "Paused (Roaming)"),
    BATTERY_SAVER("batterySaver", "Paused (Battery Saver)"),
    HOT("hot", "Paused (Device warm)"),
    DATA_SAVER("dataSaver", "Paused (Data Saver)"),
    PROXY("proxy", "Paused (Proxy set)"),
    WIFI_ONLY("wifiOnly", "Paused (Wi-Fi only)"),
    CHARGING("charging", "Paused (Not charging)"),
    LOW_BATTERY("lowBattery", "Paused (Low battery)"),
    SCREEN_OFF("screenOff", "Paused (Screen off)"),
    SCHEDULE("schedule", "Paused (Outside schedule)"),
    STOPPED("stopped", "Stopped for current transfer"),
}

/**
 * Decision rules ported from Maglev's `BoostPolicy` (GPL-3.0).
 */
object BoostPolicy {
    // PowerManager.THERMAL_STATUS_MODERATE = 2, THERMAL_STATUS_SEVERE = 3
    const val THERMAL_MODERATE = 2
    const val THERMAL_SEVERE = 3

    const val IDLE_RELEASE_MS = 30_000L
    const val VPN_QUIET_MS = 60_000L
    const val RELEASE_FLOOR_MS = 10_000L
    const val UNAVAILABLE_AFTER_MS = 20_000L
    const val REQUEST_RETRY_MS = 60_000L
    const val BIND_RETRY_MS = 30_000L

    /** First matching reason Boost must not request or use mobile data, or null if allowed. */
    fun blocker(i: BoostInputs): BoostState? = when {
        !i.enabled -> BoostState.OFF
        i.wifiOnly -> BoostState.WIFI_ONLY
        i.proxySet -> BoostState.PROXY
        i.respectVpn && i.vpn -> BoostState.VPN
        i.roaming -> BoostState.ROAMING
        i.dataSaver -> BoostState.DATA_SAVER
        i.batterySaver -> BoostState.BATTERY_SAVER
        i.hot -> BoostState.HOT
        i.chargingOnly && !i.charging -> BoostState.CHARGING
        i.lowBattery -> BoostState.LOW_BATTERY
        i.outsideSchedule -> BoostState.SCHEDULE
        i.screenOffIdle -> BoostState.SCREEN_OFF
        i.capHit -> BoostState.LIMIT
        i.userStopped -> BoostState.STOPPED
        else -> null
    }

    /** True when [hourOfDay] (0..23) falls inside the Night Owl window `[startHour, endHour)` (supports overnight wrap). */
    fun isWithinSchedule(hourOfDay: Int, startHour: Int, endHour: Int): Boolean {
        val h = hourOfDay.mod(24)
        val s = startHour.mod(24)
        val e = endHour.mod(24)
        if (s == e) return true
        return if (s < e) h in s until e else (h >= s || h < e)
    }

    /** Whether Android should hold an active cellular network request right now. */
    fun wantsCellular(i: BoostInputs): Boolean =
        blocker(i) == null && i.engineUp && i.wanted && i.onWifi

    /** Compute the user-visible state from policy inputs and live handle state. */
    fun state(
        i: BoostInputs,
        handleSet: Boolean,
        unavailable: Boolean,
        mobileFailing: Boolean = false,
    ): BoostState {
        blocker(i)?.let { return it }
        if (!i.engineUp || !i.wanted || !i.onWifi) return BoostState.IDLE
        return when {
            handleSet && mobileFailing -> BoostState.MOBILE_FAILING
            handleSet -> BoostState.BOOSTING
            unavailable -> BoostState.UNAVAILABLE
            else -> BoostState.WAITING
        }
    }

    /** Thermal hysteresis: trips at SEVERE, recovers only below MODERATE. */
    fun isHot(previous: Boolean, thermalStatus: Int): Boolean = when {
        thermalStatus >= THERMAL_SEVERE -> true
        thermalStatus < THERMAL_MODERATE -> false
        else -> previous
    }

    /** Human-readable decimal size matching Maglev's UI labels (312 MB, 1 GB, 1.5 GB). */
    fun formatSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        if (safe >= 999_500_000L) {
            val tenths = (safe + 50_000_000L) / 100_000_000L
            return if (tenths % 10 == 0L) "${tenths / 10} GB" else "${tenths / 10}.${tenths % 10} GB"
        }
        return "${safe / 1_000_000L} MB"
    }

    /** Human-readable transfer speed. */
    fun formatSpeed(bytesPerSec: Long): String {
        val safe = bytesPerSec.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000L -> String.format(java.util.Locale.US, "%.1f MB/s", safe / 1_000_000.0)
            safe >= 1_000L -> "${safe / 1_000L} KB/s"
            else -> "$safe B/s"
        }
    }

    fun subText(
        state: BoostState,
        active: Boolean,
        usedBytes: Long,
        limitBytes: Long,
        period: BoostPeriod,
    ): String? {
        if (!active) return null
        val span = if (period == BoostPeriod.MONTH) "this month" else "today"
        return when (state) {
            BoostState.BOOSTING -> if (limitBytes > 0L) {
                "Boost · ${formatSize(usedBytes)} of ${formatSize(limitBytes)} $span"
            } else {
                "Boost · ${formatSize(usedBytes)} $span"
            }
            BoostState.WAITING, BoostState.UNAVAILABLE -> "Boost · waiting for mobile data"
            BoostState.MOBILE_FAILING -> "Boost · mobile data isn't reaching the server"
            BoostState.LIMIT -> "Boost paused · limit reached"
            BoostState.VPN -> "Boost paused · VPN active"
            BoostState.ROAMING -> "Boost paused · roaming"
            BoostState.BATTERY_SAVER -> "Boost paused · battery saver"
            BoostState.HOT -> "Boost paused · device warm"
            BoostState.DATA_SAVER -> "Boost paused · Data Saver on"
            BoostState.CHARGING -> "Boost paused · not charging"
            BoostState.WIFI_ONLY -> "Boost paused · Wi-Fi only"
            else -> null
        }
    }
}
