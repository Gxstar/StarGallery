package com.gxstar.stargallery.ui.common

import android.graphics.Outline
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import androidx.coordinatorlayout.widget.CoordinatorLayout
import com.gxstar.stargallery.R
import com.gxstar.stargallery.databinding.FragmentPhotosBinding
import com.gxstar.stargallery.databinding.ItemOverflowRowBinding
import com.gxstar.stargallery.databinding.ItemOverflowSectionBinding

/**
 * 右上角「更多」玻璃菜单：与顶栏玻璃胶囊同源（GlassStyler 配方 + backdropSource = 内容根），
 * 实时采样照片网格，替代原生白纸板 PopupMenu。
 *
 * 首页与相册详情共用 fragment_photos.xml，通过 [show] 传入各自的分组与动作，
 * 不存在「复用同一份 menu XML 靠隐藏项裁剪 → 可见项点击无响应」的问题。
 */
class OverflowMenu(
    private val binding: FragmentPhotosBinding,
    backdrop: View,
    private val onAction: (String) -> Unit
) {
    data class Item(
        val id: String,
        val iconRes: Int,
        val title: String,
        val value: String? = null,
        val showArrow: Boolean = false
    )

    data class Section(val title: String, val items: List<Item>)

    var isShowing: Boolean = false
        private set

    private val glass = binding.glassOverflowMenu
    private val container = binding.overflowMenuContainer
    private val scrim = binding.menuScrim
    private val density = glass.resources.displayMetrics.density

    init {
        GlassStyler.apply(glass, backdrop)
        // GlassStyler 默认按 min(w,h)/2 取圆角（适合正圆钮/胶囊），
        // 菜单面板是高矩形，需固定 20dp 圆角，否则会被裁成两端大半圆。
        val radius = 20f * density
        glass.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        scrim.setOnClickListener { dismiss() }
    }

    fun show(anchor: View, sections: List<Section>) {
        val inflater = LayoutInflater.from(glass.context)
        container.removeAllViews()

        sections.forEachIndexed { index, section ->
            if (index > 0) {
                val divider = View(glass.context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1
                    ).apply {
                        setMargins((16f * density).toInt(), 0, (16f * density).toInt(), 0)
                    }
                    setBackgroundColor(glass.context.getColor(R.color.info_divider))
                }
                container.addView(divider)
            }

            ItemOverflowSectionBinding.inflate(inflater, container, false).apply {
                root.text = section.title
                container.addView(root)
            }

            section.items.forEach { item ->
                val row = ItemOverflowRowBinding.inflate(inflater, container, false)
                row.ivIcon.setImageResource(item.iconRes)
                row.tvTitle.text = item.title
                if (item.value.isNullOrEmpty()) {
                    row.tvValue.visibility = View.GONE
                } else {
                    row.tvValue.text = item.value
                    row.tvValue.visibility = View.VISIBLE
                }
                row.ivArrow.visibility = if (item.showArrow) View.VISIBLE else View.GONE
                row.root.setOnClickListener {
                    dismiss()
                    onAction(item.id)
                }
                container.addView(row.root)
            }
        }

        // 锚定在「更多」按钮下方 8dp，右边缘对齐；坐标换算为根容器本地坐标
        val rootLoc = IntArray(2)
        val anchorLoc = IntArray(2)
        binding.root.getLocationOnScreen(rootLoc)
        anchor.getLocationOnScreen(anchorLoc)
        val topMargin = (anchorLoc[1] - rootLoc[1] + anchor.height + 8f * density).toInt()

        val lp = glass.layoutParams as CoordinatorLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.END
        lp.topMargin = topMargin
        glass.layoutParams = lp

        // 防止在矮屏 / 横屏上超出底部
        val maxHeight = (binding.root.height - topMargin - 16f * density).toInt().coerceAtLeast(240)
        container.post {
            if (glass.height > maxHeight) {
                glass.layoutParams = lp.apply { height = maxHeight }
            }
        }

        glass.alpha = 0f
        glass.translationY = (-8f * density)
        glass.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        isShowing = true
        glass.animate().alpha(1f).translationY(0f).setDuration(180).start()
    }

    fun dismiss() {
        if (!isShowing) return
        isShowing = false
        scrim.visibility = View.GONE
        glass.animate().alpha(0f).translationY(-6f * density).setDuration(140)
            .withEndAction {
                if (!isShowing) {
                    glass.visibility = View.GONE
                }
            }.start()
    }
}
