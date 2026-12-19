package com.gxstar.stargallery.ui.detail.display

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayModeResolverTest {

    @Test
    fun hdrEnabled_hdrContent_resolvesHdr() {
        val traits = DisplayTraits(isHdr = true, isWideGamut = true)
        assertEquals(
            DisplayMode.HDR,
            DisplayModeResolver.resolveTraits(traits, hdrEnabled = true, allowWide = true)
        )
    }

    @Test
    fun hdrDisabled_hdrWideContent_keepsWideColor() {
        val traits = DisplayTraits(isHdr = true, isWideGamut = true)
        assertEquals(
            DisplayMode.WIDE,
            DisplayModeResolver.resolveTraits(traits, hdrEnabled = false, allowWide = true)
        )
    }

    @Test
    fun hdrDisabled_hdrSrgbContent_fallsBackToDefault() {
        val traits = DisplayTraits(isHdr = true, isWideGamut = false)
        assertEquals(
            DisplayMode.DEFAULT,
            DisplayModeResolver.resolveTraits(traits, hdrEnabled = false, allowWide = true)
        )
    }

    @Test
    fun hdrEnabled_wideSdrContent_resolvesWide() {
        assertEquals(
            DisplayMode.WIDE,
            DisplayModeResolver.resolveTraits(DisplayTraits(false, true), hdrEnabled = true, allowWide = true)
        )
    }

    @Test
    fun sdrSrgbContent_resolvesDefault() {
        assertEquals(
            DisplayMode.DEFAULT,
            DisplayModeResolver.resolveTraits(DisplayTraits(false, false), hdrEnabled = true, allowWide = true)
        )
    }

    @Test
    fun allowWideDisabled_forcesDefault() {
        assertEquals(
            DisplayMode.DEFAULT,
            DisplayModeResolver.resolveTraits(DisplayTraits(false, true), hdrEnabled = true, allowWide = false)
        )
        assertEquals(
            DisplayMode.DEFAULT,
            DisplayModeResolver.resolveTraits(DisplayTraits(true, true), hdrEnabled = false, allowWide = false)
        )
    }

    @Test
    fun applyPolicy_downgradesHdrOnlyWhenDisabled() {
        assertEquals(
            DisplayMode.DEFAULT,
            DisplayModeResolver.applyPolicy(DisplayMode.HDR, hdrEnabled = false)
        )
        assertEquals(
            DisplayMode.HDR,
            DisplayModeResolver.applyPolicy(DisplayMode.HDR, hdrEnabled = true)
        )
        assertEquals(
            DisplayMode.WIDE,
            DisplayModeResolver.applyPolicy(DisplayMode.WIDE, hdrEnabled = false)
        )
        assertEquals(
            DisplayMode.DEFAULT,
            DisplayModeResolver.applyPolicy(DisplayMode.WIDE, hdrEnabled = true, allowWide = false)
        )
    }
}
