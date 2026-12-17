package com.gxstar.stargallery.ui.common

import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver

/**
 * 屏蔽 Fragment 退出动画结束那一帧的「回弹闪帧」。
 *
 * androidx Fragment 的退出动画会被包进 FragmentAnim$EndViewTransitionAnimation：
 * 容器先 startViewTransition 让视图留在层级里，动画播完时内层 AnimationSet 返回 false
 * 且不再写入变换，外层仍返回 true，于是退出中的 Fragment 根视图会在这一帧以原始位置
 * 被完整画出来 —— 表现就是「滑回列表后又闪一帧详情页」。
 *
 * 这里在 pre-draw 里检测到该包装动画已播完就把根视图透明化，
 * 让那一帧以及移除前的后续帧不再显示旧页面。
 */
object ExitAnimationFlashGuard {

    private const val WRAPPER_NAME = "EndViewTransitionAnimation"

    fun attach(view: View) {
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val animation = view.animation ?: return true
                if (!animation.javaClass.name.contains(WRAPPER_NAME)) return true
                val start = animation.startTime
                val duration = animation.duration
                if (start > 0L && duration > 0L && SystemClock.uptimeMillis() - start >= duration) {
                    view.alpha = 0f
                }
                return true
            }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.viewTreeObserver.addOnPreDrawListener(listener)
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (v.viewTreeObserver.isAlive) {
                    v.viewTreeObserver.removeOnPreDrawListener(listener)
                }
            }
        })
        if (view.isAttachedToWindow) {
            view.viewTreeObserver.addOnPreDrawListener(listener)
        }
    }
}
