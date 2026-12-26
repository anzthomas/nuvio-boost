package com.nuvioboost.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.companion.AddonRoutingBackup
import com.nuvioboost.core.companion.NuvioBackendConfig
import com.nuvioboost.core.companion.NuvioSession
import com.nuvioboost.core.policy.BoostPrefs
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class BoostStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nuvio_boost_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun loadBoostPrefs(): BoostPrefs {
        val raw = prefs.getString(KEY_BOOST_PREFS, null) ?: return BoostPrefs()
        return runCatching { sanitizePrefs(json.decodeFromString<BoostPrefs>(raw)) }.getOrElse { BoostPrefs() }
    }

    fun saveBoostPrefs(value: BoostPrefs) {
        prefs.edit().putString(KEY_BOOST_PREFS, json.encodeToString(sanitizePrefs(value))).apply()
    }

    fun loadUpstreamAddons(): List<UpstreamAddon> {
        val raw = prefs.getString(KEY_ADDONS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<UpstreamAddon>>(raw) }.getOrElse { emptyList() }
    }

    fun saveUpstreamAddons(list: List<UpstreamAddon>) {
        prefs.edit().putString(KEY_ADDONS, json.encodeToString(list)).apply()
    }

    fun loadBackendConfig(): NuvioBackendConfig {
        val raw = prefs.getString(KEY_BACKEND_CONFIG, null) ?: return NuvioBackendConfig()
        return runCatching { json.decodeFromString<NuvioBackendConfig>(raw) }.getOrElse { NuvioBackendConfig() }
    }

    fun saveBackendConfig(config: NuvioBackendConfig) {
        prefs.edit().putString(KEY_BACKEND_CONFIG, json.encodeToString(config)).apply()
    }

    fun loadNuvioSession(): NuvioSession? {
        val rawEnc = prefs.getString(KEY_NUVIO_SESSION_ENC, null)
        if (!rawEnc.isNullOrBlank()) {
            return runCatching {
                val plain = decryptSecret(rawEnc)
                json.decodeFromString<NuvioSession>(plain)
            }.getOrNull()
        }
        // Seamless migration from legacy plaintext session key -> encrypted key.
        val legacy = prefs.getString(KEY_NUVIO_SESSION, null) ?: return null
        val session = runCatching { json.decodeFromString<NuvioSession>(legacy) }.getOrNull()
        if (session != null) {
            saveNuvioSession(session)
            prefs.edit().remove(KEY_NUVIO_SESSION).apply()
        }
        return session
    }

    fun saveNuvioSession(session: NuvioSession?) {
        if (session == null) {
            prefs.edit()
                .remove(KEY_NUVIO_SESSION)
                .remove(KEY_NUVIO_SESSION_ENC)
                .apply()
        } else {
            val serialized = json.encodeToString(session)
            val encrypted = runCatching { encryptSecret(serialized) }.getOrNull()
            if (encrypted != null) {
                prefs.edit()
                    .putString(KEY_NUVIO_SESSION_ENC, encrypted)
                    .remove(KEY_NUVIO_SESSION)
                    .apply()
            } else {
                prefs.edit().putString(KEY_NUVIO_SESSION, serialized).apply()
            }
        }
    }

    fun loadRoutingBackup(): AddonRoutingBackup? {
        val raw = prefs.getString(KEY_ROUTING_BACKUP, null) ?: return null
        return runCatching { json.decodeFromString<AddonRoutingBackup>(raw) }.getOrNull()
    }

    fun saveRoutingBackup(backup: AddonRoutingBackup?) {
        if (backup == null) {
            prefs.edit().remove(KEY_ROUTING_BACKUP).apply()
        } else {
            prefs.edit().putString(KEY_ROUTING_BACKUP, json.encodeToString(backup)).apply()
        }
    }

    fun loadSourceUsage(): Map<String, SourceUsageEntry> {
        val raw = prefs.getString(KEY_SOURCE_USAGE, null) ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, SourceUsageEntry>>(raw) }.getOrElse { emptyMap() }
    }

    fun saveSourceUsage(map: Map<String, SourceUsageEntry>) {
        prefs.edit().putString(KEY_SOURCE_USAGE, json.encodeToString(map)).apply()
    }

    fun exportBackupJson(): String {
        val bundle = ConfigBackupBundle(
            prefs = loadBoostPrefs(),
            addons = loadUpstreamAddons(),
            backend = loadBackendConfig(),
        )
        return json.encodeToString(bundle)
    }

    fun importBackupJson(rawJson: String): ConfigBackupBundle {
        require(rawJson.length <= 200_000) { "Backup JSON too large" }
        val bundle = json.decodeFromString<ConfigBackupBundle>(rawJson)
        val safePrefs = sanitizePrefs(bundle.prefs)
        val safeBackend = if (bundle.backend.apiBaseUrl.startsWith("https://", ignoreCase = true)) {
            bundle.backend
        } else {
            NuvioBackendConfig()
        }
        val safeAddons = bundle.addons
            .filter {
                it.manifestUrl.startsWith("https://", ignoreCase = true) ||
                    it.manifestUrl.startsWith("http://", ignoreCase = true)
            }
            .take(100)
        val sanitized = ConfigBackupBundle(prefs = safePrefs, addons = safeAddons, backend = safeBackend)
        saveBoostPrefs(safePrefs)
        saveUpstreamAddons(safeAddons)
        saveBackendConfig(safeBackend)
        return sanitized
    }

    private fun sanitizePrefs(p: BoostPrefs): BoostPrefs = p.copy(
        limitMb = p.limitMb.coerceIn(0, 1_000_000),
        monthStartDay = p.monthStartDay.coerceIn(1, 31),
        httpParts = p.httpParts.coerceIn(2, 16),
        torrentMobileSlots = p.torrentMobileSlots.coerceIn(1, 8),
        torrentSessionMaxMobilePeers = p.torrentSessionMaxMobilePeers.coerceIn(1, 64),
        proxyPort = if (p.proxyPort in 1024..65535) p.proxyPort else 8765,
        maxTorrentCacheGb = p.maxTorrentCacheGb.coerceIn(0, 100),
        mobileSplitRatio = when {
            p.mobileSplitRatio <= 33 -> 25
            p.mobileSplitRatio >= 67 -> 75
            else -> 50
        },
        lowBatteryThresholdPct = p.lowBatteryThresholdPct.coerceIn(5, 50),
        scheduleStartHour = p.scheduleStartHour.mod(24),
        scheduleEndHour = p.scheduleEndHour.mod(24),
        dohProvider = if (p.dohProvider in setOf("off", "cloudflare", "quad9")) p.dohProvider else "off",
        updateChannel = if (p.updateChannel in setOf("stable", "beta")) p.updateChannel else "stable",
    )

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encryptSecret(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ct.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptSecret(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ct = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    @kotlinx.serialization.Serializable
    data class SourceUsageEntry(
        val wifiBytes: Long = 0L,
        val mobileBytes: Long = 0L,
    )

    @kotlinx.serialization.Serializable
    data class ConfigBackupBundle(
        val prefs: BoostPrefs = BoostPrefs(),
        val addons: List<UpstreamAddon> = emptyList(),
        val backend: NuvioBackendConfig = NuvioBackendConfig(),
    )

    fun getOrCreateProxyToken(): String {
        val existing = prefs.getString(KEY_PROXY_TOKEN, null)
        if (!existing.isNullOrBlank() && existing.length >= 16) return existing
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        val fresh = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_PROXY_TOKEN, fresh).apply()
        return fresh
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "nuvio_boost_session_aes256"
        private const val KEY_BOOST_PREFS = "boost_prefs_v1"
        private const val KEY_ADDONS = "upstream_addons_v1"
        private const val KEY_BACKEND_CONFIG = "nuvio_backend_config_v1"
        private const val KEY_NUVIO_SESSION = "nuvio_session_v1"
        private const val KEY_NUVIO_SESSION_ENC = "nuvio_session_enc_v1"
        private const val KEY_ROUTING_BACKUP = "nuvio_routing_backup_v1"
        private const val KEY_SOURCE_USAGE = "source_usage_v1"
        private const val KEY_PROXY_TOKEN = "proxy_session_token_v1"
    }
}
