package com.thermiq.android.ble

import com.thermiq.android.model.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayProvisioningProtocolTest {
    @Test
    fun parsesValidProvisioningStatusJson() {
        val raw = """{"state":"connected","ssid":"PartyWiFi","ip":"192.168.4.25","last_http":200,"error":""}"""
        val parsed = RelayProvisioningProtocol.parseStatusJson(raw)
        assertNotNull(parsed)
        assertEquals("connected", parsed?.state)
        assertEquals("PartyWiFi", parsed?.ssid)
        assertEquals("192.168.4.25", parsed?.ip)
        assertEquals(200, parsed?.last_http)
        assertEquals("", parsed?.error)
    }

    @Test
    fun returnsNullForMalformedStatusJson() {
        assertNull(RelayProvisioningProtocol.parseStatusJson("{not valid json"))
    }

    @Test
    fun validatesSsidPasswordAndOptionalHttpsUrl() {
        assertNotNull(RelayProvisioningProtocol.validateSsid("   "))
        assertNull(RelayProvisioningProtocol.validateSsid("Guest-2.4G"))
        assertNotNull(RelayProvisioningProtocol.validateSsid("a".repeat(33)))

        assertNull(RelayProvisioningProtocol.validatePassword(""))
        assertNull(RelayProvisioningProtocol.validatePassword("valid-passphrase-123"))
        assertNotNull(RelayProvisioningProtocol.validatePassword("p".repeat(65)))

        assertNull(RelayProvisioningProtocol.validateOptionalRelayUrl(""))
        assertNull(RelayProvisioningProtocol.validateOptionalRelayUrl("https://thermiq.example.net/api/v1/relay/readings"))
        assertNotNull(RelayProvisioningProtocol.validateOptionalRelayUrl("http://thermiq.example.net/api/v1/relay/readings"))
    }

    @Test
    fun telemetrySnapshotLabelsTravelRelayCleanly() {
        val travel = TelemetrySnapshot(
            source = "ble",
            device_id = "ble-relay",
            observed_at = "2026-12-21T16:00:00Z",
            active_relay_role = "travel",
        )
        assertTrue(travel.isTravelRelay)
        assertEquals("Bluetooth relay · Travel", travel.sourceLabel)

        val home = travel.copy(active_relay_role = "home")
        assertFalse(home.isTravelRelay)
        assertEquals("Bluetooth relay", home.sourceLabel)
    }
}
