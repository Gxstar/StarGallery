package com.gxstar.stargallery.ui.common

import android.graphics.Outline
import android.util.Log
import android.view.View
import android.view.ViewOutlineProvider
import com.example.liquidglass.LiquidGlassView
import java.util.WeakHashMap

/**
 * 液态玻璃统一配置（2026-12 定稿配方，与底栏/详情页完全一致）。
 *
 * 所有新增 LiquidGlassView 必须调用此函数，否则：
 * - 不开 enableDynamicBackground 只采样首帧，滚动后发灰
 * - backdropSource 默认指向直接父容器（空面板），拍不到照片网格
 * - 不开边缘高光/传感器高光 → 白底上像一块塑料片
 */
object GlassStyler {

    /** 已注册的玻璃视图（弱引用）；窗口色彩模式切换后据此统一重建镜头渲染器 */
    private val registry = WeakHashMap<LiquidGlassView, Boolean>()

    /**
     * 把玻璃视图纳入统一管理。GlassStyler.apply 会自动注册；
     * 详情页顶/底栏那 6 块玻璃是手写配方（未走 apply），需在配置处显式调用。
     */
    fun register(glass: LiquidGlassView) {
        synchronized(registry) { registry[glass] = true }
    }

    fun apply(glass: LiquidGlassView, backdropSource: View) {
        register(glass)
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

    /**
     * 窗口色彩模式（HDR / WIDE / DEFAULT）实际切换后，重建当前窗口里所有已 attach
     * 玻璃视图的镜头渲染器。库的 RenderNode/AGSL 管线在色域切换后会持续输出空白
     * （玻璃整块发白），必须释放重建才能恢复；GONE 但已 attach 的视图（如详情页期间
     * 隐藏的底部导航）也要清掉旧渲染器，等重新可见时按当前窗口状态新建。
     */
    fun resetAllAttached() {
        val snapshot = synchronized(registry) {
            registry.keys.filterNotNull().toList()
        }
        snapshot.forEach { glass ->
            if (glass.isAttachedToWindow) {
                resetLensRenderer(glass)
            }
        }
    }

    /**
     * 释放并重建镜头着色器渲染器（GlassLensRenderer）。
     *
     * 库的 RenderNode/AGSL 管线在 Activity 窗口色彩模式从 HDR/WIDE 切回默认后，
     * 会持续输出空白背景（玻璃整块发白，且 enableDynamicBackground 每帧重绘也一直是白），
     * 只有重新 attach 或重建渲染器才能恢复。库没有公开 reset 接口，这里反射清掉
     * `lensRenderer` 字段，下一帧绘制时库会自动按当前窗口状态重建。
     */
    fun resetLensRenderer(glass: LiquidGlassView) {
        try {
            val field = LiquidGlassView::class.java.getDeclaredField("lensRenderer")
            field.isAccessible = true
            val renderer = field.get(glass)
            if (renderer != null) {
                try {
                    renderer.javaClass.getMethod("release").invoke(renderer)
                } catch (_: Throwable) {
                }
                field.set(glass, null)
            }
            glass.invalidate()
        } catch (t: Throwable) {
            Log.w("GlassStyler", "resetLensRenderer failed", t)
        }
    }
}
