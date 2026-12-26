package com.nuvioboost.app.data

import android.content.Context
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.companion.AddonRoutingBackup
import com.nuvioboost.core.companion.NuvioBackendConfig
import com.nuvioboost.core.companion.NuvioSession
import com.nuvioboost.core.policy.BoostPrefs
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class BoostStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nuvio_boost_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun loadBoostPrefs(): BoostPrefs {
        val raw = prefs.getString(KEY_BOOST_PREFS, null) ?: return BoostPrefs()
        return runCatching { json.decodeFromString<BoostPrefs>(raw) }.getOrElse { BoostPrefs() }
    }

    fun saveBoostPrefs(value: BoostPrefs) {
        prefs.edit().putString(KEY_BOOST_PREFS, json.encodeToString(value)).apply()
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
        val raw = prefs.getString(KEY_NUVIO_SESSION, null) ?: return null
        return runCatching { json.decodeFromString<NuvioSession>(raw) }.getOrNull()
    }

    fun saveNuvioSession(session: NuvioSession?) {
        if (session == null) {
            prefs.edit().remove(KEY_NUVIO_SESSION).apply()
        } else {
            prefs.edit().putString(KEY_NUVIO_SESSION, json.encodeToString(session)).apply()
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
        val bundle = json.decodeFromString<ConfigBackupBundle>(rawJson)
        saveBoostPrefs(bundle.prefs)
        saveUpstreamAddons(bundle.addons)
        saveBackendConfig(bundle.backend)
        return bundle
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

    companion object {
        private const val KEY_BOOST_PREFS = "boost_prefs_v1"
        private const val KEY_ADDONS = "upstream_addons_v1"
        private const val KEY_BACKEND_CONFIG = "nuvio_backend_config_v1"
        private const val KEY_NUVIO_SESSION = "nuvio_session_v1"
        private const val KEY_ROUTING_BACKUP = "nuvio_routing_backup_v1"
        private const val KEY_SOURCE_USAGE = "source_usage_v1"
    }
}
