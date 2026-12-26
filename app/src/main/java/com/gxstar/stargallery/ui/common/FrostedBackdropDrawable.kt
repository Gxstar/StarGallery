package com.gxstar.stargallery.ui.common

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.roundToInt

/**
 * 信息卡毛玻璃背板：画「底层画面的真实高斯模糊」+ 压暗 + 半透明染色。
 *
 * 用于 BottomSheetDialog 这种独立窗口：窗口里无法直接对后面的 Activity 画面做实时模糊，
 * 所以在弹窗打开时抓一张底层详情页的缩略截图、离屏做高斯模糊，再按**屏幕坐标**对齐绘制。
 * 面板拖动/重排时每次 draw 重新取 host 的屏幕位置，背板始终与下方照片对齐。
 *
 * 相比 LiquidGlassView + 不透明衬底：没有了意义不明的纯色底，模糊画面仍透出柔和色彩，
 * 但高频细节已被抹平，76% 染色足以保证小字清晰。
 */
class FrostedBackdropDrawable(
    private val host: View,
    private val cornerRadius: Float,
    /** 底部圆角：底部贴屏幕边的 sheet 面板传 0（只保留顶部圆角） */
    private val bottomCornerRadius: Float = cornerRadius
) : Drawable() {

    /** 8 值圆角表（tl, tr, br, bl 各 x/y），支持四角与底部不同 */
    private val radii = floatArrayOf(
        cornerRadius, cornerRadius,
        cornerRadius, cornerRadius,
        bottomCornerRadius, bottomCornerRadius,
        bottomCornerRadius, bottomCornerRadius
    )
    private val borderRadii = FloatArray(8)
    private val borderPath = Path()

    private var backdrop: Bitmap? = null
    private var backdropScale = 1f
    private var backdropOriginX = 0
    private var backdropOriginY = 0

    private var tintColor = Color.TRANSPARENT
    private var dimColor = Color.TRANSPARENT
    private var borderColor = Color.TRANSPARENT
    private var borderWidth = 0f

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clipPath = Path()
    private val boundsF = RectF()
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val screenLoc = IntArray(2)

    fun setColors(tint: Int, dim: Int, border: Int, borderWidth: Float) {
        tintColor = tint
        dimColor = dim
        borderColor = border
        this.borderWidth = borderWidth
        invalidateSelf()
    }

    fun setBackdrop(bitmap: Bitmap, scale: Float, originX: Int, originY: Int) {
        backdrop = bitmap
        backdropScale = scale
        backdropOriginX = originX
        backdropOriginY = originY
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width()
        val h = bounds.height()
        if (w <= 0 || h <= 0) return

        boundsF.set(bounds)
        clipPath.reset()
        clipPath.addRoundRect(boundsF, radii, Path.Direction.CW)

        canvas.withClip(clipPath) {
            val bmp = backdrop
            if (bmp != null && !bmp.isRecycled) {
                host.getLocationOnScreen(screenLoc)
                val sx = (screenLoc[0] - backdropOriginX) * backdropScale
                val sy = (screenLoc[1] - backdropOriginY) * backdropScale
                val sw = w * backdropScale
                val sh = h * backdropScale
                val bmpW = bmp.width.toFloat()
                val bmpH = bmp.height.toFloat()
                val sx0 = sx.coerceIn(0f, bmpW)
                val sy0 = sy.coerceIn(0f, bmpH)
                val sx1 = (sx + sw).coerceIn(0f, bmpW)
                val sy1 = (sy + sh).coerceIn(0f, bmpH)
                if (sx1 > sx0 && sy1 > sy0 && sw > 0f && sh > 0f) {
                    srcRect.set(sx0.toInt(), sy0.toInt(), sx1.toInt(), sy1.toInt())
                    dstRect.set(
                        ((sx0 - sx) / sw * w).roundToInt(),
                        ((sy0 - sy) / sh * h).roundToInt(),
                        ((sx1 - sx) / sw * w).roundToInt(),
                        ((sy1 - sy) / sh * h).roundToInt()
                    )
                    drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
                }
            }

            if (Color.alpha(dimColor) > 0) drawColor(dimColor)
            if (Color.alpha(tintColor) > 0) drawColor(tintColor)
        }

        if (borderWidth > 0f && Color.alpha(borderColor) > 0) {
            borderPaint.color = borderColor
            borderPaint.strokeWidth = borderWidth
            val inset = borderWidth / 2f
            boundsF.inset(inset, inset)
            for (i in 0 until 8) {
                borderRadii[i] = (radii[i] - inset).coerceAtLeast(0f)
            }
            borderPath.reset()
            borderPath.addRoundRect(boundsF, borderRadii, Path.Direction.CW)
            canvas.drawPath(borderPath, borderPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        bitmapPaint.alpha = alpha
        borderPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bitmapPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 轻量离屏高斯近似：对下采样后的小图做 3 趟可分离盒式模糊（滑动窗口，O(n)）。
 * 240~260px 宽的小图 3 趟耗时只有几毫秒，适合在后台线程现算。
 */
internal object FastBlur {

    fun blur(source: Bitmap, radius: Int): Bitmap {
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val temp = IntArray(w * h)
        val r = radius.coerceAtLeast(1)
        repeat(3) {
            blurHorizontal(pixels, temp, w, h, r)
            blurVertical(temp, pixels, w, h, r)
        }
        val out = createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun blurHorizontal(input: IntArray, output: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (y in 0 until h) {
            val base = y * w
            var a = 0; var red = 0; var green = 0; var blue = 0
            for (i in -r..r) {
                val p = input[base + i.coerceIn(0, w - 1)]
                a += (p ushr 24) and 0xFF
                red += (p shr 16) and 0xFF
                green += (p shr 8) and 0xFF
                blue += p and 0xFF
            }
            for (x in 0 until w) {
                output[base + x] = (((a / div) shl 24) or
                        ((red / div) shl 16) or
                        ((green / div) shl 8) or
                        (blue / div))
                val outP = input[base + (x - r).coerceIn(0, w - 1)]
                val inP = input[base + (x + r + 1).coerceIn(0, w - 1)]
                a += ((inP ushr 24) and 0xFF) - ((outP ushr 24) and 0xFF)
                red += ((inP shr 16) and 0xFF) - ((outP shr 16) and 0xFF)
                green += ((inP shr 8) and 0xFF) - ((outP shr 8) and 0xFF)
                blue += (inP and 0xFF) - (outP and 0xFF)
            }
        }
    }

    private fun blurVertical(input: IntArray, output: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (x in 0 until w) {
            var a = 0; var red = 0; var green = 0; var blue = 0
            for (i in -r..r) {
                val p = input[i.coerceIn(0, h - 1) * w + x]
                a += (p ushr 24) and 0xFF
                red += (p shr 16) and 0xFF
                green += (p shr 8) and 0xFF
                blue += p and 0xFF
            }
            for (y in 0 until h) {
                output[y * w + x] = (((a / div) shl 24) or
                        ((red / div) shl 16) or
                        ((green / div) shl 8) or
                        (blue / div))
                val outP = input[(y - r).coerceIn(0, h - 1) * w + x]
                val inP = input[(y + r + 1).coerceIn(0, h - 1) * w + x]
                a += ((inP ushr 24) and 0xFF) - ((outP ushr 24) and 0xFF)
                red += ((inP shr 16) and 0xFF) - ((outP shr 16) and 0xFF)
                green += ((inP shr 8) and 0xFF) - ((outP shr 8) and 0xFF)
                blue += (inP and 0xFF) - (outP and 0xFF)
            }
        }
    }
}
