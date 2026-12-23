package com.thermiq.android.data

import android.content.Context
import com.thermiq.android.BuildConfig
import com.thermiq.android.model.ChartMode
import com.thermiq.android.model.DEFAULT_HISTORY_WINDOW_ID
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.findHistoryWindow

data class EndpointConfig(
    val internalHostsText: String,
    val externalUrl: String,
    val unit: TemperatureUnit = TemperatureUnit.F,
    val debugMode: Boolean = false,
    val collapsedProbeIds: Set<String> = emptySet(),
    val chartMode: ChartMode = ChartMode.SCROLLING,
    val chartWindowId: String = DEFAULT_HISTORY_WINDOW_ID,
    val enableEyeChartModes: Boolean = false,
    val plotEyeChart: Boolean = false,
    val activeCookOnly: Boolean = true,
    val alertsEnabled: Boolean = true,
    val keepScreenAwake: Boolean = false,
)

interface EndpointSettingsRepository {
    fun load(): EndpointConfig
    fun save(config: EndpointConfig)
    fun defaults(): EndpointConfig
}

class InMemoryEndpointSettingsRepository(
    initial: EndpointConfig,
    private val defaultConfig: EndpointConfig = initial,
) : EndpointSettingsRepository {
    private var current: EndpointConfig = initial

    override fun load(): EndpointConfig = current

    override fun save(config: EndpointConfig) {
        current = config
    }

    override fun defaults(): EndpointConfig = defaultConfig
}

class SharedPreferencesEndpointStore(
    context: Context,
) : EndpointSettingsRepository {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun defaults(): EndpointConfig = EndpointConfig(
        internalHostsText = BuildConfig.DEFAULT_INTERNAL_HOSTS,
        externalUrl = BuildConfig.DEFAULT_EXTERNAL_URL,
        unit = TemperatureUnit.F,
        debugMode = false,
        collapsedProbeIds = emptySet(),
        chartMode = ChartMode.SCROLLING,
        chartWindowId = DEFAULT_HISTORY_WINDOW_ID,
        enableEyeChartModes = false,
        plotEyeChart = false,
        activeCookOnly = true,
        alertsEnabled = true,
    )

    override fun load(): EndpointConfig {
        val defaultConfig = defaults()
        val storedInternal = prefs.getString(KEY_INTERNAL_HOSTS, null)
        val storedExternal = prefs.getString(KEY_EXTERNAL_URL, null)
        val storedUnit = prefs.getString(KEY_UNIT, null)
        val debugMode = prefs.getBoolean(KEY_DEBUG_MODE, false)
        val collapsedProbes = prefs.getStringSet(KEY_COLLAPSED_PROBES, null)?.toSet() ?: emptySet()
        val chartMode = ChartMode.fromId(prefs.getString(KEY_CHART_MODE, null))
        val chartWindowId = findHistoryWindow(prefs.getString(KEY_CHART_WINDOW_ID, null)).id
        val enableEyeChartModes = prefs.getBoolean(KEY_ENABLE_EYE_CHART_MODES, false)
        val plotEyeChart = enableEyeChartModes && prefs.getBoolean(KEY_PLOT_EYE_CHART, false)
        val activeCookOnly = prefs.getBoolean(KEY_ACTIVE_COOK_ONLY, true)
        val alertsEnabled = prefs.getBoolean(KEY_ALERTS_ENABLED, true)
        val keepScreenAwake = prefs.getBoolean(KEY_KEEP_SCREEN_AWAKE, false)

        val unit = when (storedUnit) {
            TemperatureUnit.C.name -> TemperatureUnit.C
            else -> TemperatureUnit.F
        }

        return EndpointConfig(
            internalHostsText = storedInternal ?: defaultConfig.internalHostsText,
            externalUrl = storedExternal ?: defaultConfig.externalUrl,
            unit = unit,
            debugMode = debugMode,
            collapsedProbeIds = collapsedProbes,
            chartMode = chartMode,
            chartWindowId = chartWindowId,
            enableEyeChartModes = enableEyeChartModes,
            plotEyeChart = plotEyeChart,
            activeCookOnly = activeCookOnly,
            alertsEnabled = alertsEnabled,
            keepScreenAwake = keepScreenAwake,
        )
    }

    override fun save(config: EndpointConfig) {
        prefs.edit()
            .putString(KEY_INTERNAL_HOSTS, config.internalHostsText.trim())
            .putString(KEY_EXTERNAL_URL, config.externalUrl.trim())
            .putString(KEY_UNIT, config.unit.name)
            .putBoolean(KEY_DEBUG_MODE, config.debugMode)
            .putStringSet(KEY_COLLAPSED_PROBES, config.collapsedProbeIds.toSet())
            .putString(KEY_CHART_MODE, config.chartMode.id)
            .putString(KEY_CHART_WINDOW_ID, config.chartWindowId)
            .putBoolean(KEY_ENABLE_EYE_CHART_MODES, config.enableEyeChartModes)
            .putBoolean(KEY_PLOT_EYE_CHART, config.enableEyeChartModes && config.plotEyeChart)
            .putBoolean(KEY_ACTIVE_COOK_ONLY, config.activeCookOnly)
            .putBoolean(KEY_ALERTS_ENABLED, config.alertsEnabled)
            .putBoolean(KEY_KEEP_SCREEN_AWAKE, config.keepScreenAwake)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "thermiq_endpoint_settings"
        private const val KEY_INTERNAL_HOSTS = "internal_hosts"
        private const val KEY_EXTERNAL_URL = "external_url"
        private const val KEY_UNIT = "temperature_unit"
        private const val KEY_DEBUG_MODE = "debug_mode"
        private const val KEY_COLLAPSED_PROBES = "collapsed_probes"
        private const val KEY_CHART_MODE = "chart_mode"
        private const val KEY_CHART_WINDOW_ID = "chart_window_id"
        private const val KEY_ENABLE_EYE_CHART_MODES = "enable_eye_chart_modes"
        private const val KEY_PLOT_EYE_CHART = "plot_eye_chart"
        private const val KEY_ACTIVE_COOK_ONLY = "active_cook_only"
        private const val KEY_ALERTS_ENABLED = "alerts_enabled"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
    }
}
