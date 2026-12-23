package com.thermiq.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.thermiq.android.MainActivity
import com.thermiq.android.R
import com.thermiq.android.alerts.SseStatusPayload
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.celsiusToDisplayValue
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

class ThermIqCookWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val title = prefs.getString(KEY_TITLE, "ThermIQ") ?: "ThermIQ"
        val updated = prefs.getString(KEY_UPDATED, "Tap to open") ?: "Tap to open"
        val summary = prefs.getString(KEY_SUMMARY, "Waiting for probe readings…") ?: "Waiting for probe readings…"
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildViews(context, title, updated, summary))
        }
    }

    companion object {
        private const val PREFS_NAME = "thermiq_widget_state"
        private const val KEY_TITLE = "title"
        private const val KEY_UPDATED = "updated"
        private const val KEY_SUMMARY = "summary"
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")

        private fun buildViews(
            context: Context,
            title: String,
            updated: String,
            summary: String,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_thermiq_cook)
            views.setTextViewText(R.id.widget_title, title)
            views.setTextViewText(R.id.widget_updated, updated)
            views.setTextViewText(R.id.widget_summary, summary)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context,
                9100,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            return views
        }

        private fun push(context: Context, title: String, updated: String, summary: String) {
            val appCtx = context.applicationContext
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TITLE, title)
                .putString(KEY_UPDATED, updated)
                .putString(KEY_SUMMARY, summary)
                .apply()

            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = manager.getAppWidgetIds(ComponentName(appCtx, ThermIqCookWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildViews(appCtx, title, updated, summary)
            for (id in ids) {
                manager.updateAppWidget(id, views)
            }
        }

        fun updateFromSnapshot(
            context: Context,
            snapshot: TelemetrySnapshot,
            unit: TemperatureUnit,
        ) {
            val title = when {
                snapshot.isSimulated -> "ThermIQ · SIM"
                snapshot.isTravelRelay -> "ThermIQ · Travel"
                else -> "ThermIQ"
            }
            val updated = LocalTime.now().format(TIME_FMT)
            val lines = snapshot.probes.take(4).map { probe ->
                val core = snapshot.readings.firstOrNull {
                    it.probe_id == probe.id && it.sensor_type == "food_core"
                }
                val temp = if (core?.quality == "valid" && core.temperature_c != null) {
                    String.format(Locale.US, "%.1f%s", celsiusToDisplayValue(core.temperature_c, unit), unit.symbol)
                } else {
                    "—"
                }
                val tag = when {
                    probe.resting_started_at != null -> "Rest"
                    probe.prediction_started_at != null && probe.target_temp_c != null ->
                        String.format(Locale.US, "→ %.0f%s", celsiusToDisplayValue(probe.target_temp_c, unit), unit.symbol)
                    probe.prediction_started_at != null -> "On heat"
                    else -> ""
                }
                if (tag.isNotEmpty()) "${probe.name}: $temp ($tag)" else "${probe.name}: $temp"
            }
            val summary = if (lines.isEmpty()) "No probes connected" else lines.joinToString("\n")
            push(context, title, updated, summary)
        }

        fun updateFromSseStatus(
            context: Context,
            status: SseStatusPayload,
            unit: TemperatureUnit,
        ) {
            val title = if (status.simulated) "ThermIQ · SIM" else "ThermIQ"
            val updated = LocalTime.now().format(TIME_FMT)
            val lines = status.active_probes.take(4).map { probe ->
                val temp = probe.core_temp_c?.let {
                    String.format(Locale.US, "%.1f%s", celsiusToDisplayValue(it, unit), unit.symbol)
                } ?: "—"
                val eta = when {
                    probe.reached -> "Ready!"
                    probe.phase == "resting" -> "Resting"
                    probe.eta_seconds != null && probe.eta_seconds > 0 -> {
                        val m = (probe.eta_seconds + 59) / 60
                        if (m < 60) "~${m}m" else "~${m / 60}h${m % 60}m"
                    }
                    else -> "On heat"
                }
                "${probe.name}: $temp · $eta"
            }
            val summary = if (lines.isEmpty()) "No active cooks" else lines.joinToString("\n")
            push(context, title, updated, summary)
        }
    }
}
