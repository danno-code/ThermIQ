package com.thermiq.android.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointNormalizerTest {
    @Test
    fun parseInternalHostsSplitsAndTrimsEntries() {
        val raw = " 192.168.1.100 , 100.64.0.10;\n10.0.2.2:8080\r\n   "
        assertEquals(
            listOf("192.168.1.100", "100.64.0.10", "10.0.2.2:8080"),
            EndpointNormalizer.parseInternalHosts(raw),
        )
    }

    @Test
    fun normalizeInternalCandidatesDefaultsSchemeAndPort8080() {
        val normalized = EndpointNormalizer.normalizeInternalCandidates(
            listOf(
                "192.168.1.100",
                "http://192.168.1.100/",
                "100.64.0.10",
                "http://thermiq.local:9090/",
                "https://lan.example.net",
                "  ",
            ),
        )
        assertEquals(
            listOf(
                "http://192.168.1.100:8080",
                "http://100.64.0.10:8080",
                "http://thermiq.local:9090",
                "https://lan.example.net:8080",
            ),
            normalized,
        )
    }

    @Test
    fun normalizeInternalCandidatesSupportsIpv6Literals() {
        val normalized = EndpointNormalizer.normalizeInternalCandidates(
            listOf("[::1]", "http://[fd00::1]:8085/"),
        )
        assertEquals(
            listOf("http://[::1]:8080", "http://[fd00::1]:8085"),
            normalized,
        )
    }

    @Test
    fun normalizeExternalCandidatesExpandsPortlessUrlTo8081ThenStandardPort() {
        val normalized = EndpointNormalizer.normalizeExternalCandidates("http://thermiq.example.net/")
        assertEquals(
            listOf(
                "http://thermiq.example.net:8081",
                "http://thermiq.example.net",
            ),
            normalized,
        )
    }

    @Test
    fun normalizeExternalCandidatesPreservesExplicitPort() {
        val normalized = EndpointNormalizer.normalizeExternalCandidates("https://thermiq.example.net:8443/")
        assertEquals(listOf("https://thermiq.example.net:8443"), normalized)
    }

    @Test
    fun normalizeExternalCandidatesReturnsEmptyWhenBlank() {
        assertTrue(EndpointNormalizer.normalizeExternalCandidates("   ").isEmpty())
    }
}
