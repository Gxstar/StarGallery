package com.gxstar.stargallery.ui.editor.lut

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CubeLutParserTest {

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-3f) {
        assertEquals(expected.toDouble(), actual.toDouble(), eps.toDouble())
    }

    private val identity2Cube = """
        # simple identity cube
        TITLE "Identity 2"
        LUT_3D_SIZE 2
        DOMAIN_MIN 0.0 0.0 0.0
        DOMAIN_MAX 1.0 1.0 1.0

        0 0 0   # black
        1 0 0
        0 1 0
        1 1 0
        0 0 1
        1 0 1
        0 1 1
        1 1 1   # white
    """.trimIndent()

    @Test
    fun parse_identityCube_samplesIdentity() {
        val lut = CubeLutParser.parse(identity2Cube)
        assertEquals(2, lut.size)
        val out = FloatArray(3)
        lut.sample(0.3f, 0.6f, 0.9f, out)
        assertClose(0.3f, out[0])
        assertClose(0.6f, out[1])
        assertClose(0.9f, out[2])
    }

    @Test
    fun parse_dataIsStoredRFastestThenGThenB() {
        val lut = CubeLutParser.parse(identity2Cube)
        // index (r=1,g=0,b=0) → (1,0,0)
        assertEquals(1f, lut.data[3], 1e-6f)
        assertEquals(0f, lut.data[4], 1e-6f)
        // index (r=0,g=0,b=1) → data offset 4*3 = 12, blue=1
        assertEquals(1f, lut.data[14], 1e-6f)
    }

    @Test
    fun parse_missingSize_throws() {
        assertThrows(LutParseException::class.java) {
            CubeLutParser.parse("0 0 0\n1 1 1")
        }
    }

    @Test
    fun parse_rowCountMismatch_throws() {
        val tooFew = "LUT_3D_SIZE 2\n0 0 0\n1 0 0\n"
        assertThrows(LutParseException::class.java) { CubeLutParser.parse(tooFew) }

        val tooMany = identity2Cube + "\n1 1 1\n"
        assertThrows(LutParseException::class.java) { CubeLutParser.parse(tooMany) }
    }

    @Test
    fun parse_tooManyRowsAfterDataStarts_throws() {
        // 数据段内出现多余行（包含看起来像数值的内容）
        val text = "LUT_3D_SIZE 2\n" + "0 0 0\n".repeat(9)
        assertThrows(LutParseException::class.java) { CubeLutParser.parse(text) }
    }

    @Test
    fun parse_nonFiniteOrNonNumeric_throws() {
        val nan = "LUT_3D_SIZE 2\nNaN 0 0\n" + "0 0 0\n".repeat(7)
        assertThrows(LutParseException::class.java) { CubeLutParser.parse(nan) }
        val garbage = "LUT_3D_SIZE 2\nabc 0 0\n" + "0 0 0\n".repeat(7)
        assertThrows(LutParseException::class.java) { CubeLutParser.parse(garbage) }
    }

    @Test
    fun parse_both3dAnd1dSize_throws() {
        val text = "LUT_3D_SIZE 2\nLUT_1D_SIZE 2\n" + "0 0 0\n".repeat(8)
        assertThrows(LutParseException::class.java) { CubeLutParser.parse(text) }
    }

    @Test
    fun parse_invalidSize_throws() {
        assertThrows(LutParseException::class.java) {
            CubeLutParser.parse("LUT_3D_SIZE 1\n0 0 0")
        }
        assertThrows(LutParseException::class.java) {
            CubeLutParser.parse("LUT_3D_SIZE 129\n" + "0 0 0\n".repeat(129 * 129 * 129))
        }
    }

    @Test
    fun parse_valuesAreClampedToUnitRange() {
        val text = "LUT_3D_SIZE 2\n" +
            "-0.5 0.5 2.0\n".repeat(8)
        val lut = CubeLutParser.parse(text)
        assertEquals(0f, lut.data[0], 1e-6f)
        assertEquals(1f, lut.data[2], 1e-6f)
    }

    @Test
    fun parse_1dLut_resamplesTo33Cube() {
        val text = """
            LUT_1D_SIZE 2
            0 0 0
            1 1 1
        """.trimIndent()
        val lut = CubeLutParser.parse(text)
        assertEquals(CubeLutParser.FALLBACK_SIZE, lut.size)
        val out = FloatArray(3)
        lut.sample(0.25f, 0.5f, 0.75f, out)
        assertClose(0.25f, out[0])
        assertClose(0.5f, out[1])
        assertClose(0.75f, out[2])
    }

    @Test
    fun parse_domainIsNormalizedToUnitRange() {
        // 输入域 [0,2]：标准域 x 对应原表 (x-0)/2
        val text = """
            LUT_3D_SIZE 2
            DOMAIN_MIN 0 0 0
            DOMAIN_MAX 2 2 2
            0 0 0
            1 1 1
            0 0 0
            1 1 1
            0 0 0
            1 1 1
            0 0 0
            1 1 1
        """.trimIndent()
        val lut = CubeLutParser.parse(text)
        val out = FloatArray(3)
        // 标准输入 0.5 → 原表位置 0.25 → 输出 0.25
        lut.sample(0.5f, 0.5f, 0.5f, out)
        assertClose(0.25f, out[0], 2e-2f)
        // 标准输入 1.0 → 原表位置 0.5 → 输出 0.5
        lut.sample(1f, 1f, 1f, out)
        assertClose(0.5f, out[0], 2e-2f)
    }

    @Test
    fun resample_largeLutTo33_preservesIdentity() {
        val big = CubeLutParser.identity(70)
        val small = CubeLutParser.resample(big, 33)
        assertEquals(33, small.size)
        val out = FloatArray(3)
        small.sample(0.42f, 0.55f, 0.77f, out)
        assertClose(0.42f, out[0])
        assertClose(0.55f, out[1])
        assertClose(0.77f, out[2])
    }

    @Test
    fun sample_clampsOutOfRangeInput() {
        val lut = CubeLutParser.identity(17)
        val out = FloatArray(3)
        lut.sample(-1f, 2f, 0.5f, out)
        assertClose(0f, out[0])
        assertClose(1f, out[1])
        assertClose(0.5f, out[2])
    }

    @Test
    fun parse_titleAndCommentsAreIgnored() {
        val text = """
            # leading comment
            TITLE    "Warm Look"
            LUT_3D_SIZE 2
            # mid comment
            0 0 0
            1 0 0
            0 1 0
            1 1 0
            0 0 1
            1 0 1
            0 1 1
            1 1 1
        """.trimIndent()
        val lut = CubeLutParser.parse(text)
        assertEquals(2, lut.size)
        assertTrue(lut.data.isNotEmpty())
    }
}
