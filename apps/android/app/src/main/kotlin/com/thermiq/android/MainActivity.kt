package com.thermiq.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.thermiq.android.alerts.CookAlertService
import com.thermiq.android.alerts.CookNotificationHelper
import com.thermiq.android.data.SharedPreferencesEndpointStore
import com.thermiq.android.model.hasStartedOnHeat
import com.thermiq.android.ui.DashboardScreen
import com.thermiq.android.ui.ThermIqViewModel
import com.thermiq.android.ui.theme.ThermIqTheme
import com.thermiq.android.update.AppUpdateClient
import com.thermiq.android.update.AppUpdateInstaller
import com.thermiq.android.update.AppUpdateUiState
import com.thermiq.android.widget.ThermIqCookWidgetProvider

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        CookNotificationHelper.ensureChannels(applicationContext)
        AppUpdateInstaller.cleanupOldApks(applicationContext, BuildConfig.VERSION_CODE)
        val settingsStore = SharedPreferencesEndpointStore(applicationContext)
        val appUpdateClient = AppUpdateClient(
            updateSecret = BuildConfig.APP_UPDATE_SECRET,
            currentVersionCode = BuildConfig.VERSION_CODE,
            updatesDirProvider = { AppUpdateInstaller.updatesDir(applicationContext) },
        )

        setContent {
            ThermIqTheme {
                val vm: ThermIqViewModel = viewModel(
                    factory = ThermIqViewModel.factory(
                        settingsRepository = settingsStore,
                        appUpdateClient = appUpdateClient,
                    ),
                )
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val lifecycleOwner = LocalLifecycleOwner.current

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { /* User choice respected; CookNotificationHelper checks permission before posting. */ }

                LaunchedEffect(uiState.alertsEnabled) {
                    if (uiState.alertsEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                // Pause 2s foreground polling when screen turns off / app goes to background.
                DisposableEffect(lifecycleOwner, vm) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_START -> vm.setForegroundActive(true)
                            Lifecycle.Event.ON_RESUME -> {
                                if (vm.uiState.value.appUpdateState is AppUpdateUiState.AwaitingInstallPermission &&
                                    AppUpdateInstaller.canInstallPackages(this@MainActivity)
                                ) {
                                    vm.onInstallPermissionGranted()
                                }
                            }
                            Lifecycle.Event.ON_STOP -> vm.setForegroundActive(false)
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                // Keep lightweight SSE push-alert service running only while alerts are ON and a probe is On heat.
                // Guard with `snapshotLoaded` so cold Activity recreation during discovery doesn't stop a running service.
                val snapshotLoaded = uiState.snapshot != null
                val hasActiveOnHeatCook = uiState.snapshot?.probes?.any(::hasStartedOnHeat) == true
                val baseUrl = uiState.connectedServer?.baseUrl
                val unit = uiState.endpointConfig.unit
                LaunchedEffect(uiState.alertsEnabled, snapshotLoaded, hasActiveOnHeatCook, baseUrl, unit) {
                    if (!uiState.alertsEnabled || snapshotLoaded) {
                        CookAlertService.sync(
                            context = this@MainActivity,
                            alertsEnabled = uiState.alertsEnabled,
                            hasActiveOnHeatCook = hasActiveOnHeatCook,
                            baseUrl = baseUrl,
                            unit = unit,
                        )
                    }
                }

                // Keep home-screen AppWidget fresh whenever live telemetry updates in foreground.
                val liveSnap = uiState.snapshot
                LaunchedEffect(liveSnap?.observed_at, unit) {
                    if (liveSnap != null) {
                        ThermIqCookWidgetProvider.updateFromSnapshot(this@MainActivity, liveSnap, unit)
                    }
                }

                // Launch Android PackageInstaller when a verified APK update is ready.
                val updateState = uiState.appUpdateState
                LaunchedEffect(updateState) {
                    if (updateState is AppUpdateUiState.ReadyToInstall) {
                        if (AppUpdateInstaller.canInstallPackages(this@MainActivity)) {
                            AppUpdateInstaller.launchPackageInstaller(this@MainActivity, updateState.apkFile)
                            vm.onInstallIntentLaunched()
                        } else {
                            vm.onNeedsInstallPermission()
                            AppUpdateInstaller.openUnknownSourcesSettings(this@MainActivity)
                        }
                    }
                }

                DashboardScreen(
                    state = uiState,
                    onUnitChange = vm::setUnit,
                    onChartModeChange = vm::setChartMode,
                    onChartWindowChange = vm::setChartWindow,
                    onChartChannelChange = vm::setChartChannel,
                    onEnableEyeChartModesChange = vm::setEnableEyeChartModes,
                    onPlotEyeChartChange = vm::setPlotEyeChart,
                    onActiveCookOnlyChange = vm::setActiveCookOnly,
                    onAlertsEnabledChange = vm::setAlertsEnabled,
                    onKeepScreenAwakeChange = vm::setKeepScreenAwake,
                    onDismissAlert = vm::dismissAlert,
                    onCheckForUpdate = { vm.checkForAppUpdate(manual = true) },
                    onDownloadUpdate = vm::downloadAndInstallAppUpdate,
                    onDismissUpdateBanner = vm::dismissAppUpdateBanner,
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
                    onRestProbe = vm::restProbeNow,
                    onResumeProbe = vm::resumeProbeOnHeat,
                    onClearProbeOnHeat = vm::clearProbeOnHeat,
                    onRenameProbe = vm::renameProbe,
                    onDismissFeedback = vm::clearActionFeedback,
                )
            }
        }
    }
}
