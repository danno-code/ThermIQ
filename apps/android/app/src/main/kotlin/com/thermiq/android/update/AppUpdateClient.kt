package com.thermiq.android.update

import com.thermiq.android.BuildConfig
import com.thermiq.android.network.ServerDiscoveryClient
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
data class AppUpdateManifest(
    val version_code: Int,
    val version_name: String,
    val sha256: String,
    val size_bytes: Long,
    val published_at: String,
    val release_notes: String = "",
)

sealed interface AppUpdateUiState {
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data class UpToDate(val checkedAtMs: Long) : AppUpdateUiState
    data class Available(
        val manifest: AppUpdateManifest,
        val dismissed: Boolean = false,
    ) : AppUpdateUiState

    data class Downloading(
        val manifest: AppUpdateManifest,
        val progressPct: Int,
    ) : AppUpdateUiState

    data class AwaitingInstallPermission(
        val manifest: AppUpdateManifest,
        val apkFile: File,
    ) : AppUpdateUiState

    data class ReadyToInstall(
        val manifest: AppUpdateManifest,
        val apkFile: File,
    ) : AppUpdateUiState

    data class Error(
        val message: String,
        val manifest: AppUpdateManifest? = null,
    ) : AppUpdateUiState
}

/**
 * Checks and downloads updates from the self-hosted ThermIQ RPi server (`:8080` or `:8081`).
 *
 * Every request is authenticated with a time-bounded HMAC-SHA256 signature so un-sideloaded
 * browsers and scanners on `:8081` receive HTTP 404. Downloaded APKs are verified against exact
 * `size_bytes` and `sha256` before being handed to Android's PackageInstaller.
 */
class AppUpdateClient(
    private val updateSecret: String = "",
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val updatesDirProvider: (() -> File)? = null,
    baseClient: OkHttpClient = ServerDiscoveryClient.defaultHttpClient(),
    private val json: Json = ServerDiscoveryClient.defaultJson,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    val isConfigured: Boolean
        get() = updateSecret.length >= MIN_SECRET_LEN

    private val checkClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val downloadClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun signGet(path: String, tsSeconds: Long): String {
        val canonical = "GET\n$path\n$tsSeconds\n".toByteArray(StandardCharsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(updateSecret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(canonical).toHexLower()
    }

    /**
     * Checks `<baseUrl>/api/v1/app/update`.
     * Returns the newer [AppUpdateManifest], or `null` if no update is published (`204`),
     * the installed version is already current, or update signing is unconfigured.
     */
    suspend fun checkForUpdate(baseUrl: String): AppUpdateManifest? = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext null
        val ts = clockSeconds()
        val sig = signGet(UPDATE_CHECK_PATH, ts)
        val normalizedBase = baseUrl.trimEnd('/')
        val request = Request.Builder()
            .url("$normalizedBase$UPDATE_CHECK_PATH")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header(HEADER_TS, ts.toString())
            .header(HEADER_SIG, sig)
            .get()
            .build()

        checkClient.newCall(request).execute().use { response ->
            when (response.code) {
                204 -> null
                404 -> throw IOException("Update endpoint unavailable or secret mismatch (404)")
                200 -> {
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) {
                        null
                    } else {
                        val manifest = json.decodeFromString<AppUpdateManifest>(body)
                        if (manifest.version_code > currentVersionCode) manifest else null
                    }
                }
                else -> throw IOException("Update check failed (HTTP ${response.code})")
            }
        }
    }

    /**
     * Streams `<baseUrl>/api/v1/app/update/apk` into the app cache directory, verifying exact
     * byte count and SHA-256 digest before renaming the temp file into place.
     */
    suspend fun downloadUpdate(
        baseUrl: String,
        manifest: AppUpdateManifest,
        onProgress: (Int) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        if (!isConfigured) {
            throw IOException("App updater is not configured in this build")
        }
        val updatesDir = updatesDirProvider?.invoke()
            ?: throw IOException("Updates cache directory unavailable")
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            throw IOException("Could not create update cache directory")
        }

        val expectedSha = manifest.sha256.trim().lowercase()
        val finalApk = File(updatesDir, "thermiq-${manifest.version_code}.apk")
        val partApk = File(updatesDir, "thermiq-${manifest.version_code}.apk.part")
        if (partApk.exists()) {
            partApk.delete()
        }

        val ts = clockSeconds()
        val sig = signGet(UPDATE_APK_PATH, ts)
        val normalizedBase = baseUrl.trimEnd('/')
        val request = Request.Builder()
            .url("$normalizedBase$UPDATE_APK_PATH")
            .header("Accept", "application/vnd.android.package-archive")
            .header("Cache-Control", "no-store")
            .header(HEADER_TS, ts.toString())
            .header(HEADER_SIG, sig)
            .get()
            .build()

        try {
            downloadClient.newCall(request).execute().use { response ->
                if (response.code != 200) {
                    throw IOException("Update download failed (HTTP ${response.code})")
                }
                val body = response.body ?: throw IOException("Empty update download response")
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var totalRead = 0L
                var lastPct = -1
                val expectedBytes = manifest.size_bytes.coerceAtLeast(1L)

                body.byteStream().use { input ->
                    partApk.outputStream().use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            totalRead += read
                            if (totalRead > MAX_APK_BYTES) {
                                throw IOException("Downloaded APK exceeds safety limit")
                            }
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            val pct = ((totalRead * 100L) / expectedBytes).toInt().coerceIn(0, 99)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }

                if (totalRead != manifest.size_bytes) {
                    throw IOException("Update size mismatch (got $totalRead, expected ${manifest.size_bytes})")
                }
                val actualSha = digest.digest().toHexLower()
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IOException("Update SHA-256 verification failed")
                }
            }

            if (finalApk.exists()) {
                finalApk.delete()
            }
            if (!partApk.renameTo(finalApk)) {
                partApk.copyTo(finalApk, overwrite = true)
                partApk.delete()
            }
            onProgress(100)
            finalApk
        } catch (error: Exception) {
            if (partApk.exists()) {
                partApk.delete()
            }
            throw error
        }
    }

    private fun ByteArray.toHexLower(): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    companion object {
        const val UPDATE_CHECK_PATH = "/api/v1/app/update"
        const val UPDATE_APK_PATH = "/api/v1/app/update/apk"
        const val HEADER_TS = "X-ThermIQ-Update-Ts"
        const val HEADER_SIG = "X-ThermIQ-Update-Sig"
        private const val MIN_SECRET_LEN = 32
        private const val MAX_APK_BYTES = 64L * 1024L * 1024L
    }
}
