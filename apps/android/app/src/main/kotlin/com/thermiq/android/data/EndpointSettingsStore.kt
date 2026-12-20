package com.thermiq.android.data

import android.content.Context
import com.thermiq.android.BuildConfig
import com.thermiq.android.model.TemperatureUnit

data class EndpointConfig(
    val internalHostsText: String,
    val externalUrl: String,
    val unit: TemperatureUnit = TemperatureUnit.F,
    val debugMode: Boolean = false,
    val collapsedProbeIds: Set<String> = emptySet(),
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
    )

    override fun load(): EndpointConfig {
        val defaultConfig = defaults()
        val storedInternal = prefs.getString(KEY_INTERNAL_HOSTS, null)
        val storedExternal = prefs.getString(KEY_EXTERNAL_URL, null)
        val storedUnit = prefs.getString(KEY_UNIT, null)
        val debugMode = prefs.getBoolean(KEY_DEBUG_MODE, false)
        val collapsedProbes = prefs.getStringSet(KEY_COLLAPSED_PROBES, null)?.toSet() ?: emptySet()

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
        )
    }

    override fun save(config: EndpointConfig) {
        prefs.edit()
            .putString(KEY_INTERNAL_HOSTS, config.internalHostsText.trim())
            .putString(KEY_EXTERNAL_URL, config.externalUrl.trim())
            .putString(KEY_UNIT, config.unit.name)
            .putBoolean(KEY_DEBUG_MODE, config.debugMode)
            .putStringSet(KEY_COLLAPSED_PROBES, config.collapsedProbeIds.toSet())
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "thermiq_endpoint_settings"
        private const val KEY_INTERNAL_HOSTS = "internal_hosts"
        private const val KEY_EXTERNAL_URL = "external_url"
        private const val KEY_UNIT = "temperature_unit"
        private const val KEY_DEBUG_MODE = "debug_mode"
        private const val KEY_COLLAPSED_PROBES = "collapsed_probes"
    }
}
