package com.thermiq.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BluetoothSearching
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.thermiq.android.ble.ProvisioningPhase
import com.thermiq.android.ble.RelayProvisioningClient
import com.thermiq.android.ui.theme.ThermIqColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelayProvisioningSheet(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val client = remember { RelayProvisioningClient(context.applicationContext) }
    val state by client.state.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    DisposableEffect(client) {
        onDispose { client.close() }
    }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    var permissionsGranted by remember {
        mutableStateOf(
            requiredPermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            },
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        permissionsGranted = requiredPermissions.all { perm -> results[perm] == true }
        if (permissionsGranted) {
            client.startScan()
        }
    }

    var ssidDraft by remember { mutableStateOf("") }
    var passwordDraft by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var showAdvancedUrl by remember { mutableStateOf(false) }
    var relayUrlDraft by remember(state.currentRelayUrl) { mutableStateOf(state.currentRelayUrl) }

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
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.BluetoothSearching,
                    contentDescription = null,
                    tint = ThermIqColors.Teal,
                )
                Text(
                    text = "Provision Travel Relay",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Surface(
                color = ThermIqColors.Background,
                border = BorderStroke(1.dp, ThermIqColors.BorderSubtle),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Hold the front button on your AtomS3 Travel Relay for 3 seconds until its LED pulses blue, then scan and send the local 2.4 GHz Wi-Fi credentials.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ThermIqColors.TextSecondary,
                    modifier = Modifier.padding(12.dp),
                )
            }

            if (state.error != null) {
                Surface(
                    color = ThermIqColors.ErrorBg,
                    border = BorderStroke(1.dp, ThermIqColors.ErrorBorder),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = state.error.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.ErrorText,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (state.message.isNotBlank()) {
                val isSuccess = state.phase == ProvisioningPhase.CONNECTED
                Surface(
                    color = if (isSuccess) ThermIqColors.TealContainer else ThermIqColors.Background,
                    border = BorderStroke(
                        1.dp,
                        if (isSuccess) ThermIqColors.TealBorder else ThermIqColors.BorderSubtle,
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (state.phase == ProvisioningPhase.SCANNING ||
                            state.phase == ProvisioningPhase.CONNECTING ||
                            state.phase == ProvisioningPhase.APPLYING
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = ThermIqColors.Teal,
                            )
                        }
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isSuccess) ThermIqColors.TealText else ThermIqColors.TextPrimary,
                        )
                    }
                }
            }

            val isConnectedToRelay =
                state.phase == ProvisioningPhase.READY || state.phase == ProvisioningPhase.APPLYING

            if (!isConnectedToRelay && state.phase != ProvisioningPhase.CONNECTED) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            if (!permissionsGranted) {
                                permissionLauncher.launch(requiredPermissions)
                            } else {
                                client.startScan()
                            }
                        },
                        enabled = state.phase != ProvisioningPhase.CONNECTING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            if (state.phase == ProvisioningPhase.SCANNING) "Rescan" else "Scan for Travel Relay",
                        )
                    }
                    if (state.phase == ProvisioningPhase.SCANNING) {
                        OutlinedButton(onClick = { client.stopScan() }) {
                            Text("Stop")
                        }
                    }
                }

                if (state.discovered.isNotEmpty()) {
                    Text(
                        text = "Discovered relays",
                        style = MaterialTheme.typography.titleSmall,
                        color = ThermIqColors.TextSecondary,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.discovered.forEach { relay ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(ThermIqColors.Background, RoundedCornerShape(10.dp))
                                    .border(1.dp, ThermIqColors.Border, RoundedCornerShape(10.dp))
                                    .clickable { client.connect(relay) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Text(
                                        text = relay.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ThermIqColors.TextPrimary,
                                    )
                                    Text(
                                        text = "Signal ${relay.rssi} dBm · Tap to connect",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ThermIqColors.TextSecondary,
                                    )
                                }
                                Text(
                                    text = "Connect",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = ThermIqColors.Teal,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            if (isConnectedToRelay) {
                HorizontalDivider(color = ThermIqColors.BorderSubtle)

                OutlinedTextField(
                    value = ssidDraft,
                    onValueChange = { ssidDraft = it },
                    label = { Text("2.4 GHz Wi-Fi Network (SSID)") },
                    supportingText = { Text("ESP32-S3 connects to 2.4 GHz Wi-Fi networks only") },
                    singleLine = true,
                    enabled = state.phase == ProvisioningPhase.READY,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = passwordDraft,
                    onValueChange = { passwordDraft = it },
                    label = { Text("Wi-Fi Password") },
                    supportingText = { Text("Leave blank only for open networks") },
                    singleLine = true,
                    enabled = state.phase == ProvisioningPhase.READY,
                    visualTransformation = if (passwordVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                imageVector = if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (passwordVisible) "Hide password" else "Show password",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                TextButton(onClick = { showAdvancedUrl = !showAdvancedUrl }) {
                    Text(
                        if (showAdvancedUrl) "Hide advanced server URL" else "Advanced: Override relay HTTPS URL",
                        color = ThermIqColors.TextSecondary,
                    )
                }

                if (showAdvancedUrl) {
                    OutlinedTextField(
                        value = relayUrlDraft,
                        onValueChange = { relayUrlDraft = it },
                        label = { Text("Relay HTTPS Readings URL") },
                        supportingText = { Text("Keep default unless your external HTTPS host changed") },
                        singleLine = true,
                        enabled = state.phase == ProvisioningPhase.READY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = { client.exitPairing() },
                        enabled = state.phase == ProvisioningPhase.READY,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Exit pairing")
                    }
                    Button(
                        onClick = {
                            val urlOverride = if (showAdvancedUrl) relayUrlDraft else null
                            client.applyWifi(ssidDraft, passwordDraft, urlOverride)
                        },
                        enabled = state.phase == ProvisioningPhase.READY && ssidDraft.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Save & Connect")
                    }
                }
            }

            if (state.phase == ProvisioningPhase.CONNECTED) {
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Done")
                }
            }
        }
    }
}
