package com.gxstar.stargallery.ui.albums

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import androidx.core.view.isVisible
import kotlin.math.roundToInt

/**
 * 「回忆」卡片的 1~4 图拼贴布局：
 * 1 张铺满；2 张左右分屏；3 张左大右双叠；4 张 2x2。
 * 只摆放可见子 View，间隔 2dp，无额外开销。
 */
class MemoryCollageLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    private val gap = (resources.displayMetrics.density * 2f).roundToInt()

    private fun visibleChildren(): List<android.view.View> {
        val result = ArrayList<android.view.View>(4)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.isVisible) {
                result.add(child)
                if (result.size == 4) break
            }
        }
        return result
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        val children = visibleChildren()
        val rects = computeRects(width, height, children.size)
        children.forEachIndexed { index, child ->
            val rect = rects[index]
            child.measure(
                MeasureSpec.makeMeasureSpec(rect.width(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(rect.height(), MeasureSpec.EXACTLY)
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val height = b - t
        val children = visibleChildren()
        val rects = computeRects(width, height, children.size)
        children.forEachIndexed { index, child ->
            val rect = rects[index]
            child.layout(rect.left, rect.top, rect.right, rect.bottom)
        }
    }

    private fun computeRects(width: Int, height: Int, count: Int): List<RectLite> {
        if (count <= 0 || width <= 0 || height <= 0) return emptyList()
        return when (count) {
            1 -> listOf(RectLite(0, 0, width, height))
            2 -> {
                val half = (width - gap) / 2
                listOf(
                    RectLite(0, 0, half, height),
                    RectLite(half + gap, 0, width, height)
                )
            }
            3 -> {
                val leftWidth = (width - gap) * 3 / 5
                val topHeight = (height - gap) / 2
                listOf(
                    RectLite(0, 0, leftWidth, height),
                    RectLite(leftWidth + gap, 0, width, topHeight),
                    RectLite(leftWidth + gap, topHeight + gap, width, height)
                )
            }
            else -> {
                val halfW = (width - gap) / 2
                val halfH = (height - gap) / 2
                listOf(
                    RectLite(0, 0, halfW, halfH),
                    RectLite(halfW + gap, 0, width, halfH),
                    RectLite(0, halfH + gap, halfW, height),
                    RectLite(halfW + gap, halfH + gap, width, height)
                )
            }
        }
    }

    private data class RectLite(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun width(): Int = right - left
        fun height(): Int = bottom - top
    }
}
