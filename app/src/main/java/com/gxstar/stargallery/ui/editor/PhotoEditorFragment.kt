package com.gxstar.stargallery.ui.editor

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.gxstar.stargallery.R
import com.gxstar.stargallery.databinding.FragmentPhotoEditorBinding
import com.gxstar.stargallery.databinding.ViewEditorSliderRowBinding
import com.gxstar.stargallery.ui.common.GlassStyler
import com.gxstar.stargallery.ui.editor.crop.CropGeometryOps
import com.gxstar.stargallery.ui.editor.lut.LutEntry
import com.gxstar.stargallery.ui.editor.model.AdjustCategory
import com.gxstar.stargallery.ui.editor.model.AdjustParam
import com.gxstar.stargallery.ui.editor.model.EditAdjustments
import com.gxstar.stargallery.ui.editor.model.EditState
import com.gxstar.stargallery.ui.editor.model.EditorTool
import com.gxstar.stargallery.ui.editor.render.PreviewRenderer
import com.gxstar.stargallery.ui.editor.ui.EditorSliderView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@AndroidEntryPoint
class PhotoEditorFragment : Fragment() {

    private var _binding: FragmentPhotoEditorBinding? = null
    private val binding get() = _binding!!

    private val viewModel: PhotoEditorViewModel by viewModels()

    private lateinit var previewRenderer: PreviewRenderer
    private lateinit var lutAdapter: PhotoEditorLutAdapter

    private data class SliderRow(
        val root: View,
        val slider: EditorSliderView,
        val label: TextView,
        val value: TextView
    )

    private data class RatioChip(val key: String, val labelRes: Int, val ratio: Float?)

    private val sliderRows = LinkedHashMap<AdjustParam, SliderRow>()
    private val ratioChips = ArrayList<Pair<RatioChip, TextView>>()

    private var currentTool: EditorTool = EditorTool.ADJUST
    private var currentCategory: AdjustCategory = AdjustCategory.TONE
    private var isCropMode = false
    private var isComparing = false
    private var currentCropBitmap: Bitmap? = null
    private var selectedRatioKey: String = KEY_FREE
    private val lutThumbs = HashMap<String, Bitmap>()
    private var thumbsJob: Job? = null
    private var lastLoadedThumbKey: String? = null
    private var gestureInsetLeft = 0
    private var gestureInsetRight = 0

    /** 竖屏面板折叠档位：默认半开（3 行滑块），把画布还给预览；横屏始终全高 */
    private enum class PanelDetent { COLLAPSED, HALF, FULL }
    private var panelDetent = PanelDetent.HALF
    private var panelHeightAnimator: ValueAnimator? = null
    private var panelFadeAnimator: ValueAnimator? = null

    private val importLutLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { viewModel.importLut(it, queryDisplayName(it)) }
        }

    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            onCloseRequested()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentPhotoEditorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        previewRenderer = PreviewRenderer()
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        setupGlass()
        setupInsets()
        setupSliders()
        setupRatioChips()
        setupLutAdapter()
        setupViews()
        setupPanelGrabber()
        setupObservers()
        applyOrientationLayout()
        updatePanelHeights()
        applySystemBarStyle()

        binding.canvasContainer.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                binding.canvasContainer.post { if (isCropMode) updateCropOverlayGeometry() }
            }
        }
    }

    private fun setupGlass() {
        // 与详情页/底栏同一配方；采样源指向画布容器（内含照片），否则拍到的是空面板
        GlassStyler.apply(binding.glassClose, binding.canvasContainer)
        GlassStyler.apply(binding.glassTitleCapsule, binding.canvasContainer)
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { _, windowInsets ->
            applyInsets(windowInsets)
            windowInsets
        }
    }

    private fun applyInsets(windowInsets: WindowInsetsCompat) {
        val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape) {
            // 横屏：状态栏区域整条留作深色底，避免白色图标压在白色面板上
            binding.editorRow.setPadding(0, bars.top, 0, 0)
            binding.editorTopBar.setPadding(0, 0, 0, 0)
            binding.mainColumn.setPadding(bars.left, 0, 0, 0)
            binding.bottomPanel.setPadding(0, 0, bars.right, bars.bottom + dp(6))
        } else {
            binding.editorRow.setPadding(0, 0, 0, 0)
            binding.editorTopBar.setPadding(0, bars.top, 0, 0)
            binding.mainColumn.setPadding(0, 0, 0, 0)
            binding.bottomPanel.setPadding(0, 0, 0, bars.bottom + dp(6))
        }
        val gestures = windowInsets.getInsets(WindowInsetsCompat.Type.systemGestures())
        gestureInsetLeft = gestures.left
        gestureInsetRight = gestures.right
        updateCanvasPadding()
    }

    /** 裁剪态给画布留出手势避让边距，避免裁框手柄贴屏幕边缘时误触发系统返回手势 */
    private fun updateCanvasPadding() {
        if (_binding == null) return
        if (isCropMode) {
            val extra = dp(6)
            binding.canvasContainer.setPadding(gestureInsetLeft + extra, 0, gestureInsetRight + extra, 0)
        } else {
            // 常规态：预览图左右留 24dp 画布边距（设计稿），竖直方向在剩余空间居中
            val side = dp(PREVIEW_SIDE_MARGIN_DP)
            binding.canvasContainer.setPadding(side, 0, side, 0)
        }
    }

    private fun setupSliders() {
        sliderRows.clear()
        for (param in AdjustParam.values()) {
            val row = ViewEditorSliderRowBinding.inflate(layoutInflater, binding.slidersContainer, false)
            row.tvSliderLabel.setText(labelResOf(param))
            row.slider.configure(
                min = param.min,
                max = param.max,
                step = param.step,
                resetValue = param.default,
                bimodal = true,
                value = param.default
            )
            row.slider.valueFormatter = { v -> formatBubbleValue(param, v) }
            row.slider.onGestureStart = { viewModel.beginGesture() }
            row.slider.onValueChanged = { v, finished ->
                viewModel.onAdjustValueChanged(param, v, finished)
            }
            binding.slidersContainer.addView(row.root)
            val rowView = SliderRow(row.root, row.slider, row.tvSliderLabel, row.tvSliderValue)
            sliderRows[param] = rowView
            applyRowVisibility(param.category)
        }
        applyRowVisibility(AdjustCategory.TONE)
    }

    private fun setupRatioChips() {
        val chips = listOf(
            RatioChip(KEY_FREE, R.string.editor_crop_free, null),
            RatioChip(KEY_ORIGINAL, R.string.editor_crop_original, null),
            RatioChip("1:1", R.string.editor_crop_ratio_1_1, 1f),
            RatioChip("4:3", R.string.editor_crop_ratio_4_3, 4f / 3f),
            RatioChip("3:4", R.string.editor_crop_ratio_3_4, 3f / 4f),
            RatioChip("16:9", R.string.editor_crop_ratio_16_9, 16f / 9f),
            RatioChip("9:16", R.string.editor_crop_ratio_9_16, 9f / 16f)
        )
        val ctx = requireContext()
        ratioChips.clear()
        for (chip in chips) {
            val tv = TextView(ctx).apply {
                text = getString(chip.labelRes)
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColorStateList(ctx, R.color.editor_chip_text))
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_editor_chip)
                isClickable = true
                isFocusable = true
                setPadding(dp(14), 0, dp(14), 0)
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34)
            )
            lp.marginEnd = dp(8)
            tv.layoutParams = lp
            tv.setOnClickListener { applyRatioChip(chip) }
            binding.cropRatioContainer.addView(tv)
            ratioChips.add(chip to tv)
        }
        updateRatioChipSelection()
    }

    private fun setupLutAdapter() {
        lutAdapter = PhotoEditorLutAdapter(
            originalThumbnail = { viewModel.originalLutThumbnail() },
            onSelect = { entry -> viewModel.selectLut(entry) },
            onImport = { launchImportLut() },
            onLongPressCustom = { entry -> confirmDeleteLut(entry) }
        )
        binding.lutRecycler.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.lutRecycler.adapter = lutAdapter
        binding.lutRecycler.itemAnimator = null

        binding.sliderLutStrength.configure(
            min = 0f, max = 100f, step = 1f, resetValue = 100f, bimodal = false, value = 100f
        )
        binding.sliderLutStrength.valueFormatter = { v -> getString(R.string.editor_lut_strength_value, v.roundToInt()) }
        binding.sliderLutStrength.contentDescription = getString(R.string.editor_lut_strength)
        binding.sliderLutStrength.onGestureStart = { viewModel.beginGesture() }
        binding.sliderLutStrength.onValueChanged = { v, finished ->
            viewModel.onLutStrengthChanged(v, finished)
        }
    }

    // 按住对比是纯粹的按住手势（ACTION_DOWN/UP 切换预览），不产生点击语义，不适用 performClick
    @SuppressLint("ClickableViewAccessibility")
    private fun setupViews() {
        binding.btnClose.setOnClickListener { onCloseRequested() }
        binding.tvCancelCrop.setOnClickListener { onCloseRequested() }
        binding.btnDone.setOnClickListener {
            if (isCropMode) {
                viewModel.confirmCrop()
            } else {
                viewModel.save()
            }
        }

        // 长按画布 / 「按住对比」胶囊：临时关闭 RenderEffect 显示未调色原图
        val compareTouch = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    setComparing(true)
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    setComparing(false)
                    true
                }
                else -> true
            }
        }
        binding.ivPreview.setOnTouchListener(compareTouch)
        binding.tvCenterTitle.setOnTouchListener(compareTouch)

        binding.tabCrop.setOnClickListener { viewModel.enterCropMode() }
        binding.tabAdjust.setOnClickListener { onToolTabClicked(EditorTool.ADJUST) }
        binding.tabLut.setOnClickListener { onToolTabClicked(EditorTool.LUT) }

        binding.btnUndo.setOnClickListener { viewModel.undo() }
        binding.btnRedo.setOnClickListener { viewModel.redo() }
        binding.btnResetPanel.setOnClickListener { viewModel.resetCurrentPanel() }

        binding.tabTone.setOnClickListener { viewModel.selectAdjustCategory(AdjustCategory.TONE) }
        binding.tabColor.setOnClickListener { viewModel.selectAdjustCategory(AdjustCategory.COLOR) }

        binding.btnImportLut.setOnClickListener { launchImportLut() }
        binding.btnCancelSave.setOnClickListener { viewModel.cancelSave() }

        binding.btnCropRotate.setOnClickListener {
            viewModel.cropRotate90()
            resetRatioToFree()
        }
        binding.btnCropFlipH.setOnClickListener { viewModel.cropFlipHorizontal() }
        binding.btnCropFlipV.setOnClickListener { viewModel.cropFlipVertical() }
        binding.btnCropReset.setOnClickListener {
            viewModel.cropResetGeometry()
            resetRatioToFree()
        }

        binding.cropOverlay.onCropChanged = { rect ->
            viewModel.onCropRectChanged(rect)
        }
    }

    private fun setupObservers() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.loading.collect { loading ->
                        binding.progressLoading.visibility = if (loading) View.VISIBLE else View.GONE
                        updateDoneEnabled()
                        if (!loading) refreshLutTiles(viewModel.lutEntries.value)
                    }
                }
                launch {
                    viewModel.loadFailed.collect { failed ->
                        binding.tvEditorError.visibility = if (failed) View.VISIBLE else View.GONE
                        updateDoneEnabled()
                    }
                }
                launch {
                    viewModel.previewBitmap.collect { bmp ->
                        if (!isCropMode && bmp != null) {
                            binding.ivPreview.setImageBitmap(bmp)
                        }
                        applyPreviewEffect()
                    }
                }
                launch {
                    viewModel.editState.collect { state -> onEditStateChanged(state) }
                }
                launch {
                    viewModel.lutAtlas.collect { applyPreviewEffect() }
                }
                launch {
                    viewModel.tool.collect { tool -> onToolChanged(tool) }
                }
                launch {
                    viewModel.adjustCategory.collect { cat -> onCategoryChanged(cat) }
                }
                launch {
                    viewModel.cropMode.collect { mode -> onCropModeChanged(mode) }
                }
                launch {
                    viewModel.cropDraft.collect { draft -> onCropDraftChanged(draft) }
                }
                launch {
                    viewModel.cropFullBitmap.collect { bmp ->
                        currentCropBitmap = bmp
                        if (isCropMode && bmp != null) {
                            binding.ivPreview.setImageBitmap(bmp)
                            binding.canvasContainer.post { updateCropOverlayGeometry() }
                        }
                    }
                }
                launch {
                    viewModel.canUndo.collect { can ->
                        binding.btnUndo.isEnabled = can
                        binding.btnUndo.alpha = if (can) 1f else 0.3f
                    }
                }
                launch {
                    viewModel.canRedo.collect { can ->
                        binding.btnRedo.isEnabled = can
                        binding.btnRedo.alpha = if (can) 1f else 0.3f
                    }
                }
                launch {
                    viewModel.lutEntries.collect { refreshLutTiles(it) }
                }
                launch {
                    viewModel.lutThumbVersion.collect {
                        lutThumbs.clear()
                        lastLoadedThumbKey = null
                        refreshLutTiles(viewModel.lutEntries.value)
                    }
                }
                launch {
                    viewModel.saving.collect { saving -> onSavingChanged(saving) }
                }
                launch {
                    viewModel.saveProgress.collect { progress ->
                        binding.tvSaving.text = getString(R.string.editor_save_progress, progress)
                    }
                }
                launch {
                    viewModel.events.collect { event -> onEvent(event) }
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 状态 → UI
    // ---------------------------------------------------------------------------------------------

    private fun onEditStateChanged(state: EditState) {
        updateSliderValues(state.adjustments)
        updateLutState(state)
        updateDoneEnabled()
        applyPreviewEffect()
    }

    private fun updateSliderValues(adj: EditAdjustments) {
        for ((param, row) in sliderRows) {
            val value = adj.valueOf(param)
            row.slider.setValueSilently(value)
            val display = displayValueOf(param, value)
            row.value.text = display
            row.slider.contentDescription = "${row.label.text}，$display"
        }
    }

    private fun updateLutState(state: EditState) {
        val selection = state.lut
        lutAdapter.updateSelection(selection?.id)
        val visibility = if (selection != null) View.VISIBLE else View.GONE
        binding.lutStrengthRow.visibility = visibility
        binding.lutSelectedRow.visibility = visibility
        if (selection != null) {
            val entry = viewModel.lutEntries.value.firstOrNull { it.id == selection.id }
            val builtin = entry?.builtin ?: selection.id.startsWith("builtin:")
            binding.tvLutSelectedName.text = entry?.name ?: selection.name
            binding.tvLutSelectedTag.setText(
                if (builtin) R.string.editor_lut_builtin_tag else R.string.editor_lut_custom_tag
            )
            val percent = selection.strength * 100f
            val rounded = percent.roundToInt()
            binding.sliderLutStrength.setValueSilently(percent)
            binding.tvLutStrengthSummary.text = getString(R.string.editor_lut_strength_summary, rounded)
            binding.sliderLutStrength.contentDescription =
                "${getString(R.string.editor_lut_strength)}，$rounded%"
        }
    }

    /** 底栏三页签选中态：裁剪态恒选「裁剪」；其余以 ViewModel 当前工具为准（cropMode 与 tool 分属两个 Flow，收集有先后） */
    private fun updateToolTabSelection() {
        val tool = viewModel.tool.value
        binding.tabCrop.isSelected = isCropMode
        binding.tabAdjust.isSelected = !isCropMode && tool == EditorTool.ADJUST
        binding.tabLut.isSelected = !isCropMode && tool == EditorTool.LUT
    }

    /**
     * 底栏工具页签点击：裁剪态且裁剪框/旋转/翻转有未提交改动时，先明确询问「应用 / 放弃 / 继续裁剪」；
     * 无改动则静默退出裁剪并切换，不弹确认。任何离开裁剪的方式都不会隐式提交裁剪。
     */
    private fun onToolTabClicked(tool: EditorTool) {
        if (isCropMode && viewModel.isCropDraftDirty()) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.editor_crop_leave_title)
                .setMessage(R.string.editor_crop_leave_message)
                .setPositiveButton(R.string.editor_crop_leave_apply) { _, _ ->
                    viewModel.applyCropAndSelectTool(tool)
                }
                .setNeutralButton(R.string.editor_crop_leave_discard) { _, _ ->
                    viewModel.discardCropAndSelectTool(tool)
                }
                .setNegativeButton(R.string.editor_crop_leave_stay, null)
                .show()
        } else {
            viewModel.selectTool(tool)
        }
    }

    private fun onToolChanged(tool: EditorTool) {
        val changed = currentTool != tool
        currentTool = tool
        updateToolTabSelection()
        binding.adjustPanel.visibility = if (tool == EditorTool.ADJUST) View.VISIBLE else View.GONE
        binding.lutPanel.visibility = if (tool == EditorTool.LUT) View.VISIBLE else View.GONE
        binding.tvPanelTitle.setText(if (tool == EditorTool.LUT) R.string.editor_tool_lut else R.string.editor_tool_adjust)
        if (tool == EditorTool.LUT) refreshLutTiles(viewModel.lutEntries.value)
        // 收起态下点工具页签，自动展开到半开让用户看到内容
        if (panelDetent == PanelDetent.COLLAPSED) {
            panelDetent = PanelDetent.HALF
        }
        // 高度一次到位：LUT 是 RecyclerView，若在 0 高度下首布局会不填 item，
        // 必须等滑动才触发重排（空列表 bug）。改用淡入做工具切换过渡，绝不压缩 RV 高度。
        applyPanelDetent(animate = false)
        if (changed && !isCropMode) {
            // 先复位两块内容，避免上一次淡入被取消时 alpha 卡在中间值
            binding.lutPanel.alpha = 1f
            binding.adjustPanel.alpha = 1f
            panelFadeAnimator?.cancel()
            val content = if (tool == EditorTool.LUT) binding.lutPanel else binding.adjustPanel
            content.alpha = 0f
            panelFadeAnimator = ObjectAnimator.ofFloat(content, View.ALPHA, 0f, 1f).apply {
                duration = 200L
                interpolator = android.view.animation.DecelerateInterpolator()
                start()
            }
        }
    }

    private fun onCategoryChanged(category: AdjustCategory) {
        currentCategory = category
        binding.tabTone.isSelected = category == AdjustCategory.TONE
        binding.tabColor.isSelected = category == AdjustCategory.COLOR
        for ((param, row) in sliderRows) {
            row.root.visibility = if (param.category == category) View.VISIBLE else View.GONE
        }
        binding.slidersScroll.scrollTo(0, 0)
        // 面板高度随分类内容收缩（明度 6 行 / 色彩 4 行）
        updatePanelHeights()
    }

    private fun applyRowVisibility(category: AdjustCategory) {
        // 仅初始化首个分类的可见性（之后由 onCategoryChanged 统一维护）
        for ((param, row) in sliderRows) {
            row.root.visibility = if (param.category == category) View.VISIBLE else View.GONE
        }
    }

    private fun onCropModeChanged(mode: Boolean) {
        if (_binding == null) return
        isCropMode = mode
        binding.normalPanel.visibility = if (mode) View.GONE else View.VISIBLE
        binding.cropPanel.visibility = if (mode) View.VISIBLE else View.GONE
        // 底栏三页签在裁剪态保持可见：「裁剪」高亮；点「调整 / LUT」按是否有未提交改动决定是否弹确认
        binding.toolTabs.visibility = View.VISIBLE
        updateToolTabSelection()
        binding.cropOverlay.visibility = if (mode) View.VISIBLE else View.GONE
        // 裁剪态顶栏：左侧「取消」文字胶囊（藏 × 圆钮），中间纯文字标题（藏玻璃胶囊）
        binding.btnClose.visibility = if (mode) View.GONE else View.VISIBLE
        binding.tvCancelCrop.visibility = if (mode) View.VISIBLE else View.GONE
        binding.glassTitleCapsule.visibility = if (mode) View.GONE else View.VISIBLE
        binding.tvCropTitle.visibility = if (mode) View.VISIBLE else View.GONE
        binding.tvCenterTitle.setText(if (mode) R.string.editor_crop_title else R.string.editor_compare_hold)
        binding.btnDone.setText(if (mode) R.string.editor_done_crop else R.string.editor_done)
        binding.btnResetPanel.visibility = View.VISIBLE
        updateCanvasPadding()

        if (mode) {
            isComparing = false
            selectedRatioKey = KEY_FREE
            binding.cropOverlay.setAspectRatio(null)
            updateRatioChipSelection()
            currentCropBitmap = viewModel.cropFullBitmap.value
            binding.ivPreview.setImageBitmap(currentCropBitmap ?: viewModel.previewBitmap.value)
            binding.canvasContainer.post { updateCropOverlayGeometry() }
        } else {
            binding.cropOverlay.setAspectRatio(null)
            binding.ivPreview.setImageBitmap(viewModel.previewBitmap.value)
        }
        updateDoneEnabled()
        applyPreviewEffect()
        // 与折叠档位对齐（裁剪态由上面显式设置的可见性不受影响）
        applyPanelDetent(animate = false)
    }

    private fun onCropDraftChanged(draft: com.gxstar.stargallery.ui.editor.model.EditGeometry?) {
        if (draft == null || !isCropMode || _binding == null) return
        val current = binding.cropOverlay.currentNormalizedCrop()
        val target = CropGeometryOps.cropRectOf(draft)
        if (!CropGeometryOps.nearlyEqual(current, target, 1e-3f)) {
            binding.cropOverlay.setNormalizedCrop(target)
        }
    }

    private fun updateCropOverlayGeometry() {
        val bmp = currentCropBitmap ?: return
        val draft = viewModel.cropDraft.value ?: return
        val viewW = binding.cropOverlay.width
        val viewH = binding.cropOverlay.height
        if (viewW <= 0 || viewH <= 0) return
        val scale = min(viewW / bmp.width.toFloat(), viewH / bmp.height.toFloat())
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val left = (viewW - dw) / 2f
        val top = (viewH - dh) / 2f
        binding.cropOverlay.setImageRect(RectF(left, top, left + dw, top + dh), CropGeometryOps.cropRectOf(draft))
    }

    private fun onSavingChanged(saving: Boolean) {
        binding.savingOverlay.visibility = if (saving) View.VISIBLE else View.GONE
        binding.btnClose.isEnabled = !saving
        updateDoneEnabled()
    }

    private fun updateDoneEnabled() {
        if (_binding == null) return
        val enabled = !viewModel.saving.value && !viewModel.loading.value && !viewModel.loadFailed.value &&
            (isCropMode || viewModel.editState.value.isDirty)
        binding.btnDone.isEnabled = enabled
    }

    private fun onEvent(event: PhotoEditorViewModel.EditorEvent) {
        when (event) {
            is PhotoEditorViewModel.EditorEvent.Toast -> {
                val text = if (event.arg != null) getString(event.resId, event.arg) else getString(event.resId)
                Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show()
            }
            is PhotoEditorViewModel.EditorEvent.Saved -> {
                val sourceId = viewModel.photo?.id ?: -1L
                setFragmentResult(
                    RESULT_KEY_PHOTO_EDITED,
                    Bundle().apply {
                        putLong("new_photo_id", event.newPhotoId)
                        putLong("source_photo_id", sourceId)
                    }
                )
                Toast.makeText(requireContext(), R.string.saved, Toast.LENGTH_SHORT).show()
                if (isAdded) findNavController().navigateUp()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 预览调色
    // ---------------------------------------------------------------------------------------------

    private fun applyPreviewEffect() {
        if (_binding == null) return
        if (isComparing) {
            previewRenderer.clear(binding.ivPreview)
            return
        }
        val state = viewModel.editState.value
        if (state.adjustments.isDefault && state.lut == null) {
            previewRenderer.clear(binding.ivPreview)
            return
        }
        previewRenderer.apply(
            binding.ivPreview,
            state.adjustments,
            viewModel.lutAtlas.value,
            state.lut?.strength ?: 0f
        )
    }

    private fun setComparing(on: Boolean) {
        if (isCropMode || isComparing == on) return
        isComparing = on
        applyPreviewEffect()
    }

    // ---------------------------------------------------------------------------------------------
    // 裁剪比例 / 裁剪几何
    // ---------------------------------------------------------------------------------------------

    private fun resolveRatio(chip: RatioChip): Float? {
        if (chip.key == KEY_ORIGINAL) {
            val baseRatio = viewModel.originalAspectRatio() ?: run {
                val p = viewModel.photo
                val w = p?.width ?: 0
                val h = p?.height ?: 0
                if (w > 0 && h > 0) w.toFloat() / h.toFloat() else 1f
            }
            // 当前画面若已旋转 90°/270°，显示坐标下的「原始」比例需取倒数
            val turns = viewModel.cropDraft.value?.quarterTurns ?: 0
            return if (turns % 2 != 0) 1f / baseRatio else baseRatio
        }
        return chip.ratio
    }

    private fun applyRatioChip(chip: RatioChip) {
        selectedRatioKey = chip.key
        val ratio = resolveRatio(chip)
        val overlay = binding.cropOverlay
        overlay.setAspectRatio(ratio)
        if (ratio != null) {
            overlay.applyRatioCentered(ratio)
            viewModel.onCropRectChanged(overlay.currentNormalizedCrop())
        }
        updateRatioChipSelection()
    }

    private fun resetRatioToFree() {
        selectedRatioKey = KEY_FREE
        binding.cropOverlay.setAspectRatio(null)
        updateRatioChipSelection()
    }

    private fun updateRatioChipSelection() {
        ratioChips.forEach { (chip, tv) -> tv.isSelected = chip.key == selectedRatioKey }
    }

    // ---------------------------------------------------------------------------------------------
    // LUT 列表
    // ---------------------------------------------------------------------------------------------

    private fun refreshLutTiles(entries: List<LutEntry>) {
        if (_binding == null) return
        // 照片尚未解码完成时先不生成缩略图，loading 结束与 thumbVersion 变化会再次触发
        if (viewModel.loading.value) return
        val selectedId = viewModel.editState.value.lut?.id
        lutAdapter.submit(entries, selectedId, HashMap(lutThumbs))
        val builtinCount = entries.count { it.builtin }
        val customCount = entries.size - builtinCount
        binding.tvLutCount.text = getString(R.string.editor_lut_count, builtinCount, customCount)
        updateLutState(viewModel.editState.value)

        val missing = entries.filter { !lutThumbs.containsKey(it.id) }
        if (missing.isNotEmpty()) {
            thumbsJob?.cancel()
            thumbsJob = viewLifecycleOwner.lifecycleScope.launch {
                val loaded = withContext(Dispatchers.Default) {
                    missing.mapNotNull { e -> viewModel.lutThumbnail(e)?.let { e.id to it } }
                }
                loaded.forEach { (id, bmp) -> lutThumbs[id] = bmp }
                if (_binding != null) {
                    lutAdapter.submit(
                        viewModel.lutEntries.value,
                        viewModel.editState.value.lut?.id,
                        HashMap(lutThumbs)
                    )
                }
            }
        }
    }

    private fun launchImportLut() {
        try {
            // .cube 常被识别为 application/octet-stream / text/plain，不能按 MIME 过滤
            importLutLauncher.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            Toast.makeText(requireContext(), R.string.editor_lut_import_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            requireContext().contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.substringBeforeLast('.', "")?.takeIf { it.isNotBlank() }
    }

    private fun confirmDeleteLut(entry: LutEntry) {
        if (entry.builtin) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.editor_lut_delete_title)
            .setMessage(R.string.editor_lut_delete_message)
            .setPositiveButton(R.string.editor_lut_delete_positive) { _, _ -> viewModel.deleteLut(entry) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------------------------------------
    // 返回 / 放弃确认
    // ---------------------------------------------------------------------------------------------

    private fun onCloseRequested() {
        if (viewModel.saving.value) return
        if (isCropMode) {
            viewModel.cancelCrop()
            return
        }
        if (viewModel.editState.value.isDirty) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.editor_exit_confirm_title)
                .setMessage(R.string.editor_exit_confirm_message)
                .setPositiveButton(R.string.editor_exit_confirm_positive) { _, _ ->
                    if (isAdded) findNavController().navigateUp()
                }
                .setNegativeButton(R.string.editor_keep_editing, null)
                .show()
        } else {
            findNavController().navigateUp()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 文案与格式化
    // ---------------------------------------------------------------------------------------------

    private fun labelResOf(param: AdjustParam): Int = when (param) {
        AdjustParam.EXPOSURE -> R.string.editor_param_exposure
        AdjustParam.CONTRAST -> R.string.editor_param_contrast
        AdjustParam.HIGHLIGHTS -> R.string.editor_param_highlights
        AdjustParam.SHADOWS -> R.string.editor_param_shadows
        AdjustParam.WHITES -> R.string.editor_param_whites
        AdjustParam.BLACKS -> R.string.editor_param_blacks
        AdjustParam.SATURATION -> R.string.editor_param_saturation
        AdjustParam.VIBRANCE -> R.string.editor_param_vibrance
        AdjustParam.TEMPERATURE -> R.string.editor_param_temperature
        AdjustParam.TINT -> R.string.editor_param_tint
    }

    private fun formatBubbleValue(param: AdjustParam, value: Float): String {
        return if (param.isEv) formatSignedDecimal(value) else formatSignedInt(value)
    }

    private fun displayValueOf(param: AdjustParam, value: Float): String {
        return if (param.isEv) formatSignedDecimal(value) else formatSignedInt(value)
    }

    private fun formatSignedDecimal(v: Float): String =
        if (abs(v) < 0.05f) "0.0" else String.format(Locale.US, "%+.1f", v)

    private fun formatSignedInt(v: Float): String {
        val i = v.roundToInt()
        return if (i > 0) "+$i" else i.toString()
    }

    // ---------------------------------------------------------------------------------------------
    // 横屏 / 主题 / 系统栏
    // ---------------------------------------------------------------------------------------------

    /** 竖屏：底栏在下方；横屏：底栏变为右侧面板，把高度留给画布 */
    private fun applyOrientationLayout() {
        if (_binding == null) return
        val dm = resources.displayMetrics
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape) {
            binding.editorRow.orientation = LinearLayout.HORIZONTAL
            binding.mainColumn.layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            val panelWidth = (dm.widthPixels * 0.42f).toInt().coerceIn(
                min(dp(260), dm.widthPixels / 2), dp(360)
            )
            binding.bottomPanel.layoutParams = LinearLayout.LayoutParams(
                panelWidth, ViewGroup.LayoutParams.MATCH_PARENT
            )
            binding.bottomPanel.setBackgroundResource(R.drawable.bg_editor_panel_land)
            binding.panelGrabber.visibility = View.GONE
        } else {
            binding.editorRow.orientation = LinearLayout.VERTICAL
            binding.mainColumn.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            binding.bottomPanel.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            binding.bottomPanel.setBackgroundResource(R.drawable.bg_editor_panel)
            binding.panelGrabber.visibility = View.VISIBLE
        }
    }

    private fun sliderContentHeightPx(): Int {
        // 面板高度随当前分类内容收缩：明度 6 行 / 色彩 4 行
        val rows = if (currentCategory == AdjustCategory.TONE) TONE_ROW_COUNT else COLOR_ROW_COUNT
        return dp(SLIDER_ROW_HEIGHT_DP) * rows + dp(6)
    }

    private fun landscapeSliderCapPx(): Int {
        val dm = resources.displayMetrics
        // 横屏右侧面板占满整屏高度，扣掉页签/标题/分段/系统栏后的剩余给滑杆列表
        return max(dp(112), dm.heightPixels - dp(192))
    }

    /** 竖屏三档滑块区高度上限：收起 0 / 半开约 3 行 / 全开至 40% 屏高 */
    private fun halfSliderHeightPx(): Int {
        val h = resources.displayMetrics.heightPixels
        return max(dp(72), min(dp(SLIDER_ROW_HEIGHT_DP) * 3 + dp(6), (h * 0.18f).toInt()))
    }

    private fun fullSliderHeightPx(): Int =
        min(sliderContentHeightPx(), (resources.displayMetrics.heightPixels * 0.40f).toInt())

    private fun lutFullHeightPx(): Int =
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) dp(88) else dp(104)

    /** 滑块列表在给定档位下的高度 */
    private fun sliderTargetHeightPx(): Int {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return when {
            landscape -> min(sliderContentHeightPx(), landscapeSliderCapPx())
            panelDetent == PanelDetent.COLLAPSED -> 0
            panelDetent == PanelDetent.HALF -> min(sliderContentHeightPx(), halfSliderHeightPx())
            else -> fullSliderHeightPx()
        }
    }

    /** 测量 normalPanel 在 WRAP_CONTENT 下的自然高度（不改最终状态） */
    private fun measureNormalPanelNaturalHeight(): Int {
        val p = binding.normalPanel
        val prevVis = p.visibility
        val prevH = p.layoutParams.height
        p.visibility = View.VISIBLE
        p.layoutParams = p.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
        val w = binding.bottomPanel.width.coerceAtLeast(1)
        p.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val measured = p.measuredHeight
        p.layoutParams = p.layoutParams.apply { height = prevH }
        p.visibility = prevVis
        return measured
    }

    private fun setViewHeightNow(v: View, px: Int) {
        v.layoutParams = v.layoutParams.apply { height = px }
        v.requestLayout()
    }

    /** 通用高度动画：from→to，结束后收敛到自适应/隐藏状态 */
    private fun animatePanelHeight(from: Int, to: Int, contentVisible: Boolean) {
        panelHeightAnimator?.cancel()
        if (!contentVisible && !isCropMode) binding.normalPanel.visibility = View.GONE
        if (from == to) return
        panelHeightAnimator = ValueAnimator.ofInt(from, to).apply {
            duration = 220L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { a ->
                if (_binding != null) setViewHeightNow(animTargetView, a.animatedValue as Int)
            }
            addListener(object : android.animation.Animator.AnimatorListener {
                override fun onAnimationStart(animation: android.animation.Animator) {}
                override fun onAnimationCancel(animation: android.animation.Animator) {}
                override fun onAnimationRepeat(animation: android.animation.Animator) {}
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // 收敛到 WRAP_CONTENT / GONE，避免固定高度裁掉后续动态出现的行（如 LUT 强度行）
                    if (_binding != null) applyPanelDetent(animate = false)
                }
            })
            start()
        }
    }

    /** 当前高度动画作用对象：LUT 折叠裁剪 normalPanel，调整折叠改 slidersScroll。
     *  必须 lateinit，不能在字段初始化时访问 binding（Fragment 构造阶段 _binding 仍为 null） */
    private lateinit var animTargetView: View

    /** 按当前档位应用面板高度；animate=true 平滑过渡 */
    private fun applyPanelDetent(animate: Boolean) {
        if (_binding == null) return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val contentVisible = landscape || panelDetent != PanelDetent.COLLAPSED
        // 裁剪态的 normalPanel 可见性由 onCropModeChanged 接管，这里不碰
        if (!isCropMode && contentVisible) binding.normalPanel.visibility = View.VISIBLE

        if (currentTool == EditorTool.LUT) {
            // LUT 是 RecyclerView：高度必须恒定，绝不能从 0 展开或压到 0，
            // 否则 0 高度首布局不 fill item、拉高后不重排（卡片消失）。
            // 折叠改为裁剪 normalPanel 高度，RV 自身始终完整高度。
            setViewHeightNow(binding.lutRecycler, lutFullHeightPx())
            setViewHeightNow(binding.slidersScroll, sliderTargetHeightPx())
            val natural = measureNormalPanelNaturalHeight()
            val target = if (contentVisible) natural else 0
            animTargetView = binding.normalPanel
            val start = if (binding.normalPanel.layoutParams.height == ViewGroup.LayoutParams.WRAP_CONTENT) {
                natural
            } else {
                binding.normalPanel.layoutParams.height
            }
            if (!animate || start == target) {
                panelHeightAnimator?.cancel()
                setViewHeightNow(binding.normalPanel, if (contentVisible) ViewGroup.LayoutParams.WRAP_CONTENT else 0)
                if (!isCropMode && !contentVisible) binding.normalPanel.visibility = View.GONE
            } else {
                animatePanelHeight(start, target, contentVisible)
            }
        } else {
            // 调整面板：折叠滑块列表（ScrollView），normalPanel 恢复自适应高度
            panelHeightAnimator?.cancel()
            setViewHeightNow(binding.lutRecycler, lutFullHeightPx())
            setViewHeightNow(binding.normalPanel, ViewGroup.LayoutParams.WRAP_CONTENT)
            animTargetView = binding.slidersScroll
            val target = sliderTargetHeightPx()
            val start = binding.slidersScroll.layoutParams.height
            if (!animate || start == target) {
                setViewHeightNow(binding.slidersScroll, target)
                if (!isCropMode && !contentVisible) binding.normalPanel.visibility = View.GONE
            } else {
                animatePanelHeight(start, target, contentVisible)
            }
        }
    }

    private fun updatePanelHeights() = applyPanelDetent(animate = false)

    /** 竖屏拖拽/轻点 grabber 切换面板档位；横屏与裁剪态不参与 */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupPanelGrabber() {
        var downY = 0f
        var startHeight = 0
        var dragMax = 0
        var lutNatural = 0
        var dragging = false
        var moved = false
        binding.panelGrabber.setOnTouchListener { v, event ->
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (landscape || isCropMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 必须用屏幕绝对坐标 rawY：面板移动会带着 grabber 一起跑，
                    // 若用相对 view 的 event.y，位移会被自身移动反向抵消，导致拖不动/过冲
                    downY = event.rawY
                    val isLut = currentTool == EditorTool.LUT
                    if (isLut) {
                        lutNatural = measureNormalPanelNaturalHeight()
                        dragMax = lutNatural
                        startHeight = if (panelDetent == PanelDetent.COLLAPSED) 0 else lutNatural
                    } else {
                        dragMax = min(sliderContentHeightPx(), (resources.displayMetrics.heightPixels * 0.40f).toInt())
                        startHeight = binding.slidersScroll.layoutParams.height
                    }
                    dragging = true
                    moved = false
                    panelHeightAnimator?.cancel()
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return@setOnTouchListener false
                    val dy = downY - event.rawY // 上滑为正 → 展开
                    if (abs(dy) > dp(6)) moved = true
                    val newH = (startHeight + dy).toInt().coerceIn(0, dragMax)
                    if (binding.normalPanel.visibility != View.VISIBLE) {
                        binding.normalPanel.visibility = View.VISIBLE
                    }
                    setViewHeightNow(if (currentTool == EditorTool.LUT) binding.normalPanel else binding.slidersScroll, newH)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return@setOnTouchListener false
                    dragging = false
                    val draggedView = if (currentTool == EditorTool.LUT) binding.normalPanel else binding.slidersScroll
                    if (!moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        if (currentTool == EditorTool.LUT) {
                            // LUT 单行卡片：展开 ↔ 收起两态
                            panelDetent = if (panelDetent == PanelDetent.COLLAPSED) {
                                PanelDetent.HALF
                            } else {
                                PanelDetent.COLLAPSED
                            }
                        } else {
                            // 调整面板三档循环：半开 → 全开 → 收起 → 半开
                            panelDetent = when (panelDetent) {
                                PanelDetent.HALF -> PanelDetent.FULL
                                PanelDetent.FULL -> PanelDetent.COLLAPSED
                                PanelDetent.COLLAPSED -> PanelDetent.HALF
                            }
                        }
                    } else {
                        val h = draggedView.layoutParams.height
                        if (currentTool == EditorTool.LUT) {
                            panelDetent = if (h < lutNatural * 0.45f) PanelDetent.COLLAPSED else PanelDetent.HALF
                        } else {
                            val halfH = min(sliderContentHeightPx(), halfSliderHeightPx())
                            val fullH = min(sliderContentHeightPx(), (resources.displayMetrics.heightPixels * 0.40f).toInt())
                            panelDetent = when {
                                h < halfH * 0.45f -> PanelDetent.COLLAPSED
                                h < (halfH + fullH) / 2f -> PanelDetent.HALF
                                else -> PanelDetent.FULL
                            }
                        }
                    }
                    applyPanelDetent(animate = true)
                    v.performClick()
                    true
                }
                else -> false
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (_binding == null) return
        applyOrientationLayout()
        updatePanelHeights()
        applySystemBarStyle()
        binding.editorRoot.requestApplyInsets()
        // 旋转到竖屏时回到半开默认档，避免保留横屏态的异常高度
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) {
            panelDetent = PanelDetent.HALF
            applyPanelDetent(animate = false)
        }
        binding.canvasContainer.post {
            if (_binding != null && isCropMode) updateCropOverlayGeometry()
        }
    }

    private fun applySystemBarStyle() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val window = requireActivity().window
        WindowCompat.getInsetsController(window, window.decorView).apply {
            // 状态栏始终在深色画布/顶栏或横屏深色留白上 → 白色图标
            isAppearanceLightStatusBars = false
            // 导航栏：竖屏日间压在白色面板上要深色图标；横屏居中落在深色画布上要白色图标
            isAppearanceLightNavigationBars = !night && !landscape
        }
    }

    override fun onResume() {
        super.onResume()
        applySystemBarStyle()
    }

    override fun onDestroyView() {
        thumbsJob?.cancel()
        panelHeightAnimator?.cancel()
        panelHeightAnimator = null
        panelFadeAnimator?.cancel()
        panelFadeAnimator = null
        currentCropBitmap = null
        // 释放对旧视图/位图的引用：sliderRows/ratioChips 持有 View，lutThumbs/lutAdapter 持有 LUT 缩略图
        sliderRows.clear()
        ratioChips.clear()
        lutThumbs.clear()
        lastLoadedThumbKey = null
        _binding?.lutRecycler?.adapter = null
        if (::lutAdapter.isInitialized) lutAdapter.release()
        _binding = null
        super.onDestroyView()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val RESULT_KEY_PHOTO_EDITED = "photo_edited"
        private const val KEY_FREE = "free"
        private const val KEY_ORIGINAL = "original"
        private const val PREVIEW_SIDE_MARGIN_DP = 24
        private const val SLIDER_ROW_HEIGHT_DP = 50
        private const val TONE_ROW_COUNT = 6
        private const val COLOR_ROW_COUNT = 4
    }
}
