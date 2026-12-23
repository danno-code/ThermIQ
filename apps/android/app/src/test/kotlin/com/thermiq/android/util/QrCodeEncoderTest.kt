package com.thermiq.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeEncoderTest {
    @Test
    fun encodesPartyUrlWithValidFinderPatternsAndDarkModule() {
        val qr = QrCodeEncoder.encode("http://thermiq.example.net:8081/?view=party")
        assertTrue(qr.version in 3..6)
        assertEquals(17 + qr.version * 4, qr.size)
        for ((r0, c0) in listOf(0 to 0, 0 to qr.size - 7, qr.size - 7 to 0)) {
            assertTrue(qr.modules[r0][c0])
            assertTrue(qr.modules[r0 + 6][c0 + 6])
            assertTrue(qr.modules[r0 + 3][c0 + 3])
            assertFalse(qr.modules[r0 + 1][c0 + 1])
        }
        assertTrue(qr.modules[qr.size - 8][8])
    }
}
