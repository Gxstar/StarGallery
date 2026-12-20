package com.gxstar.stargallery.ui.editor.render

import android.graphics.BitmapShader
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import com.gxstar.stargallery.ui.editor.lut.LutAtlasData
import com.gxstar.stargallery.ui.editor.model.EditAdjustments

/**
 * 编辑页唯一一份像素着色器（预览与导出共用）。
 *
 * 管线顺序：sRGB→线性 → 白平衡 → 曝光 → 高光/阴影 → 白色/黑色 → 对比度 → 饱和/自然饱和
 *          → 线性→sRGB → 3D LUT（三线性）→ 强度混合。
 *
 * 说明：
 * - `image` 输入来自 RenderEffect / 离屏 RenderNode（fragCoord 即内容像素坐标）；
 * - `lut` 输入是 [LutAtlasData] 生成的图集（BitmapShader），采样坐标用图集像素坐标；
 * - 手写 8 点三线性，不依赖 BitmapShader 的采样滤波器（不同 GPU 结果一致）。
 */
object EditorShader {

    val SOURCE: String = """
uniform shader image;
uniform shader lut;

uniform float uExposure;
uniform float uContrast;
uniform float uHighlights;
uniform float uShadows;
uniform float uWhites;
uniform float uBlacks;
uniform float uSaturation;
uniform float uVibrance;
uniform float uTemperature;
uniform float uTint;
uniform float uHasLut;
uniform float uLutStrength;
uniform float uLutSize;
uniform float uLutCols;

float3 srgbToLinear(float3 c) {
    float3 x = clamp(c, float3(0.0), float3(1.0));
    float3 lo = x / 12.92;
    float3 hi = pow((x + 0.055) / 1.055, float3(2.4));
    return mix(hi, lo, float3(1.0) - step(float3(0.04045), x));
}

float3 linearToSrgb(float3 c) {
    float3 x = max(c, float3(0.0));
    float3 lo = x * 12.92;
    float3 hi = 1.055 * pow(x, float3(1.0 / 2.4)) - 0.055;
    return mix(hi, lo, float3(1.0) - step(float3(0.0031308), x));
}

float2 lutAtlasUV(float r, float g, float b) {
    float n = max(uLutSize, 2.0);
    float cols = max(uLutCols, 1.0);
    float col = b - floor(b / cols) * cols;
    float row = floor(b / cols);
    return float2(col * n + r + 0.5, row * n + g + 0.5);
}

float3 sampleLut(float3 c) {
    float n = max(uLutSize, 2.0);
    float3 s = clamp(c, float3(0.0), float3(1.0)) * (n - 1.0);
    float r0 = floor(s.r);
    float g0 = floor(s.g);
    float b0 = floor(s.b);
    float r1 = min(r0 + 1.0, n - 1.0);
    float g1 = min(g0 + 1.0, n - 1.0);
    float b1 = min(b0 + 1.0, n - 1.0);
    float fr = s.r - r0;
    float fg = s.g - g0;
    float fb = s.b - b0;

    float3 c000 = float3(lut.eval(lutAtlasUV(r0, g0, b0)).rgb);
    float3 c100 = float3(lut.eval(lutAtlasUV(r1, g0, b0)).rgb);
    float3 c010 = float3(lut.eval(lutAtlasUV(r0, g1, b0)).rgb);
    float3 c110 = float3(lut.eval(lutAtlasUV(r1, g1, b0)).rgb);
    float3 c001 = float3(lut.eval(lutAtlasUV(r0, g0, b1)).rgb);
    float3 c101 = float3(lut.eval(lutAtlasUV(r1, g0, b1)).rgb);
    float3 c011 = float3(lut.eval(lutAtlasUV(r0, g1, b1)).rgb);
    float3 c111 = float3(lut.eval(lutAtlasUV(r1, g1, b1)).rgb);

    float3 c00 = mix(c000, c100, fr);
    float3 c10 = mix(c010, c110, fr);
    float3 c01 = mix(c001, c101, fr);
    float3 c11 = mix(c011, c111, fr);
    float3 c0 = mix(c00, c10, fg);
    float3 c1 = mix(c01, c11, fg);
    return mix(c0, c1, fb);
}

half4 main(float2 fragCoord) {
    half4 src = image.eval(fragCoord);
    float alpha = float(src.a);
    float3 c = alpha > 0.0001 ? float3(src.rgb) / alpha : float3(src.rgb);
    c = clamp(c, float3(0.0), float3(1.0));
    c = srgbToLinear(c);

    // 白平衡（线性域，亮度守恒归一化）
    float3 gain = float3(1.0 + 0.12 * uTemperature, 1.0 - 0.06 * uTint, 1.0 - 0.12 * uTemperature);
    float gainLum = dot(gain, float3(0.2126, 0.7152, 0.0722));
    c = c * gain / max(gainLum, 0.001);

    // 曝光
    c = c * exp2(uExposure);

    float lum = dot(c, float3(0.2126, 0.7152, 0.0722));

    // 高光 / 阴影：亮度软掩码
    float wHigh = smoothstep(0.35, 1.0, lum);
    float wShadow = 1.0 - smoothstep(0.0, 0.30, lum);
    c = c * (1.0 + 0.45 * uHighlights * wHigh);
    c = c + max(uShadows, 0.0) * 0.35 * wShadow * float3(1.0);
    c = c + min(uShadows, 0.0) * 0.35 * wShadow * max(c, float3(0.0));

    // 白色 / 黑色点
    float wWhite = smoothstep(0.65, 1.0, lum);
    c = c * (1.0 + 0.35 * uWhites * wWhite);
    c = c + 0.10 * uBlacks * (1.0 - smoothstep(0.0, 0.20, lum));

    // 对比度（绕线性 0.18 中灰）
    c = (c - 0.18) * (1.0 + 0.6 * uContrast) + 0.18;
    c = max(c, float3(0.0));

    // 饱和度 / 自然饱和度（保亮度）
    lum = dot(c, float3(0.2126, 0.7152, 0.0722));
    c = float3(lum) + (c - float3(lum)) * (1.0 + uSaturation);
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float chroma = (mx - mn) / max(mx, 0.0001);
    float vibFactor = 1.0 + uVibrance * (1.0 - clamp(chroma, 0.0, 1.0)) * 0.9;
    c = float3(lum) + (c - float3(lum)) * vibFactor;
    c = max(c, float3(0.0));

    float3 outC = clamp(linearToSrgb(c), float3(0.0), float3(1.0));

    // LUT 在 sRGB 域应用，再按强度混合
    if (uHasLut > 0.5 && uLutStrength > 0.0001) {
        float3 graded = sampleLut(outC);
        outC = mix(outC, graded, clamp(uLutStrength, 0.0, 1.0));
    }

    return half4(half3(outC * alpha), half(alpha));
}
""".trimIndent()

    fun createRuntimeShader(): RuntimeShader = RuntimeShader(SOURCE)

    /**
     * 全量写入 uniform（每次重设避免旧值残留）。
     * @param exposureEv 曝光 EV（-2..+2），其余调整项传入 UI 原始值（-100..100），内部换算到 [-1,1]
     */
    fun bind(
        shader: RuntimeShader,
        adjustments: EditAdjustments,
        lutAtlas: LutAtlasData?,
        lutStrength: Float,
        fallbackLutShader: Shader?
    ) {
        shader.setFloatUniform("uExposure", adjustments.exposureEv)
        shader.setFloatUniform("uContrast", adjustments.contrast / 100f)
        shader.setFloatUniform("uHighlights", adjustments.highlights / 100f)
        shader.setFloatUniform("uShadows", adjustments.shadows / 100f)
        shader.setFloatUniform("uWhites", adjustments.whites / 100f)
        shader.setFloatUniform("uBlacks", adjustments.blacks / 100f)
        shader.setFloatUniform("uSaturation", adjustments.saturation / 100f)
        shader.setFloatUniform("uVibrance", adjustments.vibrance / 100f)
        shader.setFloatUniform("uTemperature", adjustments.temperature / 100f)
        shader.setFloatUniform("uTint", adjustments.tint / 100f)

        if (lutAtlas != null) {
            shader.setFloatUniform("uHasLut", 1f)
            shader.setFloatUniform("uLutStrength", lutStrength.coerceIn(0f, 1f))
            shader.setFloatUniform("uLutSize", lutAtlas.size.toFloat())
            shader.setFloatUniform("uLutCols", lutAtlas.cols.toFloat())
            val bitmapShader = BitmapShader(lutAtlas.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shader.setInputShader("lut", bitmapShader)
        } else {
            shader.setFloatUniform("uHasLut", 0f)
            shader.setFloatUniform("uLutStrength", 0f)
            shader.setFloatUniform("uLutSize", 2f)
            shader.setFloatUniform("uLutCols", 1f)
            if (fallbackLutShader != null) {
                shader.setInputShader("lut", fallbackLutShader)
            }
        }
    }

    /** 预览用 RenderEffect：输入 shader 固定命名为 image */
    fun createEffect(shader: RuntimeShader): RenderEffect =
        RenderEffect.createRuntimeShaderEffect(shader, "image")
}
