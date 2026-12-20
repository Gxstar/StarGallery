package com.gxstar.stargallery.ui.editor.render

import com.gxstar.stargallery.ui.editor.lut.Lut3D
import com.gxstar.stargallery.ui.editor.model.EditAdjustments
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 与 [EditorShader] 等价的 CPU 像素数学（纯 Kotlin，不依赖 Android，JVM 单测直接验证）。
 *
 * 输入/输出均为 sRGB 编码的 [0,1] 浮点值；调整在线性域，LUT 在 sRGB 域按强度混合。
 * 用于：CPU 导出兜底、LUT 缩略图、单测 golden 参考。
 */
object ColorMath {

    private const val LUM_R = 0.2126f
    private const val LUM_G = 0.7152f
    private const val LUM_B = 0.0722f
    private const val CONTRAST_PIVOT = 0.18f

    fun srgbToLinear(v: Float): Float {
        val x = v.coerceIn(0f, 1f)
        return if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    }

    fun linearToSrgb(v: Float): Float {
        val x = max(v, 0f)
        return if (x <= 0.0031308f) x * 12.92f else (1.055f * x.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
    }

    /**
     * 处理单个像素（sRGB 0..1）。
     * @param out 输出数组长度 3
     */
    fun processRgb(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        adj: EditAdjustments,
        lut: Lut3D?,
        lutStrength: Float,
        out: FloatArray
    ) {
        var r = srgbToLinear(rIn.coerceIn(0f, 1f))
        var g = srgbToLinear(gIn.coerceIn(0f, 1f))
        var b = srgbToLinear(bIn.coerceIn(0f, 1f))

        // 白平衡（线性域，亮度守恒归一化）
        val temp = adj.temperature / 100f
        val tint = adj.tint / 100f
        val gr = 1f + 0.12f * temp
        val gg = 1f - 0.06f * tint
        val gb = 1f - 0.12f * temp
        val gainLum = gr * LUM_R + gg * LUM_G + gb * LUM_B
        val invGainLum = 1f / max(gainLum, 0.001f)
        r *= gr * invGainLum
        g *= gg * invGainLum
        b *= gb * invGainLum

        // 曝光
        val expMul = 2.0.pow(adj.exposureEv.toDouble()).toFloat()
        r *= expMul; g *= expMul; b *= expMul

        var lum = r * LUM_R + g * LUM_G + b * LUM_B
        val high = adj.highlights / 100f
        val shadow = adj.shadows / 100f
        val wHigh = smoothstep(0.35f, 1.0f, lum)
        val wShadow = 1f - smoothstep(0.0f, 0.30f, lum)
        val highMul = 1f + 0.45f * high * wHigh
        r *= highMul; g *= highMul; b *= highMul
        if (shadow >= 0f) {
            val add = shadow * 0.35f * wShadow
            r += add; g += add; b += add
        } else {
            val k = 1f + shadow * 0.35f * wShadow
            r = max(r, 0f) * k; g = max(g, 0f) * k; b = max(b, 0f) * k
        }

        // 白色 / 黑色点
        val whites = adj.whites / 100f
        val blacks = adj.blacks / 100f
        val wWhite = smoothstep(0.65f, 1.0f, lum)
        val whiteMul = 1f + 0.35f * whites * wWhite
        r *= whiteMul; g *= whiteMul; b *= whiteMul
        val blackAdd = 0.10f * blacks * (1f - smoothstep(0.0f, 0.20f, lum))
        r += blackAdd; g += blackAdd; b += blackAdd

        // 对比度（绕线性 0.18 中灰）
        val contrastMul = 1f + 0.6f * (adj.contrast / 100f)
        r = (r - CONTRAST_PIVOT) * contrastMul + CONTRAST_PIVOT
        g = (g - CONTRAST_PIVOT) * contrastMul + CONTRAST_PIVOT
        b = (b - CONTRAST_PIVOT) * contrastMul + CONTRAST_PIVOT
        r = max(r, 0f); g = max(g, 0f); b = max(b, 0f)

        // 饱和度 / 自然饱和度（保亮度）
        lum = r * LUM_R + g * LUM_G + b * LUM_B
        val satMul = 1f + adj.saturation / 100f
        r = lum + (r - lum) * satMul
        g = lum + (g - lum) * satMul
        b = lum + (b - lum) * satMul

        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val chroma = (mx - mn) / max(mx, 0.0001f)
        val vibMul = 1f + (adj.vibrance / 100f) * (1f - chroma.coerceIn(0f, 1f)) * 0.9f
        val r2 = lum + (r - lum) * vibMul
        val g2 = lum + (g - lum) * vibMul
        val b2 = lum + (b - lum) * vibMul

        var outR = linearToSrgb(max(r2, 0f)).coerceIn(0f, 1f)
        var outG = linearToSrgb(max(g2, 0f)).coerceIn(0f, 1f)
        var outB = linearToSrgb(max(b2, 0f)).coerceIn(0f, 1f)

        if (lut != null && lutStrength > 0.0001f) {
            lut.sample(outR, outG, outB, out)
            val t = lutStrength.coerceIn(0f, 1f)
            outR += (out[0] - outR) * t
            outG += (out[1] - outG) * t
            outB += (out[2] - outB) * t
        }

        out[0] = outR.coerceIn(0f, 1f)
        out[1] = outG.coerceIn(0f, 1f)
        out[2] = outB.coerceIn(0f, 1f)
    }

    /** 仅套 LUT（缩略图用）：sRGB 三线性采样 + 强度混合 */
    fun applyLut(r: Float, g: Float, b: Float, lut: Lut3D, strength: Float, out: FloatArray) {
        lut.sample(r, g, b, out)
        val t = strength.coerceIn(0f, 1f)
        out[0] = r + (out[0] - r) * t
        out[1] = g + (out[1] - g) * t
        out[2] = b + (out[2] - b) * t
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x < edge0) 0f else 1f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
