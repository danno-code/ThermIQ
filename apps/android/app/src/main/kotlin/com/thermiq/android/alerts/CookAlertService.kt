package com.thermiq.android.alerts

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.thermiq.android.data.SharedPreferencesEndpointStore
import com.thermiq.android.model.ProbePredictionPatch
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.network.DiscoveryResult
import com.thermiq.android.network.EndpointNormalizer
import com.thermiq.android.network.ServerDiscoveryClient
import com.thermiq.android.network.ThermIqApiClient
import com.thermiq.android.widget.ThermIqCookWidgetProvider
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Lightweight foreground service that maintains a single low-bandwidth Server-Sent Events (SSE)
 * connection to `/api/v1/alerts/stream` while an active cook is On heat. Stops automatically
 * when no probes remain On heat or when the user mutes alerts.
 */
class CookAlertService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var streamJob: Job? = null
    private var activeBaseUrl: String? = null
    private var activeUnit: TemperatureUnit = TemperatureUnit.F
    private var activeCall: okhttp3.Call? = null

    private val sseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val discoveryClient: ServerDiscoveryClient by lazy { ServerDiscoveryClient() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopStream()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUTE_ALERTS -> {
                val store = SharedPreferencesEndpointStore(applicationContext)
                val updated = store.load().copy(alertsEnabled = false)
                store.save(updated)
                stopStream()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REST_ALL -> {
                serviceScope.launch {
                    val store = SharedPreferencesEndpointStore(applicationContext)
                    val cfg = store.load()
                    val internal = EndpointNormalizer.parseInternalHosts(cfg.internalHostsText)
                    val discovered = discoveryClient.discover(internal, cfg.externalUrl)
                    if (discovered is DiscoveryResult.Connected && !discovered.server.readOnly) {
                        val api = ThermIqApiClient()
                        try {
                            val snap = api.fetchTelemetry(discovered.server.baseUrl)
                            snap.probes
                                .filter { it.prediction_started_at != null && it.resting_started_at == null }
                                .forEach { probe ->
                                    api.updateProbePrediction(
                                        discovered.server,
                                        probe.id,
                                        ProbePredictionPatch(restNow = true),
                                    )
                                }
                        } catch (_: Exception) {
                            // Best-effort quick action
                        }
                    }
                }
                return START_STICKY
            }
        }

        val store = SharedPreferencesEndpointStore(applicationContext)
        val config = store.load()
        if (!config.alertsEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }

        val requestedUrl = intent?.getStringExtra(EXTRA_BASE_URL)?.takeIf { it.isNotBlank() }
        val unitName = intent?.getStringExtra(EXTRA_UNIT)
        val unit = if (unitName == TemperatureUnit.C.name) TemperatureUnit.C else config.unit

        startForegroundSafely(
            CookNotificationHelper.buildMonitorNotification(
                context = applicationContext,
                status = null,
                unit = unit,
                connecting = true,
            ),
        )

        if (streamJob?.isActive == true && requestedUrl == activeBaseUrl && unit == activeUnit) {
            return START_STICKY
        }

        activeBaseUrl = requestedUrl
        activeUnit = unit
        restartStream(requestedUrl, unit)
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopStream()
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopStream()
        stopSelf()
    }

    override fun onDestroy() {
        stopStream()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundSafely(notification: android.app.Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            CookNotificationHelper.MONITOR_NOTIFICATION_ID,
            notification,
            fgsType,
        )
    }

    private fun stopStream() {
        activeCall?.cancel()
        activeCall = null
        streamJob?.cancel()
        streamJob = null
    }

    private fun restartStream(initialBaseUrl: String?, unit: TemperatureUnit) {
        stopStream()
        streamJob = serviceScope.launch {
            var currentUrl = initialBaseUrl
            var attempt = 0
            val backoffMs = longArrayOf(3_000L, 6_000L, 15_000L)

            while (isActive) {
                val store = SharedPreferencesEndpointStore(applicationContext)
                val config = store.load()
                if (!config.alertsEnabled) {
                    stopSelf()
                    return@launch
                }

                if (currentUrl.isNullOrBlank()) {
                    val internal = EndpointNormalizer.parseInternalHosts(config.internalHostsText)
                    currentUrl = when (val discovered = discoveryClient.discover(internal, config.externalUrl)) {
                        is DiscoveryResult.Connected -> discovered.server.baseUrl
                        is DiscoveryResult.Unreachable -> null
                    }
                    if (currentUrl == null) {
                        val wait = backoffMs[attempt.coerceAtMost(backoffMs.lastIndex)]
                        attempt += 1
                        delay(wait)
                        continue
                    }
                }

                val shouldStop = consumeSseOnce(currentUrl, unit)
                if (shouldStop) {
                    stopSelf()
                    return@launch
                }

                // Re-discover reachable internal:8080 -> external:8081 endpoint on next loop iteration.
                currentUrl = null
                val wait = backoffMs[attempt.coerceAtMost(backoffMs.lastIndex)]
                attempt += 1
                delay(wait)
            }
        }
    }

    /**
     * Reads SSE frames until closed or errored. Returns `true` if the server reports
     * `active_cook == false` so the service should stop itself.
     */
    private fun consumeSseOnce(baseUrl: String, unit: TemperatureUnit): Boolean {
        val request = Request.Builder()
            .url("$baseUrl/api/v1/alerts/stream?unit=${unit.name}")
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-store")
            .get()
            .build()

        val call = sseClient.newCall(request)
        activeCall = call
        var cookEnded = false
        val notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    return false
                }
                val source = response.body?.source() ?: return false
                val parser = SseLineParser { frame ->
                    val nowMs = System.currentTimeMillis()
                    when (frame.event) {
                        "status" -> {
                            val status = parseSseStatusJson(frame.data) ?: return@SseLineParser
                            if (!status.active_cook) {
                                cookEnded = true
                                call.cancel()
                                return@SseLineParser
                            }
                            notifManager.notify(
                                CookNotificationHelper.MONITOR_NOTIFICATION_ID,
                                CookNotificationHelper.buildMonitorNotification(
                                    context = applicationContext,
                                    status = status,
                                    unit = unit,
                                ),
                            )
                            ThermIqCookWidgetProvider.updateFromSseStatus(applicationContext, status, unit)
                            val fired = CookAlertCoordinator.handleSseStatus(status, nowMs, unit)
                            fired.forEach { CookNotificationHelper.postCookAlert(applicationContext, it) }
                        }
                        "alert" -> {
                            val payload = parseSseAlertJson(frame.data) ?: return@SseLineParser
                            val fired = CookAlertCoordinator.handleSseAlert(payload, nowMs)
                            if (fired != null) {
                                CookNotificationHelper.postCookAlert(applicationContext, fired)
                            }
                        }
                    }
                }

                while (serviceScope.isActive && !source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    parser.feed(line)
                    if (cookEnded) return true
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            if (cookEnded) return true
        } finally {
            if (activeCall === call) activeCall = null
        }
        return cookEnded
    }

    companion object {
        private const val EXTRA_BASE_URL = "extra_base_url"
        private const val EXTRA_UNIT = "extra_unit"
        const val ACTION_STOP = "com.thermiq.android.alerts.STOP"
        const val ACTION_MUTE_ALERTS = "com.thermiq.android.alerts.MUTE"
        const val ACTION_REST_ALL = "com.thermiq.android.alerts.REST_ALL"

        fun sync(
            context: Context,
            alertsEnabled: Boolean,
            hasActiveOnHeatCook: Boolean,
            baseUrl: String?,
            unit: TemperatureUnit,
        ) {
            val appCtx = context.applicationContext
            if (alertsEnabled && hasActiveOnHeatCook) {
                val intent = Intent(appCtx, CookAlertService::class.java).apply {
                    putExtra(EXTRA_BASE_URL, baseUrl)
                    putExtra(EXTRA_UNIT, unit.name)
                }
                try {
                    ContextCompat.startForegroundService(appCtx, intent)
                } catch (_: IllegalStateException) {
                    // Android 12+ background FGS start restriction; foreground resume will retry.
                }
            } else {
                appCtx.stopService(Intent(appCtx, CookAlertService::class.java))
            }
        }
    }
}
