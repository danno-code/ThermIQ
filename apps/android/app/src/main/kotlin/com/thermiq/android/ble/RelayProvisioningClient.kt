package com.thermiq.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.util.Arrays
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

data class DiscoveredTravelRelay(
    val address: String,
    val name: String,
    val rssi: Int,
    val device: BluetoothDevice,
)

enum class ProvisioningPhase {
    IDLE,
    SCANNING,
    CONNECTING,
    READY,
    APPLYING,
    CONNECTED,
    ERROR,
}

data class ProvisioningUiState(
    val phase: ProvisioningPhase = ProvisioningPhase.IDLE,
    val discovered: List<DiscoveredTravelRelay> = emptyList(),
    val connectedDeviceName: String? = null,
    val currentRelayUrl: String = "",
    val relayStatus: RelayProvisioningStatus? = null,
    val message: String = "",
    val error: String? = null,
)

/**
 * Android BLE GATT client for provisioning Wi-Fi credentials on the ThermIQ Travel Relay
 * (M5Stack AtomS3 Lite). Credentials are wiped from byte arrays immediately after transmission
 * and are never logged.
 */
@SuppressLint("MissingPermission")
class RelayProvisioningClient(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gattMutex = Mutex()

    private val _state = MutableStateFlow(ProvisioningUiState())
    val state: StateFlow<ProvisioningUiState> = _state.asStateFlow()

    private var scanner: BluetoothLeScanner? = null
    private var scanTimeoutJob: Job? = null
    private var gatt: BluetoothGatt? = null
    private var activeOperation: CompletableDeferred<Int>? = null
    private var activeReadResult: CompletableDeferred<String?>? = null

    private val bluetoothAdapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val name = result.scanRecord?.deviceName ?: device.name ?: RelayProvisioningProtocol.DEVICE_NAME
            val matchesUuid = result.scanRecord?.serviceUuids?.any {
                it.uuid == RelayProvisioningProtocol.SERVICE_UUID
            } == true
            val matchesName = name.equals(RelayProvisioningProtocol.DEVICE_NAME, ignoreCase = true)
            if (!matchesUuid && !matchesName) return

            val entry = DiscoveredTravelRelay(
                address = device.address,
                name = name,
                rssi = result.rssi,
                device = device,
            )
            _state.update { current ->
                val updated = current.discovered
                    .filterNot { it.address == entry.address }
                    .plus(entry)
                    .sortedByDescending { it.rssi }
                current.copy(discovered = updated)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            stopScan()
            _state.update {
                it.copy(
                    phase = ProvisioningPhase.ERROR,
                    error = "Bluetooth scan failed (code $errorCode). Check Bluetooth is on and retry.",
                )
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                g.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasCompleted = _state.value.phase == ProvisioningPhase.CONNECTED
                activeOperation?.complete(BluetoothGatt.GATT_FAILURE)
                activeReadResult?.complete(null)
                closeGatt()
                if (!wasCompleted) {
                    _state.update {
                        it.copy(
                            phase = ProvisioningPhase.IDLE,
                            connectedDeviceName = null,
                            message = "Disconnected from travel relay.",
                        )
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("Could not discover travel relay GATT service (status $status).")
                return
            }
            val service = g.getService(RelayProvisioningProtocol.SERVICE_UUID)
            if (service == null) {
                failConnection("Device does not expose the ThermIQ Travel Relay provisioning service.")
                return
            }
            scope.launch {
                val subscribed = enableStatusNotifications(g)
                val url = readCharacteristicUtf8(g, RelayProvisioningProtocol.CHAR_RELAY_URL_UUID).orEmpty()
                val initialStatusRaw = readCharacteristicUtf8(g, RelayProvisioningProtocol.CHAR_STATUS_UUID)
                val parsed = initialStatusRaw?.let(RelayProvisioningProtocol::parseStatusJson)
                _state.update {
                    it.copy(
                        phase = ProvisioningPhase.READY,
                        currentRelayUrl = url,
                        relayStatus = parsed,
                        message = if (subscribed) {
                            "Connected. Enter the 2.4 GHz Wi-Fi credentials for your travel relay."
                        } else {
                            "Connected (status notifications unavailable)."
                        },
                        error = null,
                    )
                }
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            activeOperation?.complete(status)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            activeOperation?.complete(status)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val text = if (status == BluetoothGatt.GATT_SUCCESS) {
                    characteristic.value?.toString(Charsets.UTF_8)
                } else {
                    null
                }
                activeReadResult?.complete(text)
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            val text = if (status == BluetoothGatt.GATT_SUCCESS) {
                value.toString(Charsets.UTF_8)
            } else {
                null
            }
            activeReadResult?.complete(text)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val raw = characteristic.value?.toString(Charsets.UTF_8) ?: return
                handleStatusNotification(raw)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleStatusNotification(value.toString(Charsets.UTF_8))
        }
    }

    private fun handleStatusNotification(raw: String) {
        val status = RelayProvisioningProtocol.parseStatusJson(raw) ?: return
        _state.update { current ->
            when (status.state) {
                "connecting" -> current.copy(
                    phase = ProvisioningPhase.APPLYING,
                    relayStatus = status,
                    message = "Connecting travel relay to \"${status.ssid}\"…",
                    error = null,
                )
                "connected" -> current.copy(
                    phase = ProvisioningPhase.CONNECTED,
                    relayStatus = status,
                    message = "Connected to \"${status.ssid}\" (${status.ip}). Travel relay is exiting pairing mode and resuming probe scanning.",
                    error = null,
                )
                "error" -> current.copy(
                    phase = ProvisioningPhase.READY,
                    relayStatus = status,
                    message = "",
                    error = RelayProvisioningProtocol.humanErrorMessage(status.error),
                )
                else -> current.copy(
                    relayStatus = status,
                    error = if (status.error.isNotBlank()) RelayProvisioningProtocol.humanErrorMessage(status.error) else current.error,
                )
            }
        }
    }

    fun startScan() {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            _state.update {
                it.copy(
                    phase = ProvisioningPhase.ERROR,
                    error = "Bluetooth is turned off. Enable Bluetooth and retry.",
                )
            }
            return
        }
        stopScan()
        closeGatt()

        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            _state.update {
                it.copy(
                    phase = ProvisioningPhase.ERROR,
                    error = "Bluetooth LE scanner is unavailable on this device.",
                )
            }
            return
        }

        scanner = leScanner
        _state.update {
            it.copy(
                phase = ProvisioningPhase.SCANNING,
                discovered = emptyList(),
                connectedDeviceName = null,
                relayStatus = null,
                message = "Scanning for ${RelayProvisioningProtocol.DEVICE_NAME}…",
                error = null,
            )
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(RelayProvisioningProtocol.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        leScanner.startScan(listOf(filter), settings, scanCallback)
        scanTimeoutJob = scope.launch {
            delay(15_000)
            stopScan()
            _state.update { current ->
                if (current.phase == ProvisioningPhase.SCANNING) {
                    current.copy(
                        phase = ProvisioningPhase.IDLE,
                        message = if (current.discovered.isEmpty()) {
                            "No travel relay found in pairing mode. Hold the AtomS3 front button for 3 seconds until it pulses blue, then scan again."
                        } else {
                            "Select your travel relay below."
                        },
                    )
                } else {
                    current
                }
            }
        }
    }

    fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    fun connect(relay: DiscoveredTravelRelay) {
        stopScan()
        closeGatt()
        _state.update {
            it.copy(
                phase = ProvisioningPhase.CONNECTING,
                connectedDeviceName = relay.name,
                message = "Connecting to ${relay.name}…",
                error = null,
            )
        }
        gatt = relay.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun applyWifi(ssid: String, password: String, relayUrlOverride: String? = null) {
        val g = gatt
        if (g == null) {
            _state.update { it.copy(error = "Not connected to travel relay.") }
            return
        }
        val ssidErr = RelayProvisioningProtocol.validateSsid(ssid)
        val passErr = RelayProvisioningProtocol.validatePassword(password)
        val urlErr = relayUrlOverride?.let(RelayProvisioningProtocol::validateOptionalRelayUrl)
        val firstErr = ssidErr ?: passErr ?: urlErr
        if (firstErr != null) {
            _state.update { it.copy(error = firstErr) }
            return
        }

        val trimmedSsid = ssid.trim()
        val trimmedUrl = relayUrlOverride?.trim().orEmpty()
        _state.update {
            it.copy(
                phase = ProvisioningPhase.APPLYING,
                message = "Sending Wi-Fi credentials to travel relay…",
                error = null,
            )
        }

        scope.launch {
            val ssidBytes = trimmedSsid.toByteArray(Charsets.UTF_8)
            val passBytes = password.toByteArray(Charsets.UTF_8)
            try {
                if (!writeCharacteristicBytes(g, RelayProvisioningProtocol.CHAR_WIFI_SSID_UUID, ssidBytes)) {
                    throw IllegalStateException("Failed to write Wi-Fi SSID.")
                }
                if (!writeCharacteristicBytes(g, RelayProvisioningProtocol.CHAR_WIFI_PASS_UUID, passBytes)) {
                    throw IllegalStateException("Failed to write Wi-Fi password.")
                }
                if (trimmedUrl.isNotEmpty() && trimmedUrl != _state.value.currentRelayUrl) {
                    val urlBytes = trimmedUrl.toByteArray(Charsets.UTF_8)
                    if (!writeCharacteristicBytes(g, RelayProvisioningProtocol.CHAR_RELAY_URL_UUID, urlBytes)) {
                        throw IllegalStateException("Failed to write relay URL.")
                    }
                }
                val cmdBytes = RelayProvisioningProtocol.CMD_APPLY_AND_CONNECT.toByteArray(Charsets.UTF_8)
                if (!writeCharacteristicBytes(g, RelayProvisioningProtocol.CHAR_COMMAND_UUID, cmdBytes)) {
                    throw IllegalStateException("Failed to trigger Wi-Fi connect.")
                }
                _state.update {
                    it.copy(
                        message = "Waiting for travel relay to join \"$trimmedSsid\"…",
                        error = null,
                    )
                }
            } catch (exc: Exception) {
                _state.update {
                    it.copy(
                        phase = ProvisioningPhase.READY,
                        error = exc.message ?: "Provisioning write failed.",
                    )
                }
            } finally {
                // Clear sensitive password bytes from RAM immediately after GATT transfer.
                Arrays.fill(passBytes, 0.toByte())
            }
        }
    }

    fun exitPairing() {
        val g = gatt ?: return
        scope.launch {
            writeCharacteristicBytes(
                g,
                RelayProvisioningProtocol.CHAR_COMMAND_UUID,
                RelayProvisioningProtocol.CMD_EXIT_PAIRING.toByteArray(Charsets.UTF_8),
            )
            delay(250)
            disconnect()
        }
    }

    fun disconnect() {
        stopScan()
        closeGatt()
        _state.update {
            it.copy(
                phase = ProvisioningPhase.IDLE,
                connectedDeviceName = null,
            )
        }
    }

    fun close() {
        stopScan()
        closeGatt()
        scope.cancel()
    }

    private fun closeGatt() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    private fun failConnection(reason: String) {
        closeGatt()
        _state.update {
            it.copy(
                phase = ProvisioningPhase.ERROR,
                connectedDeviceName = null,
                error = reason,
            )
        }
    }

    private suspend fun enableStatusNotifications(g: BluetoothGatt): Boolean = gattMutex.withLock {
        val service = g.getService(RelayProvisioningProtocol.SERVICE_UUID) ?: return false
        val ch = service.getCharacteristic(RelayProvisioningProtocol.CHAR_STATUS_UUID) ?: return false
        if (!g.setCharacteristicNotification(ch, true)) return false
        val cccd = ch.getDescriptor(RelayProvisioningProtocol.CCCD_UUID) ?: return false
        val deferred = CompletableDeferred<Int>()
        activeOperation = deferred
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
        if (!started) {
            activeOperation = null
            return false
        }
        return try {
            withTimeout(5_000) { deferred.await() == BluetoothGatt.GATT_SUCCESS }
        } catch (_: Exception) {
            false
        } finally {
            activeOperation = null
        }
    }

    private suspend fun readCharacteristicUtf8(g: BluetoothGatt, uuid: java.util.UUID): String? =
        gattMutex.withLock {
            val service = g.getService(RelayProvisioningProtocol.SERVICE_UUID) ?: return null
            val ch = service.getCharacteristic(uuid) ?: return null
            val deferred = CompletableDeferred<String?>()
            activeReadResult = deferred
            if (!g.readCharacteristic(ch)) {
                activeReadResult = null
                return null
            }
            return try {
                withTimeout(5_000) { deferred.await() }
            } catch (_: Exception) {
                null
            } finally {
                activeReadResult = null
            }
        }

    private suspend fun writeCharacteristicBytes(
        g: BluetoothGatt,
        uuid: java.util.UUID,
        bytes: ByteArray,
    ): Boolean = gattMutex.withLock {
        val service = g.getService(RelayProvisioningProtocol.SERVICE_UUID) ?: return false
        val ch = service.getCharacteristic(uuid) ?: return false
        val deferred = CompletableDeferred<Int>()
        activeOperation = deferred
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(
                ch,
                bytes,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            ch.value = bytes
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
        if (!started) {
            activeOperation = null
            return false
        }
        return try {
            withTimeout(6_000) { deferred.await() == BluetoothGatt.GATT_SUCCESS }
        } catch (_: Exception) {
            false
        } finally {
            activeOperation = null
        }
    }
}
