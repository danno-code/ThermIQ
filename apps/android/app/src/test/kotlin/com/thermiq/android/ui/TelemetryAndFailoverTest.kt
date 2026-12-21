package com.thermiq.android.ui

import com.thermiq.android.data.EndpointConfig
import com.thermiq.android.data.InMemoryEndpointSettingsRepository
import com.thermiq.android.model.ChartMode
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.ProbePredictionPatch
import com.thermiq.android.model.SensorReading
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.batteryStatus
import com.thermiq.android.model.displayValueToCelsius
import com.thermiq.android.model.formatCookerTemperature
import com.thermiq.android.model.formatTemperature
import com.thermiq.android.model.hasStartedOnHeat
import com.thermiq.android.network.ConnectedServer
import com.thermiq.android.network.ConnectionTier
import com.thermiq.android.network.ReadOnlyServerException
import com.thermiq.android.network.ServerDiscoveryClient
import com.thermiq.android.network.ThermIqApiClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
    fun cookerTemperatureAndOnHeatHelpersFormatCorrectly() {
        assertEquals("Auto", formatCookerTemperature(null, TemperatureUnit.F))
        assertEquals("Auto", formatCookerTemperature(Double.NaN, TemperatureUnit.C))
        assertEquals("225.0°F", formatCookerTemperature(107.222, TemperatureUnit.F))
        assertEquals("175.0°C", formatCookerTemperature(175.0, TemperatureUnit.C))

        val idle = ProbeInfo(id = "probe-1", name = "Probe 1", prediction_started_at = null)
        val active = idle.copy(prediction_started_at = "2026-12-20T21:00:00Z")
        val invalid = idle.copy(prediction_started_at = "not-a-timestamp")
        assertFalse(hasStartedOnHeat(idle))
        assertTrue(hasStartedOnHeat(active))
        assertFalse(hasStartedOnHeat(invalid))
    }

    @Test
    fun predictionPatchEmitsExactPartialJsonSemantics() {
        val fullPatch = ProbePredictionPatch(
            setFoodType = true,
            foodType = "brisket",
            setTargetTempC = true,
            targetTempC = 95.0,
            setTargetAmbientC = true,
            targetAmbientC = 121.11,
        ).toJsonString()
        val fullObj = Json.parseToJsonElement(fullPatch).jsonObject
        assertEquals("brisket", fullObj["food_type"]!!.jsonPrimitive.content)
        assertEquals(95.0, fullObj["target_temp_c"]!!.jsonPrimitive.double, 0.001)
        assertEquals(121.11, fullObj["target_ambient_c"]!!.jsonPrimitive.double, 0.001)
        assertFalse(fullObj.containsKey("start_now"))
        assertFalse(fullObj.containsKey("started_at"))

        val clearPatch = ProbePredictionPatch(
            setFoodType = true,
            foodType = null,
            setTargetTempC = true,
            targetTempC = null,
            setTargetAmbientC = true,
            targetAmbientC = null,
        ).toJsonString()
        val clearObj = Json.parseToJsonElement(clearPatch).jsonObject
        assertEquals(JsonNull, clearObj["food_type"])
        assertEquals(JsonNull, clearObj["target_temp_c"])
        assertEquals(JsonNull, clearObj["target_ambient_c"])

        val startJson = ProbePredictionPatch(startNow = true).toJsonString()
        val startObj = Json.parseToJsonElement(startJson).jsonObject
        assertEquals(setOf("start_now"), startObj.keys)
        assertTrue(startObj["start_now"]!!.jsonPrimitive.boolean)

        val offHeatJson = ProbePredictionPatch(clearStartedAt = true).toJsonString()
        val offHeatObj = Json.parseToJsonElement(offHeatJson).jsonObject
        assertEquals(setOf("started_at"), offHeatObj.keys)
        assertEquals(JsonNull, offHeatObj["started_at"])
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

    @Test(expected = ReadOnlyServerException::class)
    fun apiClientRejectsPredictionPatchOnReadOnlyExternalServer() = runTest {
        val apiClient = ThermIqApiClient()
        val server = ConnectedServer(
            baseUrl = externalServer.url("").toString().trimEnd('/'),
            tier = ConnectionTier.EXTERNAL,
            readOnly = true,
        )
        apiClient.updateProbePrediction(server, "probe-1", ProbePredictionPatch(startNow = true))
    }

    @Test
    fun debugModeAndCollapsedStatePersistAcrossTelemetryPolls() = runTest {
        val internalUrl = internalServer.url("").toString().trimEnd('/')
        val repo = InMemoryEndpointSettingsRepository(
            EndpointConfig(
                internalHostsText = internalUrl,
                externalUrl = "",
                unit = TemperatureUnit.F,
            ),
        )
        val vm = ThermIqViewModel(
            settingsRepository = repo,
            discoveryClient = ServerDiscoveryClient(internalTimeoutMs = 250L, externalTimeoutMs = 400L),
            apiClient = ThermIqApiClient(requestTimeoutMs = 400L),
            autoStart = false,
        )

        assertFalse(vm.uiState.value.debugMode)
        assertTrue(vm.uiState.value.collapsedProbeIds.isEmpty())

        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":false}"""))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:00Z")))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":2,"window_seconds":600}"""))

        val server = vm.performDiscovery(null)
        assertNotNull(server)
        assertEquals(1, vm.uiState.value.rollingHistory.size)

        vm.setDebugMode(true)
        assertTrue(vm.uiState.value.debugMode)
        assertTrue(repo.load().debugMode)
        assertNotNull(vm.uiState.value.snapshot)
        assertEquals(1, vm.uiState.value.rollingHistory.size)

        vm.toggleProbeCollapsed("probe-1")
        assertEquals(setOf("probe-1"), vm.uiState.value.collapsedProbeIds)
        assertEquals(setOf("probe-1"), repo.load().collapsedProbeIds)

        // Survives subsequent telemetry refresh (history already cached)
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:02Z")))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        assertTrue(vm.pollOnce(server!!))
        assertEquals(setOf("probe-1"), vm.uiState.value.collapsedProbeIds)

        vm.setAllProbesCollapsed(true)
        assertEquals(setOf("probe-1", "probe-2"), vm.uiState.value.collapsedProbeIds)
        assertEquals(setOf("probe-1", "probe-2"), repo.load().collapsedProbeIds)

        vm.setAllProbesCollapsed(false)
        assertTrue(vm.uiState.value.collapsedProbeIds.isEmpty())
        assertTrue(repo.load().collapsedProbeIds.isEmpty())
    }

    @Test
    fun onHeatAndCookerTempApplyAllSendExactCelsiusPayloads() = runTest {
        val internalUrl = internalServer.url("").toString().trimEnd('/')
        val externalUrl = externalServer.url("").toString().trimEnd('/')
        val repo = InMemoryEndpointSettingsRepository(
            EndpointConfig(
                internalHostsText = internalUrl,
                externalUrl = externalUrl,
                unit = TemperatureUnit.F,
            ),
        )
        val vm = ThermIqViewModel(
            settingsRepository = repo,
            discoveryClient = ServerDiscoveryClient(internalTimeoutMs = 250L, externalTimeoutMs = 400L),
            apiClient = ThermIqApiClient(requestTimeoutMs = 400L),
            autoStart = false,
        )

        // Connect internal with 2 probes
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":false}"""))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:00Z")))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":2,"window_seconds":600}"""))
        assertNotNull(vm.performDiscovery(null))
        // Drain discovery requests (access, telemetry, sessions, history)
        internalServer.takeRequest()
        internalServer.takeRequest()
        internalServer.takeRequest()
        internalServer.takeRequest()

        // 1. Update probe-1 with cooker temp applied to all probes
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"probe_id":"probe-1"}"""))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"probe_id":"probe-2"}"""))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:02Z")))

        vm.updateProbeTarget(
            probeId = "probe-1",
            foodType = "steak",
            targetTempC = 54.44,
            targetAmbientC = 176.67,
            applyCookerToAll = true,
        )
        val req1 = awaitRequest(internalServer)
        assertEquals("PUT", req1.method)
        assertEquals("/api/v1/probes/probe-1/prediction", req1.path)
        val body1 = Json.parseToJsonElement(req1.body.readUtf8()).jsonObject
        assertEquals("steak", body1["food_type"]!!.jsonPrimitive.content)
        assertEquals(54.44, body1["target_temp_c"]!!.jsonPrimitive.double, 0.001)
        assertEquals(176.67, body1["target_ambient_c"]!!.jsonPrimitive.double, 0.001)

        val req2 = awaitRequest(internalServer)
        assertEquals("PUT", req2.method)
        assertEquals("/api/v1/probes/probe-2/prediction", req2.path)
        val body2 = Json.parseToJsonElement(req2.body.readUtf8()).jsonObject
        assertEquals(setOf("target_ambient_c"), body2.keys)
        assertEquals(176.67, body2["target_ambient_c"]!!.jsonPrimitive.double, 0.001)

        // Drain snapshot refresh
        awaitRequest(internalServer)
        awaitNotBusy(vm)

        // 2. Mark probe-1 on heat
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"probe_id":"probe-1"}"""))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:04Z")))
        vm.startProbeOnHeat("probe-1")

        val startReq = awaitRequest(internalServer)
        assertEquals("/api/v1/probes/probe-1/prediction", startReq.path)
        assertEquals("""{"start_now":true}""", startReq.body.readUtf8())
        awaitRequest(internalServer)
        awaitNotBusy(vm)

        // 3. Clear heat start on probe-1
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"probe_id":"probe-1"}"""))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:06Z")))
        vm.clearProbeOnHeat("probe-1")

        val clearReq = awaitRequest(internalServer)
        assertEquals("/api/v1/probes/probe-1/prediction", clearReq.path)
        assertEquals("""{"started_at":null}""", clearReq.body.readUtf8())
        awaitRequest(internalServer)
        awaitNotBusy(vm)

        // 3b. Start all probes on heat
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:07Z")))
        vm.startAllProbesOnHeat()
        val allStartReq = awaitRequest(internalServer)
        assertEquals("POST", allStartReq.method)
        assertEquals("/api/v1/probes/predictions/start", allStartReq.path)
        assertEquals("""{"probe_ids":["probe-1","probe-2"]}""", allStartReq.body.readUtf8())
        awaitRequest(internalServer)
        awaitNotBusy(vm)

        // 4. Fail over to external read-only and verify on-heat/target calls are blocked
        internalServer.enqueue(MockResponse().setResponseCode(503))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":true}"""))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:08Z")))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("null"))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":2,"window_seconds":600}"""))
        val ext = vm.performDiscovery(vm.uiState.value.connectedServer)
        assertNotNull(ext)
        assertTrue(vm.uiState.value.isReadOnly)

        val beforeExtCount = externalServer.requestCount
        vm.startProbeOnHeat("probe-1")
        vm.startAllProbesOnHeat()
        vm.clearProbeOnHeat("probe-1")
        vm.updateProbeTarget("probe-1", "steak", 54.44, 176.67, true)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(beforeExtCount, externalServer.requestCount)
        assertEquals("Action unavailable in external read-only mode.", vm.uiState.value.actionFeedback)
    }

    @Test
    fun historyBackfillFetchesLargerWindowAndPredictionModeRequestsShaftOnExternal() = runTest {
        val externalUrl = externalServer.url("").toString().trimEnd('/')
        val repo = InMemoryEndpointSettingsRepository(
            EndpointConfig(
                internalHostsText = "",
                externalUrl = externalUrl,
                unit = TemperatureUnit.F,
            ),
        )
        val vm = ThermIqViewModel(
            settingsRepository = repo,
            discoveryClient = ServerDiscoveryClient(internalTimeoutMs = 250L, externalTimeoutMs = 400L),
            apiClient = ThermIqApiClient(requestTimeoutMs = 400L),
            autoStart = false,
        )

        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":true}"""))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:00Z")))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("null"))
        externalServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"snapshots":[${twoProbeTelemetryJson("2026-12-20T20:55:00Z")}],"bucket_seconds":2,"window_seconds":600}""",
            ),
        )
        assertNotNull(vm.performDiscovery(null))
        assertEquals(1, vm.uiState.value.serverHistorySnapshots.size)

        // Drain initial 4 requests
        repeat(4) { externalServer.takeRequest() }

        // Expand window to 24h -> triggers fetch with window_seconds=86400
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":128,"window_seconds":86400}"""))
        vm.setChartWindow("24h")
        val hist24h = awaitRequest(externalServer)
        assertEquals("/api/v1/telemetry/history?window_seconds=86400", hist24h.path)
        assertEquals("24h", vm.uiState.value.chartWindow.id)

        // Switch to Prediction mode -> triggers fetch with include_shaft=true
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":2,"window_seconds":600}"""))
        vm.setChartMode(ChartMode.PREDICTION)
        val predHist = awaitRequest(externalServer)
        assertEquals("/api/v1/telemetry/history?window_seconds=600&include_shaft=true", predHist.path)
        assertEquals(ChartMode.PREDICTION, vm.uiState.value.chartMode)
    }

    @Test
    fun eyeChartSettingForcesScrollingAndRequestsShaftHistoryOnExternal() = runTest {
        val externalUrl = externalServer.url("").toString().trimEnd('/')
        val repo = InMemoryEndpointSettingsRepository(
            EndpointConfig(
                internalHostsText = "",
                externalUrl = externalUrl,
                unit = TemperatureUnit.F,
                chartMode = ChartMode.PREDICTION,
            ),
        )
        val vm = ThermIqViewModel(
            settingsRepository = repo,
            discoveryClient = ServerDiscoveryClient(internalTimeoutMs = 250L, externalTimeoutMs = 400L),
            apiClient = ThermIqApiClient(requestTimeoutMs = 400L),
            autoStart = false,
        )

        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"read_only":true}"""))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody(twoProbeTelemetryJson("2026-12-20T21:00:00Z")))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("null"))
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":2,"window_seconds":600}"""))
        assertNotNull(vm.performDiscovery(null))
        repeat(4) { externalServer.takeRequest() }

        // Cannot enable plotEyeChart while enableEyeChartModes is off
        vm.setPlotEyeChart(true)
        assertFalse(vm.uiState.value.plotEyeChart)
        assertEquals(ChartMode.PREDICTION, vm.uiState.value.effectiveChartMode)

        // Enabling eye chart modes + checking Plot the eye chart forces Scrolling mode
        vm.setEnableEyeChartModes(true)
        assertTrue(vm.uiState.value.enableEyeChartModes)
        vm.setPlotEyeChart(true)
        assertTrue(vm.uiState.value.plotEyeChart)
        assertEquals(ChartMode.SCROLLING, vm.uiState.value.effectiveChartMode)

        // Popover requesting 1h shaft history fetches include_shaft=true on external read-only
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":4,"window_seconds":3600}"""))
        vm.requestShaftHistoryWindow(3600)
        val shaftHist = awaitRequest(externalServer)
        assertEquals("/api/v1/telemetry/history?window_seconds=3600&include_shaft=true", shaftHist.path)

        // Disabling eye chart modes clears plotEyeChart and restores underlying Prediction mode
        vm.setEnableEyeChartModes(false)
        assertFalse(vm.uiState.value.enableEyeChartModes)
        assertFalse(vm.uiState.value.plotEyeChart)
        assertEquals(ChartMode.PREDICTION, vm.uiState.value.effectiveChartMode)
    }

    private fun awaitRequest(server: MockWebServer, timeoutMs: Long = 5_000L): RecordedRequest {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            val req = server.takeRequest(25L, TimeUnit.MILLISECONDS)
            if (req != null) return req
        }
        throw AssertionError("Timed out waiting for MockWebServer request after ${timeoutMs}ms")
    }

    private fun awaitNotBusy(vm: ThermIqViewModel, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            if (!vm.uiState.value.isActionBusy) return
            Thread.sleep(10L)
        }
        throw AssertionError("Timed out waiting for ViewModel action to finish")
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
        internalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":2,"window_seconds":600}"""))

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
        externalServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"snapshots":[],"bucket_seconds":2,"window_seconds":600}"""))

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

    private fun twoProbeTelemetryJson(observedAt: String): String =
        """
        {
          "source": "simulator",
          "device_id": "sim-device",
          "observed_at": "$observedAt",
          "probes": [
            {"id": "probe-1", "name": "Probe 1"},
            {"id": "probe-2", "name": "Probe 2"}
          ],
          "readings": [
            {
              "probe_id": "probe-1",
              "sensor_id": "probe-1-core",
              "sensor_type": "food_core",
              "temperature_c": 55.0,
              "measured_at": "$observedAt",
              "quality": "valid"
            },
            {
              "probe_id": "probe-2",
              "sensor_id": "probe-2-core",
              "sensor_type": "food_core",
              "temperature_c": 60.0,
              "measured_at": "$observedAt",
              "quality": "valid"
            }
          ]
        }
        """.trimIndent()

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
