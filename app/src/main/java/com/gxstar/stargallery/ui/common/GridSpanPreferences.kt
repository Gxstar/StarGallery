package com.gxstar.stargallery.ui.common

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * 网格列数偏好：按"竖屏/横屏"分别存储，互不干扰。
 * 解析规则：
 *   1) 当前方向存了用户主动设置的值 → 用
 *   2) 否则使用 [fallback]（按当前方向屏宽自动计算的默认列数，通常为按宽度自适应值）
 *
 * 注意：不会复用另一方向的用户设置。否则竖屏设 5 列，
 * 旋转到横屏会原样沿用 5 列（缩略图被拉得巨大），而不是横屏应有的默认列数。
 *
 * 提供 [save] 抽象（用 key 前缀区分不同页面），
 * 避免 PhotosFragment 与 AlbumDetailFragment 互相覆盖。
 */
object GridSpanPreferences {

    private const val PREFIX_PORTRAIT = "_portrait"
    private const val PREFIX_LANDSCAPE = "_landscape"

    fun resolveForOrientation(
        prefs: SharedPreferences,
        prefix: String,
        isLandscape: Boolean,
        fallback: Int
    ): Int {
        val key = prefix + if (isLandscape) PREFIX_LANDSCAPE else PREFIX_PORTRAIT
        val saved = prefs.getInt(key, -1)
        return if (saved > 0) saved else fallback
    }

    fun save(prefs: SharedPreferences, prefix: String, isLandscape: Boolean, value: Int) {
        val key = prefix + if (isLandscape) PREFIX_LANDSCAPE else PREFIX_PORTRAIT
        prefs.edit { putInt(key, value) }
    }
}
