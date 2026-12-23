package com.thermiq.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeGridLayoutTest {
    @Test
    fun pixelTabletLandscapeAdaptsUpToFourAcross() {
        // Pixel Tablet landscape: ~1280x800dp (sw800)
        assertEquals(1, computeProbeGridColumns(1280, 800, isLandscape = true, probeCount = 0))
        assertEquals(1, computeProbeGridColumns(1280, 800, isLandscape = true, probeCount = 1))
        assertEquals(2, computeProbeGridColumns(1280, 800, isLandscape = true, probeCount = 2))
        assertEquals(3, computeProbeGridColumns(1280, 800, isLandscape = true, probeCount = 3))
        assertEquals(4, computeProbeGridColumns(1280, 800, isLandscape = true, probeCount = 4))
        assertEquals(4, computeProbeGridColumns(1280, 800, isLandscape = true, probeCount = 5))
    }

    @Test
    fun pixelTabletPortraitStaysTwoAcross() {
        // Pixel Tablet portrait: ~800x1280dp (sw800)
        assertEquals(1, computeProbeGridColumns(800, 800, isLandscape = false, probeCount = 1))
        assertEquals(2, computeProbeGridColumns(800, 800, isLandscape = false, probeCount = 2))
        assertEquals(2, computeProbeGridColumns(800, 800, isLandscape = false, probeCount = 3))
        assertEquals(2, computeProbeGridColumns(800, 800, isLandscape = false, probeCount = 4))
    }

    @Test
    fun phonePortraitIsSingleAndPhoneLandscapeIsMaxTwo() {
        // Pixel 11 Pro portrait (< 600dp)
        assertEquals(1, computeProbeGridColumns(412, 412, isLandscape = false, probeCount = 3))
        // Pixel 11 Pro landscape (sw412, width ~915dp)
        assertEquals(2, computeProbeGridColumns(915, 412, isLandscape = true, probeCount = 3))
        assertEquals(2, computeProbeGridColumns(915, 412, isLandscape = true, probeCount = 4))
    }
}
