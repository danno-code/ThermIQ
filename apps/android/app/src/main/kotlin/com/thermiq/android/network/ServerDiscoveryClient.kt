package com.thermiq.android.network

import com.thermiq.android.model.AccessResponse
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

enum class ConnectionTier {
    INTERNAL,
    EXTERNAL,
}

enum class AttemptOutcome {
    CONNECTED,
    TIMEOUT,
    UNREACHABLE,
    INVALID_RESPONSE,
}

data class CandidateAttempt(
    val baseUrl: String,
    val tier: ConnectionTier,
    val outcome: AttemptOutcome,
    val httpStatus: Int? = null,
    val latencyMs: Long = 0L,
)

data class ConnectedServer(
    val baseUrl: String,
    val tier: ConnectionTier,
    val readOnly: Boolean,
)

sealed interface DiscoveryResult {
    data class Connected(
        val server: ConnectedServer,
        val attempts: List<CandidateAttempt>,
    ) : DiscoveryResult

    data class Unreachable(
        val attempts: List<CandidateAttempt>,
    ) : DiscoveryResult
}

/**
 * Discovers the best reachable ThermIQ server by probing `GET /api/access` without redirects.
 * Internal candidates are tried sequentially first; if all fail, external candidates are tried
 * and strictly forced to `readOnly = true`.
 */
class ServerDiscoveryClient(
    baseClient: OkHttpClient = defaultHttpClient(),
    private val internalTimeoutMs: Long = DEFAULT_INTERNAL_TIMEOUT_MS,
    private val externalTimeoutMs: Long = DEFAULT_EXTERNAL_TIMEOUT_MS,
    private val json: Json = defaultJson,
) {
    private val internalClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(internalTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(internalTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(internalTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(internalTimeoutMs + 500L, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private val externalClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(externalTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(externalTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(externalTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(externalTimeoutMs + 1000L, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun discover(
        internalEntries: List<String>,
        externalRaw: String,
    ): DiscoveryResult = withContext(Dispatchers.IO) {
        val attempts = mutableListOf<CandidateAttempt>()

        val internalCandidates = EndpointNormalizer.normalizeInternalCandidates(internalEntries)
        for (baseUrl in internalCandidates) {
            val (attempt, access) = probeCandidate(baseUrl, ConnectionTier.INTERNAL, internalClient)
            attempts.add(attempt)
            if (attempt.outcome == AttemptOutcome.CONNECTED && access != null) {
                return@withContext DiscoveryResult.Connected(
                    server = ConnectedServer(
                        baseUrl = baseUrl,
                        tier = ConnectionTier.INTERNAL,
                        readOnly = access.read_only,
                    ),
                    attempts = attempts,
                )
            }
        }

        val externalCandidates = EndpointNormalizer.normalizeExternalCandidates(externalRaw)
        for (baseUrl in externalCandidates) {
            val (attempt, access) = probeCandidate(baseUrl, ConnectionTier.EXTERNAL, externalClient)
            attempts.add(attempt)
            if (attempt.outcome == AttemptOutcome.CONNECTED && access != null) {
                // External fallback is strictly read-only regardless of server flag.
                return@withContext DiscoveryResult.Connected(
                    server = ConnectedServer(
                        baseUrl = baseUrl,
                        tier = ConnectionTier.EXTERNAL,
                        readOnly = true,
                    ),
                    attempts = attempts,
                )
            }
        }

        DiscoveryResult.Unreachable(attempts = attempts)
    }

    /**
     * Probes only internal candidates to see if the device can promote back from EXTERNAL.
     */
    suspend fun probeInternalUpgrade(internalEntries: List<String>): ConnectedServer? =
        withContext(Dispatchers.IO) {
            val candidates = EndpointNormalizer.normalizeInternalCandidates(internalEntries)
            for (baseUrl in candidates) {
                val (attempt, access) = probeCandidate(baseUrl, ConnectionTier.INTERNAL, internalClient)
                if (attempt.outcome == AttemptOutcome.CONNECTED && access != null) {
                    return@withContext ConnectedServer(
                        baseUrl = baseUrl,
                        tier = ConnectionTier.INTERNAL,
                        readOnly = access.read_only,
                    )
                }
            }
            null
        }

    private fun probeCandidate(
        baseUrl: String,
        tier: ConnectionTier,
        client: OkHttpClient,
    ): Pair<CandidateAttempt, AccessResponse?> {
        val request = Request.Builder()
            .url("$baseUrl/api/access")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()

        val startNanos = System.nanoTime()
        return try {
            client.newCall(request).execute().use { response ->
                val latencyMs = (System.nanoTime() - startNanos) / 1_000_000L
                val code = response.code
                if (code != 200) {
                    return CandidateAttempt(
                        baseUrl = baseUrl,
                        tier = tier,
                        outcome = AttemptOutcome.INVALID_RESPONSE,
                        httpStatus = code,
                        latencyMs = latencyMs,
                    ) to null
                }
                val bodyText = response.body?.string().orEmpty()
                val access = try {
                    json.decodeFromString<AccessResponse>(bodyText)
                } catch (_: SerializationException) {
                    return CandidateAttempt(
                        baseUrl = baseUrl,
                        tier = tier,
                        outcome = AttemptOutcome.INVALID_RESPONSE,
                        httpStatus = code,
                        latencyMs = latencyMs,
                    ) to null
                } catch (_: IllegalArgumentException) {
                    return CandidateAttempt(
                        baseUrl = baseUrl,
                        tier = tier,
                        outcome = AttemptOutcome.INVALID_RESPONSE,
                        httpStatus = code,
                        latencyMs = latencyMs,
                    ) to null
                }
                CandidateAttempt(
                    baseUrl = baseUrl,
                    tier = tier,
                    outcome = AttemptOutcome.CONNECTED,
                    httpStatus = code,
                    latencyMs = latencyMs,
                ) to access
            }
        } catch (_: SocketTimeoutException) {
            val latencyMs = (System.nanoTime() - startNanos) / 1_000_000L
            CandidateAttempt(
                baseUrl = baseUrl,
                tier = tier,
                outcome = AttemptOutcome.TIMEOUT,
                latencyMs = latencyMs,
            ) to null
        } catch (error: IOException) {
            val latencyMs = (System.nanoTime() - startNanos) / 1_000_000L
            val outcome = if (error.message?.contains("timeout", ignoreCase = true) == true) {
                AttemptOutcome.TIMEOUT
            } else {
                AttemptOutcome.UNREACHABLE
            }
            CandidateAttempt(
                baseUrl = baseUrl,
                tier = tier,
                outcome = outcome,
                latencyMs = latencyMs,
            ) to null
        }
    }

    companion object {
        const val DEFAULT_INTERNAL_TIMEOUT_MS = 1_500L
        const val DEFAULT_EXTERNAL_TIMEOUT_MS = 3_000L

        val defaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = false
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
