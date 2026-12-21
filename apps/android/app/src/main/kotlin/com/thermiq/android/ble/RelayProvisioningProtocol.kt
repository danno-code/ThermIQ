package com.thermiq.android.ble

import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object RelayProvisioningProtocol {
    const val DEVICE_NAME = "ThermIQ-Travel-Setup"

    val SERVICE_UUID: UUID = UUID.fromString("7b4e0001-9f3a-4c6e-8b2d-1a5f9e0c3d11")
    val CHAR_WIFI_SSID_UUID: UUID = UUID.fromString("7b4e0002-9f3a-4c6e-8b2d-1a5f9e0c3d11")
    val CHAR_WIFI_PASS_UUID: UUID = UUID.fromString("7b4e0003-9f3a-4c6e-8b2d-1a5f9e0c3d11")
    val CHAR_RELAY_URL_UUID: UUID = UUID.fromString("7b4e0004-9f3a-4c6e-8b2d-1a5f9e0c3d11")
    val CHAR_STATUS_UUID: UUID = UUID.fromString("7b4e0005-9f3a-4c6e-8b2d-1a5f9e0c3d11")
    val CHAR_COMMAND_UUID: UUID = UUID.fromString("7b4e0006-9f3a-4c6e-8b2d-1a5f9e0c3d11")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val CMD_APPLY_AND_CONNECT = "apply_and_connect"
    const val CMD_EXIT_PAIRING = "exit_pairing"
    const val CMD_FACTORY_RESET_WIFI = "factory_reset_wifi"

    private val json = Json { ignoreUnknownKeys = true }

    fun parseStatusJson(raw: String): RelayProvisioningStatus? =
        try {
            json.decodeFromString<RelayProvisioningStatus>(raw)
        } catch (_: Exception) {
            null
        }

    fun validateSsid(ssid: String): String? {
        val trimmed = ssid.trim()
        if (trimmed.isEmpty()) return "Enter a 2.4 GHz Wi-Fi network name (SSID)."
        if (trimmed.toByteArray(Charsets.UTF_8).size > 32) {
            return "Wi-Fi SSID must be 32 bytes or shorter."
        }
        return null
    }

    fun validatePassword(password: String): String? {
        if (password.toByteArray(Charsets.UTF_8).size > 64) {
            return "Wi-Fi password must be 64 bytes or shorter."
        }
        return null
    }

    fun validateOptionalRelayUrl(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("https://")) {
            return "Relay URL must start with https://"
        }
        if (trimmed.toByteArray(Charsets.UTF_8).size > 192) {
            return "Relay URL must be 192 bytes or shorter."
        }
        return null
    }

    fun humanErrorMessage(code: String): String = when (code) {
        "" -> ""
        "wifi_connect_failed" -> "Could not join that Wi-Fi network. Double-check the 2.4 GHz SSID and password, then try again."
        "invalid_relay_url" -> "Relay URL was rejected (must start with https://)."
        "invalid_wifi_credentials" -> "Wi-Fi SSID or password exceeded allowed length."
        "missing_ssid" -> "No Wi-Fi SSID was provided."
        "wifi_reset" -> "Saved Wi-Fi credentials cleared."
        else -> code
    }
}

@Serializable
data class RelayProvisioningStatus(
    val state: String = "",
    val ssid: String = "",
    val ip: String = "",
    val last_http: Int = 0,
    val error: String = "",
)
