package com.gxstar.stargallery.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoInfoFormatterTest {

    @Test
    fun resolveFormatName_handlesCommonAndRawTypes() {
        assertEquals("JPG", PhotoInfoFormatter.resolveFormatName("image/jpeg"))
        assertEquals("HEIC", PhotoInfoFormatter.resolveFormatName("image/heic"))
        assertEquals("WebP", PhotoInfoFormatter.resolveFormatName("image/webp"))
        assertEquals("DNG", PhotoInfoFormatter.resolveFormatName("image/x-adobe-dng"))
        assertEquals("RAW", PhotoInfoFormatter.resolveFormatName("image/x-fuji-rsf"))
        assertEquals("视频", PhotoInfoFormatter.resolveFormatName("video/mp4"))
        assertEquals("AVIF", PhotoInfoFormatter.resolveFormatName("image/avif"))
    }

    @Test
    fun formatFileSize_scalesUnits() {
        assertEquals("0 B", PhotoInfoFormatter.formatFileSize(0))
        assertEquals("512 B", PhotoInfoFormatter.formatFileSize(512))
        assertEquals("1.5 KB", PhotoInfoFormatter.formatFileSize(1536))
        assertEquals("2.5 MB", PhotoInfoFormatter.formatFileSize(2_600_000))
    }

    @Test
    fun formatLutText_combinesNameAndOpacity() {
        assertNull(PhotoInfoFormatter.formatLutText(null, 80))
        assertNull(PhotoInfoFormatter.formatLutText("   ", 80))
        assertEquals("秋日暖阳", PhotoInfoFormatter.formatLutText(" 秋日暖阳 ", 120))
        assertEquals("青橙 (65%)", PhotoInfoFormatter.formatLutText("青橙", 65))
        assertEquals("胶片 (0%)", PhotoInfoFormatter.formatLutText("胶片", 0))
    }

    @Test
    fun formatCameraDisplay_deduplicatesMakeInModel() {
        assertNull(PhotoInfoFormatter.formatCameraDisplay(null, null))
        assertEquals("Xiaomi", PhotoInfoFormatter.formatCameraDisplay("Xiaomi", null))
        assertEquals("Xiaomi 17", PhotoInfoFormatter.formatCameraDisplay("Xiaomi", "Xiaomi 17"))
        assertEquals("Xiaomi 17", PhotoInfoFormatter.formatCameraDisplay("Xiaomi", "17"))
        assertEquals("Xiaomi LUMIX", PhotoInfoFormatter.formatCameraDisplay("Xiaomi", "LUMIX"))
    }

    @Test
    fun formatResolution_andAperture_andExposure() {
        assertEquals("4096 × 3072  •  12.6 MP", PhotoInfoFormatter.formatResolution(4096, 3072))
        assertEquals("f/1.7", PhotoInfoFormatter.formatAperture(1.7f))
        assertEquals("+0.00 EV", PhotoInfoFormatter.formatExposureCompensation(0f))
        assertEquals("-0.67 EV", PhotoInfoFormatter.formatExposureCompensation(-0.67f))
    }

    @Test
    fun resolveMeteringMode_respectsLocale() {
        assertEquals("Center weighted average", PhotoInfoFormatter.resolveMeteringMode("Center weighted average", false))
        assertEquals("中央重点", PhotoInfoFormatter.resolveMeteringMode("Center weighted average", true))
        assertEquals("Custom", PhotoInfoFormatter.resolveMeteringMode("Custom", true))
    }

    @Test
    fun dmsFormatting_includesHemisphere() {
        assertEquals("30°45'0.0\"", PhotoInfoFormatter.decimalToDms(30.75))
        assertEquals("30°45'0.0\" N  106°30'0.0\" E", PhotoInfoFormatter.buildDmsText(30.75, 106.5))
        assertEquals("30°45'0.0\" S  106°30'0.0\" W", PhotoInfoFormatter.buildDmsText(-30.75, -106.5))
    }
}
