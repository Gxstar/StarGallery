package com.gxstar.stargallery.ui.editor.render

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import com.gxstar.stargallery.ui.editor.crop.CropGeometryOps
import com.gxstar.stargallery.ui.editor.model.EditGeometry

/**
 * 位图几何变换：翻转 → 顺时针旋转 quarterTurns×90° → 归一化裁剪。
 * 预览和 CPU 导出共用同一套矩阵，保证「预览所见 = 导出所得」。
 */
object EditorBitmapOps {

    /**
     * 源像素坐标 → 输出像素坐标（单次矩阵映射，无需中间位图）。
     * @param outW/outH 目标的像素尺寸，必须与 [CropGeometryOps.outputSize] 对同一几何求得的值一致。
     */
    fun composeSourceToOutput(
        srcW: Int,
        srcH: Int,
        geometry: EditGeometry,
        outW: Int,
        outH: Int
    ): Matrix {
        val display = CropGeometryOps.displaySize(srcW, srcH, geometry.quarterTurns)
        val crop = CropGeometryOps.cropRectOf(geometry)
        val q = CropGeometryOps.normalizeTurns(geometry.quarterTurns)

        val m = Matrix()
        m.postTranslate(-srcW / 2f, -srcH / 2f)
        if (geometry.flipH || geometry.flipV) {
            m.postScale(if (geometry.flipH) -1f else 1f, if (geometry.flipV) -1f else 1f)
        }
        if (q != 0) m.postRotate(q * 90f)
        m.postTranslate(display.width / 2f, display.height / 2f)
        m.postTranslate(-crop.left * display.width, -crop.top * display.height)

        val cropPixelW = crop.width * display.width
        val cropPixelH = crop.height * display.height
        val sx = outW / cropPixelW
        val sy = outH / cropPixelH
        if (kotlin.math.abs(sx - 1f) > 1e-4f || kotlin.math.abs(sy - 1f) > 1e-4f) {
            m.postScale(sx, sy)
        }
        return m
    }

    /**
     * 应用几何变换并输出裁剪后的位图。
     * 几何为默认值时直接返回源位图（不复制）。
     */
    fun applyGeometry(src: Bitmap, geometry: EditGeometry): Bitmap {
        if (geometry.isDefault) return src
        val out = CropGeometryOps.outputSize(src.width, src.height, geometry)
        val dst = createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(dst)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val matrix = composeSourceToOutput(src.width, src.height, geometry, out.width, out.height)
        canvas.drawBitmap(src, matrix, paint)
        return dst
    }

    /** 仅做翻转+旋转（不裁剪）的显示位图，用于裁剪态底图 */
    fun applyDisplayOnly(src: Bitmap, geometry: EditGeometry): Bitmap {
        val full = geometry.copy(cropLeft = 0f, cropTop = 0f, cropRight = 1f, cropBottom = 1f)
        return applyGeometry(src, full)
    }
}
