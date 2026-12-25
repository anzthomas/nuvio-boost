package com.nuvioboost.app.data

import android.content.Context
import com.nuvioboost.core.addon.UpstreamAddon
import com.nuvioboost.core.policy.BoostPrefs
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class BoostStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nuvio_boost_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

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

    companion object {
        private const val KEY_BOOST_PREFS = "boost_prefs_v1"
        private const val KEY_ADDONS = "upstream_addons_v1"
    }
}
