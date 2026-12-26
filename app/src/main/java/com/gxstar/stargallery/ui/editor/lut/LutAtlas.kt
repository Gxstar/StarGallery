package com.gxstar.stargallery.ui.editor.lut

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Color
import kotlin.math.ceil
import kotlin.math.sqrt

/** GPU 采样用的 LUT 图集：cols×rows 个 N×N 切片平铺到一张位图 */
data class LutAtlasData(
    val bitmap: Bitmap,
    val size: Int,
    val cols: Int,
    val rows: Int
)

object LutAtlas {

    /**
     * 把 3D LUT 打成 2D 图集（ARGB_8888，每片 N×N）。
     * 切片序号 k = b 通道：第 b 片位于 (col = b % cols, row = b / cols)，片内 (r, g) 对应像素 (x = col*N + r, y = row*N + g)。
     */
    fun create(lut: Lut3D): LutAtlasData {
        val n = lut.size
        val cols = ceil(sqrt(n.toDouble())).toInt().coerceAtLeast(1)
        val rows = (n + cols - 1) / cols
        val w = cols * n
        val h = rows * n
        val pixels = IntArray(w * h) { Color.BLACK }
        for (b in 0 until n) {
            val col = b % cols
            val row = b / cols
            for (g in 0 until n) {
                val y = row * n + g
                for (r in 0 until n) {
                    val idx = (r + g * n + b * n * n) * 3
                    val red = encode(lut.data[idx])
                    val green = encode(lut.data[idx + 1])
                    val blue = encode(lut.data[idx + 2])
                    pixels[y * w + col * n + r] = Color.rgb(red, green, blue)
                }
            }
        }
        val bitmap = createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return LutAtlasData(bitmap, n, cols, rows)
    }

    fun encode(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
}
