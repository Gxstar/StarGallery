package com.gxstar.stargallery.ui.common

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.coordinatorlayout.widget.CoordinatorLayout

/**
 * 平板（宽度 >= 600dp）上把 CoordinatorLayout 的顶栏 + 内容限宽并水平居中，
 * 避免选项行/正文在平板上被拉伸到全宽。设置页与关于页系列统一调用。
 */
fun View.constrainContentMaxWidth(maxWidthDp: Int = 640) {
    if (resources.configuration.screenWidthDp < 600) return
    val maxWidthPx = (maxWidthDp * resources.displayMetrics.density).toInt()
        .coerceAtMost(resources.displayMetrics.widthPixels)
    val root = this as? ViewGroup ?: return
    for (i in 0 until root.childCount) {
        val child = root.getChildAt(i)
        val lp = child.layoutParams as? CoordinatorLayout.LayoutParams ?: continue
        lp.width = maxWidthPx
        lp.gravity = Gravity.CENTER_HORIZONTAL
        child.layoutParams = lp
    }
}
