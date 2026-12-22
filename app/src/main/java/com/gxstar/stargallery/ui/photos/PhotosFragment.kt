package com.gxstar.stargallery.ui.photos

import com.gxstar.stargallery.data.model.SortType
import android.Manifest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import android.view.Gravity
import androidx.core.content.ContextCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResultListener
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.integration.recyclerview.RecyclerViewPreloader
import com.bumptech.glide.util.ViewPreloadSizeProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatDelegate
import com.gxstar.stargallery.MainActivity
import com.gxstar.stargallery.R
import com.gxstar.stargallery.StarGalleryApp
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.data.repository.MediaRepository
import com.gxstar.stargallery.databinding.FragmentPhotosBinding
import com.gxstar.stargallery.ui.photos.filter.ActiveCondition
import com.gxstar.stargallery.ui.photos.filter.FilterBottomSheet
import com.gxstar.stargallery.ui.photos.filter.FilterDimensionId
import com.google.android.material.chip.Chip
import me.zhanghai.android.fastscroll.FastScrollerBuilder
import com.gxstar.stargallery.ui.common.FloatingNavMetrics
import com.gxstar.stargallery.ui.common.ExitAnimationFlashGuard
import com.gxstar.stargallery.ui.common.FloatingNavMetrics.applyFloatingNavBottomInset
import com.gxstar.stargallery.ui.common.FloatingNavMetrics.applyHeaderTopInsets
import com.gxstar.stargallery.ui.common.GlassStyler
import com.gxstar.stargallery.ui.common.OverflowMenu
import com.gxstar.stargallery.ui.common.GridSpanCalculator
import com.gxstar.stargallery.ui.common.GridSpanPreferences
import com.gxstar.stargallery.ui.photos.action.BatchActionHandler
import com.gxstar.stargallery.ui.photos.animation.PhotoItemAnimator
import com.gxstar.stargallery.ui.photos.launcher.IntentSenderManager
import com.gxstar.stargallery.ui.photos.model.PhotoModel
import com.gxstar.stargallery.ui.photos.refresh.MediaChangeDetector
import com.gxstar.stargallery.ui.photos.selection.PhotoSelectionManager
import com.gxstar.stargallery.ui.detail.PhotoDetailListCache
import com.gxstar.stargallery.util.MediaAccessHelper
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 照片列表 Fragment
 * 职责：协调各管理器，处理 UI 事件
 * 数据源：Room Flow（PhotoDao.getAllPhotosFlow），ListAdapter 提交，实时刷新
 */
/** 四元组，用于 combine 四个 StateFlow */
private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@AndroidEntryPoint
class PhotosFragment : Fragment() {

    private var _binding: FragmentPhotosBinding? = null
    private val binding get() = _binding!!

    // 提到 Activity 作用域：tab 切到相册再回来时不重建 ViewModel，
    // 列表/筛选/排序全部保留，避免重新查库 + 重建 5900 条数据造成的「重新加载」观感
    private val viewModel: PhotosViewModel by activityViewModels()

    // 管理器
    private lateinit var selectionManager: PhotoSelectionManager
    private lateinit var batchActionHandler: BatchActionHandler
    private lateinit var intentSenderManager: IntentSenderManager
    private lateinit var mediaChangeDetector: MediaChangeDetector

    // UI 组件
    private var photoAdapter: PhotoListAdapter? = null
    private var gridLayoutManager: GridLayoutManager? = null
    private var photoItemAnimator: PhotoItemAnimator? = null
    private var glidePreloader: RecyclerViewPreloader<*>? = null
    private var gridSpacingItemDecoration: GridSpacingItemDecoration? = null
    private var gridScrollHelper: PhotoGridFastScrollHelper? = null

    @Inject
    lateinit var sharedPreferences: SharedPreferences

    @Inject
    lateinit var mediaRepository: MediaRepository

    @Inject
    lateinit var photoDetailListCache: PhotoDetailListCache

    // 右上角玻璃菜单
    private var overflowMenu: OverflowMenu? = null

    // 状态
    private var currentSpanCount = GridSpanCalculator.MIN_SPAN_COUNT
    private var itemSize = 0
    /** 本次 view 重建后是否还需要恢复滚动位置（首次提交列表后执行一次） */
    private var savedScrollPosition = -1
    private var savedScrollOffset = 0
    /** 离开本页时保存的 LayoutManager 原生状态，返回时交给 LayoutManager 自己恢复（视觉位置零误差） */
    private var savedGridState: android.os.Parcelable? = null
    /** 上次销毁视图时的列表 paddingTop，返回重建时先还原，避免首帧按 XML 默认 72dp 布局后再跳一次 */
    private var lastGridPaddingTop = 0
    private var fastScrollerReady = false

    // 收藏操作类型
    private var pendingFavoriteAction = BatchActionHandler.FAVORITE_ACTION_NONE

    // Adapter provider
    private var isSelectionModeProvider: () -> Boolean = { false }
    private var isSelectedProvider: (Int) -> Boolean = { false }

    /** 生效条件 chip 条当前是否有条件（多选模式下会临时隐藏） */
    private var hasActiveConditions = false

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            selectionManager.exitSelectionMode()
        }
    }

    /** 搜索态返回键：只退出搜索，不退出 App（与 AlbumsFragment 的 searchBackCallback 一致） */
    private val searchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitSearchMode()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // 权限状态以系统实际授予为准，不依赖回调结果（部分授权下结果具有误导性）
        lastAccessLevel = MediaAccessHelper.getAccessLevel(requireContext())
        refreshMediaAccessState(triggerScan = true)
    }

    /** 跳转到系统应用详情页，引导用户手动授予完整照片访问权 */
    private fun openAppSettings() {
        val intent = android.content.Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${requireContext().packageName}")
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
            Toast.makeText(requireContext(), R.string.partial_access_toast, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            android.util.Log.e("PhotosFragment", "Cannot open app settings", e)
        }
    }

    /**
     * 刷新媒体权限状态 UI，并按需要触发扫描。
     * - FULL：隐藏提示条；授权升级时对账补扫
     * - PARTIAL：显示提示条，引导去设置；触发对账补扫
     * - NONE：隐藏提示条（权限被拒，保持空列表）
     *
     * @param triggerScan 是否触发扫描。首次进入为 false（ViewModel.init 已处理扫描），
     *                    权限回调 / onResume 检测到变化时为 true。
     */
    private fun refreshMediaAccessState(triggerScan: Boolean) {
        val level = MediaAccessHelper.getAccessLevel(requireContext())
        val isPartial = level == MediaAccessHelper.AccessLevel.PARTIAL
        _binding?.partialAccessBanner?.visibility = if (isPartial) View.VISIBLE else View.GONE
        scheduleHeaderLayoutUpdate()

        if (!triggerScan) return
        when (level) {
            MediaAccessHelper.AccessLevel.FULL -> viewModel.onFullAccessAvailable()
            MediaAccessHelper.AccessLevel.PARTIAL -> viewModel.reconcileMediaCount()
            MediaAccessHelper.AccessLevel.NONE -> Unit
        }
    }

    /** 记录上次权限级别，仅在发生变化时做对应处理，避免每次 onResume 重复扫描 */
    private var lastAccessLevel: MediaAccessHelper.AccessLevel? = null

    private fun checkMediaAccessOnResume() {
        val current = MediaAccessHelper.getAccessLevel(requireContext())
        if (current == lastAccessLevel) return
        lastAccessLevel = current
        refreshMediaAccessState(triggerScan = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intentSenderManager = IntentSenderManager(this)
        requireActivity().onBackPressedDispatcher.addCallback(this, backPressedCallback)
        requireActivity().onBackPressedDispatcher.addCallback(this, searchBackCallback)
        setupSettings()
        initAdapter()
        initManagers()
        bindSelectionProviders()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPhotosBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ExitAnimationFlashGuard.attach(view)
        initMediaChangeDetector()
        setupRecyclerView()
        setupHeaderOverlay()
        setupClickListeners()
        setupSearchViews()
        setupFragmentResultListener()
        observeData()
        observeSelectionState()
        (requireActivity() as? MainActivity)?.let { activity ->
            activity.bindBottomSearch(this) { enterSearchMode() }
            activity.setBottomSearchVisible(true)
        }
        checkPermissions()
    }

    /**
     * 初始化 Adapter
     */
    private fun initAdapter() {
        photoAdapter = PhotoListAdapter(
            itemSize = itemSize,
            onPhotoClick = { photo -> handlePhotoClick(photo) },
            onPhotoLongClick = { position -> selectionManager.startDragSelection(position) },
            isSelectionModeProvider = { isSelectionModeProvider() },
            isSelectedProvider = { position -> isSelectedProvider(position) }
        ).apply {
            stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY
        }
    }

    private fun bindSelectionProviders() {
        isSelectionModeProvider = { selectionManager.isInSelectionMode() }
        isSelectedProvider = { position -> selectionManager.isSelectedPosition(position) }
    }

    private fun initManagers() {
        // 延迟初始化 selectionManager，因为需要 recyclerView
        batchActionHandler = BatchActionHandler(this, mediaRepository, childFragmentManager)
    }

    /**
     * 初始化媒体变化检测器
     * ContentObserver 作为触发器，检测到变化时刷新 Room 数据
     */
    private fun initMediaChangeDetector() {
        mediaChangeDetector = MediaChangeDetector(
            lifecycleOwner = viewLifecycleOwner,
            context = requireContext(),
            onChangeDetected = {
                viewModel.silentRefresh()
            },
            shouldSkipRefresh = {
                System.currentTimeMillis() - lastExplicitRefreshTime < 1000
            }
        )
    }

    private var lastExplicitRefreshTime = 0L

    // 首屏列表是否已渲染完成。用于解耦首屏渲染与后台静默同步：
    // 先让 Room 已有数据立即渲染列表，渲染完成后再触发增量扫描，
    // 避免冷启动时增量扫描（全量查 MediaStore + Room 差集）阻塞列表整体出现。
    private var hasRenderedFirstList = false

    /** 顶栏渐隐底完全消失所需的滚动距离（px） */
    private var headerFadeDistancePx = 1f

    /**
     * 顶栏浮层：配置玻璃材质 + 渐隐底滚动联动 + 列表顶部 padding 动态预留。
     * 列表全屏铺到顶栏下方，照片滚动时从玻璃胶囊后面穿过，渐隐底 72dp 内淡出并略微上移。
     */
    private fun setupHeaderOverlay() {
        val backdrop = binding.root
        GlassStyler.apply(binding.glassTitlePill, backdrop)
        GlassStyler.apply(binding.glassActionPill, backdrop)
        GlassStyler.apply(binding.glassSearchBack, backdrop)
        GlassStyler.apply(binding.glassSearchField, backdrop)
        GlassStyler.apply(binding.btnSearchClear, backdrop)
        GlassStyler.apply(binding.glassSelectionPill, backdrop)
        GlassStyler.apply(binding.glassSelectionActions, backdrop)
        overflowMenu = OverflowMenu(binding, backdrop) { handleOverflowAction(it) }

        applyHeaderTopInsets(binding.topHeaderContent, binding.statusBarScrim)
        headerFadeDistancePx = 72f * resources.displayMetrics.density
        binding.topHeaderLayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateGridTopPadding()
        }
        binding.rvPhotos.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                applyHeaderScrollState()
            }
        })
        scheduleHeaderLayoutUpdate()
    }

    private fun scheduleHeaderLayoutUpdate() {
        val b = _binding ?: return
        b.topHeaderLayer.post {
            if (_binding == null) return@post
            updateGridTopPadding()
            applyHeaderScrollState()
        }
    }

    /** 列表顶部 padding = 顶栏浮层高度，静止时第一行从顶栏下方开始 */
    private fun updateGridTopPadding() {
        val b = _binding ?: return
        val headerHeight = b.topHeaderLayer.height
        if (headerHeight <= 0) return
        if (b.rvPhotos.paddingTop != headerHeight) {
            b.rvPhotos.updatePadding(top = headerHeight)
        }
    }

    /**
     * 顶栏渐隐底：正常/搜索/多选三种模式共用同一套滚动联动。
     * 选择态和搜索态不再强制切回白底，顶栏玻璃同样浮在照片上；
     * 搜索副标题直接压在透明区会看不清，跟随底一起淡出。
     */
    private fun applyHeaderScrollState() {
        val b = _binding ?: return
        // 用与 FastScroller 同一套精确行模型算滚动偏移；RecyclerView 估算 API 在跨日期头/行高变化时会回跳
        val offset = (gridScrollHelper?.getScrollOffset() ?: b.rvPhotos.computeVerticalScrollOffset())
            .coerceAtLeast(0).toFloat()
        val maxFade = headerFadeDistancePx.coerceAtLeast(1f)
        val t = (offset / maxFade).coerceIn(0f, 1f)
        val eased = t * t * (3f - 2f * t)
        val backdropAlpha = 1f - eased
        b.topBackdrop.alpha = backdropAlpha
        b.topBackdrop.translationY = -offset.coerceAtMost(maxFade) * 0.35f
        b.tvSearchSubtitle.alpha = backdropAlpha
    }

    private fun syncBottomSearchVisibility() {
        val b = _binding ?: return
        val searching = b.searchToolbar.visibility == View.VISIBLE
        val selecting = selectionManager.isSelectionMode.value
        (activity as? MainActivity)?.setBottomSearchVisible(!searching && !selecting)
    }

    private fun setupSettings() {
        // 用当前方向（onCreate 时）解析。
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        currentSpanCount = resolveSpanCountForOrientation(isLandscape)
        calculateItemSize()

        val sortType = loadSortType()
        viewModel.setSortType(sortType)

        val groupType = loadGroupType()
        viewModel.setGroupType(groupType)
    }

    /**
     * 按"当前方向用户设置优先，否则按当前方向屏宽自动计算"解析列数：
     * 1) 当前方向存了用户值 → 用
     * 2) 否则按 [screenWidthDp] 算出的默认列数（不复用另一方向的值，避免竖屏 5 列带到横屏）
     */
    private fun resolveSpanCountForOrientation(
        isLandscape: Boolean,
        screenWidthDp: Int = resources.configuration.screenWidthDp
    ): Int {
        val fallback = if (screenWidthDp > 0) {
            GridSpanCalculator.calculateOptimalSpanCount(screenWidthDp.toFloat())
        } else {
            GridSpanCalculator.calculateOptimalSpanCount(resources.displayMetrics)
        }
        return GridSpanPreferences.resolveForOrientation(
            prefs = sharedPreferences,
            prefix = SPAN_COUNT_PREFIX,
            isLandscape = isLandscape,
            fallback = fallback
        )
    }

    private fun setupRecyclerView() {
        val photoListAdapter = photoAdapter ?: return
        gridLayoutManager = GridLayoutManager(requireContext(), currentSpanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    if (position < 0 || position >= photoListAdapter.itemCount) return 1
                    return if (photoListAdapter.getItemViewType(position) == 0) currentSpanCount else 1
                }
            }.apply {
                isSpanIndexCacheEnabled = true
            }
            isItemPrefetchEnabled = true
            isMeasurementCacheEnabled = true
            initialPrefetchItemCount = currentSpanCount * 4
        }

        binding.rvPhotos.apply {
            layoutManager = gridLayoutManager
            adapter = photoListAdapter
            val restoredTop = lastGridPaddingTop.takeIf { it > 0 } ?: viewModel.lastGridPaddingTop
            if (restoredTop > 0) {
                updatePadding(top = restoredTop)
            }
            setHasFixedSize(true)
            setItemViewCacheSize(8) // 减小缓存，避免快速刷新时出现复用残留
            photoItemAnimator = PhotoItemAnimator().apply {
                supportsChangeAnimations = false // 彻底禁用变更动画，消除残影
            }
            itemAnimator = photoItemAnimator
            val spacing = GridSpanCalculator.dpToPx(2, resources.displayMetrics)
            val decoration = GridSpacingItemDecoration(currentSpanCount, spacing, true)
            gridSpacingItemDecoration = decoration
            addItemDecoration(decoration)

            // 悬浮玻璃导航条会盖住列表底部，按导航条 + 手势条实时预留内边距
            applyFloatingNavBottomInset()
        }

        selectionManager = PhotoSelectionManager(binding.rvPhotos, photoListAdapter)
        selectionManager.init()
        bindSelectionProviders()

        // view 重建（从详情页/其他页返回）时，adapter 已持有旧列表，
        // 必须在这里直接设置 scroll 位置，让首帧就在原位置，而不是等 onResume post 一帧后再跳
        restoreScrollPosition()
        setupGlidePreloader()
    }

    private fun setupFastScroller() {
        val context = requireContext()
        val density = context.resources.displayMetrics.density
        val systemBarBottom = androidx.core.view.ViewCompat.getRootWindowInsets(binding.rvPhotos)
            ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())?.bottom ?: 0
        val bottomNavReserve = FloatingNavMetrics.contentReservePx(density, systemBarBottom)
        val spacingPx = GridSpanCalculator.dpToPx(2, context.resources.displayMetrics)
        val popupTextProvider = me.zhanghai.android.fastscroll.PopupTextProvider { _, position ->
            val list = photoAdapter?.currentList ?: return@PopupTextProvider ""
            if (position !in list.indices) return@PopupTextProvider ""
            for (i in position downTo 0) {
                when (val item = list[i]) {
                    is PhotoModel.SeparatorItem -> return@PopupTextProvider item.dateText
                    else -> {}
                }
            }
            ""
        }
        // 精确行模型同时供顶栏渐隐底计算真实滚动偏移（RecyclerView.computeVerticalScrollOffset
        // 对混合高度的日期头+照片网格是估算值，跨行时会回跳，导致渐隐底瞬间复白）
        val scrollHelper = PhotoGridFastScrollHelper(
            recyclerView = binding.rvPhotos,
            spacingPx = spacingPx,
            popupTextProvider = popupTextProvider
        )
        gridScrollHelper = scrollHelper
        FastScrollerBuilder(binding.rvPhotos)
            // 默认 RecyclerViewHelper 假设网格项等高且不跨列，
            // 与「整行日期头 + 图片格」混排的网格不符，会导致滚动条乱跳；改用精确行模型
            .setViewHelper(scrollHelper)
            .setPadding(0, 0, 0, bottomNavReserve)
            .setPopupTextProvider(popupTextProvider)
            .setPopupStyle { popupView ->
                val params = popupView.layoutParams as FrameLayout.LayoutParams
                params.gravity = Gravity.RIGHT
                popupView.layoutParams = params
                popupView.background = ContextCompat.getDrawable(context, R.drawable.bg_fastscroll_popup)
                popupView.setTextColor(ContextCompat.getColor(context, R.color.fastscroll_popup_text))
                popupView.textSize = 12f
                popupView.includeFontPadding = false
                popupView.translationX = -(32 * density)
            }
            .setTrackDrawable(ContextCompat.getDrawable(context, R.drawable.fastscroll_track)!!)
            .setThumbDrawable(ContextCompat.getDrawable(context, R.drawable.fastscroll_thumb)!!)
            .build()
    }

    private fun setupGlidePreloader() {
        val adapter = photoAdapter ?: return
        val preloadCount = currentSpanCount * 3
        val glideRequest = Glide.with(this)
        val preloadSizeProvider = ViewPreloadSizeProvider<Any>()
        val preloader = RecyclerViewPreloader(
            glideRequest,
            PhotoPreloadModelProvider(
                glideRequest,
                { position -> photoAdapter?.currentList?.getOrNull(position) as? PhotoModel.PhotoItem },
                itemSize
            ),
            preloadSizeProvider,
            preloadCount
        )
        glidePreloader?.let { binding.rvPhotos.removeOnScrollListener(it) }
        binding.rvPhotos.addOnScrollListener(preloader)
        glidePreloader = preloader
    }

    private fun setupClickListeners() {
        binding.btnMore.setOnClickListener { toggleOverflowMenu(it) }
        binding.btnFilter.setOnClickListener { viewModel.toggleFavoritesOnly() }
        binding.btnFilterExif.setOnClickListener { showFilterSheet() }
        binding.btnBack.setOnClickListener { selectionManager.exitSelectionMode() }
        binding.btnShare.setOnClickListener { handleShareAction() }
        binding.btnHide.setOnClickListener { handleHideAction() }
        binding.btnFavorite.setOnClickListener { handleFavoriteAction() }
        binding.btnDelete.setOnClickListener { handleDeleteAction() }
        binding.btnGrantFullAccess.setOnClickListener { openAppSettings() }
    }

    /**
     * 进入搜索模式：显示 searchToolbar，隐藏 normalToolbar
     */
    private fun enterSearchMode() {
        searchBackCallback.isEnabled = true
        binding.normalToolbar.visibility = View.GONE
        binding.searchToolbar.visibility = View.VISIBLE
        binding.etSearch.requestFocus()
        syncBottomSearchVisibility()
        scheduleHeaderLayoutUpdate()
        binding.etSearch.post {
            val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(binding.etSearch, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /**
     * 退出搜索模式：隐藏 searchToolbar，恢复 normalToolbar
     */
    private fun exitSearchMode() {
        searchBackCallback.isEnabled = false
        viewModel.setSearchQuery(null)
        binding.searchToolbar.visibility = View.GONE
        binding.normalToolbar.visibility = View.VISIBLE
        binding.etSearch.setText("")
        binding.btnSearchClear.visibility = View.GONE
        val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
        binding.etSearch.clearFocus()
        syncBottomSearchVisibility()
        scheduleHeaderLayoutUpdate()
    }

    private fun setupSearchViews() {
        // 返回按钮退出搜索
        binding.btnSearchBack.setOnClickListener { exitSearchMode() }

        // 清除按钮清除输入
        binding.btnSearchClear.setOnClickListener {
            binding.etSearch.setText("")
            viewModel.setSearchQuery(null)
        }

        // 输入框实时过滤
        binding.etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val text = s?.toString()?.trim()
                if (text.isNullOrEmpty()) {
                    viewModel.setSearchQuery(null)
                    binding.btnSearchClear.visibility = View.GONE
                } else {
                    viewModel.setSearchQuery(text)
                    binding.btnSearchClear.visibility = View.VISIBLE
                }
            }
        })

        // 搜索键提交
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
                binding.etSearch.clearFocus()
                true
            } else false
        }
    }

    private fun handlePhotoClick(photo: Photo) {
        if (selectionManager.isSelectionMode.value) {
            selectionManager.toggleSelection(photo)
        } else {
            navigateToDetail(photo)
        }
    }

    /**
     * 根据照片 ID 找到其在 RecyclerView 中的位置
     */
    private fun findPhotoPosition(photoId: Long): Int {
        val snapshot = photoAdapter?.currentList ?: return RecyclerView.NO_POSITION
        for (i in 0 until snapshot.size) {
            val item = snapshot[i]
            if (item is PhotoModel.PhotoItem && item.photo.id == photoId) {
                return i
            }
        }
        return RecyclerView.NO_POSITION
    }

    private fun handleShareAction() {
        val photos = getSelectedPhotosOrShowToast() ?: return
        batchActionHandler.sharePhotos(photos)
        selectionManager.exitSelectionMode()
    }

    private fun handleHideAction() {
        val photos = getSelectedPhotosOrShowToast() ?: return
        val selectedIds = photos.map { it.id }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.hide)
            .setMessage(getString(R.string.hide_selected_confirm, photos.size))
            .setPositiveButton(R.string.hide) { _, _ ->
                Toast.makeText(requireContext(), R.string.hidden_success, Toast.LENGTH_SHORT).show()
                viewModel.updateHidden(selectedIds, true)
                selectionManager.exitSelectionMode()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun handleFavoriteAction() {
        val photos = getSelectedPhotosOrShowToast() ?: return

        pendingFavoriteAction = calculateFavoriteAction(photos)
        val selectedIds = photos.map { it.id }

        intentSenderManager.setFavoriteCallback { success ->
            if (success) {
                val message = when (pendingFavoriteAction) {
                    BatchActionHandler.FAVORITE_ACTION_ADD -> getString(R.string.added_to_favorite)
                    BatchActionHandler.FAVORITE_ACTION_REMOVE -> getString(R.string.removed_from_favorite)
                    BatchActionHandler.FAVORITE_ACTION_MIXED -> getString(R.string.favorite_toggled)
                    else -> null
                }
                message?.let { Toast.makeText(requireContext(), it, Toast.LENGTH_SHORT).show() }
                selectionManager.exitSelectionMode()
                // ViewModel 通过 _refreshTrigger 或 Room invalidationTracker 自动触发列表刷新
                when (pendingFavoriteAction) {
                    BatchActionHandler.FAVORITE_ACTION_ADD -> {
                        viewModel.updateFavorite(selectedIds, true)
                    }
                    BatchActionHandler.FAVORITE_ACTION_REMOVE -> {
                        viewModel.updateFavorite(selectedIds, false)
                    }
                    BatchActionHandler.FAVORITE_ACTION_MIXED -> {
                        val toFavorite = photos.filter { !it.isFavorite }.map { it.id }
                        val toUnfavorite = photos.filter { it.isFavorite }.map { it.id }
                        viewModel.updateFavoriteMixed(toFavorite, toUnfavorite)
                    }
                }
            }
            pendingFavoriteAction = BatchActionHandler.FAVORITE_ACTION_NONE
        }

        val hasRequest = batchActionHandler.favoritePhotos(
            photos,
            intentSenderManager.favoriteLauncher,
            pendingFavoriteAction
        )

        if (!hasRequest) {
            smoothRefreshItems(selectedIds.toSet())
            selectionManager.exitSelectionMode()
        }
    }

    private fun handleDeleteAction() {
        val photos = getSelectedPhotosOrShowToast() ?: return
        val selectedIds = photos.map { it.id }
        val onSuccess: () -> Unit = {
            selectionManager.exitSelectionMode()
            viewModel.deletePhotos(selectedIds)
            lastExplicitRefreshTime = System.currentTimeMillis()
        }

        com.gxstar.stargallery.ui.common.DeleteOptionsBottomSheet.newInstance(
            onMoveToTrash = {
                intentSenderManager.setTrashCallback { success ->
                    if (success) {
                        Toast.makeText(requireContext(), R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
                        onSuccess()
                    }
                }
                batchActionHandler.moveToTrash(photos, intentSenderManager.trashLauncher) {
                    selectionManager.exitSelectionMode()
                }
            },
            onDeletePermanently = {
                intentSenderManager.setDeleteCallback { success ->
                    if (success) {
                        Toast.makeText(requireContext(), R.string.deleted, Toast.LENGTH_SHORT).show()
                        onSuccess()
                    }
                }
                batchActionHandler.deletePermanently(photos, intentSenderManager.deleteLauncher) {
                    selectionManager.exitSelectionMode()
                }
            }
        ).show(childFragmentManager, com.gxstar.stargallery.ui.common.DeleteOptionsBottomSheet.TAG)
    }

    private fun calculateFavoriteAction(photos: List<Photo>): Int {
        val hasFavorite = photos.any { !it.isFavorite }
        val hasUnfavorite = photos.any { it.isFavorite }
        return when {
            hasFavorite && hasUnfavorite -> BatchActionHandler.FAVORITE_ACTION_MIXED
            hasFavorite -> BatchActionHandler.FAVORITE_ACTION_ADD
            hasUnfavorite -> BatchActionHandler.FAVORITE_ACTION_REMOVE
            else -> BatchActionHandler.FAVORITE_ACTION_NONE
        }
    }

    private fun getSelectedPhotos(): List<Photo> {
        val selectedIds = selectionManager.selectedPhotoIds
        return selectedIds.mapNotNull { id -> findPhotoById(id) }
    }

    private fun getSelectedPhotosOrShowToast(): List<Photo>? {
        val photos = getSelectedPhotos()
        if (photos.isEmpty()) {
            Toast.makeText(requireContext(), R.string.no_photos_selected, Toast.LENGTH_SHORT).show()
            return null
        }
        return photos
    }

    private fun findPhotoById(id: Long): Photo? {
        val snapshot = photoAdapter?.currentList ?: return null
        for (i in 0 until snapshot.size) {
            val item = snapshot[i]
            if (item is PhotoModel.PhotoItem && item.photo.id == id) {
                return item.photo
            }
        }
        return null
    }

    private fun setupFragmentResultListener() {
        setFragmentResultListener(REQUEST_KEY_PHOTO_DELETED) { _, bundle ->
            val photoIds = bundle.getLongArray("photo_ids")?.toList() ?: emptyList()
            if (photoIds.isNotEmpty()) {
                if (bundle.getBoolean("is_remove", false)) {
                    // 删除/回收站操作：直接从 Room 移除，Room Flow 自动推送更新
                    viewModel.deletePhotos(photoIds)
                } else {
                    // 恢复操作：从 MediaStore 精确回写到 Room
                    viewModel.syncPhotosFromMediaStore(photoIds)
                }
            } else {
                // 无精确 ID 时兜底触发增量扫描
                refreshData()
            }
        }
    }

    private fun observeData() {
        var lastSortType: SortType? = null

        // 主列表渲染：只依赖 photoListFlow，不等待 isScanning/isExtractingExif
        // Room 中已有数据会立即渲染，扫描/EXIF 提取在后台进行，不再阻塞首屏
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.photoListFlow.collect { photoModels ->
                    val currentSortType = viewModel.currentSortType.value
                    val isSortChanged = lastSortType != null && lastSortType != currentSortType
                    lastSortType = currentSortType

                    val anchorPhotoId = if (isSortChanged) findFirstVisiblePhotoId() else -1L

                    val submitCallback = Runnable {
                        if (isSortChanged && anchorPhotoId >= 0) {
                            scrollToPhotoById(anchorPhotoId)
                        }

                        if (!fastScrollerReady && photoModels.isNotEmpty()) {
                            fastScrollerReady = true
                            binding.rvPhotos.post { setupFastScroller() }
                        }
                    }

                    if (isSortChanged) {
                        photoAdapter?.submitFullReorder(photoModels, submitCallback)
                    } else {
                        photoAdapter?.submitList(photoModels, submitCallback)
                    }

                    val isEmpty = photoModels.isEmpty()

                    // 首屏列表首次渲染完成后，再触发后台静默同步（增量扫描）
                    if (!hasRenderedFirstList && !isEmpty) {
                        hasRenderedFirstList = true
                        mediaChangeDetector.triggerInitialSync()
                    }
                }
            }
        }

        // 扫描状态独立观察：控制进度 UI 和 itemAnimator，不影响列表渲染
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.isScanning,
                    viewModel.isExtractingExif,
                    viewModel.isSyncing,
                    viewModel.photoListFlow.map { it.isEmpty() }
                ) { isScanning, isExtractingExif, isSyncing, isEmpty ->
                    Quad(isScanning, isExtractingExif, isSyncing, isEmpty)
                }.collect { (isScanning, isExtractingExif, isSyncing, isEmpty) ->
                    // 扫描/EXIF 提取期间禁用 itemAnimator，防止动画抖动
                    if (isScanning || isExtractingExif) {
                        if (binding.rvPhotos.itemAnimator != null) {
                            binding.rvPhotos.itemAnimator = null
                        }
                    } else {
                        if (binding.rvPhotos.itemAnimator == null && photoItemAnimator != null) {
                            binding.rvPhotos.itemAnimator = photoItemAnimator
                        }
                    }

                    binding.scanningView.visibility = if (isScanning && !isEmpty) View.VISIBLE else View.GONE
                    binding.progressBar.visibility = if ((isScanning || isSyncing) && isEmpty) View.VISIBLE else View.GONE
                    binding.emptyStateView.visibility = if (!isScanning && !isSyncing && isEmpty) View.VISIBLE else View.GONE
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.filteredPhotoCount.collect { updateSubtitle() }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.showFavoritesOnly.collect { showFavoritesOnly ->
                    binding.btnFilter.setImageResource(
                        if (showFavoritesOnly) R.drawable.ic_favorite_filled else R.drawable.ic_favorite
                    )
                    updateSubtitle()
                }
            }
        }

        // 筛选按钮高亮：任意维度（品牌/型号/镜头）已选时点亮
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.filterState.collect { state ->
                    binding.btnFilterExif.setImageResource(
                        if (state.hasDimensionSelection) R.drawable.ic_filter_active else R.drawable.ic_filter
                    )
                }
            }
        }

        // 生效条件 chip 条：展示当前所有筛选条件，支持逐条移除
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.activeConditions.collect { renderActiveConditionChips(it) }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.currentSortType,
                    viewModel.currentGroupType
                ) { sortType, groupType -> Pair(sortType, groupType) }
                    .collect { (sortType, groupType) ->
                        photoAdapter?.updateSortAndGroupType(sortType, groupType)
                    }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.isExtractingExif,
                    viewModel.exifProgress
                ) { extracting, progress -> extracting to progress }
                .collect { (extracting, progress) ->
                    if (extracting) {
                        binding.exifProgressBar.visibility = View.VISIBLE
                        binding.exifProgressBar.progress = (progress * 100).toInt()
                    } else {
                        binding.exifProgressBar.progress = 100
                        delay(400)
                        binding.exifProgressBar.visibility = View.GONE
                    }
                }
            }
        }

    }

    private fun findFirstVisiblePhotoId(): Long {
        val pos = gridLayoutManager?.findFirstVisibleItemPosition() ?: return -1L
        val list = photoAdapter?.currentList ?: return -1L
        for (i in pos until list.size) {
            val item = list[i]
            if (item is PhotoModel.PhotoItem) return item.photo.id
        }
        return -1L
    }

    private fun scrollToPhotoById(photoId: Long) {
        if (photoId < 0) return
        val list = photoAdapter?.currentList ?: return
        for (i in list.indices) {
            val item = list[i]
            if (item is PhotoModel.PhotoItem && item.photo.id == photoId) {
                gridLayoutManager?.scrollToPositionWithOffset(i, 0)
                return
            }
        }
    }

    private fun observeSelectionState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                selectionManager.isSelectionMode.collect { isSelectionMode ->
                    backPressedCallback.isEnabled = isSelectionMode
                    if (isSelectionMode) {
                        binding.normalToolbar.visibility = View.GONE
                        binding.searchToolbar.visibility = View.GONE
                        binding.selectionToolbar.visibility = View.VISIBLE
                    } else {
                        binding.normalToolbar.visibility = View.VISIBLE
                        binding.selectionToolbar.visibility = View.GONE
                    }
                    syncBottomSearchVisibility()
                    updateChipBarVisibility()
                    scheduleHeaderLayoutUpdate()
                    refreshVisibleItems()
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                selectionManager.selectedCount.collect { count ->
                    binding.tvSelectionCount.text = getString(R.string.selected, count)
                }
            }
        }
    }

    private fun checkPermissions() {
        // 一次性申请全部媒体权限（含 VISUAL_USER_SELECTED）。
        // 用户选「选择部分」时系统只授予 VISUAL_USER_SELECTED，refreshMediaAccessState
        // 会据此显示提示条并引导去设置，而不是静默只显示几张照片。
        val permissions = MediaAccessHelper.REQUIRED_PERMISSIONS
        // 只要已有任意媒体访问权限（完整或部分）就不再弹框：
        // 部分授权时 VISUAL_USER_SELECTED 已授予但 IMAGES 未授予，若用 all{granted}
        // 判断会重复弹框且无法进入提示流程。无权限时才发起请求。
        val hasAnyAccess = MediaAccessHelper.hasAnyAccess(requireContext())
        if (!hasAnyAccess) {
            permissionLauncher.launch(permissions)
        } else {
            // 首次进入：只同步 UI 与权限级别，扫描由 ViewModel.init 负责，避免重复
            lastAccessLevel = MediaAccessHelper.getAccessLevel(requireContext())
            refreshMediaAccessState(triggerScan = false)
        }
    }

    /** 右上角玻璃菜单：按「浏览 / 图库 / 应用」分组，带当前值，主题与关于收敛到设置页 */
    private fun toggleOverflowMenu(anchor: View) {
        val menu = overflowMenu ?: return
        if (menu.isShowing) {
            menu.dismiss()
            return
        }
        val sortValue = when (viewModel.currentSortType.value) {
            SortType.DATE_TAKEN -> getString(R.string.sort_by_date_taken)
            SortType.DATE_ADDED -> getString(R.string.sort_by_date_added)
        }
        val groupValue = when (viewModel.currentGroupType.value) {
            GroupType.DAY -> getString(R.string.group_by_day)
            GroupType.MONTH -> getString(R.string.group_by_month)
            GroupType.YEAR -> getString(R.string.group_by_year)
        }
        val selectTitle = if (selectionManager.isSelectionMode.value) {
            getString(R.string.cancel_select)
        } else {
            getString(R.string.select)
        }

        menu.show(
            anchor,
            listOf(
                OverflowMenu.Section(
                    getString(R.string.menu_group_browse),
                    listOf(
                        OverflowMenu.Item("select", R.drawable.ic_check_circle, selectTitle),
                        OverflowMenu.Item("sort", R.drawable.ic_sort, getString(R.string.sort_by), sortValue),
                        OverflowMenu.Item("group", R.drawable.ic_group, getString(R.string.group_by), groupValue),
                        OverflowMenu.Item(
                            "columns", R.drawable.ic_grid, getString(R.string.columns),
                            getString(R.string.columns_value, currentSpanCount)
                        ),
                        OverflowMenu.Item("refresh", R.drawable.ic_refresh, getString(R.string.refresh_media))
                    )
                ),
                OverflowMenu.Section(
                    getString(R.string.menu_group_library),
                    listOf(
                        OverflowMenu.Item("trash", R.drawable.ic_trash_outline, getString(R.string.trash_title)),
                        OverflowMenu.Item("hidden", R.drawable.ic_visibility_off, getString(R.string.hidden_title))
                    )
                ),
                OverflowMenu.Section(
                    getString(R.string.menu_group_app),
                    listOf(
                        OverflowMenu.Item(
                            "settings", R.drawable.ic_settings, getString(R.string.settings),
                            showArrow = true
                        )
                    )
                )
            )
        )
    }

    private fun handleOverflowAction(id: String) {
        when (id) {
            "select" -> selectionManager.toggleSelectionMode()
            "sort" -> showSortDialog()
            "group" -> showGroupDialog()
            "columns" -> showColumnsDialog()
            "refresh" -> refreshData()
            "trash" -> navigateToTrash()
            "hidden" -> navigateToHidden()
            "settings" -> navigateToSettings()
        }
    }

    private fun showSortDialog() {
        val currentSortType = viewModel.currentSortType.value
        val options = arrayOf(
            getString(R.string.sort_by_date_taken),
            getString(R.string.sort_by_date_added)
        )
        val checkedItem = when (currentSortType) {
            SortType.DATE_TAKEN -> 0
            SortType.DATE_ADDED -> 1
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.select_sort)
            .setSingleChoiceItems(options, checkedItem) { dialog, which ->
                val newSortType = if (which == 0) SortType.DATE_TAKEN else SortType.DATE_ADDED
                saveSortType(newSortType)
                viewModel.setSortType(newSortType)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun loadSortType(): SortType {
        return when (sharedPreferences.getInt(KEY_SORT_TYPE, 0)) {
            0 -> SortType.DATE_TAKEN
            else -> SortType.DATE_ADDED
        }
    }

    private fun saveSortType(sortType: SortType) {
        sharedPreferences.edit()
            .putInt(KEY_SORT_TYPE, if (sortType == SortType.DATE_TAKEN) 0 else 1)
            .apply()
    }

    private fun showGroupDialog() {
        val currentGroupType = viewModel.currentGroupType.value
        val options = arrayOf(
            getString(R.string.group_by_day),
            getString(R.string.group_by_month),
            getString(R.string.group_by_year)
        )
        val checkedItem = when (currentGroupType) {
            GroupType.DAY -> 0
            GroupType.MONTH -> 1
            GroupType.YEAR -> 2
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.select_group)
            .setSingleChoiceItems(options, checkedItem) { dialog, which ->
                val newGroupType = when (which) {
                    0 -> GroupType.DAY
                    1 -> GroupType.MONTH
                    2 -> GroupType.YEAR
                    else -> GroupType.DAY
                }
                saveGroupType(newGroupType)
                viewModel.setGroupType(newGroupType)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun loadGroupType(): GroupType {
        return when (sharedPreferences.getInt(KEY_GROUP_TYPE, 0)) {
            0 -> GroupType.DAY
            1 -> GroupType.MONTH
            2 -> GroupType.YEAR
            else -> GroupType.DAY
        }
    }

    private fun saveGroupType(groupType: GroupType) {
        val value = when (groupType) {
            GroupType.DAY -> 0
            GroupType.MONTH -> 1
            GroupType.YEAR -> 2
        }
        sharedPreferences.edit().putInt(KEY_GROUP_TYPE, value).apply()
    }

    private fun showColumnsDialog() {
        val maxSpan = GridSpanCalculator.MAX_SPAN_COUNT
        val minSpan = GridSpanCalculator.MIN_SPAN_COUNT
        val options = (minSpan..maxSpan).map { it.toString() }.toTypedArray()
        val checkedItem = (currentSpanCount - minSpan).coerceIn(0, maxSpan - minSpan)

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.select_columns)
            .setSingleChoiceItems(options, checkedItem) { dialog, which ->
                val newSpan = which + minSpan
                if (newSpan != currentSpanCount) {
                    updateSpanCount(newSpan)
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateSpanCount(newSpanCount: Int) {
        // 用户主动改列数：写入偏好
        applySpanCount(newSpanCount, persist = true)
    }

    /**
     * 应用新的列数。
     * [persist] = true 时按当前方向写入偏好（仅在用户主动改列数时使用）。
     * [persist] = false 时不写（旋转时按 resolver 解析后应用，不算"用户设置"）。
     */
    private fun applySpanCount(newSpanCount: Int, persist: Boolean) {
        currentSpanCount = newSpanCount
        if (persist) {
            val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            GridSpanPreferences.save(
                prefs = sharedPreferences,
                prefix = SPAN_COUNT_PREFIX,
                isLandscape = isLandscape,
                value = newSpanCount
            )
        }

        calculateItemSize()
        gridLayoutManager?.apply {
            spanCount = newSpanCount
            initialPrefetchItemCount = newSpanCount * 4
        }
        photoAdapter?.updateItemSize(itemSize)

        gridSpacingItemDecoration?.let { binding.rvPhotos.removeItemDecoration(it) }
        val spacing = GridSpanCalculator.dpToPx(2, resources.displayMetrics)
        val decoration = GridSpacingItemDecoration(newSpanCount, spacing, true)
        gridSpacingItemDecoration = decoration
        binding.rvPhotos.addItemDecoration(decoration)

        setupGlidePreloader()
    }

    private fun showThemeDialog() {
        val currentMode = sharedPreferences.getInt(
            StarGalleryApp.KEY_THEME_MODE,
            StarGalleryApp.DEFAULT_THEME_MODE
        )
        val checkedIndex = when (currentMode) {
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM -> 0
            AppCompatDelegate.MODE_NIGHT_NO -> 1
            AppCompatDelegate.MODE_NIGHT_YES -> 2
            else -> 0
        }

        val items = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.theme)
            .setSingleChoiceItems(items, checkedIndex) { dialog, which ->
                val mode = when (which) {
                    0 -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    1 -> AppCompatDelegate.MODE_NIGHT_NO
                    2 -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
                sharedPreferences.edit()
                    .putInt(StarGalleryApp.KEY_THEME_MODE, mode)
                    .apply()
                AppCompatDelegate.setDefaultNightMode(mode)
                dialog.dismiss()
                requireActivity().recreate()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 刷新数据
     * 触发增量扫描将 MediaStore 变化同步到 Room，Room Flow 自动推送更新
     */
    private fun refreshData() {
        lastExplicitRefreshTime = System.currentTimeMillis()
        viewModel.requestIncrementalScan()
    }

    private fun smoothRefreshItems(photoIds: Set<Long>) {
        val adapter = photoAdapter ?: return
        val firstVisible = gridLayoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val lastVisible = gridLayoutManager?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION

        if (firstVisible == RecyclerView.NO_POSITION) return

        val positions = mutableListOf<Int>()
        val searchEnd = minOf(lastVisible + 10, adapter.itemCount - 1)
        val snapshot = adapter.currentList

        for (i in maxOf(0, firstVisible - 10)..searchEnd) {
            val item = snapshot.getOrNull(i)
            if (item is PhotoModel.PhotoItem && item.photo.id in photoIds) {
                positions.add(i)
            }
        }

        if (positions.isNotEmpty()) {
            positions.forEach { position ->
                val holder = binding.rvPhotos.findViewHolderForAdapterPosition(position)
                holder?.itemView?.animate()
                    ?.alpha(0.7f)
                    ?.setDuration(150)
                    ?.withEndAction {
                        adapter.notifyItemChanged(position)
                        holder.itemView.animate()
                            ?.alpha(1f)
                            ?.setDuration(150)
                            ?.start()
                    }
                    ?.start()
            }
        }
    }

    private fun refreshVisibleItems() {
        val first = gridLayoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val last = gridLayoutManager?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
        if (first != RecyclerView.NO_POSITION && last != RecyclerView.NO_POSITION) {
            photoAdapter?.notifyItemRangeChanged(first, last - first + 1, PhotoListAdapter.PAYLOAD_SELECTION_CHANGED)
        }
    }

    private fun updateSubtitle() {
        val count = viewModel.getCurrentPhotoCount()
        val showFavoritesOnly = viewModel.showFavoritesOnly.value
        val searchQuery = viewModel.searchQuery.value
        val isSearching = !searchQuery.isNullOrBlank()

        // 普通/收藏副标题
        binding.tvSubtitle.text = if (showFavoritesOnly) {
            getString(R.string.favorite_count, count)
        } else {
            getString(R.string.photo_count, count)
        }

        // 搜索副标题
        if (isSearching) {
            binding.tvSearchSubtitle.text = getString(R.string.search_result, searchQuery, count)
        } else {
            binding.tvSearchSubtitle.text = ""
        }
    }

    private fun navigateToDetail(photo: Photo) {
        saveScrollPosition()

        // 把当前可见列表写入缓存，让详情页初始化时直接复用，避免重新查询/排序
        val currentPhotos = viewModel.photoListFlow.value
            .filterIsInstance<PhotoModel.PhotoItem>()
            .map { it.photo }
        photoDetailListCache.put(currentPhotos)

        val sortTypeValue = if (viewModel.currentSortType.value == SortType.DATE_TAKEN) 0 else 1
        val action = PhotosFragmentDirections.actionPhotosFragmentToPhotoDetailFragment(
            initialPhoto = photo,
            photoId = photo.id,
            sortType = sortTypeValue,
            favoritesOnly = viewModel.showFavoritesOnly.value,
            filterCameraMake = viewModel.filterState.value
                .selectionOf(FilterDimensionId.CAMERA_MAKE)
                .joinToString("\n").takeIf { it.isNotEmpty() },
            filterCameraModel = viewModel.filterState.value
                .selectionOf(FilterDimensionId.CAMERA_MODEL)
                .joinToString("\n").takeIf { it.isNotEmpty() },
            filterLensModel = viewModel.filterState.value
                .selectionOf(FilterDimensionId.LENS_MODEL)
                .joinToString("\n").takeIf { it.isNotEmpty() }
        )
        findNavController().navigate(action)
    }

    /**
     * 保存当前滚动位置
     */
    private fun saveScrollPosition(): Int {
        val position = gridLayoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        savedGridState = gridLayoutManager?.onSaveInstanceState()
        if (position != RecyclerView.NO_POSITION) {
            val firstVisibleView = gridLayoutManager?.findViewByPosition(position)
            // offset 相对内容区起点（paddingTop 之后）且不含 item 顶部装饰
            savedScrollOffset =
                ((firstVisibleView?.let { gridLayoutManager?.getDecoratedTop(it) } ?: 0) -
                    binding.rvPhotos.paddingTop)
        }
        savedScrollPosition = position
        return position
    }

    /**
     * 恢复滚动位置。
     * 优先使用 LayoutManager 原生 SavedState（框架级精确恢复）；
     * 仅在没有 state 时退回 position + offset 的手动锚定。
     */
    private fun restoreScrollPosition() {
        val state = savedGridState ?: viewModel.lastGridState
        savedGridState = null
        viewModel.lastGridState = null
        if (state != null) {
            savedScrollPosition = -1
            try {
                gridLayoutManager?.onRestoreInstanceState(state)
            } catch (e: Exception) {
                // 忽略
            }
            return
        }
        val position = savedScrollPosition
        if (position < 0) return
        val offset = savedScrollOffset
        savedScrollPosition = -1
        try {
            gridLayoutManager?.scrollToPositionWithOffset(position, offset)
        } catch (e: Exception) {
            // 忽略
        }
    }

    private fun navigateToTrash() {
        saveScrollPosition()
        val action = PhotosFragmentDirections.actionPhotosFragmentToTrashFragment()
        findNavController().navigate(action)
    }

    private fun navigateToHidden() {
        saveScrollPosition()
        val action = PhotosFragmentDirections.actionPhotosFragmentToHiddenFragment()
        findNavController().navigate(action)
    }

    private fun showFilterSheet(dimensionId: FilterDimensionId? = null) {
        FilterBottomSheet.newInstance(dimensionId).show(childFragmentManager, FilterBottomSheet.TAG)
    }

    /**
     * 渲染生效条件 chip 条
     *
     * 完全由 [PhotosViewModel.activeConditions] 驱动，新增筛选维度无需改动此处
     * （维度类条件统一走 [ActiveCondition.Dimension]）。
     * 收藏/搜索/排除相册的移除动作各不相同，由 [removeActiveCondition] 分派。
     */
    private fun renderActiveConditionChips(conditions: List<ActiveCondition>) {
        hasActiveConditions = conditions.isNotEmpty()
        val group = binding.chipGroupConditions
        group.removeAllViews()
        updateChipBarVisibility()
        if (conditions.isEmpty()) return

        conditions.forEach { condition ->
            val chip = Chip(
                requireContext(),
                null,
                com.google.android.material.R.style.Widget_Material3_Chip_Input
            ).apply {
                text = condition.label
                isCloseIconVisible = true
                setOnCloseIconClickListener { removeActiveCondition(condition) }
                // 维度条件点击主体直接打开该维度列表，方便快速调整
                if (condition is ActiveCondition.Dimension) {
                    setOnClickListener { showFilterSheet(condition.id) }
                }
            }
            group.addView(chip)
        }
    }

    /** chip 条可见性 = 有条件 && 不在多选模式（多选模式下隐藏，避免与批量操作混淆） */
    private fun updateChipBarVisibility() {
        binding.chipBar.visibility =
            if (hasActiveConditions && !selectionManager.isSelectionMode.value) View.VISIBLE else View.GONE
        scheduleHeaderLayoutUpdate()
    }

    /** 逐条移除生效条件，按类型分派到不同 ViewModel 动作 */
    private fun removeActiveCondition(condition: ActiveCondition) {
        when (condition) {
            is ActiveCondition.Favorites -> viewModel.setFavoritesOnly(false)
            is ActiveCondition.Search -> exitSearchMode()
            is ActiveCondition.Dimension -> viewModel.clearDimension(condition.id)
            is ActiveCondition.ExcludedAlbums -> viewModel.clearExcludedAlbums()
        }
    }

    private fun navigateToAbout() {
        saveScrollPosition()
        val action = PhotosFragmentDirections.actionPhotosFragmentToAboutFragment()
        findNavController().navigate(action)
    }

    private fun navigateToSettings() {
        saveScrollPosition()
        val action = PhotosFragmentDirections.actionPhotosFragmentToSettingsFragment()
        findNavController().navigate(action)
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置返回后检测权限是否升级（部分 → 完整）或降级，触发对应处理
        checkMediaAccessOnResume()
        restoreScrollPosition()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        // 重新按"用户在该方向设置优先"解析列数；
        // 解析出的值与当前不同才更新，避免重复 layout。
        // 使用 newConfig.orientation 而不是 resources.configuration.orientation，
        // 保证拿到旋转后的最新方向（resources 在某些场景下可能未及时更新）。
        // 旋转时不写 SharedPreferences（不属于用户设置），仅在内存中应用。
        val isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        val resolvedSpanCount = resolveSpanCountForOrientation(isLandscape, newConfig.screenWidthDp)
        if (currentSpanCount != resolvedSpanCount) {
            applySpanCount(resolvedSpanCount, persist = false)
        } else {
            calculateItemSize()
            photoAdapter?.updateItemSize(itemSize)
        }
    }

    private fun calculateItemSize() {
        val spacingPx = GridSpanCalculator.dpToPx(2, resources.displayMetrics)
        itemSize = GridSpanCalculator.calculateItemSize(
            resources.displayMetrics.widthPixels,
            currentSpanCount,
            spacingPx
        )
    }

    override fun onDestroyView() {
        // 保存 LayoutManager 原生状态（含锚点 position + 相对 paddingTop 的偏移），
        // 返回重建时原样交还 LayoutManager，避免手算 offset 误差导致列表位置偏移/闪烁
        gridLayoutManager?.let { lm ->
            viewModel.lastGridState = lm.onSaveInstanceState()
        }
        lastGridPaddingTop = binding.rvPhotos.paddingTop
        viewModel.lastGridPaddingTop = lastGridPaddingTop
        (activity as? MainActivity)?.unbindBottomSearch(this)
        // view 重建后 searchToolbar 回到 XML 默认 GONE，重置回调避免不可见搜索态拦截返回键
        searchBackCallback.isEnabled = false
        mediaChangeDetector.destroy()
        selectionManager.clear()
        gridLayoutManager?.spanSizeLookup = null
        gridLayoutManager = null
        binding.rvPhotos.itemAnimator = null
        binding.rvPhotos.layoutManager = null
        binding.rvPhotos.adapter = null
        photoItemAnimator = null
        gridSpacingItemDecoration = null
        gridScrollHelper = null
        fastScrollerReady = false
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ITEM_VIEW_CACHE_SIZE = 24

        private const val SPAN_COUNT_PREFIX = "span_count"
        private const val KEY_SORT_TYPE = "sort_type"
        private const val KEY_GROUP_TYPE = "group_type"

        const val REQUEST_KEY_PHOTO_DELETED = "photo_deleted"
    }
}
