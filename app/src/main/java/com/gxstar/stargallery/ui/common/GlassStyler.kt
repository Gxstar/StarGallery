package com.gxstar.stargallery.ui.common

import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider
import com.example.liquidglass.LiquidGlassView

/**
 * 液态玻璃统一配置（2026-12 定稿配方，与底栏/详情页完全一致）。
 *
 * 所有新增 LiquidGlassView 必须调用此函数，否则：
 * - 不开 enableDynamicBackground 只采样首帧，滚动后发灰
 * - backdropSource 默认指向直接父容器（空面板），拍不到照片网格
 * - 不开边缘高光/传感器高光 → 白底上像一块塑料片
 */
object GlassStyler {

    fun apply(glass: LiquidGlassView, backdropSource: View) {
        glass.enableDynamicBackground = true
        glass.backdropSource = backdropSource
        glass.enableShadow = false
        glass.enableEdgeHighlight = true
        glass.edgeHighlightOpacity = 80f
        glass.enableSensorHighlight = true
        glass.dispersionStrength = 0.10f
        glass.saturation = 150f

        val density = glass.resources.displayMetrics.density
        glass.bevelWidth = 14f * density
        glass.refractionHeight = 7f * density
        glass.edgeSoftness = 3f * density

        // 用系统 elevation 按圆角 outline 投柔和阴影（库自带 enableShadow 是矩形灰块，禁用）
        glass.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radius = minOf(view.width, view.height) / 2f
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        glass.elevation = 6f * density
    }
}
