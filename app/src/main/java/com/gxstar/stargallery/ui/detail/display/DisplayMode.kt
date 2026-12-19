package com.gxstar.stargallery.ui.detail.display

import android.graphics.Bitmap
import android.graphics.ColorSpace

/**
 * 详情页窗口展示模式，对应 `Window.colorMode` 的三个档位。
 */
enum class DisplayMode {
    DEFAULT, // SDR / sRGB
    WIDE,    // 广色域 SDR（Display P3、RGBA_F16 等）
    HDR      // 高动态范围（gainmap / PQ / HLG）
}

/**
 * 位图内容自身的色彩特征，与用户开关无关。
 */
data class DisplayTraits(
    val isHdr: Boolean,
    val isWideGamut: Boolean
)

/**
 * 详情页展示模式的唯一判定入口。
 *
 * 内容属性（[traitsOf]）与开关策略（[resolveTraits] / [applyPolicy]）分离：
 * - 内容是否属于 HDR（gainmap / BT2020_PQ / BT2020_HLG）只看位图；
 * - 开关“超动态显示”只控制 HDR 动态范围是否启用；广色域 WIDE 属于色彩管理，
 *   不在关闭范围内（可通过 allowWide=false 切换为彻底 SDR）。
 *
 * 注意：关闭 HDR 时，位图仍可能自带 gainmap（JPEG/HEIC 基图），但窗口保持非 HDR，
 * 系统不会应用 gainmap；若位图本身是广色域（如 Display P3），则按策略保留 WIDE 以保证色彩正确。
 */
object DisplayModeResolver {

    const val DEFAULT_ALLOW_WIDE = true

    fun traitsOf(bitmap: Bitmap?): DisplayTraits {
        if (bitmap == null) return DisplayTraits(isHdr = false, isWideGamut = false)
        val cs = bitmap.colorSpace
        val isHdr = bitmap.hasGainmap() ||
            cs?.name == ColorSpace.Named.BT2020_PQ.name ||
            cs?.name == ColorSpace.Named.BT2020_HLG.name
        return DisplayTraits(isHdr = isHdr, isWideGamut = cs?.isWideGamut == true)
    }

    fun resolve(
        bitmap: Bitmap?,
        hdrEnabled: Boolean,
        allowWide: Boolean = DEFAULT_ALLOW_WIDE
    ): DisplayMode = resolveTraits(traitsOf(bitmap), hdrEnabled, allowWide)

    /**
     * 纯函数：特征 + 开关 → 最终窗口模式。
     * - HDR 开启且内容为 HDR → HDR
     * - 否则内容为广色域且允许 WIDE → WIDE（关闭 HDR 时宽色域基图仍正常显示）
     * - 否则 → DEFAULT
     */
    fun resolveTraits(
        traits: DisplayTraits,
        hdrEnabled: Boolean,
        allowWide: Boolean = DEFAULT_ALLOW_WIDE
    ): DisplayMode = when {
        traits.isHdr && hdrEnabled -> DisplayMode.HDR
        traits.isWideGamut && allowWide -> DisplayMode.WIDE
        else -> DisplayMode.DEFAULT
    }

    /** 对已有模式再套一次策略（开关变化时立即降级用）。 */
    fun applyPolicy(
        requested: DisplayMode,
        hdrEnabled: Boolean,
        allowWide: Boolean = DEFAULT_ALLOW_WIDE
    ): DisplayMode = when (requested) {
        DisplayMode.HDR -> if (hdrEnabled) DisplayMode.HDR else DisplayMode.DEFAULT
        DisplayMode.WIDE -> if (allowWide) DisplayMode.WIDE else DisplayMode.DEFAULT
        DisplayMode.DEFAULT -> DisplayMode.DEFAULT
    }
}
