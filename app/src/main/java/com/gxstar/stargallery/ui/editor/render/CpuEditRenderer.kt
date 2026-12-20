package com.gxstar.stargallery.ui.editor.render

import android.graphics.Bitmap
import com.gxstar.stargallery.ui.editor.lut.Lut3D
import com.gxstar.stargallery.ui.editor.model.EditAdjustments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min

/**
 * 与 [EditorShader] 等价、与 [ColorMath] 同一套数学的 CPU 位图处理器：
 * - GPU 离屏导出失败或输出过大时作兜底；
 * - LUT 缩略图的生成。
 *
 * 采用分行带原地读写（不整图复制像素数组），50MP 级别也不翻倍内存。
 */
object CpuEditRenderer {

    private const val BAND_ROWS = 64

    /** 原地处理整张位图（若不透明则 alpha 保持不变；透明像素只处理颜色通道） */
    suspend fun applyInPlace(
        bitmap: Bitmap,
        adjustments: EditAdjustments,
        lut: Lut3D?,
        lutStrength: Float
    ) = withContext(Dispatchers.Default) {
        val w = bitmap.width
        val h = bitmap.height
        val tmp = FloatArray(3)
        var y = 0
        while (y < h) {
            val rows = min(BAND_ROWS, h - y)
            val pixels = IntArray(w * rows)
            bitmap.getPixels(pixels, 0, w, 0, y, w, rows)
            for (i in pixels.indices) {
                val p = pixels[i]
                val a = p ushr 24
                val r = ((p shr 16) and 0xFF) / 255f
                val g = ((p shr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                ColorMath.processRgb(r, g, b, adjustments, lut, lutStrength, tmp)
                pixels[i] = (a shl 24) or (to8(tmp[0]) shl 16) or (to8(tmp[1]) shl 8) or to8(tmp[2])
            }
            bitmap.setPixels(pixels, 0, w, 0, y, w, rows)
            y += rows
        }
    }

    /** 仅套 LUT（缩略图用，强度混合） */
    fun applyLutInPlace(bitmap: Bitmap, lut: Lut3D, strength: Float = 1f) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val tmp = FloatArray(3)
        val t = strength.coerceIn(0f, 1f)
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = p ushr 24
            val r = ((p shr 16) and 0xFF) / 255f
            val g = ((p shr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f
            ColorMath.applyLut(r, g, b, lut, t, tmp)
            pixels[i] = (a shl 24) or (to8(tmp[0]) shl 16) or (to8(tmp[1]) shl 8) or to8(tmp[2])
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    fun to8(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
}
