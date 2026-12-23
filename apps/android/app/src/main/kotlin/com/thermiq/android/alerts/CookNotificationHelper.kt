package com.thermiq.android.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.thermiq.android.MainActivity
import com.thermiq.android.R
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.celsiusToDisplayValue
import java.util.Locale

object CookNotificationHelper {
    const val CHANNEL_ALERTS_ID = "thermiq_cook_alerts"
    const val CHANNEL_MONITOR_ID = "thermiq_cook_monitor"
    const val MONITOR_NOTIFICATION_ID = 4100

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS_ID,
            "Cook alerts",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Heads-up, target reached, and probe offline alerts during active cooks"
            enableVibration(true)
        }

        val monitorChannel = NotificationChannel(
            CHANNEL_MONITOR_ID,
            "Active cook monitoring",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows background push-alert connection status while food is on heat"
            setShowBadge(false)
        }

        manager.createNotificationChannel(alertChannel)
        manager.createNotificationChannel(monitorChannel)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun postCookAlert(context: Context, event: CookAlertEvent) {
        ensureChannels(context)
        if (!hasNotificationPermission(context)) return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            context,
            event.id.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_stat_thermiq)
            .setContentTitle("ThermIQ · ${event.title}")
            .setContentText(event.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(event.body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(contentPending)
            .build()

        val id = 5000 + (event.id.hashCode() and 0x0FFFFFFF) % 10000
        NotificationManagerCompat.from(context).notify(id, notification)
    }

    fun buildMonitorNotification(
        context: Context,
        status: SseStatusPayload?,
        unit: TemperatureUnit,
        connecting: Boolean = false,
    ): Notification {
        ensureChannels(context)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            context,
            MONITOR_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val muteIntent = Intent(context, CookAlertService::class.java).apply {
            action = CookAlertService.ACTION_MUTE_ALERTS
        }
        val mutePending = PendingIntent.getService(
            context,
            MONITOR_NOTIFICATION_ID + 1,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val restAllIntent = Intent(context, CookAlertService::class.java).apply {
            action = CookAlertService.ACTION_REST_ALL
        }
        val restAllPending = PendingIntent.getService(
            context,
            MONITOR_NOTIFICATION_ID + 2,
            restAllIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val probeLines = status?.active_probes?.map { probe ->
            val core = probe.core_temp_c?.let {
                String.format(Locale.US, "%.1f%s", celsiusToDisplayValue(it, unit), unit.symbol)
            } ?: "—"
            val etaPart = when {
                probe.reached -> "Ready!"
                probe.phase == "resting" -> "Resting"
                probe.eta_seconds != null && probe.eta_seconds > 0 -> {
                    val m = (probe.eta_seconds + 59) / 60
                    if (m < 60) "~${m}m left" else "~${m / 60}h ${m % 60}m"
                }
                else -> "On heat"
            }
            val targetPart = probe.target_temp_c?.let {
                " / " + String.format(Locale.US, "%.0f%s", celsiusToDisplayValue(it, unit), unit.symbol)
            }.orEmpty()
            "${probe.name}: $core$targetPart · $etaPart"
        }.orEmpty()

        val summaryText = when {
            connecting -> "Connecting to ThermIQ alert stream…"
            probeLines.isEmpty() -> "Listening for cook alerts"
            else -> probeLines.joinToString(" · ")
        }
        val avgProgress = status?.active_probes?.mapNotNull { it.progress_pct }?.takeIf { it.isNotEmpty() }?.average()?.toInt()
        val hasOnHeat = status?.active_probes?.any { it.phase == "on_heat" } == true

        val simPrefix = if (status?.simulated == true) "SIM · " else ""
        val builder = NotificationCompat.Builder(context, CHANNEL_MONITOR_ID)
            .setSmallIcon(R.drawable.ic_stat_thermiq)
            .setContentTitle("${simPrefix}ThermIQ monitoring active cook")
            .setContentText(summaryText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (probeLines.isNotEmpty()) probeLines.joinToString("\n") else summaryText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "Mute alerts", mutePending)

        if (avgProgress != null) {
            builder.setProgress(100, avgProgress.coerceIn(0, 100), false)
        }
        if (hasOnHeat) {
            builder.addAction(0, "Rest all", restAllPending)
        }
        return builder.build()
    }
}
