package com.gxstar.stargallery.ui.editor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.gxstar.stargallery.R
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 编辑页自绘滑杆：
 * - 双极模式（默认）：从中心零点向当前值方向填充；单极模式（LUT 强度）：从左端填充；
 * - 步进量化、拖动气泡、双击归零（[resetValue]）、按下微放大 + 轻震动；
 * - 无障碍：RangeInfo + ACTION_SET_PROGRESS。
 */
class EditorSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var minValue: Float = 0f
    var maxValue: Float = 100f
    var step: Float = 1f
    var resetValue: Float = 0f
    var bimodal: Boolean = true

    var value: Float = 0f
        private set

    /** (新值, 是否抬手结束) —— 抬手 finished=true 用于提交撤销栈 */
    var onValueChanged: ((Float, Boolean) -> Unit)? = null
    var onGestureStart: (() -> Unit)? = null
    /** 数值显示格式（用于气泡与无障碍文案） */
    var valueFormatter: (Float) -> String = { v ->
        if (abs(v - v.roundToInt()) < 0.001f) {
            val i = v.roundToInt()
            if (i > 0) "+$i" else i.toString()
        } else {
            String.format(java.util.Locale.US, "%+.1f", v)
        }
    }

    private val density = resources.displayMetrics.density
    private val thumbRadius = 10f * density
    private val trackHeight = 3f * density
    private val horizontalPad = thumbRadius + 6f * density

    private val activeColor = ContextCompat.getColor(context, R.color.accent)
    private val inactiveColor = ContextCompat.getColor(context, R.color.editor_track_inactive)
    private val tickColor = ContextCompat.getColor(context, R.color.editor_slider_tick)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = activeColor; style = Paint.Style.FILL }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2E000000; style = Paint.Style.FILL }
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6000000.toInt(); style = Paint.Style.FILL }
    private val bubbleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 11f * density * resources.configuration.fontScale
    }
    private val trackRect = RectF()
    private val bubbleRect = RectF()

    private var dragging = false
    private var ignoreUpPosition = false
    private var lastDownTime = 0L
    private var lastDownX = 0f

    init {
        isFocusable = true
        isClickable = true
    }

    fun configure(
        min: Float,
        max: Float,
        step: Float,
        resetValue: Float,
        bimodal: Boolean,
        value: Float
    ) {
        this.minValue = min
        this.maxValue = max
        this.step = step
        this.resetValue = resetValue
        this.bimodal = bimodal
        setValueSilently(value)
    }

    fun setValueSilently(newValue: Float) {
        value = quantize(newValue)
        invalidate()
    }

    private fun quantize(raw: Float): Float {
        val clamped = raw.coerceIn(minValue, maxValue)
        if (step <= 0f) return clamped
        val steps = ((clamped - minValue) / step).roundToInt()
        return (minValue + steps * step).coerceIn(minValue, maxValue)
    }

    private fun trackY(): Float = height - 16f * density
    private fun usableWidth(): Float = (width - 2f * horizontalPad).coerceAtLeast(1f)

    private fun xForValue(v: Float): Float {
        val ratio = if (maxValue > minValue) (v - minValue) / (maxValue - minValue) else 0f
        return horizontalPad + ratio * usableWidth()
    }

    private fun valueForX(x: Float): Float {
        val ratio = ((x - horizontalPad) / usableWidth()).coerceIn(0f, 1f)
        return quantize(minValue + ratio * (maxValue - minValue))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultHeight = (56f * density).toInt()
        val height = resolveSize(defaultHeight, heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val cy = trackY()
        val trackLeft = horizontalPad
        val trackRight = width - horizontalPad
        val halfTrack = trackHeight / 2f

        // 轨道
        trackPaint.color = inactiveColor
        trackRect.set(trackLeft, cy - halfTrack, trackRight, cy + halfTrack)
        canvas.drawRoundRect(trackRect, halfTrack, halfTrack, trackPaint)

        // 激活段
        val thumbX = xForValue(value)
        if (bimodal) {
            val zeroX = xForValue(0f.coerceIn(minValue, maxValue))
            if (abs(thumbX - zeroX) > 0.5f) {
                trackRect.set(minOf(zeroX, thumbX), cy - halfTrack, maxOf(zeroX, thumbX), cy + halfTrack)
                canvas.drawRoundRect(trackRect, halfTrack, halfTrack, activePaint)
            }
        } else if (thumbX > trackLeft + 0.5f) {
            trackRect.set(trackLeft, cy - halfTrack, thumbX, cy + halfTrack)
            canvas.drawRoundRect(trackRect, halfTrack, halfTrack, activePaint)
        }

        // 中心刻度
        if (bimodal) {
            val zeroX = xForValue(0f.coerceIn(minValue, maxValue))
            trackPaint.color = tickColor
            trackPaint.strokeWidth = 1f * density
            canvas.drawLine(zeroX, cy - 5f * density, zeroX, cy + 5f * density, trackPaint)
        }

        // 滑块（柔和外圈阴影 + 白圆）
        val r = thumbRadius * (if (dragging) 1.15f else 1f)
        canvas.drawCircle(thumbX, cy, r + 2.5f * density, shadowPaint)
        canvas.drawCircle(thumbX, cy, r, thumbPaint)

        // 气泡
        if (dragging) {
            val text = valueFormatter(value)
            val textWidth = bubbleTextPaint.measureText(text)
            val bw = textWidth + 16f * density
            val bh = 20f * density
            var left = thumbX - bw / 2f
            left = left.coerceIn(0f, (width - bw).coerceAtLeast(0f))
            val bottom = cy - r - 4f * density
            val top = bottom - bh
            bubbleRect.set(left, top, left + bw, bottom)
            canvas.drawRoundRect(bubbleRect, 6f * density, 6f * density, bubblePaint)
            val baseline = top + (bh + bubbleTextPaint.textSize) / 2f - 1.5f * density
            canvas.drawText(text, left + bw / 2f, baseline, bubbleTextPaint)
        }
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val now = event.eventTime
                val isDoubleTap = now - lastDownTime < 280L && abs(event.x - lastDownX) < 28f * density
                lastDownTime = now
                lastDownX = event.x
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                ignoreUpPosition = isDoubleTap
                onGestureStart?.invoke()
                if (isDoubleTap) {
                    value = quantize(resetValue)
                } else {
                    value = valueForX(event.x)
                }
                onValueChanged?.invoke(value, false)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // 双击归位后的轻微抖动不改值，确保「双击重置」稳定生效
                if (dragging && !ignoreUpPosition) {
                    val newValue = valueForX(event.x)
                    if (newValue != value) {
                        value = newValue
                        onValueChanged?.invoke(value, false)
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    if (event.actionMasked == MotionEvent.ACTION_UP && !ignoreUpPosition) {
                        val newValue = valueForX(event.x)
                        if (newValue != value) {
                            value = newValue
                            onValueChanged?.invoke(value, false)
                        }
                    }
                    ignoreUpPosition = false
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onValueChanged?.invoke(value, true)
                    invalidate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, minValue, maxValue, value
        )
        if (isEnabled) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        }
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id && args != null) {
            val newValue = args.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)
            value = quantize(newValue)
            onValueChanged?.invoke(value, false)
            onValueChanged?.invoke(value, true)
            invalidate()
            return true
        }
        return super.performAccessibilityAction(action, args)
    }
}
