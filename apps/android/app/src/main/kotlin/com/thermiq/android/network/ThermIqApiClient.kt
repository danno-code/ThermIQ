package com.thermiq.android.network

import com.thermiq.android.model.CookSessionDto
import com.thermiq.android.model.ProbePreferenceDto
import com.thermiq.android.model.ProbePredictionPatch
import com.thermiq.android.model.ProbePredictionStartRequest
import com.thermiq.android.model.ProbePredictionStateDto
import com.thermiq.android.model.PublicActiveCook
import com.thermiq.android.model.RelayHistoryDto
import com.thermiq.android.model.StartSessionRequest
import com.thermiq.android.model.TelemetrySnapshot
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class ReadOnlyServerException(
    message: String = "Action unavailable in external read-only mode",
) : IllegalStateException(message)

class ThermIqApiException(
    val statusCode: Int,
    message: String,
) : IOException(message)

/**
 * HTTP client for the ThermIQ API. Read-only enforcement is checked locally before issuing
 * any owner/mutating request so external connections can never attempt writes.
 */
class ThermIqApiClient(
    baseClient: OkHttpClient = ServerDiscoveryClient.defaultHttpClient(),
    private val json: Json = ServerDiscoveryClient.defaultJson,
    requestTimeoutMs: Long = 5_000L,
    historyTimeoutMs: Long = 12_000L,
) {
    private val client: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(requestTimeoutMs + 1_000L, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val historyClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(historyTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(historyTimeoutMs + 1_000L, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun fetchTelemetry(baseUrl: String): TelemetrySnapshot = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/api/v1/telemetry")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        val body = executeForBody(request, "Temperature feed unavailable")
        json.decodeFromString<TelemetrySnapshot>(body)
    }

    /**
     * Fetches historical telemetry snapshots from both internal (`:8080`) and read-only external
     * (`:8081`) endpoints.
     */
    suspend fun fetchTelemetryHistory(
        baseUrl: String,
        windowSeconds: Int,
        includeShaft: Boolean = false,
    ): RelayHistoryDto = withContext(Dispatchers.IO) {
        val clamped = windowSeconds.coerceIn(60, 86_400)
        val shaftQuery = if (includeShaft) "&include_shaft=true" else ""
        val request = Request.Builder()
            .url("$baseUrl/api/v1/telemetry/history?window_seconds=$clamped$shaftQuery")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        val body = executeForBody(request, "Telemetry history unavailable", httpClient = historyClient)
        json.decodeFromString<RelayHistoryDto>(body)
    }

    suspend fun fetchPublicActiveCook(baseUrl: String): PublicActiveCook? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/api/v1/view/active-cook")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        val body = executeForBody(request, "Active cook unavailable").trim()
        if (body.isEmpty() || body == "null") {
            null
        } else {
            json.decodeFromString<PublicActiveCook>(body)
        }
    }

    suspend fun fetchSessions(server: ConnectedServer): List<CookSessionDto> = withContext(Dispatchers.IO) {
        requireWritable(server)
        val request = Request.Builder()
            .url("${server.baseUrl}/api/v1/sessions")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        val body = executeForBody(request, "Could not load cook sessions")
        json.decodeFromString<List<CookSessionDto>>(body)
    }

    suspend fun startSession(server: ConnectedServer, name: String): CookSessionDto = withContext(Dispatchers.IO) {
        requireWritable(server)
        val payload = json.encodeToString(StartSessionRequest(name = name.trim()))
        val request = Request.Builder()
            .url("${server.baseUrl}/api/v1/sessions")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBody(request, "Could not start cook")
        json.decodeFromString<CookSessionDto>(body)
    }

    suspend fun finishSession(server: ConnectedServer, sessionId: String): CookSessionDto =
        withContext(Dispatchers.IO) {
            requireWritable(server)
            val encodedId = encodePathSegment(sessionId)
            val request = Request.Builder()
                .url("${server.baseUrl}/api/v1/sessions/$encodedId/finish")
                .header("Accept", "application/json")
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val body = executeForBody(request, "Could not finish cook")
            json.decodeFromString<CookSessionDto>(body)
        }

    suspend fun updateProbePrediction(
        server: ConnectedServer,
        probeId: String,
        patch: ProbePredictionPatch,
    ): ProbePredictionStateDto = withContext(Dispatchers.IO) {
        requireWritable(server)
        val encodedId = encodePathSegment(probeId)
        val payload = patch.toJsonString()
        val request = Request.Builder()
            .url("${server.baseUrl}/api/v1/probes/$encodedId/prediction")
            .header("Accept", "application/json")
            .put(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBody(request, "Could not update probe target")
        json.decodeFromString<ProbePredictionStateDto>(body)
    }

    suspend fun startPredictionsForProbes(
        server: ConnectedServer,
        probeIds: List<String>,
    ): List<ProbePredictionStateDto> = withContext(Dispatchers.IO) {
        requireWritable(server)
        val payload = json.encodeToString(ProbePredictionStartRequest(probe_ids = probeIds))
        val request = Request.Builder()
            .url("${server.baseUrl}/api/v1/probes/predictions/start")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBody(request, "Could not start probes on heat")
        json.decodeFromString<List<ProbePredictionStateDto>>(body)
    }

    suspend fun saveProbePreferences(
        server: ConnectedServer,
        items: List<ProbePreferenceDto>,
    ): List<ProbePreferenceDto> = withContext(Dispatchers.IO) {
        requireWritable(server)
        val payload = json.encodeToString(items)
        val request = Request.Builder()
            .url("${server.baseUrl}/api/v1/probes")
            .header("Accept", "application/json")
            .put(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBody(request, "Could not save probe names")
        json.decodeFromString<List<ProbePreferenceDto>>(body)
    }

    private fun requireWritable(server: ConnectedServer) {
        if (server.readOnly) {
            throw ReadOnlyServerException()
        }
    }

    private fun executeForBody(
        request: Request,
        fallbackError: String,
        httpClient: OkHttpClient = client,
    ): String {
        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = extractErrorDetail(body) ?: "$fallbackError (HTTP ${response.code})"
                throw ThermIqApiException(response.code, detail)
            }
            return body
        }
    }

    private fun extractErrorDetail(body: String): String? =
        try {
            val element = json.parseToJsonElement(body).jsonObject["detail"] ?: return null
            element.jsonPrimitive.content.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }

    private fun encodePathSegment(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8.name()).replace("+", "%20")

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
