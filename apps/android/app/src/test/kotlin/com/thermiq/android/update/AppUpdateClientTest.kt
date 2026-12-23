package com.thermiq.android.update

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class AppUpdateClientTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private val testSecret = "s".repeat(64)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = Files.createTempDirectory("thermiq_update_test").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun checkForUpdateSignsRequestAndHandlesNoUpdateOrNewerVersion() = runTest {
        val fixedTs = 1_700_000_000L
        val client = AppUpdateClient(
            updateSecret = testSecret,
            currentVersionCode = 2,
            updatesDirProvider = { tempDir },
            clockSeconds = { fixedTs },
        )
        val baseUrl = server.url("").toString().trimEnd('/')

        // 204 -> null
        server.enqueue(MockResponse().setResponseCode(204))
        assertNull(client.checkForUpdate(baseUrl))
        val req1 = server.takeRequest()
        assertEquals("/api/v1/app/update", req1.path)
        assertEquals(fixedTs.toString(), req1.getHeader(AppUpdateClient.HEADER_TS))
        assertEquals(client.signGet("/api/v1/app/update", fixedTs), req1.getHeader(AppUpdateClient.HEADER_SIG))

        // Same version -> null
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"version_code":2,"version_name":"0.2.0","sha256":"${"a".repeat(64)}","size_bytes":10,"published_at":"2026-12-23T00:00:00Z","release_notes":""}""",
            ),
        )
        assertNull(client.checkForUpdate(baseUrl))

        // Newer version -> manifest
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"version_code":3,"version_name":"0.2.1","sha256":"${"b".repeat(64)}","size_bytes":25,"published_at":"2026-12-23T01:00:00Z","release_notes":"OTA test"}""",
            ),
        )
        val manifest = client.checkForUpdate(baseUrl)
        assertNotNull(manifest)
        assertEquals(3, manifest?.version_code)
        assertEquals("0.2.1", manifest?.version_name)
    }

    @Test
    fun checkForUpdateThrowsOn404OrBlankSecretSkipsGracefully() = runTest {
        val unconfigured = AppUpdateClient(updateSecret = "", currentVersionCode = 2)
        assertFalse(unconfigured.isConfigured)
        assertNull(unconfigured.checkForUpdate(server.url("").toString()))
        assertEquals(0, server.requestCount)

        val client = AppUpdateClient(updateSecret = testSecret, currentVersionCode = 2)
        server.enqueue(MockResponse().setResponseCode(404))
        try {
            client.checkForUpdate(server.url("").toString())
            fail("Expected IOException on 404")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun downloadUpdateVerifiesSha256AndCleansUpOnMismatch() = runTest {
        val client = AppUpdateClient(
            updateSecret = testSecret,
            currentVersionCode = 2,
            updatesDirProvider = { tempDir },
            clockSeconds = { 1_700_000_000L },
        )
        val payload = "PK\u0003\u0004fake-apk-bytes-123456".toByteArray()
        val manifest = AppUpdateManifest(
            version_code = 3,
            version_name = "0.2.1",
            sha256 = sha256Hex(payload),
            size_bytes = payload.size.toLong(),
            published_at = "2026-12-23T01:00:00Z",
        )
        val baseUrl = server.url("").toString().trimEnd('/')

        // Valid download succeeds
        val progresses = mutableListOf<Int>()
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
        val downloaded = client.downloadUpdate(baseUrl, manifest) { progresses.add(it) }
        assertTrue(downloaded.exists())
        assertArrayEquals(payload, downloaded.readBytes())
        assertEquals(100, progresses.last())

        // Corrupted download throws and leaves no .part file
        val badManifest = manifest.copy(version_code = 4, sha256 = "0".repeat(64))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
        try {
            client.downloadUpdate(baseUrl, badManifest)
            fail("Expected IOException on SHA-256 mismatch")
        } catch (_: IOException) {
            // expected
        }
        assertFalse(File(tempDir, "thermiq-4.apk").exists())
        assertFalse(File(tempDir, "thermiq-4.apk.part").exists())
    }
}
