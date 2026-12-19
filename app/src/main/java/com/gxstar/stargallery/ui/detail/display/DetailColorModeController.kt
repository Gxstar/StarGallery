package com.gxstar.stargallery.ui.detail.display

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.gxstar.stargallery.ui.common.GlassStyler
import com.gxstar.stargallery.util.HdrDisplayManager

/**
 * 详情页窗口色彩模式状态机——全 App 唯一写 `window.colorMode` 的地方（列表页除外）。
 *
 * 输入：
 * - `resumed`：PhotoDetailFragment 是否 onResume
 * - `activePhotoId`：ViewPager2 当前页
 * - `resolvedModes`：各页图片解码完成后由 [onImageReady] 报告的模式（已套用开关策略）
 * - `hdrEnabled`：HdrDisplayManager 开关
 *
 * 输出：
 * - 当前页模式确定且页面可见时才写 `window.colorMode`，且只在实际变化时写（幂等去重）
 * - 每次实际变化后通知 [onGlassReset] 重置窗口内所有已注册 LiquidGlassView 的
 *   AGSL 镜头渲染器（立即一帧 + 320ms 转场后兜底一次）
 *
 * 线程：所有方法必须在主线程调用。
 */
class DetailColorModeController(
    private val activityProvider: () -> Activity?,
    private val hdrManager: HdrDisplayManager,
    private val onGlassReset: () -> Unit = { GlassStyler.resetAllAttached() }
) {
    private val handler = Handler(Looper.getMainLooper())

    /** photoId → 解析后的展示模式；LRU 限制数量，避免长列表无限增长 */
    private val resolvedModes = object : LinkedHashMap<Long, DisplayMode>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, DisplayMode>?): Boolean =
            size > MAX_CACHED_PAGES
    }

    private var activePhotoId: Long? = null
    private var resumed = false
    private var released = false

    /** 已实际写入（或确认等于）窗口的展示模式 */
    private var appliedMode: DisplayMode = currentWindowMode()

    private val applyRunnable = Runnable { applyPendingTarget() }
    private val glassResetRunnable = Runnable { onGlassReset() }
    private val glassResetDelayedRunnable = Runnable { onGlassReset() }

    fun isHdrDisplayEnabled(): Boolean = hdrManager.isHdrDisplayEnabled

    /** 当前页变化（由 ViewPager2 onPageSelected 驱动）。 */
    fun setActivePage(photoId: Long?) {
        if (released || activePhotoId == photoId) return
        activePhotoId = photoId
        applyIfNeeded()
    }

    /** 某个页面的图片解码完成，报告其位图（内部按当前开关计算最终模式）。 */
    fun onImageReady(photoId: Long, bitmap: Bitmap?) {
        if (released) return
        val mode = DisplayModeResolver.resolve(
            bitmap = bitmap,
            hdrEnabled = hdrManager.isHdrDisplayEnabled,
            allowWide = DisplayModeResolver.DEFAULT_ALLOW_WIDE
        )
        resolvedModes[photoId] = mode
        if (photoId == activePhotoId && resumed) {
            applyIfNeeded()
        }
    }

    /** PhotoDetailFragment.onResume */
    fun onResumed() {
        if (released) return
        resumed = true
        applyIfNeeded()
    }

    /**
     * PhotoDetailFragment.onPause：只标为不可见并撤销待处理应用，不再同步切回 DEFAULT。
     * 窗口色彩模式切换会让当前仍可见的详情页整屏闪一帧白（HDR/WIDE 下渲染的浅色 surface
     * 切到 SDR 时短暂按原色绘制），因此推迟到 [release]（退出转场结束、详情页已不可见）
     * 再统一复位，并在那时重建玻璃渲染器。
     */
    fun onPaused() {
        if (released) return
        resumed = false
        handler.removeCallbacks(applyRunnable)
    }

    /**
     * 设置开关变化：清掉旧策略下的所有解析结果；若关闭 HDR 且当前处于 HDR，
     * 立刻退出 HDR（不等重新解码），随后 Fragment 重载当前页并按新策略校准（可能是 WIDE）。
     */
    fun onPolicyChanged() {
        if (released) return
        resolvedModes.clear()
        if (!hdrManager.isHdrDisplayEnabled && appliedMode == DisplayMode.HDR) {
            handler.removeCallbacks(applyRunnable)
            applyMode(DisplayMode.DEFAULT)
        }
    }

    /** 某张照片被删除/移出列表 */
    fun onPageRemoved(photoId: Long) {
        resolvedModes.remove(photoId)
    }

    /** PhotoDetailFragment.onDestroyView */
    fun release() {
        if (released) return
        resumed = false
        handler.removeCallbacks(applyRunnable)
        applyMode(DisplayMode.DEFAULT)
        resolvedModes.clear()
        activePhotoId = null
        released = true
    }

    // ---------------- 内部状态机 ----------------

    private fun currentTarget(): DisplayMode {
        if (!resumed) return DisplayMode.DEFAULT
        val id = activePhotoId ?: return DisplayMode.DEFAULT
        // 当前页还没解码完成：维持现状，等 onImageReady 后一次切到位（避免提前猜测造成多余重配）
        return resolvedModes[id] ?: appliedMode
    }

    private fun applyIfNeeded() {
        val target = currentTarget()
        if (target == appliedMode) {
            handler.removeCallbacks(applyRunnable)
            return
        }
        // 推迟到当前消息批次后执行，避免在 ViewPager2 触摸/转场过程中打断状态转换
        handler.removeCallbacks(applyRunnable)
        handler.post(applyRunnable)
    }

    private fun applyPendingTarget() {
        if (released) return
        applyMode(currentTarget())
    }

    private fun applyMode(mode: DisplayMode) {
        val window = activityProvider()?.window ?: return
        val targetWindowMode = mode.toWindowColorMode()
        val changed = window.colorMode != targetWindowMode
        if (changed) {
            window.colorMode = targetWindowMode
        }
        appliedMode = mode
        if (changed) {
            Log.d(TAG, "window.colorMode -> $mode (activePage=$activePhotoId)")
            scheduleGlassReset()
        }
    }

    private fun scheduleGlassReset() {
        // 立即一帧：常规情况下已能按新窗口状态重建；
        // 320ms 后再兜底一次：覆盖 SurfaceFlinger/转场尚未完成时重建失败的情况
        handler.removeCallbacks(glassResetRunnable)
        handler.removeCallbacks(glassResetDelayedRunnable)
        handler.post(glassResetRunnable)
        handler.postDelayed(glassResetDelayedRunnable, GLASS_RESET_FALLBACK_DELAY_MS)
    }

    private fun currentWindowMode(): DisplayMode {
        return when (activityProvider()?.window?.colorMode) {
            ActivityInfo.COLOR_MODE_HDR -> DisplayMode.HDR
            ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT -> DisplayMode.WIDE
            else -> DisplayMode.DEFAULT
        }
    }

    private fun DisplayMode.toWindowColorMode(): Int = when (this) {
        DisplayMode.HDR -> ActivityInfo.COLOR_MODE_HDR
        DisplayMode.WIDE -> ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
        DisplayMode.DEFAULT -> ActivityInfo.COLOR_MODE_DEFAULT
    }

    companion object {
        private const val TAG = "DetailColorMode"
        private const val MAX_CACHED_PAGES = 12
        private const val GLASS_RESET_FALLBACK_DELAY_MS = 320L
    }
}
