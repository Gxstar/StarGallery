package com.gxstar.stargallery.ui.photos.filter

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * 详情页翻页所需的活动筛选条件快照（导航参数用）。
 *
 * 用「维度名 -> 选中值列表」的通用结构替代原先硬编码的
 * filterCameraMake / filterCameraModel / filterLensModel 三个字符串参数：
 * 新增维度时只要在 [FilterDimensions] 注册即可自动传递与过滤，无需再改导航与详情页。
 */
@Parcelize
data class FilterCriteria(
    /** key = [FilterDimensionId.name]，value = 该维度选中的归一化值（空串代表「未知」） */
    val selections: Map<String, List<String>> = emptyMap()
) : Parcelable {

    fun selectionOf(id: FilterDimensionId): Set<String> =
        selections[id.name]?.toSet() ?: emptySet()

    val isEmpty: Boolean
        get() = selections.isEmpty()

    companion object {
        /** 从首页筛选状态提取非空维度选择；没有任何维度筛选时返回 null */
        fun from(state: FilterState): FilterCriteria? {
            val active = state.selections.filterValues { it.isNotEmpty() }
            if (active.isEmpty()) return null
            return FilterCriteria(
                active.mapKeys { it.key.name }.mapValues { it.value.toList() }
            )
        }
    }
}
