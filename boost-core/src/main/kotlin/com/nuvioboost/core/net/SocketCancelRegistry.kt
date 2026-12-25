package com.nuvioboost.core.net

import com.nuvioboost.core.policy.MobileDataBudget
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Who owns a cellular connection. Only HTTP/HLS downloads count toward `mobileFailing`;
 * BitTorrent peers routinely refuse or time out even when mobile data is healthy.
 */
enum class RelayUse {
    DOWNLOADS,
    PEERS,
}

/**
 * Tracks every cellular socket handle & cancellation ticket under a single lock so clearing
 * the network handle (e.g., VPN came up, data cap hit, Boost disabled) immediately closes
 * every active and in-flight mobile socket before returning.
 */
class SocketCancelRegistry(
    private val budget: MobileDataBudget,
) {
    companion object {
        const val BIND_FAILS_MAX = 3
        const val FAILING_AFTER = 3
        const val FAILING_PAUSE_MS = 30_000L
    }

    class Ticket internal constructor(
        val id: Long,
        val handle: Long,
        private val registry: SocketCancelRegistry,
    ) : Closeable {
        private val cancelled = AtomicBoolean(false)
        private val resource = AtomicReference<Closeable?>(null)
        private val onCancelCallbacks = mutableListOf<() -> Unit>()

        fun isCancelled(): Boolean = cancelled.get()

        fun attach(closeable: Closeable) {
            resource.set(closeable)
            if (cancelled.get()) {
                runCatching { closeable.close() }
            }
        }

        fun onCancel(cb: () -> Unit) {
            val fireNow = synchronized(this) {
                if (cancelled.get()) {
                    true
                } else {
                    onCancelCallbacks.add(cb)
                    false
                }
            }
            if (fireNow) runCatching(cb)
        }

        internal fun cancelNow() {
            if (!cancelled.compareAndSet(false, true)) return
            runCatching { resource.get()?.close() }
            val callbacks = synchronized(this) {
                onCancelCallbacks.toList().also { onCancelCallbacks.clear() }
            }
            callbacks.forEach { runCatching(it) }
        }

        override fun close() {
            registry.unregister(id)
        }
    }

    private val lock = Any()
    private var currentHandle: Long = 0L
    private var nextId: Long = 0L
    private var bindFails: Int = 0
    private var bindFailed: Boolean = false
    private val live = ConcurrentHashMap<Long, Ticket>()

    private val connectFails = AtomicInteger(0)
    private val lastBindErrno = AtomicInteger(0)

    // Rolling throughput counters
    private val totalMobileBytes = AtomicLong(0L)
    private val totalWifiBytes = AtomicLong(0L)
    private val speedLock = Any()
    private var lastSpeedTimeNs = System.nanoTime()
    private var lastMobileSnapshot = 0L
    private var lastWifiSnapshot = 0L
    @Volatile var mobileBps: Long = 0L
        private set
    @Volatile var wifiBps: Long = 0L
        private set

    private val wantedCount = AtomicInteger(0)

    fun acquireWanted(): Closeable {
        wantedCount.incrementAndGet()
        val once = AtomicBoolean(false)
        return Closeable {
            if (once.compareAndSet(false, true)) {
                wantedCount.decrementAndGet()
            }
        }
    }

    fun isWanted(): Boolean = wantedCount.get() > 0

    fun setNetworkHandle(handle: Long) {
        val toCancel: List<Ticket>
        synchronized(lock) {
            val changed = currentHandle != handle
            toCancel = if (handle == 0L || changed) live.values.toList() else emptyList()
            currentHandle = handle
            bindFails = 0
            bindFailed = false
            if (handle == 0L || changed) {
                connectFails.set(0)
            }
        }
        toCancel.forEach { it.cancelNow() }
    }

    fun getNetworkHandle(): Long = synchronized(lock) { currentHandle }
    fun isNetworkOn(): Boolean = synchronized(lock) { currentHandle != 0L }
    fun isBindFailed(): Boolean = synchronized(lock) { bindFailed }
    fun lastBindErrno(): Int = lastBindErrno.get()
    fun liveConnections(): Int = live.size
    fun isMobileFailing(): Boolean = connectFails.get() >= FAILING_AFTER

    fun register(allowWhenCapHit: Boolean = false): Ticket? {
        if (!allowWhenCapHit && budget.isCapHit()) return null
        synchronized(lock) {
            if (currentHandle == 0L) return null
            val id = ++nextId
            val ticket = Ticket(id, currentHandle, this)
            live[id] = ticket
            return ticket
        }
    }

    private fun unregister(id: Long) {
        live.remove(id)
    }

    fun recordBindResult(handle: Long, ok: Boolean, errno: Int = 0) {
        val toCancel: List<Ticket>
        synchronized(lock) {
            if (currentHandle != handle) return
            if (ok) {
                bindFails = 0
                return
            }
            lastBindErrno.set(errno)
            bindFails += 1
            if (bindFails >= BIND_FAILS_MAX) {
                toCancel = live.values.toList()
                currentHandle = 0L
                bindFailed = true
            } else {
                toCancel = emptyList()
            }
        }
        toCancel.forEach { it.cancelNow() }
    }

    fun recordConnectFailure(handle: Long, usage: RelayUse) {
        if (usage != RelayUse.DOWNLOADS) return
        synchronized(lock) {
            if (currentHandle != handle) return
            connectFails.incrementAndGet()
        }
    }

    fun recordMobileBytes(bytes: Long, countsAsDownstreamProof: Boolean) {
        if (bytes <= 0L) return
        totalMobileBytes.addAndGet(bytes)
        if (countsAsDownstreamProof) {
            connectFails.set(0)
        }
        refreshSpeeds()
    }

    fun recordWifiBytes(bytes: Long) {
        if (bytes <= 0L) return
        totalWifiBytes.addAndGet(bytes)
        refreshSpeeds()
    }

    fun totalMobileBytes(): Long = totalMobileBytes.get()
    fun totalWifiBytes(): Long = totalWifiBytes.get()

    fun refreshSpeeds() {
        synchronized(speedLock) {
            val now = System.nanoTime()
            val dtSec = (now - lastSpeedTimeNs) / 1_000_000_000.0
            if (dtSec >= 0.85) {
                val m = totalMobileBytes.get()
                val w = totalWifiBytes.get()
                mobileBps = ((m - lastMobileSnapshot) / dtSec).toLong().coerceAtLeast(0L)
                wifiBps = ((w - lastWifiSnapshot) / dtSec).toLong().coerceAtLeast(0L)
                lastMobileSnapshot = m
                lastWifiSnapshot = w
                lastSpeedTimeNs = now
            }
        }
    }

    fun cancelAll() {
        val all = live.values.toList()
        all.forEach { it.cancelNow() }
    }
}
