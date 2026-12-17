package com.gxstar.stargallery.ui.photos

import android.graphics.Canvas
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gxstar.stargallery.R
import com.gxstar.stargallery.ui.photos.model.PhotoModel
import me.zhanghai.android.fastscroll.FastScroller
import me.zhanghai.android.fastscroll.PopupTextProvider
import me.zhanghai.android.fastscroll.Predicate
import kotlin.math.max

/**
 * 照片网格专用的快速滚动条 [FastScroller.ViewHelper]。
 *
 * 背景：fastscroll 库默认的 RecyclerViewHelper 假设网格项「等高且不跨列」：
 * - getItemHeight() 直接取第一个子 View 的高度当作所有行高
 * - getItemCount()/getFirstItemPosition() 按 adapter 位置 / spanCount 估算行号
 *
 * 而照片网格里混有占满整行的日期分组头（高度远小于照片格，且跨列），
 * 只扣收藏后几乎每组都是「日期头 + 1~2 张照片」交替出现：
 * 第一个子 View 的高度在日期头/照片之间反复切换，行号换算也完全失真，
 * 导致右侧滚动条滑块剧烈乱跳、拖动定位不准。
 *
 * 本实现按列表内容精确构建「行模型」：
 * - 日期头独占一行（高度由 item_date_header 实测）
 * - 照片按 spanCount 打包成行（首行含顶部间距，后续行只含底部间距）
 * - 记录每个 adapter 位置对应的行顶 Y，以及每行起始位置/行顶 Y
 * 这样滚动偏移与滚动范围都在同一「内容像素坐标系」中，滑块位置/拖动定位都精确且平滑。
 */
class PhotoGridFastScrollHelper(
    private val recyclerView: RecyclerView,
    private val spacingPx: Int,
    private val popupTextProvider: PopupTextProvider? = null
) : FastScroller.ViewHelper {

    private class RowModel(
        val itemCount: Int,
        /** 每个 adapter 位置所在行的行顶 Y（相对内容区第一行，不含 paddingTop） */
        val rowTopOf: IntArray,
        /** 每一行的起始 adapter 位置（升序） */
        val rowStarts: IntArray,
        /** 每一行的行顶 Y（升序，rowTops[i] 对应 rowStarts[i]） */
        val rowTops: IntArray,
        /** 内容区总高度（不含 padding） */
        val totalHeight: Int
    )

    private var cachedList: List<PhotoModel>? = null
    private var cachedSpanCount = -1
    private var cachedGridWidth = -1
    private var cachedModel: RowModel? = null
    private var headerHeight = 0

    // ==================== FastScroller.ViewHelper ====================

    override fun addOnPreDrawListener(onPreDraw: Runnable) {
        // 与库内 RecyclerViewHelper 保持一致：借 ItemDecoration.onDraw 在每次绘制时回调
        recyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
                onPreDraw.run()
            }
        })
    }

    override fun addOnScrollChangedListener(onScrollChanged: Runnable) {
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                onScrollChanged.run()
            }
        })
    }

    override fun addOnTouchEventListener(onTouchEvent: Predicate<MotionEvent>) {
        recyclerView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                return onTouchEvent.test(e)
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                onTouchEvent.test(e)
            }
        })
    }

    override fun getScrollRange(): Int {
        val model = ensureModel() ?: return 0
        return recyclerView.paddingTop + model.totalHeight + recyclerView.paddingBottom
    }

    override fun getScrollOffset(): Int {
        val model = ensureModel() ?: return 0
        val lm = recyclerView.layoutManager as? GridLayoutManager ?: return 0
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION || pos >= model.itemCount) return 0
        val child = lm.findViewByPosition(pos) ?: return 0
        val offset = recyclerView.paddingTop + model.rowTopOf[pos] - lm.getDecoratedTop(child)
        val maxOffset = (getRangeWithPadding(model) - recyclerView.height).coerceAtLeast(0)
        return offset.coerceIn(0, maxOffset)
    }

    override fun scrollTo(offset: Int) {
        val model = ensureModel() ?: return
        val lm = recyclerView.layoutManager as? GridLayoutManager ?: return
        val maxOffset = (getRangeWithPadding(model) - recyclerView.height).coerceAtLeast(0)
        val target = offset.coerceIn(0, maxOffset)
        val rowTops = model.rowTops
        if (rowTops.isEmpty()) return

        // 目标滚动位置对应的视口顶部在内容区中的 Y 坐标
        val contentY = target - recyclerView.paddingTop
        // 二分查找最后一个 rowTop <= contentY 的行
        var lo = 0
        var hi = rowTops.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (rowTops[mid] <= contentY) lo = mid else hi = mid - 1
        }
        // scrollToPositionWithOffset 的 offset 相对 paddingTop 起点：
        // 让该行行顶落在视口 y = paddingTop + rowTop - target 处
        lm.scrollToPositionWithOffset(model.rowStarts[lo], rowTops[lo] - target)
    }

    override fun getPopupText(): CharSequence? {
        val provider = popupTextProvider ?: return null
        val lm = recyclerView.layoutManager as? GridLayoutManager ?: return null
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return null
        return provider.getPopupText(recyclerView, pos)
    }

    // ==================== 行模型 ====================

    private fun getRangeWithPadding(model: RowModel): Int {
        return recyclerView.paddingTop + model.totalHeight + recyclerView.paddingBottom
    }

    private fun ensureModel(): RowModel? {
        val adapter = recyclerView.adapter as? PhotoListAdapter ?: return null
        val lm = recyclerView.layoutManager as? GridLayoutManager ?: return null
        val list = adapter.currentList
        val width = recyclerView.width
        val gridWidth = width - recyclerView.paddingLeft - recyclerView.paddingRight
        val spanCount = lm.spanCount

        val cached = cachedModel
        if (cached != null &&
            cachedList === list &&
            cachedSpanCount == spanCount &&
            cachedGridWidth == gridWidth
        ) {
            return cached
        }

        if (list.isEmpty() || gridWidth <= 0 || spanCount <= 0) {
            cachedModel = null
            cachedList = list
            cachedSpanCount = spanCount
            cachedGridWidth = gridWidth
            return null
        }

        val model = buildRowModel(list, gridWidth, spanCount)
        cachedModel = model
        cachedList = list
        cachedSpanCount = spanCount
        cachedGridWidth = gridWidth
        return model
    }

    private fun buildRowModel(
        list: List<PhotoModel>,
        gridWidth: Int,
        spanCount: Int
    ): RowModel {
        val headerH = getHeaderHeight()
        // 与 GridLayoutManager + GridSpacingItemDecoration(includeEdge=true) 的真实几何保持一致：
        // 列槽宽 = gridWidth / spanCount，最宽列的左右间距和 = spacing + spacing / spanCount
        val slotWidth = gridWidth / spanCount
        val cellSize = max(0, slotWidth - spacingPx - spacingPx / spanCount)
        // 每组第一行照片：顶部 spacing + 底部 spacing；后续行只有底部 spacing
        val firstPhotoRowHeight = cellSize + spacingPx * 2
        val normalPhotoRowHeight = cellSize + spacingPx

        val itemCount = list.size
        val rowTopOf = IntArray(itemCount)
        val rowStarts = ArrayList<Int>()
        val rowTops = ArrayList<Int>()

        var top = 0
        var i = 0
        while (i < itemCount) {
            if (list[i] is PhotoModel.SeparatorItem) {
                // 日期头：独占一整行
                rowTopOf[i] = top
                rowStarts.add(i)
                rowTops.add(top)
                top += headerH
                i++
            } else {
                // 照片行：从当前位置开始最多打包 spanCount 张（遇到日期头即止）
                val rowStart = i
                val isFirstPhotoRowInGroup =
                    rowStart == 0 || list[rowStart - 1] is PhotoModel.SeparatorItem
                val rowHeight = if (isFirstPhotoRowInGroup) {
                    firstPhotoRowHeight
                } else {
                    normalPhotoRowHeight
                }
                rowStarts.add(rowStart)
                rowTops.add(top)
                var filled = 0
                while (i < itemCount && filled < spanCount && list[i] is PhotoModel.PhotoItem) {
                    rowTopOf[i] = top
                    i++
                    filled++
                }
                top += rowHeight
            }
        }
        return RowModel(
            itemCount = itemCount,
            rowTopOf = rowTopOf,
            rowStarts = rowStarts.toIntArray(),
            rowTops = rowTops.toIntArray(),
            totalHeight = top
        )
    }

    private fun getHeaderHeight(): Int {
        if (headerHeight <= 0) {
            val view = LayoutInflater.from(recyclerView.context)
                .inflate(R.layout.item_date_header, null, false)
            val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            view.measure(spec, spec)
            headerHeight = view.measuredHeight
        }
        return headerHeight
    }
}
