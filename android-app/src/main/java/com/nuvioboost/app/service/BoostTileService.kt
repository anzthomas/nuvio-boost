package com.nuvioboost.app.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.nuvioboost.app.R
import com.nuvioboost.app.data.BoostStore
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostState

/**
 * Quick Settings tile to toggle Nuvio Boost Mode straight from the Android notification shade.
 *
 * - Dynamic icon for Off / Connecting / Connected.
 * - Tapping OFF cleanly stops the foreground service (restoring Nuvio addons first) and never
 *   calls `ensureStarted()`.
 * - Transition guard prevents async `requestUpdate()` callbacks from flickering back to ACTIVE.
 */
class BoostTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val store = BoostStore(this)
        val status = BoostForegroundService.status.value
        val currentEnabled = if (status.serviceRunning) {
            status.prefs.enabled
        } else {
            store.loadBoostPrefs().enabled
        }
        val nextEnabled = !currentEnabled

        triggerHapticFeedback()

        // Guard against stale async status snapshots flipping the tile back mid-transition.
        pendingTargetEnabled = nextEnabled
        pendingTargetUntilMs = SystemClock.elapsedRealtime() + 2_500L

        val nextPrefs = (if (status.serviceRunning) status.prefs else store.loadBoostPrefs())
            .copy(enabled = nextEnabled)
        store.saveBoostPrefs(nextPrefs)

        if (nextEnabled) {
            val svc = BoostForegroundService.instance
            if (svc != null) {
                svc.updatePrefs(nextPrefs)
            } else {
                BoostForegroundService.ensureStarted(this)
            }
            refreshTile(enabledOverride = true, forceConnecting = true)
            Toast.makeText(this, "Nuvio Boost starting…", Toast.LENGTH_SHORT).show()
        } else {
            val svc = BoostForegroundService.instance
            if (svc != null) {
                svc.updatePrefs(nextPrefs)
                // Cleanly stop the service so the ongoing notification disappears.
                val stopIntent = Intent(this, BoostForegroundService::class.java)
                    .setAction(BoostForegroundService.ACTION_STOP_SERVICE)
                runCatching { startService(stopIntent) }
            }
            refreshTile(enabledOverride = false, forceConnecting = false)
            Toast.makeText(this, "Nuvio Boost stopped", Toast.LENGTH_SHORT).show()
        }
        BoostWidgetProvider.updateAll(this)
    }

    private fun refreshTile(enabledOverride: Boolean? = null, forceConnecting: Boolean = false) {
        val tile = qsTile ?: return
        val status = BoostForegroundService.status.value
        val now = SystemClock.elapsedRealtime()
        val guardActive = now < pendingTargetUntilMs && pendingTargetEnabled != null

        val enabled = enabledOverride
            ?: if (guardActive) pendingTargetEnabled!!
            else if (status.serviceRunning) status.prefs.enabled
            else BoostStore(this).loadBoostPrefs().enabled

        val state = status.boostState
        val isConnecting = forceConnecting || (enabled && (
            !status.serviceRunning ||
                state == BoostState.WAITING ||
                state == BoostState.UNAVAILABLE ||
                state == BoostState.IDLE
            ))
        val isConnected = enabled && status.serviceRunning && state == BoostState.BOOSTING

        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Nuvio Boost"

        val iconRes = when {
            !enabled -> R.drawable.ic_stat_boost_off
            isConnected -> R.drawable.ic_stat_boost_connected
            isConnecting -> R.drawable.ic_stat_boost_connecting
            else -> R.drawable.ic_stat_boost_off
        }
        tile.icon = Icon.createWithResource(this, iconRes)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val totalBps = status.wifiBps + status.mobileBps
            tile.subtitle = when {
                !enabled -> "Off"
                isConnected && totalBps > 0L -> BoostPolicy.formatSpeed(totalBps)
                isConnected -> "Connected"
                !status.serviceRunning -> "Connecting…"
                state == BoostState.WAITING -> "Connecting…"
                state == BoostState.IDLE -> "Ready"
                else -> state.label
            }
        }
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun triggerHapticFeedback() {
        runCatching {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(25L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vib.vibrate(25L)
            }
        }
    }

    companion object {
        @Volatile private var pendingTargetEnabled: Boolean? = null
        @Volatile private var pendingTargetUntilMs: Long = 0L

        fun clearTransitionGuard() {
            pendingTargetEnabled = null
            pendingTargetUntilMs = 0L
        }

        fun requestUpdate(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching {
                    requestListeningState(context, ComponentName(context, BoostTileService::class.java))
                }
            }
        }
    }
}
