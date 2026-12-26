package com.gxstar.stargallery.ui.photos.filter

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gxstar.stargallery.R
import com.gxstar.stargallery.databinding.ItemFilterRowBinding
import com.gxstar.stargallery.databinding.LayoutBottomSheetFilterBinding
import com.gxstar.stargallery.ui.common.FastBlur
import com.gxstar.stargallery.ui.common.FrostedBackdropDrawable
import com.gxstar.stargallery.ui.common.GlassStyler
import com.gxstar.stargallery.ui.common.constrainBottomSheetWidth
import com.gxstar.stargallery.ui.photos.PhotosViewModel
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import kotlin.math.roundToInt

/**
 * 统一筛选面板（iOS 分组列表风格）
 *
 * 主视图：实时命中摘要 +「快速筛选」（只看收藏）+「按拍摄设备」维度卡片；
 * 列表子视图：维度标题 + 上游约束上下文 + 搜索框 + 胶囊选项。
 *
 * 维度行与选项全部按 [FilterDimensions] 注册表动态生成，
 * 新增筛选维度只需在注册表增加一项，这里不需要任何 when 分支。
 */
@AndroidEntryPoint
class FilterBottomSheet : BottomSheetDialogFragment() {

    private var _binding: LayoutBottomSheetFilterBinding? = null
    private val binding get() = _binding!!

    // 必须与 PhotosFragment 同用 activityViewModels()，否则面板拿到的是另一个实例，选择不会作用到首页列表
    private val viewModel: PhotosViewModel by activityViewModels()

    private val numberFormat: NumberFormat = NumberFormat.getIntegerInstance()

    /** 当前展开的维度，null 表示停留在主视图 */
    private var currentDimension: FilterDimension? = null

    /** 打开时直达的维度（来自 chip 条点击），null 表示停留在主视图 */
    private var startingDimensionId: FilterDimensionId? = null

    /** 各维度行的 binding，按注册顺序动态创建 */
    private val dimensionRows = linkedMapOf<FilterDimensionId, ItemFilterRowBinding>()

    /** 当前列表视图中的选项 View，key -> View，用于只同步选中态而不重建 */
    private val optionViewsByKey = linkedMapOf<String, FilterOptionView>()

    /** 当前维度的全部选项（不受搜索词影响），搜索只过滤渲染层 */
    private var allOptions: List<FilterOption> = emptyList()

    /** 已渲染的选项快照，内容不变则跳过重建，避免闪烁 */
    private var renderedOptions: List<FilterOption>? = null

    /** 列表页搜索词 */
    private var searchQuery: String = ""

    /** 列表是否处于展开形态（选项较多、带搜索框时启用） */
    private var listExpandedMode = false

    /** 面板轻磨砂背板（底层照片模糊 + 90% 染色） */
    private var backdropDrawable: FrostedBackdropDrawable? = null

    /** 当前持有的模糊背景位图（替换/销毁时回收） */
    private var currentBackdrop: Bitmap? = null

    /** 专用主题：在自定义 BottomSheet 主题上启用 edge-to-edge，让磨砂背景铺到屏幕底 */
    override fun getTheme(): Int = R.style.FilterSheetDialogTheme

    /** 背景抓取代次：新的请求/视图销毁后让旧回调作废 */
    private var backdropToken = 0

    /** 筛选变化后的背景刷新防抖任务 */
    private var backdropRefreshJob: Job? = null

    /** 底部安全区：主视图与列表底部 padding = 24dp + 手势条高度，避免内容贴进系统手势区 */
    private val insetsListener = androidx.core.view.OnApplyWindowInsetsListener { _, insets ->
        val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        val target = dp(24) + navBottom
        if (binding.mainView.paddingBottom != target) binding.mainView.updatePadding(bottom = target)
        if (binding.listView.paddingBottom != target) binding.listView.updatePadding(bottom = target)
        insets
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = LayoutBottomSheetFilterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        startingDimensionId = arguments
            ?.getString(ARG_DIMENSION_ID)
            ?.let { runCatching { FilterDimensionId.valueOf(it) }.getOrNull() }
        setupFrostedBackdrop()
        setupGlassButtons()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root, insetsListener)
        buildDimensionRows()
        setupListeners()
        observeViewModel()
        startingDimensionId?.let { showListView(FilterDimensions.of(it)) }
    }

    /**
     * 面板轻磨砂底
     *
     * 与信息卡同一套 [FrostedBackdropDrawable]：PixelCopy 抓底层照片网格 → 下采样 → 离屏模糊，
     * 再盖 90% 面板色染色，只透出约 10% 的色彩氛围，小字对比度不受影响；顶部 28dp 圆角、底部直角贴屏。
     */
    private fun setupFrostedBackdrop() {
        val panel = binding.root
        val density = resources.displayMetrics.density
        val radiusPx = 28f * density
        val drawable = FrostedBackdropDrawable(
            host = panel,
            cornerRadius = radiusPx,
            bottomCornerRadius = 0f
        ).apply {
            setColors(
                tint = ContextCompat.getColor(requireContext(), R.color.filter_frost_tint),
                dim = ContextCompat.getColor(requireContext(), R.color.filter_frost_dim),
                border = ContextCompat.getColor(requireContext(), R.color.filter_frost_border),
                borderWidth = 1f * density
            )
        }
        panel.background = drawable
        panel.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        panel.elevation = 10f * density
        backdropDrawable = drawable
        captureBackdrop()
    }

    /**
     * 小件玻璃：关闭圆钮 + 清除全部胶囊
     *
     * 与首页顶栏同一套 GlassStyler 配方；面板是独立对话框窗口，采样不到主窗口照片，
     * 这里采样面板自身的磨砂层做实时 backdrop，得到透面玻璃的折射边缘/高光与轻投影。
     */
    private fun setupGlassButtons() {
        val backdrop = binding.root
        GlassStyler.apply(binding.glassClose, backdrop)
        GlassStyler.apply(binding.glassClear, backdrop)
    }

    /**
     * 按注册表在分组卡片内生成维度行
     *
     * 每行自带图标容器 + 标题 + 取值摘要，行间由内缩进分割线分隔。
     */
    private fun buildDimensionRows() {
        val container = binding.dimensionContainer
        container.removeAllViews()
        dimensionRows.clear()

        FilterDimensions.ALL.forEachIndexed { index, dimension ->
            val row = ItemFilterRowBinding.inflate(layoutInflater, container, false)
            row.ivIcon.setImageResource(dimension.iconRes)
            row.tvTitle.text = getString(dimension.titleRes)
            row.divider.visibility = if (index == FilterDimensions.ALL.lastIndex) View.GONE else View.VISIBLE
            row.root.setOnClickListener { showListView(dimension) }
            container.addView(row.root)
            dimensionRows[dimension.id] = row
        }
    }

    private fun setupListeners() {
        binding.btnClose.setOnClickListener { dismiss() }
        binding.btnBackFromList.setOnClickListener { showMainView() }
        binding.btnClear.setOnClickListener { viewModel.clearAllFilters() }
        binding.rowFavorites.setOnClickListener { viewModel.toggleFavoritesOnly() }
        binding.btnClearDimension.setOnClickListener {
            currentDimension?.let { viewModel.clearDimension(it.id) }
        }
        binding.btnClearSearch.setOnClickListener { binding.etSearch.setText("") }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                binding.btnClearSearch.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                if (currentDimension != null) applyOptionFilter()
            }
        })
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else {
                false
            }
        }
    }

    private fun observeViewModel() {
        // 筛选状态 + 实时命中张数：驱动摘要、行取值、开关、清除入口与列表选中态
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(viewModel.filterState, viewModel.filteredPhotoCount) { state, count ->
                    state to count
                }.collect { (state, count) ->
                    binding.switchFavorites.isChecked = state.favoritesOnly
                    updateSummary(state, count)
                    updateRowValues(state)
                    setClearAllVisible(state.hasAnyFilter())
                    currentDimension?.let { dimension ->
                        syncOptionChecks(state.selectionOf(dimension.id))
                        binding.btnClearDimension.visibility =
                            if (state.selectionOf(dimension.id).isEmpty()) View.GONE else View.VISIBLE
                        updateListSubtitle(dimension, state)
                    }
                    // 筛选变化会重排背后照片网格：等列表刷新后重抓磨砂底
                    scheduleBackdropRefresh()
                }
            }
        }

        // 选项与计数：仅当当前维度的选项内容真的变化时才重建
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.filterOptions.collect { optionsMap ->
                    val dimension = currentDimension ?: return@collect
                    val options = optionsMap[dimension.id] ?: emptyList()
                    if (options != renderedOptions) {
                        allOptions = options
                        renderedOptions = options
                        applyOptionFilter()
                    }
                    syncOptionChecks(viewModel.filterState.value.selectionOf(dimension.id))
                }
            }
        }

        // 相册排除属于隐式过滤，这里给出可见提示
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.activeConditions.collect { conditions ->
                    val hasExcluded = conditions.any { it is ActiveCondition.ExcludedAlbums }
                    binding.tvExcludedHint.visibility =
                        if (hasExcluded) View.VISIBLE else View.GONE
                }
            }
        }
    }

    // ==================== 视图切换 ====================

    private fun showMainView() {
        currentDimension = null
        resetOptionState()
        binding.listView.visibility = View.GONE
        binding.mainScroll.visibility = View.VISIBLE
        binding.mainView.alpha = 0f
        binding.mainView.animate().alpha(1f).setDuration(200).start()
        applySheetMode(listMode = false)
        updateRowValues(viewModel.filterState.value)
    }

    private fun showListView(dimension: FilterDimension) {
        currentDimension = dimension
        resetOptionState()
        binding.etSearch.hint = getString(R.string.filter_search_hint, getString(dimension.titleRes))
        binding.mainScroll.visibility = View.GONE
        binding.listView.visibility = View.VISIBLE
        binding.listView.alpha = 0f
        binding.listView.animate().alpha(1f).setDuration(200).start()

        binding.tvListTitle.text = getString(dimension.titleRes)

        val state = viewModel.filterState.value
        updateListSubtitle(dimension, state)
        val selected = state.selectionOf(dimension.id)
        binding.btnClearDimension.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE

        val options = viewModel.filterOptions.value[dimension.id] ?: emptyList()
        allOptions = options
        renderedOptions = options
        applyOptionFilter()
        syncOptionChecks(selected)
    }

    /** 重置搜索框与选项渲染缓存（切换视图时调用） */
    private fun resetOptionState() {
        renderedOptions = null
        allOptions = emptyList()
        searchQuery = ""
        optionViewsByKey.clear()
        if (binding.etSearch.text?.isNotEmpty() == true) binding.etSearch.text.clear()
        binding.btnClearSearch.visibility = View.GONE
    }

    /**
     * 两种面板形态
     *
     * 主视图与选项少的列表按内容高度紧凑展示；
     * 选项较多、带搜索框的列表展开到约 3/4 屏 —— 顶部留出一截背景，
     * 筛选时能直接看到背后照片的实时变化；输入法弹出时顶部留白收到最小，
     * 把可用高度让给选项列表，保证搜索时选项区仍可滚动可达。
     */
    private fun applySheetMode(listMode: Boolean) {
        listExpandedMode = listMode
        binding.root.layoutParams = binding.root.layoutParams.apply {
            height = if (listMode) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        binding.listView.layoutParams = binding.listView.layoutParams.apply {
            height = if (listMode) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        binding.optionsScroll.layoutParams = (binding.optionsScroll.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (listMode) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            weight = if (listMode) 1f else 0f
        }

        val sheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val behavior = BottomSheetBehavior.from(sheet)
        behavior.isFitToContents = true
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        if (listMode) {
            updateSheetHeight()
        } else {
            // 主视图/少选项列表：恢复内容高度（紧凑）
            val lp = sheet.layoutParams
            if (lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                sheet.layoutParams = lp
            }
        }
    }

    /**
     * 列表展开时设定面板高度
     *
     * 面板约占屏高 3/4，顶部露出背后被实时筛选的照片；
     * 选项区在这个高度内滚动，能边看选项边看照片变化。
     */
    private fun updateSheetHeight() {
        val sheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val screenHeight = resources.displayMetrics.heightPixels
        val targetHeight = (screenHeight * LIST_SHEET_HEIGHT_RATIO).toInt()
        val lp = sheet.layoutParams
        if (lp.height != targetHeight) {
            lp.height = targetHeight
            sheet.layoutParams = lp
        }
    }

    // ==================== 选项渲染 ====================
    /** 按当前搜索词从 [allOptions] 过滤并渲染选项；搜索框可见性也在这里统一更新 */
    private fun applyOptionFilter() {
        val dimension = currentDimension ?: return
        val query = searchQuery.trim()
        val visible = if (query.isEmpty()) {
            allOptions
        } else {
            allOptions.filter { option ->
                displayNameOf(option).contains(query, ignoreCase = true) ||
                    option.display.contains(query, ignoreCase = true)
            }
        }
        val needSearchBox = allOptions.size > SEARCH_THRESHOLD
        binding.searchBox.visibility = if (needSearchBox) View.VISIBLE else View.GONE
        if (needSearchBox != listExpandedMode) {
            applySheetMode(listMode = needSearchBox)
        }
        renderOptions(dimension, visible, query.isNotEmpty())
    }

    private fun renderOptions(dimension: FilterDimension, options: List<FilterOption>, filtered: Boolean) {
        val group = binding.cgOptions
        group.removeAllViews()
        optionViewsByKey.clear()

        val selected = viewModel.filterState.value.selectionOf(dimension.id)
        options.forEach { option ->
            val optionView = FilterOptionView(requireContext())
            optionView.bind(
                name = displayNameOf(option),
                count = numberFormat.format(option.count),
                checked = option.key in selected
            )
            optionView.setOnClickListener {
                currentDimension?.let { viewModel.toggleDimension(it.id, option.key) }
            }
            group.addView(optionView)
            optionViewsByKey[option.key] = optionView
        }

        val hasOptions = options.isNotEmpty()
        binding.optionsScroll.visibility = if (hasOptions) View.VISIBLE else View.GONE
        binding.tvEmpty.visibility = if (hasOptions) View.GONE else View.VISIBLE
        binding.tvEmpty.text =
            getString(if (filtered) R.string.filter_empty_search else R.string.filter_empty_options)
    }

    /** 只同步选中态，不重建视图；选中态一律以 ViewModel 状态为唯一依据 */
    private fun syncOptionChecks(selected: Set<String>) {
        optionViewsByKey.forEach { (key, view) ->
            view.applyChecked(key in selected)
        }
    }

    // ==================== 文案与取值摘要 ====================

    private fun updateSummary(state: FilterState, count: Int) {
        binding.tvSummary.text = getString(
            if (state.hasAnyFilter()) R.string.filter_summary_filtered else R.string.filter_summary_total,
            numberFormat.format(count)
        )
    }

    private fun updateRowValues(state: FilterState) {
        dimensionRows.forEach { (id, row) ->
            val selected = state.selectionOf(id)
            row.tvValue.text = summarizeSelection(selected)
            row.tvValue.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (selected.isNotEmpty()) R.color.accent else R.color.text_tertiary
                )
            )
        }
    }

    /** 主视图行取值的二级摘要：未设置 / 具体值 / 已选 N 项 · 预览 */
    private fun summarizeSelection(selected: Set<String>): String {
        if (selected.isEmpty()) return getString(R.string.filter_not_set)
        val labels = selected.map { valueLabelOf(it) }
        if (labels.size == 1) return labels.first()
        val preview = labels.take(2).joinToString(", ")
        return getString(R.string.filter_multiple_summary, labels.size, preview)
    }

    /** 列表页副标题：上游约束（父维度已选）+ 当前维度已选数 */
    private fun updateListSubtitle(dimension: FilterDimension, state: FilterState) {
        val parts = mutableListOf<String>()
        nearestSelectedAncestor(dimension, state)?.let { ancestor ->
            parts += getString(
                R.string.filter_chip_dimension,
                getString(ancestor.titleRes),
                compactSelection(state.selectionOf(ancestor.id))
            )
        }
        val selectedCount = state.selectionOf(dimension.id).size
        if (selectedCount > 0) {
            parts += getString(R.string.filter_selected_count, selectedCount)
        }
        binding.tvListSubtitle.text =
            if (parts.isEmpty()) getString(R.string.filter_list_default_subtitle) else parts.joinToString(" · ")
    }

    private fun nearestSelectedAncestor(dimension: FilterDimension, state: FilterState): FilterDimension? {
        var ancestor = dimension.parent?.let { FilterDimensions.of(it) }
        while (ancestor != null) {
            if (state.selectionOf(ancestor.id).isNotEmpty()) return ancestor
            ancestor = ancestor.parent?.let { FilterDimensions.of(it) }
        }
        return null
    }

    private fun compactSelection(selected: Set<String>): String =
        if (selected.size == 1) valueLabelOf(selected.first())
        else getString(R.string.filter_selected_count, selected.size)

    private fun valueLabelOf(key: String): String =
        if (key == UNKNOWN_KEY) getString(R.string.filter_unknown) else cleanLabel(key)

    private fun displayNameOf(option: FilterOption): String =
        if (option.isUnknown) getString(R.string.filter_unknown) else cleanLabel(option.display)

    /**
     * 清洗展示用标签
     *
     * EXIF 原始字节可能带替换符（U+FFFD）、控制字符、零宽字符或换行，
     * 直接渲染会出现乱码；这里只影响显示，选择仍用原始 key。
     * 清洗后为空回退「未识别」，与真正的「未知（无 EXIF）」区分开。
     */
    private fun cleanLabel(raw: String?): String {
        if (raw.isNullOrEmpty()) return getString(R.string.filter_unrecognized)
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch == '\uFFFD' -> Unit
                ch.code < 0x20 && ch != ' ' -> Unit
                ch.code == 0x200B || ch.code == 0x200C || ch.code == 0x200D || ch.code == 0xFEFF -> Unit
                else -> sb.append(ch)
            }
        }
        val cleaned = sb.toString().replace(WHITESPACE_REGEX, " ").trim()
        return cleaned.ifEmpty { getString(R.string.filter_unrecognized) }
    }

    /** 清除全部条件（玻璃容器 + 文本）随是否存在生效条件显隐 */
    private fun setClearAllVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        binding.glassClear.visibility = v
        binding.btnClear.visibility = v
    }

    /** 筛选变化后延迟抓帧：等背后网格完成实时刷新，同时合并连续点选只取最后一帧 */
    private fun scheduleBackdropRefresh() {
        backdropRefreshJob?.cancel()
        backdropRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(BACKDROP_REFRESH_DELAY_MS)
            captureBackdrop()
        }
    }

    /**
     * 抓底层 Activity 窗口画面做模糊底
     *
     * PixelCopy 抓主窗口（不含对话框遮罩）→ 下采样约 260px 宽 → 后台 [FastBlur] 三趟盒式模糊。
     * 每次请求带 token，视图销毁或更新的请求到来后旧回调直接丢弃并回收位图。
     */
    private fun captureBackdrop() {
        val activity = activity ?: return
        val window = activity.window ?: return
        val decor = window.decorView
        val width = decor.width
        val height = decor.height
        if (width <= 0 || height <= 0) return

        val targetWidth = 260
        val scale = targetWidth.toFloat() / width
        val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
        val origin = IntArray(2)
        decor.getLocationOnScreen(origin)
        val token = ++backdropToken

        val full = try {
            createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            return
        }
        PixelCopy.request(window, full, { result ->
            if (result != PixelCopy.SUCCESS) {
                full.recycle()
                return@request
            }
            val owner = _binding?.let { viewLifecycleOwner } ?: run {
                full.recycle()
                return@request
            }
            if (token != backdropToken || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                full.recycle()
                return@request
            }
            val small = full.scale(targetWidth, targetHeight, true)
            if (small !== full) full.recycle()
            owner.lifecycleScope.launch {
                var blurred: Bitmap? = null
                try {
                    blurred = withContext(Dispatchers.Default) {
                        try {
                            FastBlur.blur(small, radius = 10)
                        } catch (t: Throwable) {
                            null
                        } finally {
                            if (!small.isRecycled) small.recycle()
                        }
                    }
                    val fresh = blurred
                    if (fresh != null && _binding != null && token == backdropToken) {
                        backdropDrawable?.setBackdrop(fresh, scale, origin[0], origin[1])
                        val old = currentBackdrop
                        currentBackdrop = fresh
                        if (old != null && old !== fresh && !old.isRecycled) old.recycle()
                        binding.root.invalidate()
                        blurred = null // 所有权已转移给 currentBackdrop
                    }
                } finally {
                    blurred?.let { if (!it.isRecycled) it.recycle() }
                }
            }
        }, Handler(Looper.getMainLooper()))
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
        binding.etSearch.clearFocus()
    }

    private fun FilterState.hasAnyFilter(): Boolean =
        favoritesOnly || hasDimensionSelection || searchQuery != null

    override fun onStart() {
        super.onStart()
        setupEdgeToEdge()
        // 选项列表较多，平板上限宽 560dp 并居中，避免横向拉伸
        constrainBottomSheetWidth(560)
        // 直达维度时确保列表形态生效（onViewCreated 阶段 behavior 可能尚未布局）
        if (currentDimension != null) applySheetMode(listMode = listExpandedMode)
        // 略降遮罩浓度：面板外露出的照片要能看清，便于对照实时筛选结果
        dialog?.window?.setDimAmount(0.3f)
    }

    /**
     * 对话框窗口改为 edge-to-edge
     *
     * 默认对话框内容区止于系统导航栏之上，底部露出的导航栏底色（主题浅色 surface）
     * 与磨砂面板形成一条横向色差，还会挤占手势条安全区、把面板下部衬得像被切断。
     * 改为 edge-to-edge 后磨砂背景铺到屏幕最底，底部内容间距由 [insetsListener] 补。
     */
    private fun setupEdgeToEdge() {
        val dialog = dialog ?: return
        val window = dialog.window ?: return
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        // 关掉系统给手势条叠的半透明保护层，避免底部再出现一层色带
        window.isNavigationBarContrastEnforced = false
        window.isStatusBarContrastEnforced = false
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        releaseBottomSheetSystemInsets()
        // Material 可能在 window attach 时再次应用 fitsSystemWindows，下一帧再兜一次
        window.decorView.post { if (_binding != null) releaseBottomSheetSystemInsets() }
    }

    /**
     * 清掉 BottomSheetDialog 容器上的系统栏内边距
     *
     * Material 的 BottomSheetDialog 在非 edge-to-edge 路径下会给 container / coordinator
     * 设 `fitsSystemWindows=true`，内容就在导航栏之上结束，底部露出窗口底色形成横向色差，
     * 面板下部也显得像被切断。这里强制释放，让磨砂面板铺到屏幕最底；
     * 手势条安全间距由 root 的 [insetsListener] 自己补在内容底部。
     */
    private fun releaseBottomSheetSystemInsets() {
        val dialog = dialog ?: return
        intArrayOf(
            com.google.android.material.R.id.container,
            com.google.android.material.R.id.coordinator
        ).forEach { id ->
            val v = dialog.findViewById<View>(id) ?: return@forEach
            if (v.fitsSystemWindows) v.fitsSystemWindows = false
            if (v.paddingLeft != 0 || v.paddingTop != 0 || v.paddingRight != 0 || v.paddingBottom != 0) {
                v.setPadding(0, 0, 0, 0)
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroyView() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root, null)
        backdropRefreshJob?.cancel()
        backdropRefreshJob = null
        backdropToken++
        backdropDrawable = null
        currentBackdrop?.let { if (!it.isRecycled) it.recycle() }
        currentBackdrop = null
        dimensionRows.clear()
        optionViewsByKey.clear()
        renderedOptions = null
        allOptions = emptyList()
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "FilterBottomSheet"
        private const val ARG_DIMENSION_ID = "dimension_id"

        /** 选项数超过该阈值才显示搜索框，避免小题大做 */
        private const val SEARCH_THRESHOLD = 8

        /** 列表展开时面板占屏高的比例，剩余部分露出背后的照片 */
        private const val LIST_SHEET_HEIGHT_RATIO = 0.72f

        /** 筛选变化后等网格刷新再重抓模糊底的防抖时长 */
        private const val BACKDROP_REFRESH_DELAY_MS = 220L

        private val WHITESPACE_REGEX = Regex("\\s+")

        /**
         * @param dimensionId 打开时直达的维度（如从 chip 条点击进入），null 表示主视图
         */
        fun newInstance(dimensionId: FilterDimensionId? = null): FilterBottomSheet =
            FilterBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_DIMENSION_ID, dimensionId?.name)
                }
            }
    }
}
