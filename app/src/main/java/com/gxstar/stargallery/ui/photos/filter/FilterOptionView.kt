package com.gxstar.stargallery.ui.photos.filter

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.Checkable
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.gxstar.stargallery.R

/**
 * 单个筛选选项胶囊
 *
 * 名称与命中张数分字号/分色排版（名称 14sp 主色，张数 12sp 次级色），
 * 未选为白底细描边，选中为 accent 实心 + 对勾，
 * 长名称单行省略，避免长相机型号撑爆流式布局。
 *
 * 选中态仍由外部（ViewModel 的 [FilterState]）驱动，这里只负责呈现。
 */
class FilterOptionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr), Checkable {

    private val nameView: TextView
    private val countView: TextView
    private val checkView: ImageView
    private var checked = false

    private val nameColorNormal = ContextCompat.getColor(context, R.color.text_primary)
    private val countColorNormal = ContextCompat.getColor(context, R.color.text_tertiary)
    private val nameColorChecked = Color.WHITE
    private val countColorChecked = 0xCCFFFFFF.toInt()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        background = ContextCompat.getDrawable(context, R.drawable.bg_filter_chip)
        minimumHeight = dp(38)
        setPadding(dp(12), 0, dp(14), 0)

        checkView = ImageView(context).apply {
            setImageResource(R.drawable.ic_check_white)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = GONE
        }
        addView(checkView, LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(5) })

        nameView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(200)
        }
        addView(nameView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        countView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            setPadding(dp(5), 0, 0, 0)
        }
        addView(countView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        applyTextColors()
    }

    /** 绑定内容与选中态（供外部在重建/同步时调用） */
    fun bind(name: String, count: String, checked: Boolean) {
        nameView.text = name
        countView.text = count
        contentDescription = "$name $count"
        applyChecked(checked)
    }

    fun isOptionChecked(): Boolean = checked

    fun applyChecked(checked: Boolean) {
        if (this.checked == checked) return
        this.checked = checked
        checkView.visibility = if (checked) VISIBLE else GONE
        applyTextColors()
        refreshDrawableState()
    }

    override fun isChecked(): Boolean = checked

    override fun setChecked(checked: Boolean) {
        applyChecked(checked)
    }

    override fun toggle() {
        applyChecked(!checked)
    }

    override fun onCreateDrawableState(extraSpace: Int): IntArray {
        val state = super.onCreateDrawableState(extraSpace + 1)
        if (checked) {
            mergeDrawableStates(state, CHECKED_STATE_SET)
        }
        return state
    }

    private fun applyTextColors() {
        nameView.setTextColor(if (checked) nameColorChecked else nameColorNormal)
        countView.setTextColor(if (checked) countColorChecked else countColorNormal)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        val CHECKED_STATE_SET = intArrayOf(android.R.attr.state_checked)
    }
}
