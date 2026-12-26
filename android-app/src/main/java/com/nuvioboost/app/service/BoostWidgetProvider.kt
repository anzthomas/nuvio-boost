package com.nuvioboost.app.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.nuvioboost.app.R
import com.nuvioboost.app.data.BoostStore
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostState

/**
 * Compact 1x1 / 2x1 home screen widget displaying live Boost status & speed with one-tap toggle.
 */
class BoostWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, buildViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_TOGGLE) {
            val store = BoostStore(context)
            val status = BoostForegroundService.status.value
            val currentEnabled = if (status.serviceRunning) status.prefs.enabled else store.loadBoostPrefs().enabled
            val nextEnabled = !currentEnabled
            val nextPrefs = (if (status.serviceRunning) status.prefs else store.loadBoostPrefs())
                .copy(enabled = nextEnabled)
            store.saveBoostPrefs(nextPrefs)

            if (nextEnabled) {
                val svc = BoostForegroundService.instance
                if (svc != null) svc.updatePrefs(nextPrefs) else BoostForegroundService.ensureStarted(context)
            } else {
                val svc = BoostForegroundService.instance
                if (svc != null) {
                    svc.updatePrefs(nextPrefs)
                    runCatching {
                        context.startService(
                            Intent(context, BoostForegroundService::class.java)
                                .setAction(BoostForegroundService.ACTION_STOP_SERVICE),
                        )
                    }
                }
            }
            updateAll(context)
            BoostTileService.requestUpdate(context)
        }
    }

    companion object {
        const val ACTION_WIDGET_TOGGLE = "com.nuvioboost.WIDGET_TOGGLE"

        fun updateAll(context: Context) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(ComponentName(context, BoostWidgetProvider::class.java))
                if (ids.isEmpty()) return
                val views = buildViews(context)
                ids.forEach { mgr.updateAppWidget(it, views) }
            }
        }

        private fun buildViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_boost)
            val status = BoostForegroundService.status.value
            val enabled = if (status.serviceRunning) status.prefs.enabled else BoostStore(context).loadBoostPrefs().enabled
            val state = status.boostState
            val totalBps = status.wifiBps + status.mobileBps

            val iconRes = when {
                !enabled -> R.drawable.ic_stat_boost_off
                status.serviceRunning && state == BoostState.BOOSTING -> R.drawable.ic_stat_boost_connected
                else -> R.drawable.ic_stat_boost_connecting
            }
            val color = when {
                !enabled -> 0xFF94A3B8.toInt()
                status.serviceRunning && state == BoostState.BOOSTING -> 0xFF34D399.toInt()
                else -> 0xFFF59E0B.toInt()
            }
            val subtitle = when {
                !enabled -> "Off"
                totalBps > 0L -> BoostPolicy.formatSpeed(totalBps)
                status.serviceRunning -> state.label
                else -> "Connecting…"
            }

            views.setImageViewResource(R.id.widget_icon, iconRes)
            views.setInt(R.id.widget_icon, "setColorFilter", color)
            views.setTextViewText(R.id.widget_title, "Nuvio Boost")
            views.setTextViewText(R.id.widget_subtitle, subtitle)
            views.setTextColor(R.id.widget_subtitle, color)

            val toggleIntent = Intent(context, BoostWidgetProvider::class.java).setAction(ACTION_WIDGET_TOGGLE)
            val pi = PendingIntent.getBroadcast(
                context,
                42,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            return views
        }
    }
}
