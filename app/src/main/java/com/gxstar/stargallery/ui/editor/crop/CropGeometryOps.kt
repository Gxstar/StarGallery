package com.gxstar.stargallery.ui.editor.crop

import com.gxstar.stargallery.ui.editor.model.EditGeometry
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 归一化裁剪矩形（显示方向坐标系，0..1） */
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun clamp(): NormRect {
        val l = left.coerceIn(0f, 1f)
        val t = top.coerceIn(0f, 1f)
        val r = right.coerceIn(0f, 1f)
        val b = bottom.coerceIn(0f, 1f)
        // 保证左<右、上<下（极端情况下给一个最小宽高兜底）
        val cl = min(l, max(0f, r - MIN_NORM_SIZE))
        val ct = min(t, max(0f, b - MIN_NORM_SIZE))
        val cr = max(r, min(1f, cl + MIN_NORM_SIZE))
        val cb = max(b, min(1f, ct + MIN_NORM_SIZE))
        return NormRect(cl, ct, cr, cb)
    }

    companion object {
        const val MIN_NORM_SIZE = 1e-4f
        val FULL = NormRect(0f, 0f, 1f, 1f)
    }
}

data class SizeI(val width: Int, val height: Int)

/**
 * 裁剪 / 旋转 / 翻转的纯几何运算（不依赖 Android 图形类，JVM 单测可直接跑）。
 *
 * 坐标约定：
 * - 源归一化坐标 (u,v) 为 upright 源图（EXIF 已应用）上的位置；
 * - 显示归一化坐标 (x,y) 为 flipH/flipV → 顺时针旋转 quarterTurns×90° 之后的画面坐标；
 * - EditGeometry 的 cropLeft/Top/Right/Bottom 都是显示坐标系下的归一化值。
 */
object CropGeometryOps {

    fun normalizeTurns(turns: Int): Int = ((turns % 4) + 4) % 4

    /** 源图在旋转后的显示尺寸（像素） */
    fun displaySize(srcW: Int, srcH: Int, quarterTurns: Int): SizeI {
        val q = normalizeTurns(quarterTurns)
        return if (q % 2 == 1) SizeI(srcH, srcW) else SizeI(srcW, srcH)
    }

    /** 源归一化 → 显示归一化 */
    fun mapPoint(u: Float, v: Float, flipH: Boolean, flipV: Boolean, quarterTurns: Int): Pair<Float, Float> {
        var uu = if (flipH) 1f - u else u
        var vv = if (flipV) 1f - v else v
        return when (normalizeTurns(quarterTurns)) {
            0 -> uu to vv
            1 -> (1f - vv) to uu
            2 -> (1f - uu) to (1f - vv)
            else -> vv to (1f - uu)
        }
    }

    /** 显示归一化 → 源归一化（mapPoint 的逆变换） */
    fun inverseMapPoint(x: Float, y: Float, flipH: Boolean, flipV: Boolean, quarterTurns: Int): Pair<Float, Float> {
        val (uu, vv) = when (normalizeTurns(quarterTurns)) {
            0 -> x to y
            1 -> y to (1f - x)
            2 -> (1f - x) to (1f - y)
            else -> (1f - y) to x
        }
        val u = if (flipH) 1f - uu else uu
        val v = if (flipV) 1f - vv else vv
        return u to v
    }

    /** 把 [from] 显示坐标系下的矩形映射到 [to] 显示坐标系 */
    fun transformRect(rect: NormRect, from: EditGeometry, to: EditGeometry): NormRect {
        val pts = floatArrayOf(
            rect.left, rect.top,
            rect.right, rect.top,
            rect.right, rect.bottom,
            rect.left, rect.bottom
        )
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var i = 0
        while (i < pts.size) {
            val (u, v) = inverseMapPoint(pts[i], pts[i + 1], from.flipH, from.flipV, from.quarterTurns)
            val (nx, ny) = mapPoint(u, v, to.flipH, to.flipV, to.quarterTurns)
            minX = min(minX, nx); maxX = max(maxX, nx)
            minY = min(minY, ny); maxY = max(maxY, ny)
            i += 2
        }
        return NormRect(minX, minY, maxX, maxY).clamp()
    }

    fun cropRectOf(geometry: EditGeometry): NormRect =
        NormRect(geometry.cropLeft, geometry.cropTop, geometry.cropRight, geometry.cropBottom)

    fun withCrop(geometry: EditGeometry, rect: NormRect): EditGeometry {
        val c = rect.clamp()
        return geometry.withCrop(c.left, c.top, c.right, c.bottom)
    }

    /** 顺时针旋转 90°：裁剪框跟随内容一起旋转（不漂移） */
    fun rotate90(geometry: EditGeometry): EditGeometry {
        val newGeo = geometry.copy(quarterTurns = normalizeTurns(geometry.quarterTurns + 1))
        return withCrop(newGeo, transformRect(cropRectOf(geometry), geometry, newGeo))
    }

    /**
     * 以「屏幕显示方向」为准的水平翻转。
     * 由于 flipH/flipV 作用在旋转之前的源坐标系，旋转 90°/270° 时需要换取另一个翻转标记。
     */
    fun flipHorizontal(geometry: EditGeometry): EditGeometry {
        val q = normalizeTurns(geometry.quarterTurns)
        val newGeo = if (q % 2 == 0) geometry.copy(flipH = !geometry.flipH) else geometry.copy(flipV = !geometry.flipV)
        return withCrop(newGeo, transformRect(cropRectOf(geometry), geometry, newGeo))
    }

    /** 以「屏幕显示方向」为准的垂直翻转 */
    fun flipVertical(geometry: EditGeometry): EditGeometry {
        val q = normalizeTurns(geometry.quarterTurns)
        val newGeo = if (q % 2 == 0) geometry.copy(flipV = !geometry.flipV) else geometry.copy(flipH = !geometry.flipH)
        return withCrop(newGeo, transformRect(cropRectOf(geometry), geometry, newGeo))
    }

    /**
     * 按比例求最大适配框（居中于整幅图像）。
     * [ratio] 为裁剪结果的像素宽高比（w/h）；null = 自由比例 → 整幅。
     */
    fun fitRatioRect(imageAspect: Float, ratio: Float?): NormRect {
        if (ratio == null || ratio <= 0f || imageAspect <= 0f) return NormRect.FULL
        val nw: Float
        val nh: Float
        if (ratio >= imageAspect) {
            nw = 1f
            nh = imageAspect / ratio
        } else {
            nh = 1f
            nw = ratio / imageAspect
        }
        val l = (1f - nw) / 2f
        val t = (1f - nh) / 2f
        return NormRect(l, t, l + nw, t + nh)
    }

    /** 给定显示方向像素尺寸与裁剪框，计算导出像素尺寸（至少 1px） */
    fun outputPixelSize(displayW: Int, displayH: Int, crop: NormRect): SizeI {
        val w = (crop.width * displayW).roundToInt().coerceAtLeast(1)
        val h = (crop.height * displayH).roundToInt().coerceAtLeast(1)
        return SizeI(w, h)
    }

    /** 整条几何链的输出尺寸（基于 upright 源图宽高） */
    fun outputSize(srcW: Int, srcH: Int, geometry: EditGeometry): SizeI {
        val display = displaySize(srcW, srcH, geometry.quarterTurns)
        return outputPixelSize(display.width, display.height, cropRectOf(geometry))
    }

    /** 给定裁剪框与显示尺寸，裁剪结果的像素宽高比 */
    fun cropAspect(displayW: Int, displayH: Int, crop: NormRect): Float {
        val w = crop.width * displayW
        val h = crop.height * displayH
        return if (h <= 0f) 1f else w / h
    }

    /** 两个裁剪框是否几乎一致 */
    fun nearlyEqual(a: NormRect, b: NormRect, eps: Float = 1e-4f): Boolean =
        abs(a.left - b.left) < eps && abs(a.top - b.top) < eps &&
            abs(a.right - b.right) < eps && abs(a.bottom - b.bottom) < eps
}
