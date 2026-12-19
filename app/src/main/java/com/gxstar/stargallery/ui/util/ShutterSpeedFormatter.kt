package com.gxstar.stargallery.ui.util

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 快门速度展示格式化。
 *
 * 相机 EXIF 的 ExposureTime 常写成近似有理数（如 8333/500000 ≈ 1/60 s），
 * 直接显示原始分数会又长又难读。这里统一按摄影惯例输出：
 * - ≥ 1s：小数秒，如 `1.6 s`
 * - < 1s：倒数接近整数时写分子为 1 的分数，如 `1/500 s`
 * - 其他情况（如 2/3 s）退回小数，如 `0.67 s`，避免把 2/3 误写成 1/2
 */
object ShutterSpeedFormatter {

    private val RATIONAL = Regex("^(\\d+)\\s*/\\s*(\\d+)$")
    private val DECIMAL = Regex("^\\d+(?:\\.\\d+)?$")

    /** 浮点秒数 → 展示文本 */
    fun format(seconds: Float): String {
        if (!seconds.isFinite() || seconds <= 0f) return "---"
        if (seconds >= 1f) return "${trimZeros(String.format(Locale.US, "%.1f", seconds))} s"

        val reciprocal = 1.0 / seconds
        val denominator = reciprocal.roundToInt()
        // 相对误差 ≤2% 才当作 1/N；2/3 这类值保留小数，避免误导
        if (denominator >= 2 && abs(reciprocal - denominator) / denominator <= 0.02) {
            return "1/$denominator s"
        }
        return "${trimZeros(String.format(Locale.US, "%.2f", seconds))} s"
    }

    /**
     * 归一化 EXIF 描述字符串，返回可直接显示的值。
     * 无法识别时返回 null，调用方保留已有的浮点格式化结果。
     */
    fun normalizeDescription(raw: String?): String? {
        val desc = raw?.trim()
            ?.removeSuffix(" s")
            ?.removeSuffix("sec")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        RATIONAL.matchEntire(desc)?.let { match ->
            val numerator = match.groupValues[1].toLongOrNull() ?: return null
            val denominator = match.groupValues[2].toLongOrNull() ?: return null
            if (numerator <= 0 || denominator <= 0) return null
            if (numerator == 1L) {
                return if (denominator == 1L) "1 s" else "1/$denominator s"
            }
            return format(numerator.toFloat() / denominator.toFloat())
        }

        if (DECIMAL.matches(desc)) {
            val seconds = desc.toFloatOrNull() ?: return null
            return format(seconds)
        }
        return null
    }

    private fun trimZeros(value: String): String =
        if (value.contains('.')) value.trimEnd('0').trimEnd('.') else value
}
