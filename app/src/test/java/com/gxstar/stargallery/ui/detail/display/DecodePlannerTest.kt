package com.gxstar.stargallery.ui.detail.display

import org.junit.Assert.assertEquals
import org.junit.Test

class DecodePlannerTest {

    private fun traits(
        avif: Boolean = false,
        jxl: Boolean = false,
        heic: Boolean = false,
        jpeg: Boolean = false,
        raw: Boolean = false,
        knownHdr: Boolean = false
    ) = PhotoDecodeTraits(
        isAvif = avif,
        isJxl = jxl,
        isHeic = heic,
        isJpeg = jpeg,
        isRaw = raw,
        isKnownHdr = knownHdr
    )

    @Test
    fun avif_alwaysUsesAdaptivePath() {
        assertEquals(
            DecodePlan.AVIF_ADAPTIVE,
            DecodePlanner.plan(traits(avif = true, jpeg = true), maxDimension = 4000, hdrEnabled = true)
        )
        assertEquals(
            DecodePlan.AVIF_ADAPTIVE,
            DecodePlanner.plan(traits(avif = true), maxDimension = 800, hdrEnabled = false)
        )
    }

    @Test
    fun jpeg_withHdrEnabled_usesHdrProbeEvenWhenSmall() {
        assertEquals(
            DecodePlan.HDR_PROBE,
            DecodePlanner.plan(traits(jpeg = true), maxDimension = 800, hdrEnabled = true)
        )
    }

    @Test
    fun jpeg_withHdrDisabled_usesSdrGlidePath() {
        assertEquals(
            DecodePlan.SUBSAMPLED,
            DecodePlanner.plan(traits(jpeg = true), maxDimension = 4000, hdrEnabled = false)
        )
        assertEquals(
            DecodePlan.FULL_IMAGE,
            DecodePlanner.plan(traits(jpeg = true), maxDimension = 800, hdrEnabled = false)
        )
    }

    @Test
    fun heicAndKnownHdr_withHdrEnabled_useHdrProbe() {
        assertEquals(
            DecodePlan.HDR_PROBE,
            DecodePlanner.plan(traits(heic = true), maxDimension = 800, hdrEnabled = true)
        )
        assertEquals(
            DecodePlan.HDR_PROBE,
            DecodePlanner.plan(traits(knownHdr = true), maxDimension = 800, hdrEnabled = true)
        )
    }

    @Test
    fun heic_withHdrDisabled_usesSdrPath() {
        assertEquals(
            DecodePlan.SUBSAMPLED,
            DecodePlanner.plan(traits(heic = true), maxDimension = 4000, hdrEnabled = false)
        )
    }

    @Test
    fun jxl_alwaysUsesDirectPath() {
        assertEquals(
            DecodePlan.JXL_DIRECT,
            DecodePlanner.plan(traits(jxl = true), maxDimension = 4000, hdrEnabled = true)
        )
        assertEquals(
            DecodePlan.JXL_DIRECT,
            DecodePlanner.plan(traits(jxl = true), maxDimension = 4000, hdrEnabled = false)
        )
    }

    @Test
    fun rawAndLargeImages_useSubsampling() {
        assertEquals(
            DecodePlan.SUBSAMPLED,
            DecodePlanner.plan(traits(raw = true), maxDimension = 800, hdrEnabled = false)
        )
        assertEquals(
            DecodePlan.SUBSAMPLED,
            DecodePlanner.plan(traits(), maxDimension = DecodePlanner.SUBSAMPLING_THRESHOLD, hdrEnabled = false)
        )
        assertEquals(
            DecodePlan.FULL_IMAGE,
            DecodePlanner.plan(traits(), maxDimension = DecodePlanner.SUBSAMPLING_THRESHOLD - 1, hdrEnabled = false)
        )
    }
}
