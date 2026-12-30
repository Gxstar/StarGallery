package com.gxstar.stargallery.util

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 详情信息卡「焦距显示」偏好的唯一真相源：等效焦距（默认）/ 物理焦距。
 *
 * 持久化在 `stargallery_prefs` 的 `focal_show_equivalent`（默认 true）。
 * 设置页写入后，详情页信息卡读取 [isShowEquivalentFocal] 决定曝光五格第五项的取值；
 * 同时监听 SharedPreferences 外部变化，保证状态与磁盘一致。
 */
@Singleton
class FocalDisplayManager @Inject constructor(
    private val sharedPreferences: SharedPreferences
) {
    private val _showEquivalent = MutableStateFlow(
        sharedPreferences.getBoolean(KEY_FOCAL_SHOW_EQUIVALENT, true)
    )
    val showEquivalent: StateFlow<Boolean> = _showEquivalent.asStateFlow()

    val isShowEquivalentFocal: Boolean
        get() = _showEquivalent.value

    // 必须持有强引用：SharedPreferencesImpl 内部用 WeakHashMap 保存 listener
    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_FOCAL_SHOW_EQUIVALENT) {
                _showEquivalent.value = sharedPreferences.getBoolean(KEY_FOCAL_SHOW_EQUIVALENT, true)
            }
        }

    init {
        sharedPreferences.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    fun setShowEquivalentFocal(showEquivalent: Boolean) {
        if (_showEquivalent.value != showEquivalent) {
            _showEquivalent.value = showEquivalent
        }
        sharedPreferences.edit { putBoolean(KEY_FOCAL_SHOW_EQUIVALENT, showEquivalent) }
    }

    companion object {
        private const val KEY_FOCAL_SHOW_EQUIVALENT = "focal_show_equivalent"
    }
}
