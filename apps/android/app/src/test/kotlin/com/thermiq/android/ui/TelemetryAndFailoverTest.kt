package com.thermiq.android.ui

import com.thermiq.android.data.EndpointConfig
import com.thermiq.android.data.InMemoryEndpointSettingsRepository
import com.thermiq.android.model.SensorReading
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.batteryStatus
import com.thermiq.android.model.displayValueToCelsius
import com.thermiq.android.model.formatTemperature
import com.thermiq.android.network.ConnectionTier
import com.thermiq.android.network.ConnectedServer
import com.thermiq.android.network.ReadOnlyServerException
import com.thermiq.android.network.ServerDiscoveryClient
import com.thermiq.android.network.ThermIqApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryAndFailoverTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var internalServer: MockWebServer
    private lateinit var externalServer: MockWebServer

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        internalServer = MockWebServer()
        externalServer = MockWebServer()
        internalServer.start()
        externalServer.start()
    }

    @After
    fun tearDown() {
        internalServer.shutdown()
        externalServer.shutdown()
        Dispatchers.resetMain()
    }

    @Test
    fun missingAndInvalidReadingsNeverCoerceToZero() {
        assertEquals("Unavailable", formatTemperature(null, "valid", TemperatureUnit.F))
        assertEquals("Unavailable", formatTemperature(65.0, "missing", TemperatureUnit.C))
        assertEquals("Unavailable", formatTemperature(Double.NaN, "valid", TemperatureUnit.C))
        assertEquals("Unavailable", formatTemperature(65.0, "stale", TemperatureUnit.F))
        assertEquals("65.0°C", formatTemperature(65.0, "valid", TemperatureUnit.C))
        assertEquals("149.0°F", formatTemperature(65.0, "valid", TemperatureUnit.F))

        val convertedC = displayValueToCelsius(203.0, TemperatureUnit.F)
        assertEquals(95.0, convertedC, 0.01)
    }

    @Test
    fun batteryStatusHandlesMissingAndLowStates() {
        val missing = SensorReading(
            probe_id = "probe-1",
            sensor_id = "probe-1-battery",
            sensor_type = "battery",
            temperature_c = null,
            battery_percent = null,
            measured_at = "2026-12-20T21:00:00Z",
            quality = "missing",
        )
        val missingStatus = batteryStatus(missing)
        assertNotNull(missingStatus)
        assertEquals("--%", missingStatus!!.text)
        assertTrue(missingStatus.stale)

        val low = missing.copy(battery_percent = 12.0, quality = "valid")
        val lowStatus = batteryStatus(low)
        assertEquals("12%", lowStatus!!.text)
        assertTrue(lowStatus.low)
        assertFalse(lowStatus.stale)
    }

    @Test(expected = ReadOnlyServerException::class)
    fun apiClientRejectsStartSessionOnReadOnlyExternalServer() = runTest {
        val apiClient = ThermIqApiClient()
        val server = ConnectedServer(
            baseUrl = externalServer.url("").toString().trimEnd('/'),
            tier = ConnectionTier.EXTERNAL,
            readOnly = true,
        )
        apiClient.startSession(server, "Brisket")
    }

    @Test
    fun viewModelFailsOverToExternalReadOnlyAndPromotesBackToInternal() = runTest {
        val internalUrl = internalServer.url("").toString().trimEnd('/')
        val externalUrl = externalServer.url("").toString().trimEnd('/')

        val repo = InMemoryEndpointSettingsRepository(
            EndpointConfig(
                internalHostsText = internalUrl,
                externalUrl = externalUrl,
                unit = TemperatureUnit.C,
            ),
        )
        val vm = ThermIqViewModel(
            settingsRepository = repo,
            discoveryClient = ServerDiscoveryClient(internalTimeoutMs = 250L, externalTimeoutMs = 400L),
            apiClient = ThermIqApiClient(requestTimeoutMs = 400L),
            timing = TimingConfig(
                pollIntervalMs = 1_000L,
                offlineRetryDelayMs = 1_000L,
                internalUpgradeIntervalMs = 0L,
                maxConsecutiveFailures = 2,
            ),
            autoStart = false,
        )

        // 1. Connect to internal (read/write)
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":false}"""))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(sampleTelemetryJson("2026-12-20T21:00:00Z", 55.0)))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        val connected = vm.performDiscovery(previousServer = null)
        assertNotNull(connected)
        assertEquals(ConnectionTier.INTERNAL, connected!!.tier)
        assertFalse(vm.uiState.value.isReadOnly)
        assertEquals("probe-1", vm.uiState.value.snapshot?.probes?.first()?.id)
        assertTrue(vm.uiState.value.snapshot?.isSimulated == true)

        // 2. Internal poll fails -> marks stale
        internalServer.enqueue(MockResponse().setResponseCode(500))
        assertFalse(vm.pollOnce(connected))
        assertTrue(vm.uiState.value.isStale)
        assertNotNull(vm.uiState.value.snapshot)

        // 3. Re-discovery fails over to external read-only when internal is unreachable
        internalServer.enqueue(MockResponse().setResponseCode(503))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":true}"""))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody(sampleTelemetryJson("2026-12-20T21:00:04Z", 56.5)))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("null"))

        val failover = vm.performDiscovery(previousServer = connected)
        assertNotNull(failover)
        assertEquals(ConnectionTier.EXTERNAL, failover!!.tier)
        assertTrue(vm.uiState.value.isReadOnly)
        assertFalse(vm.uiState.value.isStale)
        assertEquals(2, vm.uiState.value.rollingHistory.size)
        assertEquals(56.5, vm.uiState.value.snapshot?.readings?.first()?.temperature_c ?: 0.0, 0.01)

        // 4. Verify internal upgrade probe detects recovered internal server
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":false}"""))
        val discovery = ServerDiscoveryClient(internalTimeoutMs = 250L, externalTimeoutMs = 400L)
        val recovered = discovery.probeInternalUpgrade(listOf(internalUrl))
        assertNotNull(recovered)
        assertEquals(ConnectionTier.INTERNAL, recovered!!.tier)
        assertFalse(recovered.readOnly)
    }

    private fun sampleTelemetryJson(observedAt: String, coreTempC: Double): String =
        """
        {
          "source": "simulator",
          "device_id": "sim-device",
          "observed_at": "$observedAt",
          "probes": [
            {"id": "probe-1", "name": "Probe 1"}
          ],
          "readings": [
            {
              "probe_id": "probe-1",
              "sensor_id": "probe-1-core",
              "sensor_type": "food_core",
              "temperature_c": $coreTempC,
              "measured_at": "$observedAt",
              "quality": "valid"
            },
            {
              "probe_id": "probe-1",
              "sensor_id": "probe-1-ambient",
              "sensor_type": "ambient",
              "temperature_c": null,
              "measured_at": "$observedAt",
              "quality": "missing"
            }
          ]
        }
        """.trimIndent()
}
