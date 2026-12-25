package com.nuvioboost.core.policy

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.YearMonth
import java.util.TreeMap

/**
 * Durable lease-based mobile data budget ported from Maglev's `boost.rs` (GPL-3.0).
 *
 * Guarantees:
 * - A lease (`LEASE_BYTES`) is atomically persisted (`tmp` + `fsync` + `rename`) BEFORE any socket
 *   may spend it, so a process kill cannot overshoot the cap.
 * - Counts payload bytes + 3% packet-header overhead estimate.
 * - Tracks recent period keys (`others`) so clock rollback cannot hand out free quota.
 * - Tracks `epoch` so grants acquired before a reset or rollover cannot refund into the new period.
 */
class MobileDataBudget(
    private val stateDir: File,
    private val clock: () -> LocalDate = { LocalDate.now() },
) {
    companion object {
        const val LEASE_BYTES: Long = 16L * 1024L * 1024L
        const val OVERHEAD_PCT: Long = 3L
        private const val COUNT_FILE = "boost.json"
        private const val KEEP_PAST = 14
        private const val KEEP_FUTURE_DAYS = 3L
        private const val KEEP_FUTURE_MONTHS = 1L

        fun withOverhead(bytes: Long): Long {
            val safe = bytes.coerceAtLeast(0L)
            return safe + (safe * OVERHEAD_PCT + 99L) / 100L
        }

        fun periodKey(period: BoostPeriod, monthStartDay: Int, date: LocalDate): String = when (period) {
            BoostPeriod.DAY -> "%04d-%02d-%02d".format(date.year, date.monthValue, date.dayOfMonth)
            BoostPeriod.MONTH -> {
                val start = monthStartDay.coerceIn(1, 31)
                val first = minOf(start, YearMonth.of(date.year, date.monthValue).lengthOfMonth())
                if (date.dayOfMonth >= first) {
                    "%04d-%02d".format(date.year, date.monthValue)
                } else {
                    val prev = YearMonth.of(date.year, date.monthValue).minusMonths(1)
                    "%04d-%02d".format(prev.year, prev.monthValue)
                }
            }
        }
    }

    @Serializable
    private data class SavedBudget(
        val period: String,
        val used: Long,
        val others: Map<String, Long> = emptyMap(),
    )

    data class Grant(val bytes: Long, val epoch: Long)

    data class BudgetSnapshot(
        val periodKey: String,
        val period: BoostPeriod,
        val usedBytes: Long,
        val limitBytes: Long,
        val capHit: Boolean,
        val diskBroken: Boolean,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    private var limitBytes: Long = 1_000_000_000L
    private var period: BoostPeriod = BoostPeriod.DAY
    private var monthStartDay: Int = 1
    private var key: String = ""
    private val others = TreeMap<String, Long>()
    private var saved: Long = 0L
    private var lease: Long = 0L
    private var used: Long = 0L
    private var broken: Boolean = false
    private var epoch: Long = 0L

    init {
        synchronized(lock) {
            stateDir.mkdirs()
            loadLocked()
        }
    }

    fun setLimit(limitBytes: Long, period: BoostPeriod, monthStartDay: Int) = synchronized(lock) {
        rollLocked(keepCountOnKeyChange = false)
        this.limitBytes = if (limitBytes <= 0L) Long.MAX_VALUE else limitBytes
        this.period = period
        this.monthStartDay = monthStartDay.coerceIn(1, 31)
        rollLocked(keepCountOnKeyChange = true)
        val spent = (saved - lease).coerceAtLeast(0L)
        val remaining = if (this.limitBytes == Long.MAX_VALUE) Long.MAX_VALUE else (this.limitBytes - spent).coerceAtLeast(0L)
        lease = minOf(lease, remaining)
    }

    fun reset() = synchronized(lock) {
        rollLocked(keepCountOnKeyChange = false)
        saved = 0L
        lease = 0L
        used = 0L
        epoch += 1L
        writeLocked(0L)
    }

    fun isCapHit(): Boolean = synchronized(lock) {
        rollLocked(keepCountOnKeyChange = false)
        isCapHitLocked()
    }

    fun snapshot(): BudgetSnapshot = synchronized(lock) {
        rollLocked(keepCountOnKeyChange = false)
        BudgetSnapshot(
            periodKey = key,
            period = period,
            usedBytes = used,
            limitBytes = if (limitBytes == Long.MAX_VALUE) 0L else limitBytes,
            capHit = isCapHitLocked(),
            diskBroken = broken,
        )
    }

    /**
     * Reserve up to [wantPayloadBytes] before reading from a cellular socket.
     * Returns a [Grant] whose [Grant.bytes] is 0 when the limit is exhausted.
     */
    fun take(wantPayloadBytes: Long): Grant = synchronized(lock) {
        val want = wantPayloadBytes.coerceAtLeast(0L)
        if (want == 0L) return Grant(0L, epoch)
        rollLocked(keepCountOnKeyChange = false)
        reserveLocked()
        if (lease <= 0L) return Grant(0L, epoch)
        val cost = minOf(withOverhead(want), lease)
        lease -= cost
        used += cost
        val allowed = (cost * 100L / (100L + OVERHEAD_PCT)).coerceIn(1L, want)
        Grant(allowed, epoch)
    }

    /**
     * Return unused bytes from an earlier [Grant] after the socket read completes or fails.
     */
    fun giveBack(grant: Grant, actualMovedBytes: Long) = synchronized(lock) {
        val moved = actualMovedBytes.coerceAtLeast(0L)
        if (moved >= grant.bytes) return
        if (epoch != grant.epoch) return
        val back = (withOverhead(grant.bytes) - withOverhead(moved)).coerceAtMost(used)
        used -= back
        val diskHeadroom = (saved - minOf(used, saved)).coerceAtLeast(0L)
        val limitHeadroom = if (limitBytes == Long.MAX_VALUE) Long.MAX_VALUE else (limitBytes - used).coerceAtLeast(0L)
        lease = minOf(lease + back, diskHeadroom, limitHeadroom)
    }

    private fun isCapHitLocked(): Boolean =
        broken || (limitBytes != Long.MAX_VALUE && saved >= limitBytes && lease <= 0L)

    private fun reserveLocked() {
        if (lease > 0L) return
        if (limitBytes != Long.MAX_VALUE && saved >= limitBytes) return
        val room = if (limitBytes == Long.MAX_VALUE) LEASE_BYTES else (limitBytes - saved).coerceAtLeast(0L)
        val grant = minOf(room, LEASE_BYTES)
        if (grant <= 0L) return
        if (writeLocked(saved + grant)) {
            saved += grant
            lease = grant
        }
    }

    private fun rollLocked(keepCountOnKeyChange: Boolean) {
        val nextKey = periodKey(period, monthStartDay, clock())
        if (nextKey == key) return
        if (key.isEmpty() || nextKey.length != key.length) {
            others.clear()
            key = nextKey
        } else {
            val oldKey = key
            key = nextKey
            others[oldKey] = saved
            val known = others.remove(nextKey) ?: 0L
            saved = if (keepCountOnKeyChange) maxOf(saved, known) else known
            lease = 0L
            used = saved
            epoch += 1L
            pruneLocked()
        }
        writeLocked(saved)
    }

    private fun pruneLocked() {
        val nowOrd = keyOrdinal(key) ?: run {
            others.clear()
            return
        }
        val slack = if (key.length == 7) KEEP_FUTURE_MONTHS else KEEP_FUTURE_DAYS
        val toDrop = others.keys.filter { k ->
            k.length != key.length || (keyOrdinal(k)?.let { it > nowOrd + slack } ?: true)
        }
        toDrop.forEach { others.remove(it) }
        val past = others.keys.filter { it < key }
        val excess = past.size - KEEP_PAST
        if (excess > 0) {
            past.take(excess).forEach { others.remove(it) }
        }
    }

    private fun keyOrdinal(k: String): Long? = runCatching {
        val parts = k.split('-')
        val y = parts[0].toInt()
        val m = parts[1].toInt()
        if (parts.size == 2) {
            y.toLong() * 12L + m.toLong()
        } else if (parts.size == 3) {
            LocalDate.of(y, m, parts[2].toInt()).toEpochDay()
        } else {
            null
        }
    }.getOrNull()

    private fun loadLocked() {
        key = periodKey(period, monthStartDay, clock())
        saved = 0L
        lease = 0L
        others.clear()
        val file = File(stateDir, COUNT_FILE)
        val disk = if (file.isFile) {
            runCatching { json.decodeFromString<SavedBudget>(file.readText()) }.getOrNull()
        } else {
            null
        }
        if (disk != null) {
            if (disk.period.length != key.length) {
                saved = disk.used
            } else {
                val merged = TreeMap(disk.others)
                merged[disk.period] = maxOf(merged[disk.period] ?: 0L, disk.used)
                saved = merged.remove(key) ?: 0L
                others.putAll(merged)
                pruneLocked()
            }
        }
        used = saved
        broken = false
    }

    private fun writeLocked(newSaved: Long): Boolean {
        return try {
            stateDir.mkdirs()
            val tmp = File(stateDir, "$COUNT_FILE.tmp")
            val target = File(stateDir, COUNT_FILE)
            val body = json.encodeToString(SavedBudget(key, newSaved, others.toMap()))
            FileOutputStream(tmp).use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            broken = false
            true
        } catch (_: Exception) {
            broken = true
            false
        }
    }
}
