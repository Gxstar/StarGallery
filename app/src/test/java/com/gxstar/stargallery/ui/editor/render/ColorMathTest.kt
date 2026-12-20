package com.gxstar.stargallery.ui.editor.render

import com.gxstar.stargallery.ui.editor.lut.CubeLutParser
import com.gxstar.stargallery.ui.editor.lut.Lut3D
import com.gxstar.stargallery.ui.editor.model.EditAdjustments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorMathTest {

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-3f) {
        assertEquals(expected.toDouble(), actual.toDouble(), eps.toDouble())
    }

    private fun process(
        r: Float, g: Float, b: Float,
        adj: EditAdjustments = EditAdjustments(),
        lut: Lut3D? = null,
        strength: Float = 1f
    ): FloatArray {
        val out = FloatArray(3)
        ColorMath.processRgb(r, g, b, adj, lut, strength, out)
        return out
    }

    private fun constantLut(r: Float, g: Float, b: Float): Lut3D {
        val data = FloatArray(2 * 2 * 2 * 3)
        for (i in 0 until 8) {
            data[i * 3] = r
            data[i * 3 + 1] = g
            data[i * 3 + 2] = b
        }
        return Lut3D(2, data)
    }

    @Test
    fun srgbLinearRoundTrip() {
        for (v in listOf(0.02f, 0.25f, 0.5f, 0.9f)) {
            val linear = ColorMath.srgbToLinear(v)
            assertClose(v, ColorMath.linearToSrgb(linear), 1e-4f)
        }
        assertClose(0.214041f, ColorMath.srgbToLinear(0.5f), 1e-4f)
    }

    @Test
    fun defaultAdjustments_leaveRgbUnchanged() {
        val out = process(0.2f, 0.5f, 0.8f)
        assertClose(0.2f, out[0], 2e-3f)
        assertClose(0.5f, out[1], 2e-3f)
        assertClose(0.8f, out[2], 2e-3f)
    }

    @Test
    fun exposurePlusOne_roughlyDoublesLinearValue() {
        val out = process(0.5f, 0.5f, 0.5f, EditAdjustments(exposureEv = 1f))
        val expected = ColorMath.linearToSrgb(ColorMath.srgbToLinear(0.5f) * 2f)
        assertClose(expected, out[0], 2e-3f)
        assertTrue(out[0] > 0.5f)
    }

    @Test
    fun exposureMinusOne_darkens() {
        val out = process(0.5f, 0.5f, 0.5f, EditAdjustments(exposureEv = -1f))
        assertTrue(out[0] < 0.5f)
    }

    @Test
    fun saturationMinus100_producesGray() {
        val out = process(0.8f, 0.2f, 0.2f, EditAdjustments(saturation = -100f))
        assertClose(out[0], out[1], 1e-4f)
        assertClose(out[1], out[2], 1e-4f)
    }

    @Test
    fun temperatureWarm_raisesRedRelativeToBlue() {
        val out = process(0.5f, 0.5f, 0.5f, EditAdjustments(temperature = 100f))
        assertTrue(out[0] > out[2])
    }

    @Test
    fun tintPositive_shiftsTowardMagenta() {
        // 正方向 tint 压低绿色增益（品红方向）
        val out = process(0.5f, 0.5f, 0.5f, EditAdjustments(tint = 100f))
        assertTrue(out[1] < out[0])
        assertTrue(out[1] < out[2])
    }

    @Test
    fun highlightsPositive_brightensBrightPixelMoreThanDark() {
        val adj = EditAdjustments(highlights = 100f)
        val dark = process(0.1f, 0.1f, 0.1f, adj)
        val bright = process(0.9f, 0.9f, 0.9f, adj)
        val darkGain = dark[0] - 0.1f
        val brightDelta = bright[0] - 0.9f
        assertTrue(brightDelta > 0f)
        assertTrue(darkGain < brightDelta)
    }

    @Test
    fun shadowsPositive_liftsDarkPixel() {
        val out = process(0.1f, 0.1f, 0.1f, EditAdjustments(shadows = 100f))
        assertTrue(out[0] > 0.1f)
    }

    @Test
    fun contrastZero_isIdentityAtMidGray() {
        // 线性 0.18 对应 sRGB ≈ 0.4614，是设计的对比度枢轴
        val pivotSrgb = ColorMath.linearToSrgb(0.18f)
        val out = process(pivotSrgb, pivotSrgb, pivotSrgb, EditAdjustments(contrast = 100f))
        assertClose(pivotSrgb, out[0], 2e-3f)
    }

    @Test
    fun identityLut_doesNotChangeOutput() {
        val lut = CubeLutParser.identity(17)
        val plain = process(0.3f, 0.55f, 0.8f, EditAdjustments(exposureEv = 0.4f, contrast = 20f))
        val withLut = process(
            0.3f, 0.55f, 0.8f,
            EditAdjustments(exposureEv = 0.4f, contrast = 20f),
            lut = lut, strength = 1f
        )
        assertClose(plain[0], withLut[0], 2e-3f)
        assertClose(plain[1], withLut[1], 2e-3f)
        assertClose(plain[2], withLut[2], 2e-3f)
    }

    @Test
    fun lutStrength_mixesLinearlyWithBase() {
        val lut = constantLut(0.2f, 0.4f, 0.6f)
        // 只考察 LUT 阶段：先用默认调整，让基础值就是输入
        val base = process(0.6f, 0.6f, 0.6f)
        val half = process(0.6f, 0.6f, 0.6f, lut = lut, strength = 0.5f)
        assertClose((base[0] + 0.2f) / 2f, half[0])
        assertClose((base[1] + 0.4f) / 2f, half[1])
        assertClose((base[2] + 0.6f) / 2f, half[2])
    }

    @Test
    fun lutStrengthZero_ignoresLut() {
        val lut = constantLut(0.2f, 0.2f, 0.2f)
        val out = process(0.7f, 0.6f, 0.5f, lut = lut, strength = 0f)
        assertClose(0.7f, out[0])
        assertClose(0.6f, out[1])
        assertClose(0.5f, out[2])
    }

    @Test
    fun applyLut_mixesWithStrength() {
        val lut = constantLut(0f, 0.5f, 1f)
        val out = FloatArray(3)
        ColorMath.applyLut(0.8f, 0.4f, 0.2f, lut, 0.5f, out)
        assertClose(0.4f, out[0])
        assertClose(0.45f, out[1])
        assertClose(0.6f, out[2])
    }
}
