package com.thermiq.android.network

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServerDiscoveryClientTest {
    private lateinit var internalPrimary: MockWebServer
    private lateinit var internalSecondary: MockWebServer
    private lateinit var externalServer: MockWebServer
    private lateinit var client: ServerDiscoveryClient

    @Before
    fun setUp() {
        internalPrimary = MockWebServer()
        internalSecondary = MockWebServer()
        externalServer = MockWebServer()
        internalPrimary.start()
        internalSecondary.start()
        externalServer.start()
        client = ServerDiscoveryClient(
            internalTimeoutMs = 250L,
            externalTimeoutMs = 400L,
        )
    }

    @After
    fun tearDown() {
        internalPrimary.shutdown()
        internalSecondary.shutdown()
        externalServer.shutdown()
    }

    @Test
    fun firstInternalReachableStopsDiscoveryWithoutCallingOthers() = runTest {
        internalPrimary.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"read_only":false}"""),
        )

        val result = client.discover(
            internalEntries = listOf(urlOf(internalPrimary), urlOf(internalSecondary)),
            externalRaw = urlOf(externalServer),
        )

        assertTrue(result is DiscoveryResult.Connected)
        val connected = result as DiscoveryResult.Connected
        assertEquals(ConnectionTier.INTERNAL, connected.server.tier)
        assertFalse(connected.server.readOnly)
        assertEquals(urlOf(internalPrimary), connected.server.baseUrl)
        assertEquals(1, connected.attempts.size)
        assertEquals("/api/access", internalPrimary.takeRequest().path)
        assertEquals(0, internalSecondary.requestCount)
        assertEquals(0, externalServer.requestCount)
    }

    @Test
    fun firstInternalTimeoutFallsThroughToSecondInternal() = runTest {
        internalPrimary.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"read_only":false}""")
                .setBodyDelay(900L, TimeUnit.MILLISECONDS),
        )
        internalSecondary.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"read_only":false}"""),
        )

        val result = client.discover(
            internalEntries = listOf(urlOf(internalPrimary), urlOf(internalSecondary)),
            externalRaw = urlOf(externalServer),
        )

        assertTrue(result is DiscoveryResult.Connected)
        val connected = result as DiscoveryResult.Connected
        assertEquals(ConnectionTier.INTERNAL, connected.server.tier)
        assertEquals(urlOf(internalSecondary), connected.server.baseUrl)
        assertEquals(AttemptOutcome.TIMEOUT, connected.attempts[0].outcome)
        assertEquals(AttemptOutcome.CONNECTED, connected.attempts[1].outcome)
        assertEquals(0, externalServer.requestCount)
    }

    @Test
    fun captivePortalRedirectAndHtmlAreRejected() = runTest {
        internalPrimary.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "http://portal.example.net/login"),
        )
        internalSecondary.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("<html><body>Login</body></html>"),
        )
        externalServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"read_only":true}"""),
        )

        val result = client.discover(
            internalEntries = listOf(urlOf(internalPrimary), urlOf(internalSecondary)),
            externalRaw = urlOf(externalServer),
        )

        assertTrue(result is DiscoveryResult.Connected)
        val connected = result as DiscoveryResult.Connected
        assertEquals(ConnectionTier.EXTERNAL, connected.server.tier)
        assertTrue(connected.server.readOnly)
        assertEquals(AttemptOutcome.INVALID_RESPONSE, connected.attempts[0].outcome)
        assertEquals(302, connected.attempts[0].httpStatus)
        assertEquals(AttemptOutcome.INVALID_RESPONSE, connected.attempts[1].outcome)
        assertEquals(AttemptOutcome.CONNECTED, connected.attempts[2].outcome)
    }

    @Test
    fun externalFallbackAlwaysEnforcesReadOnlyEvenIfServerSaysFalse() = runTest {
        internalPrimary.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        externalServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"read_only":false}"""),
        )

        val result = client.discover(
            internalEntries = listOf(urlOf(internalPrimary)),
            externalRaw = urlOf(externalServer),
        )

        assertTrue(result is DiscoveryResult.Connected)
        val connected = result as DiscoveryResult.Connected
        assertEquals(ConnectionTier.EXTERNAL, connected.server.tier)
        assertTrue(connected.server.readOnly)
    }

    @Test
    fun allCandidatesUnreachableReturnsUnreachableWithAttempts() = runTest {
        internalPrimary.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        internalSecondary.enqueue(MockResponse().setResponseCode(502))
        externalServer.enqueue(MockResponse().setResponseCode(404))

        val result = client.discover(
            internalEntries = listOf(urlOf(internalPrimary), urlOf(internalSecondary)),
            externalRaw = urlOf(externalServer),
        )

        assertTrue(result is DiscoveryResult.Unreachable)
        val unreachable = result as DiscoveryResult.Unreachable
        assertEquals(3, unreachable.attempts.size)
        assertEquals(AttemptOutcome.UNREACHABLE, unreachable.attempts[0].outcome)
        assertEquals(AttemptOutcome.INVALID_RESPONSE, unreachable.attempts[1].outcome)
        assertEquals(AttemptOutcome.INVALID_RESPONSE, unreachable.attempts[2].outcome)
    }

    @Test
    fun probeInternalUpgradeReturnsInternalServerWhenRecovered() = runTest {
        internalPrimary.enqueue(MockResponse().setResponseCode(503))
        assertNull(client.probeInternalUpgrade(listOf(urlOf(internalPrimary))))

        internalPrimary.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"read_only":false}"""),
        )
        val upgraded = client.probeInternalUpgrade(listOf(urlOf(internalPrimary)))
        assertNotNull(upgraded)
        assertEquals(ConnectionTier.INTERNAL, upgraded!!.tier)
        assertFalse(upgraded.readOnly)
    }

    private fun urlOf(server: MockWebServer): String =
        server.url("").toString().trimEnd('/')
}
