package com.gxstar.stargallery.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShutterSpeedFormatterTest {

    @Test
    fun format_shortExposure_usesUnitFraction() {
        assertEquals("1/500 s", ShutterSpeedFormatter.format(1f / 500f))
        assertEquals("1/60 s", ShutterSpeedFormatter.format(8333f / 500000f))
        assertEquals("1/8000 s", ShutterSpeedFormatter.format(0.000125f))
    }

    @Test
    fun format_nonUnitFraction_fallsBackToDecimal() {
        assertEquals("0.67 s", ShutterSpeedFormatter.format(2f / 3f))
        assertEquals("0.75 s", ShutterSpeedFormatter.format(0.75f))
    }

    @Test
    fun format_longExposure_usesDecimal() {
        assertEquals("1.6 s", ShutterSpeedFormatter.format(1.6f))
        assertEquals("2 s", ShutterSpeedFormatter.format(2f))
    }

    @Test
    fun normalizeDescription_approximatedRational_becomesUnitFraction() {
        assertEquals("1/60 s", ShutterSpeedFormatter.normalizeDescription("8333/500000"))
        assertEquals("1/500 s", ShutterSpeedFormatter.normalizeDescription("1/500"))
    }

    @Test
    fun normalizeDescription_decimalAndSuffixes() {
        assertEquals("1/100 s", ShutterSpeedFormatter.normalizeDescription("0.01"))
        assertEquals("1/60 s", ShutterSpeedFormatter.normalizeDescription("1/60 sec"))
        assertEquals("1 s", ShutterSpeedFormatter.normalizeDescription("1/1"))
        assertNull(ShutterSpeedFormatter.normalizeDescription("unknown"))
    }
}
