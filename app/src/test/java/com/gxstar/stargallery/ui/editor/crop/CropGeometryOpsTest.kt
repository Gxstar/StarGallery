package com.gxstar.stargallery.ui.editor.crop

import com.gxstar.stargallery.ui.editor.model.EditGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CropGeometryOpsTest {

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-4f) {
        assertEquals(expected.toDouble(), actual.toDouble(), eps.toDouble())
    }

    private fun assertRect(expected: NormRect, actual: NormRect, eps: Float = 1e-4f) {
        assertClose(expected.left, actual.left, eps)
        assertClose(expected.top, actual.top, eps)
        assertClose(expected.right, actual.right, eps)
        assertClose(expected.bottom, actual.bottom, eps)
    }

    @Test
    fun normalizeTurns_wrapsNegativeAndLargeValues() {
        assertEquals(0, CropGeometryOps.normalizeTurns(4))
        assertEquals(3, CropGeometryOps.normalizeTurns(-1))
        assertEquals(1, CropGeometryOps.normalizeTurns(5))
    }

    @Test
    fun displaySize_swapsForOddTurns() {
        assertEquals(SizeI(4, 3), CropGeometryOps.displaySize(4, 3, 0))
        assertEquals(SizeI(3, 4), CropGeometryOps.displaySize(4, 3, 1))
        assertEquals(SizeI(4, 3), CropGeometryOps.displaySize(4, 3, 2))
        assertEquals(SizeI(3, 4), CropGeometryOps.displaySize(4, 3, 3))
    }

    @Test
    fun mapPoint_rotatesClockwise() {
        // 90° 顺时针：源图左上 (0.2,0.3) → 显示坐标 (1-v, u) = (0.7,0.2)
        assertEquals(0.7f to 0.2f, CropGeometryOps.mapPoint(0.2f, 0.3f, false, false, 1))
        assertEquals(0.8f to 0.7f, CropGeometryOps.mapPoint(0.2f, 0.3f, false, false, 2))
        assertEquals(0.3f to 0.8f, CropGeometryOps.mapPoint(0.2f, 0.3f, false, false, 3))
        assertEquals(0.8f to 0.3f, CropGeometryOps.mapPoint(0.2f, 0.3f, true, false, 0))
    }

    @Test
    fun inverseMapPoint_roundTripsForAllFlipAndTurnCombos() {
        val u = 0.23f
        val v = 0.71f
        for (q in 0..3) {
            for (flipH in listOf(false, true)) {
                for (flipV in listOf(false, true)) {
                    val (x, y) = CropGeometryOps.mapPoint(u, v, flipH, flipV, q)
                    val (uu, vv) = CropGeometryOps.inverseMapPoint(x, y, flipH, flipV, q)
                    assertClose(u, uu)
                    assertClose(v, vv)
                }
            }
        }
    }

    @Test
    fun rotate90_keepsCropOnSameContent() {
        val geometry = EditGeometry(
            cropLeft = 0.1f, cropTop = 0.2f, cropRight = 0.7f, cropBottom = 0.6f
        )
        val rotated = CropGeometryOps.rotate90(geometry)
        assertEquals(1, rotated.quarterTurns)
        // 旧矩形四角经 (u,v)->(1-v,u) 映射后的包围框
        assertRect(NormRect(0.4f, 0.1f, 0.8f, 0.7f), CropGeometryOps.cropRectOf(rotated))
    }

    @Test
    fun rotate90_fourTimes_restoresCrop() {
        var g = EditGeometry(cropLeft = 0.1f, cropTop = 0.2f, cropRight = 0.7f, cropBottom = 0.6f)
        repeat(4) { g = CropGeometryOps.rotate90(g) }
        assertEquals(0, g.quarterTurns)
        assertRect(NormRect(0.1f, 0.2f, 0.7f, 0.6f), CropGeometryOps.cropRectOf(g))
    }

    @Test
    fun flipHorizontal_usesScreenOrientation() {
        // 0° 时水平翻转 = flipH
        val even = CropGeometryOps.flipHorizontal(EditGeometry())
        assertTrue(even.flipH)
        assertFalse(even.flipV)

        // 旋转 90° 后屏幕水平翻转 = 源坐标系的 flipV（交换翻转标记）
        val odd = CropGeometryOps.flipHorizontal(EditGeometry(quarterTurns = 1))
        assertFalse(odd.flipH)
        assertTrue(odd.flipV)
    }

    @Test
    fun flipTwice_restoresGeometryAndCrop() {
        val original = EditGeometry(
            cropLeft = 0.15f, cropTop = 0.25f, cropRight = 0.65f, cropBottom = 0.85f,
            quarterTurns = 1
        )
        val once = CropGeometryOps.flipHorizontal(original)
        val twice = CropGeometryOps.flipHorizontal(once)
        assertEquals(original.quarterTurns, twice.quarterTurns)
        assertEquals(original.flipH, twice.flipH)
        assertEquals(original.flipV, twice.flipV)
        assertRect(CropGeometryOps.cropRectOf(original), CropGeometryOps.cropRectOf(twice))

        val vTwice = CropGeometryOps.flipVertical(CropGeometryOps.flipVertical(original))
        assertRect(CropGeometryOps.cropRectOf(original), CropGeometryOps.cropRectOf(vTwice))
    }

    @Test
    fun fitRatioRect_centersMaxBoxInsideImage() {
        // 宽高比 2:1 的图里取 1:1 → 宽 0.5 居中
        assertRect(
            NormRect(0.25f, 0f, 0.75f, 1f),
            CropGeometryOps.fitRatioRect(2f, 1f)
        )
        // 2:1 的图里取 4:1 → 宽占满，高 0.5 居中
        assertRect(
            NormRect(0f, 0.25f, 1f, 0.75f),
            CropGeometryOps.fitRatioRect(2f, 4f)
        )
        assertRect(NormRect.FULL, CropGeometryOps.fitRatioRect(2f, null))
    }

    @Test
    fun outputSize_followsRotationAndCrop() {
        val full = CropGeometryOps.outputSize(400, 300, EditGeometry(quarterTurns = 1))
        assertEquals(SizeI(300, 400), full)

        val cropped = CropGeometryOps.outputSize(
            400, 300,
            EditGeometry(
                cropLeft = 0.25f, cropTop = 0.25f, cropRight = 0.75f, cropBottom = 0.75f,
                quarterTurns = 0
            )
        )
        assertEquals(SizeI(200, 150), cropped)
    }

    @Test
    fun cropAspect_reflectsDisplayPixels() {
        val aspect = CropGeometryOps.cropAspect(
            200, 100, NormRect(0f, 0f, 0.5f, 0.5f)
        )
        assertClose(2f, aspect)
    }

    @Test
    fun nearlyEqual_detectsSmallDifference() {
        assertTrue(CropGeometryOps.nearlyEqual(NormRect(0f, 0f, 1f, 1f), NormRect(0f, 0f, 1f, 1f)))
        assertFalse(CropGeometryOps.nearlyEqual(NormRect(0f, 0f, 1f, 1f), NormRect(0f, 0f, 0.9f, 1f)))
    }
}
