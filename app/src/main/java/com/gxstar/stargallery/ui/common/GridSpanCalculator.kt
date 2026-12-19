package com.gxstar.stargallery.ui.common

import android.util.DisplayMetrics
import kotlin.math.roundToInt

object GridSpanCalculator {
    const val MIN_SPAN_COUNT = 3
    const val MAX_SPAN_COUNT = 12

    /**
     * 默认列数按"目标缩略图边长"反推：列数 = 屏宽 / 100dp 四舍五入。
     * 让任何设备在竖屏/横屏下的缩略图观感大小都落在舒适区间，且随屏宽自适应：
     * 典型手机竖屏 375dp → 4 列，横屏 817dp → 8 列。
     */
    const val TARGET_CELL_WIDTH_DP = 100

    fun calculateOptimalSpanCount(displayMetrics: DisplayMetrics): Int {
        val screenWidthDp = displayMetrics.widthPixels / displayMetrics.density
        return calculateOptimalSpanCount(screenWidthDp)
    }

    fun calculateOptimalSpanCount(screenWidthDp: Float): Int {
        val spanCount = (screenWidthDp / TARGET_CELL_WIDTH_DP).roundToInt()
        return spanCount.coerceIn(MIN_SPAN_COUNT, MAX_SPAN_COUNT)
    }

    fun calculateItemSize(screenWidthPx: Int, spanCount: Int, spacingPx: Int): Int {
        val totalSpacing = spacingPx * (spanCount + 1)
        return (screenWidthPx - totalSpacing) / spanCount
    }

    fun dpToPx(dp: Int, displayMetrics: DisplayMetrics): Int =
        (dp * displayMetrics.density).toInt()
}
