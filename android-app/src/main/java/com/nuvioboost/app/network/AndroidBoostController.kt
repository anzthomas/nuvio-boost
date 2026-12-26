package com.nuvioboost.app.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.util.Log
import com.nuvioboost.core.diagnostics.BoostLogBuffer
import com.nuvioboost.core.net.ConfigurableDohDns
import com.nuvioboost.core.net.DohProvider
import com.nuvioboost.core.net.DualNetworkProvider
import com.nuvioboost.core.net.HttpClientFactory
import com.nuvioboost.core.net.PublicAddressFilter
import com.nuvioboost.core.net.RelayUse
import com.nuvioboost.core.net.SocketCancelRegistry
import com.nuvioboost.core.policy.BoostInputs
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostPrefs
import com.nuvioboost.core.policy.BoostState
import com.nuvioboost.core.policy.MobileDataBudget
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Android dual-network controller ported from Maglev's `BoostController.kt` (GPL-3.0).
 *
 * Requests `TRANSPORT_CELLULAR` while Wi-Fi remains the default network, enforces every
 * safety rule (VPN, roaming, Data Saver, Battery Saver, thermal throttling, charging-only,
 * low battery, screen-off idle, Night Owl schedule, data cap), and exposes bound `Socket`s +
 * `OkHttpClient` to `boost-core`.
 */
class AndroidBoostController(
    context: Context,
    private val budget: MobileDataBudget,
    private val registry: SocketCancelRegistry,
    initialPrefs: BoostPrefs,
    private val onStateChanged: (BoostState) -> Unit = {},
) : DualNetworkProvider {
    private val appContext = context.applicationContext
    private val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val tm = appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    private val lock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "nuvio-boost-ctrl").apply { isDaemon = true }
    }
    private var timer: ScheduledFuture<*>? = null

    private var prefs = initialPrefs
    private var defaultWifi = false
    private var defaultVpn = false
    private var vpnSeenAt = 0L
    private var charging = true
    @Volatile var batteryLevelPct: Int = 100
        private set
    private var screenInteractive = true
    private var dataSaver = false
    private var batterySaver = false
    private var hot = false
    private var roaming = false
    private var userStopped = false
    private var lastWanted = false
    private var wantedFalseSince = 0L

    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    private var cellCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var cellNetwork: Network? = null
    private var cellUsable = false
    private var bindFailed = false
    private var bindFailedAt = 0L
    private var appliedHandle = 0L
    private var waitingSince = 0L
    private var requestRetryAt = 0L
    private var requestFailed = false
    private var lastReleaseAt = 0L

    @Volatile private var cachedMobileClient: OkHttpClient? = null
    @Volatile private var cachedMobileNet: Network? = null
    @Volatile var state: BoostState = BoostState.OFF
        private set

    private var saverReceiver: BroadcastReceiver? = null
    private var powerReceiver: BroadcastReceiver? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var thermalListener: Any? = null

    private val dohDns = ConfigurableDohDns(
        providerProvider = {
            when (prefs.dohProvider.lowercase()) {
                "cloudflare" -> DohProvider.CLOUDFLARE
                "quad9" -> DohProvider.QUAD9
                else -> DohProvider.OFF
            }
        },
    )

    override val wifiHttpClient: OkHttpClient = HttpClientFactory.buildClient(dns = dohDns)

    val isHotNow: Boolean get() = synchronized(lock) { hot }

    override fun isMobileBoostActive(): Boolean =
        synchronized(lock) {
            prefs.enabled && cellNetwork != null && cellUsable && appliedHandle > 0L && !budget.isCapHit()
        }

    override fun mobileHttpClientOrNull(): OkHttpClient? {
        val net = synchronized(lock) {
            if (!prefs.enabled || !cellUsable || appliedHandle <= 0L || budget.isCapHit()) return null
            cellNetwork
        } ?: return null

        val existing = cachedMobileClient
        if (existing != null && cachedMobileNet === net) return existing

        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val resolved = net.getAllByName(hostname).toList()
                val publicOnly = resolved.filter { PublicAddressFilter.isPublic(it) }
                if (publicOnly.isEmpty()) throw IOException("No public mobile address for $hostname")
                return publicOnly
            }
        }
        return HttpClientFactory.buildClient(
            socketFactory = net.socketFactory,
            dns = dns,
        ).also {
            cachedMobileNet = net
            cachedMobileClient = it
        }
    }

    override fun openWifiSocket(host: String, port: Int, connectTimeoutMs: Int): Socket {
        val addrs = InetAddress.getAllByName(host).toList()
        return HttpClientFactory.connectWithSocketFactory(
            factory = javax.net.SocketFactory.getDefault(),
            addresses = addrs,
            port = port,
            connectTimeoutMs = connectTimeoutMs,
        )
    }

    override fun openMobileSocket(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        usage: RelayUse,
    ): Pair<Socket, SocketCancelRegistry.Ticket> {
        val ticket = registry.register() ?: throw IOException("Boost mobile line unavailable")
        val net = synchronized(lock) {
            if (cellUsable && appliedHandle == ticket.handle) cellNetwork else null
        } ?: run {
            ticket.close()
            throw IOException("Cellular network handle gone")
        }

        val addrs = try {
            net.getAllByName(host).filter { PublicAddressFilter.isPublic(it) }
        } catch (e: Exception) {
            registry.recordConnectFailure(ticket.handle, usage)
            ticket.close()
            throw IOException("Mobile DNS lookup failed", e)
        }
        if (addrs.isEmpty()) {
            ticket.close()
            throw IOException("No public address allowed on mobile data")
        }

        var lastErr: IOException? = null
        for (addr in addrs.take(2)) {
            val socket = try {
                net.socketFactory.createSocket()
            } catch (e: IOException) {
                registry.recordBindResult(ticket.handle, ok = false)
                registry.recordConnectFailure(ticket.handle, usage)
                ticket.close()
                throw e
            }
            registry.recordBindResult(ticket.handle, ok = true)
            ticket.attach(socket)
            try {
                socket.tcpNoDelay = true
                socket.connect(java.net.InetSocketAddress(addr, port), connectTimeoutMs)
                return socket to ticket
            } catch (e: IOException) {
                runCatching { socket.close() }
                registry.recordConnectFailure(ticket.handle, usage)
                lastErr = e
            }
        }
        ticket.close()
        throw lastErr ?: IOException("Mobile connect failed")
    }

    fun start() {
        synchronized(lock) {
            if (saverReceiver != null) return
            saverReceiver = registerReceiver(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
            powerReceiver = registerReceiver(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            batteryReceiver = registerReceiver(Intent.ACTION_BATTERY_CHANGED)
            screenReceiver = registerMultiReceiver(Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startThermal()
            registerDefaultNetworkWatcherLocked()
            evaluateLocked()
        }
    }

    fun updatePrefs(newPrefs: BoostPrefs) {
        synchronized(lock) {
            prefs = newPrefs
            budget.setLimit(newPrefs.limitBytes, newPrefs.period, newPrefs.monthStartDay)
            evaluateLocked()
        }
    }

    fun stopForCurrentTransfers() {
        synchronized(lock) {
            if (registry.isWanted()) userStopped = true
            evaluateLocked()
        }
    }

    fun resetBudget() {
        synchronized(lock) {
            budget.reset()
            evaluateLocked()
        }
    }

    fun poll() {
        executor.execute { evaluate() }
    }

    fun evaluate() {
        synchronized(lock) { evaluateLocked() }
    }

    fun shutdown() {
        synchronized(lock) {
            if (appliedHandle != 0L) setHandleLocked(0L)
            releaseCellularLocked(SystemClock.elapsedRealtime())
            defaultCallback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
            defaultCallback = null
            timer?.cancel(false)
            timer = null
            saverReceiver?.let { unregisterQuietly(it) }
            powerReceiver?.let { unregisterQuietly(it) }
            batteryReceiver?.let { unregisterQuietly(it) }
            screenReceiver?.let { unregisterQuietly(it) }
            saverReceiver = null
            powerReceiver = null
            batteryReceiver = null
            screenReceiver = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                thermalListener?.let { l ->
                    runCatching {
                        pm?.removeThermalStatusListener(l as PowerManager.OnThermalStatusChangedListener)
                    }
                }
            }
            thermalListener = null
        }
        executor.shutdown()
    }

    private fun evaluateLocked() {
        val now = SystemClock.elapsedRealtime()
        readAndroidLocked()
        if (defaultVpn) vpnSeenAt = now
        val vpnRecent = defaultVpn || (vpnSeenAt != 0L && now - vpnSeenAt < BoostPolicy.VPN_QUIET_MS)

        val rawWanted = registry.isWanted()
        if (rawWanted) {
            wantedFalseSince = 0L
        } else {
            if (lastWanted || wantedFalseSince == 0L) wantedFalseSince = now
            userStopped = false
        }
        lastWanted = rawWanted

        val holding = cellCallback != null || appliedHandle > 0L
        val heldWanted = rawWanted || (holding && wantedFalseSince != 0L && now - wantedFalseSince < BoostPolicy.IDLE_RELEASE_MS)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val outsideSchedule = prefs.scheduleEnabled &&
            !BoostPolicy.isWithinSchedule(hour, prefs.scheduleStartHour, prefs.scheduleEndHour)
        val lowBatt = prefs.autoPauseLowBattery && !charging && batteryLevelPct <= prefs.lowBatteryThresholdPct
        val screenOffIdle = prefs.autoPauseScreenOff && !screenInteractive && !rawWanted

        val inputs = BoostInputs(
            enabled = prefs.enabled,
            wifiOnly = prefs.wifiOnly,
            proxySet = prefs.proxySet,
            respectVpn = prefs.respectVpn,
            vpn = vpnRecent,
            roaming = roaming,
            dataSaver = dataSaver,
            batterySaver = batterySaver,
            hot = hot,
            chargingOnly = prefs.chargingOnly,
            charging = charging,
            lowBattery = lowBatt,
            screenOffIdle = screenOffIdle,
            outsideSchedule = outsideSchedule,
            capHit = budget.isCapHit(),
            userStopped = userStopped,
            engineUp = true,
            wanted = heldWanted,
            onWifi = defaultWifi && !defaultVpn,
        )

        val wantCellular = BoostPolicy.wantsCellular(inputs)
        var retryAt = 0L

        if (!wantCellular) {
            if (appliedHandle != 0L) setHandleLocked(0L)
            if (cellCallback != null) releaseCellularLocked(now)
            waitingSince = 0L
            requestFailed = false
        } else {
            if (cellCallback == null) {
                if (now < requestRetryAt) {
                    retryAt = requestRetryAt
                } else if (now - lastReleaseAt < BoostPolicy.RELEASE_FLOOR_MS) {
                    retryAt = lastReleaseAt + BoostPolicy.RELEASE_FLOOR_MS
                } else {
                    requestCellularLocked(now)
                }
            }
            if (cellCallback != null && !(cellNetwork != null && cellUsable)) {
                adoptCellularLocked()
            }
            val net = cellNetwork
            val handle = if (cellCallback != null && net != null && cellUsable && !bindFailed) {
                net.networkHandle
            } else {
                0L
            }
            if (handle != appliedHandle) setHandleLocked(handle)
            if (appliedHandle > 0L) {
                waitingSince = 0L
            } else if (waitingSince == 0L) {
                waitingSince = now
            }
        }

        if (registry.isBindFailed() && appliedHandle > 0L && !registry.isNetworkOn()) {
            bindFailed = true
            bindFailedAt = now
            appliedHandle = 0L
        }

        val unavailable = wantCellular && appliedHandle <= 0L &&
            (requestFailed || bindFailed || (waitingSince != 0L && now - waitingSince >= BoostPolicy.UNAVAILABLE_AFTER_MS))
        val next = BoostPolicy.state(inputs, appliedHandle > 0L, unavailable, registry.isMobileFailing())
        if (next != state) {
            val msg = "State $state -> $next (wifi=${inputs.onWifi} wanted=$rawWanted batt=$batteryLevelPct%)"
            Log.i(TAG, msg)
            BoostLogBuffer.add("CTRL", msg)
            state = next
            runCatching { onStateChanged(next) }
        }
        scheduleNextLocked(now, vpnRecent && !defaultVpn, holding, wantCellular, retryAt, waitingSince != 0L && wantCellular && appliedHandle <= 0L && !unavailable)
    }

    private fun setHandleLocked(handle: Long) {
        registry.setNetworkHandle(handle)
        appliedHandle = handle
        if (handle == 0L) {
            cachedMobileClient = null
            cachedMobileNet = null
        }
    }

    private fun requestCellularLocked(now: Long) {
        val manager = cm ?: run {
            requestFailed = true
            requestRetryAt = now + BoostPolicy.REQUEST_RETRY_MS
            return
        }
        val cb = CellCallback()
        try {
            manager.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb,
            )
            cellCallback = cb
            cellNetwork = null
            cellUsable = false
            bindFailed = false
            requestFailed = false
            waitingSince = now
            Log.i(TAG, "Requested cellular network for Boost")
        } catch (e: Exception) {
            Log.w(TAG, "Cellular request refused", e)
            requestFailed = true
            requestRetryAt = now + BoostPolicy.REQUEST_RETRY_MS
        }
    }

    private fun releaseCellularLocked(now: Long) {
        val cb = cellCallback ?: return
        runCatching { cm?.unregisterNetworkCallback(cb) }
        cellCallback = null
        cellNetwork = null
        cellUsable = false
        bindFailed = false
        cachedMobileClient = null
        cachedMobileNet = null
        lastReleaseAt = now
    }

    @Suppress("DEPRECATION")
    private fun usableMobile(network: Network, caps: NetworkCapabilities): Boolean {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        } else {
            val info = runCatching { cm?.getNetworkInfo(network) }.getOrNull()
            info != null && !info.isRoaming
        }
    }

    @Suppress("DEPRECATION")
    private fun adoptCellularLocked() {
        val manager = cm ?: return
        runCatching {
            val net = cellNetwork ?: manager.allNetworks.firstOrNull { n ->
                val c = manager.getNetworkCapabilities(n)
                c != null &&
                    c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } ?: return
            val caps = manager.getNetworkCapabilities(net) ?: return
            cellNetwork = net
            cellUsable = usableMobile(net, caps)
        }
    }

    private fun registerDefaultNetworkWatcherLocked() {
        val manager = cm ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                synchronized(lock) {
                    defaultVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    defaultWifi = !defaultVpn && (
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        )
                    evaluateLocked()
                }
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    val active = manager.activeNetwork
                    val caps = active?.let { manager.getNetworkCapabilities(it) }
                    defaultVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    defaultWifi = !defaultVpn && caps != null && (
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        )
                    evaluateLocked()
                }
            }
        }
        runCatching {
            manager.registerDefaultNetworkCallback(cb)
            defaultCallback = cb
            val active = manager.activeNetwork
            val caps = active?.let { manager.getNetworkCapabilities(it) }
            defaultVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            defaultWifi = !defaultVpn && caps != null && (
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                )
        }
    }

    private fun readAndroidLocked() {
        batterySaver = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        screenInteractive = runCatching { pm?.isInteractive != false }.getOrDefault(true)
        dataSaver = runCatching {
            cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        }.getOrDefault(false)
        roaming = runCatching { tm?.isNetworkRoaming == true }.getOrDefault(false)
        runCatching {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) batteryLevelPct = (level * 100) / scale
        }
    }

    private fun scheduleNextLocked(
        now: Long,
        vpnCounting: Boolean,
        holding: Boolean,
        want: Boolean,
        retryAt: Long,
        waiting: Boolean,
    ) {
        var at = Long.MAX_VALUE
        fun consider(t: Long) {
            if (t > now && t < at) at = t
        }
        if (vpnCounting) consider(vpnSeenAt + BoostPolicy.VPN_QUIET_MS)
        if (holding && !lastWanted && wantedFalseSince != 0L) consider(wantedFalseSince + BoostPolicy.IDLE_RELEASE_MS)
        if (want) consider(retryAt)
        if (waiting) consider(waitingSince + BoostPolicy.UNAVAILABLE_AFTER_MS)
        timer?.cancel(false)
        timer = null
        if (at == Long.MAX_VALUE || executor.isShutdown) return
        runCatching {
            timer = executor.schedule({ evaluate() }, at - now + 50L, TimeUnit.MILLISECONDS)
        }
    }

    private fun registerReceiver(action: String): BroadcastReceiver? = registerMultiReceiver(action)

    private fun registerMultiReceiver(vararg actions: String): BroadcastReceiver? {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                runCatching { executor.execute { evaluate() } }
            }
        }
        return runCatching {
            val filter = IntentFilter().apply { actions.forEach { addAction(it) } }
            appContext.registerReceiver(r, filter)
            r
        }.getOrNull()
    }

    private fun unregisterQuietly(r: BroadcastReceiver) {
        runCatching { appContext.unregisterReceiver(r) }
    }

    @SuppressLint("NewApi")
    private fun startThermal() {
        val manager = pm ?: return
        runCatching {
            val l = PowerManager.OnThermalStatusChangedListener { status ->
                synchronized(lock) { hot = BoostPolicy.isHot(hot, status) }
                evaluate()
            }
            manager.addThermalStatusListener(executor, l)
            thermalListener = l
            hot = BoostPolicy.isHot(false, manager.currentThermalStatus)
        }
    }

    private inner class CellCallback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(lock) {
                if (cellCallback !== this) return
                cellNetwork = network
                cellUsable = false
                bindFailed = false
                BoostLogBuffer.add("CELL", "Cellular network available")
                evaluateLocked()
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            synchronized(lock) {
                if (cellCallback !== this) return
                if (cellNetwork == null) cellNetwork = network
                if (cellNetwork != network) return
                cellUsable = usableMobile(network, caps)
                val now = SystemClock.elapsedRealtime()
                if (bindFailed && now - bindFailedAt >= BoostPolicy.BIND_RETRY_MS) bindFailed = false
                evaluateLocked()
            }
        }

        override fun onLost(network: Network) {
            synchronized(lock) {
                if (cellCallback !== this) return
                if (cellNetwork == network) {
                    cellNetwork = null
                    cellUsable = false
                    cachedMobileClient = null
                    cachedMobileNet = null
                    // Reconnect immediately on 5G/4G/LTE handoff.
                    requestRetryAt = 0L
                    BoostLogBuffer.add("CELL", "Cellular lost — auto-reconnecting")
                }
                evaluateLocked()
            }
        }
    }

    companion object {
        private const val TAG = "NuvioBoostCtrl"
    }
}
