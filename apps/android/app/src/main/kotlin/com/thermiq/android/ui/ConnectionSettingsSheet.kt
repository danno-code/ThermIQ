package com.thermiq.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.thermiq.android.BuildConfig
import com.thermiq.android.data.EndpointConfig
import com.thermiq.android.network.AttemptOutcome
import com.thermiq.android.network.CandidateAttempt
import com.thermiq.android.network.ConnectionTier
import com.thermiq.android.network.EndpointNormalizer
import com.thermiq.android.ui.theme.ThermIqColors
import com.thermiq.android.update.AppUpdateUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionSettingsSheet(
    config: EndpointConfig,
    isDisconnected: Boolean,
    latestAttempts: List<CandidateAttempt>,
    appUpdateState: AppUpdateUiState = AppUpdateUiState.Idle,
    appUpdateConfigured: Boolean = false,
    onDismiss: () -> Unit,
    onDebugModeChange: (Boolean) -> Unit,
    onEnableEyeChartModesChange: (Boolean) -> Unit,
    onAlertsEnabledChange: (Boolean) -> Unit,
    onKeepScreenAwakeChange: (Boolean) -> Unit,
    onCheckForUpdate: () -> Unit = {},
    onDownloadUpdate: () -> Unit = {},
    onOpenTravelProvisioning: () -> Unit,
    onOpenPartyShare: () -> Unit,
    onSave: (internalHostsText: String, externalUrl: String) -> Unit,
    onResetDefaults: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var internalDraft by remember(config.internalHostsText) { mutableStateOf(config.internalHostsText) }
    var externalDraft by remember(config.externalUrl) { mutableStateOf(config.externalUrl) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ThermIqColors.Surface,
        contentColor = ThermIqColors.TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Cook notifications",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ThermIqColors.TextPrimary,
                    )
                    Text(
                        text = "Keep a lightweight push alert link to your server while food is on heat so done alerts fire with screen off",
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.TextSecondary,
                    )
                }
                Switch(
                    checked = config.alertsEnabled,
                    onCheckedChange = onAlertsEnabledChange,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Debug mode",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ThermIqColors.TextPrimary,
                    )
                    Text(
                        text = "Show probe IDs, probe rename controls, device IDs, and scan diagnostics",
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.TextSecondary,
                    )
                }
                Switch(
                    checked = config.debugMode,
                    onCheckedChange = onDebugModeChange,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Enable eye chart modes",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ThermIqColors.TextPrimary,
                    )
                    Text(
                        text = "Allow plotting ambient and all 4 internal sensors across every probe on one chart",
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.TextSecondary,
                    )
                }
                Switch(
                    checked = config.enableEyeChartModes,
                    onCheckedChange = onEnableEyeChartModesChange,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Keep screen awake (Tablet mode)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ThermIqColors.TextPrimary,
                    )
                    Text(
                        text = "Prevent the display from dimming when using a kitchen tablet or phone stand",
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.TextSecondary,
                    )
                }
                Switch(
                    checked = config.keepScreenAwake,
                    onCheckedChange = onKeepScreenAwakeChange,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Party Board QR Share",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ThermIqColors.TextPrimary,
                    )
                    Text(
                        text = "Show a scannable QR code for guests to follow live temps & ETAs",
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.TextSecondary,
                    )
                }
                OutlinedButton(onClick = onOpenPartyShare) {
                    Text("QR Code")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Travel Relay Wi-Fi Setup",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ThermIqColors.TextPrimary,
                    )
                    Text(
                        text = "Send 2.4 GHz Wi-Fi credentials to your AtomS3 travel relay over Bluetooth",
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.TextSecondary,
                    )
                }
                OutlinedButton(onClick = onOpenTravelProvisioning) {
                    Text("Configure")
                }
            }

            // App updates card (self-hosted RPi updates-only feed)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "App updates",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = ThermIqColors.TextPrimary,
                        )
                        Text(
                            text = "Installed: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                            style = MaterialTheme.typography.bodySmall,
                            color = ThermIqColors.TextSecondary,
                        )
                    }
                    when (appUpdateState) {
                        is AppUpdateUiState.Available -> Button(onClick = onDownloadUpdate) {
                            Text("Update v${appUpdateState.manifest.version_name}")
                        }
                        is AppUpdateUiState.Checking -> OutlinedButton(onClick = {}, enabled = false) {
                            Text("Checking…")
                        }
                        is AppUpdateUiState.Downloading -> OutlinedButton(onClick = {}, enabled = false) {
                            Text("${appUpdateState.progressPct}%")
                        }
                        is AppUpdateUiState.AwaitingInstallPermission -> Button(onClick = onDownloadUpdate) {
                            Text("Install")
                        }
                        else -> OutlinedButton(
                            onClick = onCheckForUpdate,
                            enabled = appUpdateConfigured,
                        ) {
                            Text("Check")
                        }
                    }
                }
                val detailText = when {
                    !appUpdateConfigured -> "Self-hosted updater secret not configured in this build."
                    appUpdateState is AppUpdateUiState.Available ->
                        appUpdateState.manifest.release_notes.ifBlank {
                            "Signed update v${appUpdateState.manifest.version_name} is ready from your RPi."
                        }
                    appUpdateState is AppUpdateUiState.UpToDate -> "You are up to date."
                    appUpdateState is AppUpdateUiState.Downloading ->
                        "Downloading & verifying SHA-256… ${appUpdateState.progressPct}%"
                    appUpdateState is AppUpdateUiState.AwaitingInstallPermission ->
                        "Enable 'Install unknown apps' for ThermIQ, then tap Install."
                    appUpdateState is AppUpdateUiState.Error -> appUpdateState.message
                    else -> null
                }
                if (detailText != null) {
                    Text(
                        text = detailText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (appUpdateState is AppUpdateUiState.Error) ThermIqColors.ErrorText else ThermIqColors.TextMuted,
                    )
                }
            }

            HorizontalDivider(color = ThermIqColors.BorderSubtle)

            Text(
                text = "Server connection",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "ThermIQ tries internal addresses on port 8080 first (read/write). If none respond, it falls back to the external address as read-only.",
                style = MaterialTheme.typography.bodySmall,
                color = ThermIqColors.TextSecondary,
            )

            OutlinedTextField(
                value = internalDraft,
                onValueChange = { internalDraft = it },
                label = { Text("Internal addresses (comma or newline separated)") },
                supportingText = { Text("Bare hosts default to http://<host>:8080") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )

            AssistChip(
                onClick = {
                    val existing = EndpointNormalizer.parseInternalHosts(internalDraft)
                    if (existing.none { it.contains("10.0.2.2") }) {
                        internalDraft = (listOf("10.0.2.2:8080") + existing).joinToString(", ")
                    }
                },
                label = { Text("+ Add Emulator Host (10.0.2.2:8080)") },
            )

            OutlinedTextField(
                value = externalDraft,
                onValueChange = { externalDraft = it },
                label = { Text("External read-only fallback URL") },
                supportingText = { Text("Portless URLs try :8081 first, then the standard port") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onResetDefaults,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Reset defaults")
                }
                Button(
                    onClick = { onSave(internalDraft, externalDraft) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save & Reconnect")
                }
            }

            if ((config.debugMode || isDisconnected) && latestAttempts.isNotEmpty()) {
                HorizontalDivider(color = ThermIqColors.BorderSubtle)
                Text(
                    text = "Latest discovery scan",
                    style = MaterialTheme.typography.titleSmall,
                    color = ThermIqColors.TextSecondary,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    latestAttempts.forEach { attempt ->
                        AttemptRow(attempt)
                    }
                }
            }
        }
    }
}

@Composable
private fun AttemptRow(attempt: CandidateAttempt) {
    val tierLabel = if (attempt.tier == ConnectionTier.INTERNAL) "Internal" else "External"
    val outcomeText = when (attempt.outcome) {
        AttemptOutcome.CONNECTED -> "Connected"
        AttemptOutcome.TIMEOUT -> "Timed out"
        AttemptOutcome.UNREACHABLE -> "Unreachable"
        AttemptOutcome.INVALID_RESPONSE ->
            attempt.httpStatus?.let { "Invalid ($it)" } ?: "Invalid response"
    }
    val badgeColor = when (attempt.outcome) {
        AttemptOutcome.CONNECTED -> ThermIqColors.TealText
        AttemptOutcome.TIMEOUT -> ThermIqColors.AmberText
        AttemptOutcome.UNREACHABLE, AttemptOutcome.INVALID_RESPONSE -> ThermIqColors.ErrorText
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(ThermIqColors.Background, RoundedCornerShape(8.dp))
            .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = attempt.baseUrl,
                style = MaterialTheme.typography.bodySmall,
                color = ThermIqColors.TextPrimary,
            )
            Text(
                text = "$tierLabel · ${attempt.latencyMs} ms",
                style = MaterialTheme.typography.labelSmall,
                color = ThermIqColors.TextMuted,
            )
        }
        Text(
            text = outcomeText,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = badgeColor,
        )
    }
}
