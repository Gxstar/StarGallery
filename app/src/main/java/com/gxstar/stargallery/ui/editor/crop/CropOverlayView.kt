package com.gxstar.stargallery.ui.editor.crop

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 裁剪框交互层：
 * - 四角 L 形手柄 + 四边中点短条 + 框内拖动；框外 55% 黑遮罩 + 3×3 九宫格；
 * - 支持自由比例与锁定比例（[setAspectRatio]），最小边 64dp；
 * - 回调归一化裁剪框（相对 [setImageRect] 传入的图像显示区域）。
 */
class CropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    var onChangeStart: (() -> Unit)? = null
    var onCropChanged: ((NormRect) -> Unit)? = null
    var onChangeEnd: (() -> Unit)? = null

    private val imageRect = RectF()
    private val crop = RectF()
    private var aspectRatio: Float? = null

    private val minSize = 64f * density
    private val hitRadius = 26f * density
    private val edgeHit = 18f * density
    private val cornerLen = 18f * density
    private val borderWidth = 1.5f * density
    private val handleWidth = 3f * density

    private val maskPaint = Paint().apply { color = 0x8C000000.toInt(); style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = borderWidth
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = handleWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var activeHandle = HANDLE_NONE
    private var downX = 0f
    private var downY = 0f
    private val startCrop = RectF()

    /** 当前裁剪框对应的锁定比例（宽/高），null = 自由 */
    fun setAspectRatio(ratio: Float?) {
        aspectRatio = ratio?.takeIf { it > 0f }
    }

    fun currentAspectRatio(): Float? = aspectRatio

    /** 设置图像实际显示区域（fitCenter 后）并更新裁剪框位置 */
    fun setImageRect(rect: RectF, normalized: NormRect) {
        imageRect.set(rect)
        setNormalizedCrop(normalized)
    }

    fun setNormalizedCrop(n: NormRect) {
        if (imageRect.width() <= 0f || imageRect.height() <= 0f) return
        crop.set(
            imageRect.left + n.left.coerceIn(0f, 1f) * imageRect.width(),
            imageRect.top + n.top.coerceIn(0f, 1f) * imageRect.height(),
            imageRect.left + n.right.coerceIn(0f, 1f) * imageRect.width(),
            imageRect.top + n.bottom.coerceIn(0f, 1f) * imageRect.height()
        )
        invalidate()
    }

    fun currentNormalizedCrop(): NormRect {
        if (imageRect.width() <= 0f || imageRect.height() <= 0f) return NormRect.FULL
        return NormRect(
            ((crop.left - imageRect.left) / imageRect.width()).coerceIn(0f, 1f),
            ((crop.top - imageRect.top) / imageRect.height()).coerceIn(0f, 1f),
            ((crop.right - imageRect.left) / imageRect.width()).coerceIn(0f, 1f),
            ((crop.bottom - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)
        )
    }

    /** 把当前裁剪框调整成指定比例的最大适配框（居中于当前框/图像中心） */
    fun applyRatioCentered(ratio: Float?) {
        if (imageRect.width() <= 0f || imageRect.height() <= 0f) return
        aspectRatio = ratio?.takeIf { it > 0f }
        if (aspectRatio == null) {
            crop.set(imageRect)
        } else {
            val r = aspectRatio!!
            val imgAspect = imageRect.width() / imageRect.height()
            val nw: Float
            val nh: Float
            if (r >= imgAspect) {
                nw = imageRect.width()
                nh = nw / r
            } else {
                nh = imageRect.height()
                nw = nh * r
            }
            val cx = imageRect.centerX()
            val cy = imageRect.centerY()
            crop.set(cx - nw / 2f, cy - nh / 2f, cx + nw / 2f, cy + nh / 2f)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (crop.width() <= 0f || crop.height() <= 0f) return

        // 框外遮罩（整层）
        canvas.drawRect(0f, 0f, width.toFloat(), crop.top, maskPaint)
        canvas.drawRect(0f, crop.bottom, width.toFloat(), height.toFloat(), maskPaint)
        canvas.drawRect(0f, crop.top, crop.left, crop.bottom, maskPaint)
        canvas.drawRect(crop.right, crop.top, width.toFloat(), crop.bottom, maskPaint)

        // 九宫格
        for (i in 1..2) {
            val x = crop.left + crop.width() * i / 3f
            val y = crop.top + crop.height() * i / 3f
            canvas.drawLine(x, crop.top, x, crop.bottom, gridPaint)
            canvas.drawLine(crop.left, y, crop.right, y, gridPaint)
        }

        // 边框
        canvas.drawRect(crop, borderPaint)

        // 四角 L 形手柄
        val len = min(cornerLen, min(crop.width(), crop.height()) / 3f)
        drawCorner(canvas, crop.left, crop.top, 1f, 1f, len)
        drawCorner(canvas, crop.right, crop.top, -1f, 1f, len)
        drawCorner(canvas, crop.left, crop.bottom, 1f, -1f, len)
        drawCorner(canvas, crop.right, crop.bottom, -1f, -1f, len)

        // 四边中点短条
        val half = min(12f * density, min(crop.width(), crop.height()) / 4f)
        val cy = crop.centerY()
        val cx = crop.centerX()
        canvas.drawLine(crop.left, cy - half, crop.left, cy + half, handlePaint)
        canvas.drawLine(crop.right, cy - half, crop.right, cy + half, handlePaint)
        canvas.drawLine(cx - half, crop.top, cx + half, crop.top, handlePaint)
        canvas.drawLine(cx - half, crop.bottom, cx + half, crop.bottom, handlePaint)
    }

    private fun drawCorner(canvas: Canvas, x: Float, y: Float, dirX: Float, dirY: Float, len: Float) {
        canvas.drawLine(x, y, x + dirX * len, y, handlePaint)
        canvas.drawLine(x, y, x, y + dirY * len, handlePaint)
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (crop.width() <= 0f || crop.height() <= 0f || !isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val handle = hitTest(event.x, event.y)
                if (handle == HANDLE_NONE) return false
                activeHandle = handle
                downX = event.x
                downY = event.y
                startCrop.set(crop)
                parent?.requestDisallowInterceptTouchEvent(true)
                onChangeStart?.invoke()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeHandle == HANDLE_NONE) return false
                applyDrag(event.x - downX, event.y - downY)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle == HANDLE_NONE) return false
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    applyDrag(event.x - downX, event.y - downY)
                }
                activeHandle = HANDLE_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                onChangeEnd?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTest(x: Float, y: Float): Int {
        fun near(px: Float, py: Float) = abs(x - px) <= hitRadius && abs(y - py) <= hitRadius
        if (near(crop.left, crop.top)) return HANDLE_TL
        if (near(crop.right, crop.top)) return HANDLE_TR
        if (near(crop.right, crop.bottom)) return HANDLE_BR
        if (near(crop.left, crop.bottom)) return HANDLE_BL

        val inYBand = y >= crop.top - edgeHit && y <= crop.bottom + edgeHit
        val inXBand = x >= crop.left - edgeHit && x <= crop.right + edgeHit
        if (inYBand && abs(x - crop.left) <= edgeHit) return HANDLE_LEFT
        if (inYBand && abs(x - crop.right) <= edgeHit) return HANDLE_RIGHT
        if (inXBand && abs(y - crop.top) <= edgeHit) return HANDLE_TOP
        if (inXBand && abs(y - crop.bottom) <= edgeHit) return HANDLE_BOTTOM
        if (crop.contains(x, y)) return HANDLE_MOVE
        return HANDLE_NONE
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val b = imageRect
        val s = startCrop
        val ratio = aspectRatio
        when (activeHandle) {
            HANDLE_MOVE -> {
                val nl = (s.left + dx).coerceIn(b.left, max(b.left, b.right - s.width()))
                val nt = (s.top + dy).coerceIn(b.top, max(b.top, b.bottom - s.height()))
                crop.set(nl, nt, nl + s.width(), nt + s.height())
            }
            HANDLE_LEFT, HANDLE_RIGHT -> resizeHorizontalEdge(s, dx, ratio, b)
            HANDLE_TOP, HANDLE_BOTTOM -> resizeVerticalEdge(s, dy, ratio, b)
            else -> resizeCorner(s, dx, dy, ratio, b)
        }
        invalidate()
        onCropChanged?.invoke(currentNormalizedCrop())
    }

    private fun resizeCorner(s: RectF, dx: Float, dy: Float, ratio: Float?, b: RectF) {
        val leftSide = activeHandle == HANDLE_TL || activeHandle == HANDLE_BL
        val topSide = activeHandle == HANDLE_TL || activeHandle == HANDLE_TR
        val anchorX = if (leftSide) s.right else s.left
        val anchorY = if (topSide) s.bottom else s.top
        val movingX = if (leftSide) s.left else s.right
        val movingY = if (topSide) s.top else s.bottom
        val dirX = if (movingX < anchorX) -1f else 1f
        val dirY = if (movingY < anchorY) -1f else 1f

        val maxW = if (dirX > 0) b.right - anchorX else anchorX - b.left
        val maxH = if (dirY > 0) b.bottom - anchorY else anchorY - b.top
        val minW = min(minSize, maxW)
        val minH = min(minSize, maxH)

        var w = abs(movingX + dx - anchorX).coerceIn(minW, maxW)
        var h = abs(movingY + dy - anchorY).coerceIn(minH, maxH)

        if (ratio != null) {
            if (abs(dx) >= abs(dy)) h = w / ratio else w = h * ratio
            val minRatioW = max(minSize, minSize * ratio)
            val minRatioH = max(minSize, minSize / ratio)
            if (w < minRatioW) { w = minRatioW; h = w / ratio }
            if (h < minRatioH) { h = minRatioH; w = h * ratio }
            if (w > maxW) { w = maxW; h = w / ratio }
            if (h > maxH) { h = maxH; w = h * ratio }
            // 二次兜底（比例极端时）
            w = w.coerceIn(min(minRatioW, maxW), maxW)
            h = (w / ratio).coerceIn(min(minRatioH, maxH), maxH)
        }

        val left = if (dirX > 0) anchorX else anchorX - w
        val top = if (dirY > 0) anchorY else anchorY - h
        crop.set(left, top, left + w, top + h)
    }

    private fun resizeHorizontalEdge(s: RectF, dx: Float, ratio: Float?, b: RectF) {
        val leftEdge = activeHandle == HANDLE_LEFT
        val anchorX = if (leftEdge) s.right else s.left
        val dir = if (leftEdge) -1f else 1f
        val maxW = if (leftEdge) anchorX - b.left else b.right - anchorX
        val minW = min(minSize, maxW)
        val rawW = abs((if (leftEdge) s.left else s.right) + dx - anchorX)
        var w = rawW.coerceIn(minW, maxW)
        if (ratio == null) {
            val left = if (dir > 0) anchorX else anchorX - w
            crop.set(left, s.top, left + w, s.bottom)
            return
        }
        val cy = s.centerY()
        val maxH = 2f * min(cy - b.top, b.bottom - cy).coerceAtLeast(minSize / 2f)
        val maxWByRatio = maxH * ratio
        w = min(w, maxWByRatio)
        var h = w / ratio
        val minH = min(minSize, maxH)
        if (h < minH) { h = minH; w = h * ratio }
        if (w > maxW) { w = maxW; h = w / ratio }
        if (h > maxH) { h = maxH; w = h * ratio }
        val left = if (dir > 0) anchorX else anchorX - w
        val top = (cy - h / 2f).coerceIn(b.top, max(b.top, b.bottom - h))
        crop.set(left, top, left + w, top + h)
    }

    private fun resizeVerticalEdge(s: RectF, dy: Float, ratio: Float?, b: RectF) {
        val topEdge = activeHandle == HANDLE_TOP
        val anchorY = if (topEdge) s.bottom else s.top
        val dir = if (topEdge) -1f else 1f
        val maxH = if (topEdge) anchorY - b.top else b.bottom - anchorY
        val minH = min(minSize, maxH)
        val rawH = abs((if (topEdge) s.top else s.bottom) + dy - anchorY)
        var h = rawH.coerceIn(minH, maxH)
        if (ratio == null) {
            val top = if (dir > 0) anchorY else anchorY - h
            crop.set(s.left, top, s.right, top + h)
            return
        }
        val cx = s.centerX()
        val maxW = 2f * min(cx - b.left, b.right - cx).coerceAtLeast(minSize / 2f)
        val maxHByRatio = maxW / ratio
        h = min(h, maxHByRatio)
        var w = h * ratio
        val minW = min(minSize, maxW)
        if (w < minW) { w = minW; h = w / ratio }
        if (h > maxH) { h = maxH; w = h * ratio }
        if (w > maxW) { w = maxW; h = w / ratio }
        val top = if (dir > 0) anchorY else anchorY - h
        val left = (cx - w / 2f).coerceIn(b.left, max(b.left, b.right - w))
        crop.set(left, top, left + w, top + h)
    }

    private companion object {
        const val HANDLE_NONE = 0
        const val HANDLE_TL = 1
        const val HANDLE_TR = 2
        const val HANDLE_BR = 3
        const val HANDLE_BL = 4
        const val HANDLE_LEFT = 5
        const val HANDLE_TOP = 6
        const val HANDLE_RIGHT = 7
        const val HANDLE_BOTTOM = 8
        const val HANDLE_MOVE = 9
    }
}
