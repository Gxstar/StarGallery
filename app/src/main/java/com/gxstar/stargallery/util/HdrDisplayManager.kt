package com.gxstar.stargallery.util

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * “超动态显示”（HDR 展示）开关的唯一真相源。
 *
 * 持久化在 `stargallery_prefs` 的 `hdr_display_enabled`（默认开启）。
 * 通过 [enabled] 暴露可观察状态，设置页写入后详情页可实时响应；
 * 同时监听 SharedPreferences 外部变化，保证 `isHdrDisplayEnabled` 始终与磁盘一致。
 */
@Singleton
class HdrDisplayManager @Inject constructor(
    private val sharedPreferences: SharedPreferences
) {
    private val _enabled = MutableStateFlow(
        sharedPreferences.getBoolean(KEY_HDR_DISPLAY_ENABLED, true)
    )
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    val isHdrDisplayEnabled: Boolean
        get() = _enabled.value

    // 必须持有强引用：SharedPreferencesImpl 内部用 WeakHashMap 保存 listener
    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_HDR_DISPLAY_ENABLED) {
                _enabled.value = sharedPreferences.getBoolean(KEY_HDR_DISPLAY_ENABLED, true)
            }
        }

    init {
        sharedPreferences.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    fun setHdrDisplayEnabled(enabled: Boolean) {
        if (_enabled.value != enabled) {
            _enabled.value = enabled
        }
        sharedPreferences.edit { putBoolean(KEY_HDR_DISPLAY_ENABLED, enabled) }
    }

    companion object {
        private const val KEY_HDR_DISPLAY_ENABLED = "hdr_display_enabled"
    }
}
