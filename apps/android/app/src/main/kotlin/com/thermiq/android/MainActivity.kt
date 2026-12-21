package com.thermiq.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.thermiq.android.data.SharedPreferencesEndpointStore
import com.thermiq.android.ui.DashboardScreen
import com.thermiq.android.ui.ThermIqViewModel
import com.thermiq.android.ui.theme.ThermIqTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val settingsStore = SharedPreferencesEndpointStore(applicationContext)

        setContent {
            ThermIqTheme {
                val vm: ThermIqViewModel = viewModel(
                    factory = ThermIqViewModel.factory(settingsRepository = settingsStore),
                )
                val uiState by vm.uiState.collectAsStateWithLifecycle()

                DashboardScreen(
                    state = uiState,
                    onUnitChange = vm::setUnit,
                    onChartModeChange = vm::setChartMode,
                    onChartWindowChange = vm::setChartWindow,
                    onChartChannelChange = vm::setChartChannel,
                    onEnableEyeChartModesChange = vm::setEnableEyeChartModes,
                    onPlotEyeChartChange = vm::setPlotEyeChart,
                    onEnsureShaftHistory = vm::requestShaftHistoryWindow,
                    onStartAllOnHeat = vm::startAllProbesOnHeat,
                    onReconnect = vm::reconnectNow,
                    onDebugModeChange = vm::setDebugMode,
                    onToggleProbeCollapsed = vm::toggleProbeCollapsed,
                    onSetAllProbesCollapsed = vm::setAllProbesCollapsed,
                    onSaveEndpoints = vm::saveEndpointSettings,
                    onResetEndpoints = vm::resetEndpointDefaults,
                    onStartCook = vm::startCookSession,
                    onFinishCook = vm::finishActiveCook,
                    onUpdateProbeTarget = vm::updateProbeTarget,
                    onStartProbeOnHeat = vm::startProbeOnHeat,
                    onClearProbeOnHeat = vm::clearProbeOnHeat,
                    onRenameProbe = vm::renameProbe,
                    onDismissFeedback = vm::clearActionFeedback,
                )
            }
        }
    }
}
