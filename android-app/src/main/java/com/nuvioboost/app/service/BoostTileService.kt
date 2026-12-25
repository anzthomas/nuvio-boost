package com.nuvioboost.app.service

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nuvioboost.app.data.BoostStore
import com.nuvioboost.core.policy.BoostPolicy

/**
 * Quick Settings tile to toggle Nuvio Boost Mode straight from the Android notification shade.
 */
class BoostTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val store = BoostStore(this)
        val currentPrefs = BoostForegroundService.instance?.let { BoostForegroundService.status.value.prefs }
            ?: store.loadBoostPrefs()
        val nextPrefs = currentPrefs.copy(enabled = !currentPrefs.enabled)

        val svc = BoostForegroundService.instance
        if (svc != null) {
            svc.updatePrefs(nextPrefs)
        } else {
            store.saveBoostPrefs(nextPrefs)
            BoostForegroundService.ensureStarted(this)
        }
        refreshTile(enabledOverride = nextPrefs.enabled)
    }

    private fun refreshTile(enabledOverride: Boolean? = null) {
        val tile = qsTile ?: return
        val status = BoostForegroundService.status.value
        val enabled = enabledOverride ?: if (status.serviceRunning) {
            status.prefs.enabled
        } else {
            BoostStore(this).loadBoostPrefs().enabled
        }

        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Nuvio Boost"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val totalBps = status.wifiBps + status.mobileBps
            tile.subtitle = when {
                !enabled -> "Off"
                status.serviceRunning && totalBps > 0L -> BoostPolicy.formatSpeed(totalBps)
                status.serviceRunning -> status.boostState.label
                else -> "Starting…"
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestUpdate(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching {
                    requestListeningState(context, ComponentName(context, BoostTileService::class.java))
                }
            }
        }
    }
}
