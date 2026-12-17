package com.gxstar.stargallery.ui.albums

import android.Manifest
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.core.view.updatePadding
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import android.widget.ImageView
import com.gxstar.stargallery.MainActivity
import com.gxstar.stargallery.R
import com.gxstar.stargallery.data.model.Memory
import com.gxstar.stargallery.databinding.FragmentAlbumsBinding
import com.gxstar.stargallery.ui.common.GlassStyler
import com.gxstar.stargallery.ui.common.ExitAnimationFlashGuard
import com.gxstar.stargallery.ui.common.FloatingNavMetrics.applyFloatingNavBottomInset
import com.gxstar.stargallery.ui.common.FloatingNavMetrics.applyHeaderTopInsets
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

@AndroidEntryPoint
class AlbumsFragment : Fragment() {

    private var _binding: FragmentAlbumsBinding? = null
    private val binding get() = _binding!!

    // 同图库：提到 Activity 作用域，tab 切走再回来不重建、不重查
    private val viewModel: AlbumsViewModel by activityViewModels()
    private lateinit var adapter: AlbumPageAdapter

    private var isSearchMode = false
    /** 顶栏渐隐底完全消失所需滚动距离（px） */
    private var headerFadeDistancePx = 1f
    /** 精确累计滚动偏移（RecyclerView 估算 API 在混合高度列表跨行时会回跳） */
    private var headerScrollPx = 0f
    /** Fragment 作用域 Glide 请求管理器：页面销毁时取消在途封面请求 */
    private var coverRequestManager: RequestManager? = null
    private val searchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitSearchMode()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            viewModel.loadAlbums()
        } else {
            viewModel.onMediaPermissionDenied()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentAlbumsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ExitAnimationFlashGuard.attach(view)
        setupRecyclerView()
        setupHeaderGlass()
        setupHeaderOverlay()
        setupSearchViews()
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, searchBackCallback)
        (requireActivity() as? MainActivity)?.let { activity ->
            activity.bindBottomSearch(this) { enterSearchMode() }
            activity.setBottomSearchVisible(true)
        }
        observeData()
        checkPermissions()
    }

    private fun setupHeaderGlass() {
        val backdrop = binding.root
        GlassStyler.apply(binding.glassTitlePill, backdrop)
        GlassStyler.apply(binding.glassAlbumSearchBack, backdrop)
        GlassStyler.apply(binding.glassAlbumSearchField, backdrop)
        GlassStyler.apply(binding.btnAlbumSearchClear, backdrop)
    }

    /**
     * 顶栏浮层：与照片页同款滚动联动。
     * 列表全屏铺到顶栏下方，滚动时相册卡片从渐隐底与玻璃标题胶囊后面穿过。
     */
    private fun setupHeaderOverlay() {
        applyHeaderTopInsets(binding.topHeaderContent, binding.statusBarScrim)
        headerFadeDistancePx = 72f * resources.displayMetrics.density
        binding.topHeaderLayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateGridTopPadding()
        }
        binding.rvAlbums.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!recyclerView.canScrollVertically(-1)) {
                    headerScrollPx = 0f
                } else {
                    headerScrollPx = (headerScrollPx + dy).coerceAtLeast(0f)
                }
                applyHeaderScrollState()
            }
        })
        scheduleHeaderUpdate()
    }

    private fun scheduleHeaderUpdate() {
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
        if (b.rvAlbums.paddingTop != headerHeight) {
            b.rvAlbums.updatePadding(top = headerHeight)
        }
    }

    /** 正常/搜索态共用：滚动 72dp 内渐隐底淡出并轻微上移；搜索副标题跟随淡出 */
    private fun applyHeaderScrollState() {
        val b = _binding ?: return
        if (!b.rvAlbums.canScrollVertically(-1)) {
            headerScrollPx = 0f
        }
        val offset = headerScrollPx.coerceAtLeast(0f)
        val maxFade = headerFadeDistancePx.coerceAtLeast(1f)
        val t = (offset / maxFade).coerceIn(0f, 1f)
        val eased = t * t * (3f - 2f * t)
        val backdropAlpha = 1f - eased
        b.topBackdrop.alpha = backdropAlpha
        b.topBackdrop.translationY = -offset.coerceAtMost(maxFade) * 0.35f
        b.tvAlbumSearchSubtitle.alpha = backdropAlpha
    }

    private fun setupSearchViews() {
        binding.btnAlbumSearchBack.setOnClickListener { exitSearchMode() }
        binding.btnAlbumSearchClear.setOnClickListener {
            binding.etAlbumSearch.setText("")
            viewModel.setSearchQuery(null)
            binding.btnAlbumSearchClear.visibility = View.GONE
        }
        binding.etAlbumSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val text = s?.toString()?.trim()
                if (text.isNullOrEmpty()) {
                    viewModel.setSearchQuery(null)
                    binding.btnAlbumSearchClear.visibility = View.GONE
                } else {
                    viewModel.setSearchQuery(text)
                    binding.btnAlbumSearchClear.visibility = View.VISIBLE
                }
            }
        })
        binding.etAlbumSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(binding.etAlbumSearch.windowToken, 0)
                binding.etAlbumSearch.clearFocus()
                true
            } else false
        }
    }

    private fun enterSearchMode() {
        if (isSearchMode) return
        isSearchMode = true
        searchBackCallback.isEnabled = true
        binding.normalHeader.visibility = View.GONE
        binding.albumsSearchToolbar.visibility = View.VISIBLE
        (activity as? MainActivity)?.setBottomSearchVisible(false)
        scheduleHeaderUpdate()
        binding.etAlbumSearch.requestFocus()
        binding.etAlbumSearch.post {
            val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(binding.etAlbumSearch, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun exitSearchMode() {
        if (!isSearchMode) return
        isSearchMode = false
        searchBackCallback.isEnabled = false
        viewModel.setSearchQuery(null)
        binding.etAlbumSearch.setText("")
        binding.btnAlbumSearchClear.visibility = View.GONE
        binding.albumsSearchToolbar.visibility = View.GONE
        binding.normalHeader.visibility = View.VISIBLE
        (activity as? MainActivity)?.setBottomSearchVisible(true)
        scheduleHeaderUpdate()
        val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etAlbumSearch.windowToken, 0)
        binding.etAlbumSearch.clearFocus()
    }

    private fun checkPermissions() {
        // minSdk 35：仅需 READ_MEDIA_*（Android 13+ 模型，不请求 VISUAL_USER_SELECTED，
        // 避免"仅部分照片"授权降级，详见 PhotosFragment.checkPermissions 注释）
        val permissions = arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        val allGranted = permissions.all {
            android.content.pm.PackageManager.PERMISSION_GRANTED ==
                androidx.core.content.ContextCompat.checkSelfPermission(requireContext(), it)
        }
        if (allGranted) {
            viewModel.loadAlbums()
        } else {
            permissionLauncher.launch(permissions)
        }
    }

    private fun setupRecyclerView() {
        val requestManager = Glide.with(this).also { coverRequestManager = it }
        adapter = AlbumPageAdapter(
            // Fragment 作用域 RequestManager：随页面销毁自动取消在途封面请求，避免 Activity 级
            // 请求持有 itemView（点击回调又持有本 Fragment）导致 AlbumsFragment 泄漏
            requestManager = requestManager,
            onAlbumClick = { album ->
                val action = AlbumsFragmentDirections.actionAlbumsFragmentToAlbumDetailFragment(album.id, album.name)
                findNavController().navigate(action)
            },
            onMemoryClick = { memory ->
                val (startMs, endMs) = memoryRange(memory)
                val action = AlbumsFragmentDirections.actionAlbumsFragmentToPhotoDetailFragment(
                    photoId = memory.anchorPhotoId,
                    initialPhoto = null,
                    filterCameraMake = null,
                    filterCameraModel = null,
                    filterLensModel = null,
                    memoryStartMs = startMs,
                    memoryEndMs = endMs
                )
                findNavController().navigate(action)
            },
            onSortClick = { mode -> viewModel.setSortMode(mode) },
            onExcludedClick = {
                findNavController().navigate(AlbumsFragmentDirections.actionAlbumsFragmentToExcludedAlbumsFragment())
            }
        )
        val layoutManager = GridLayoutManager(requireContext(), computeSpanCount())
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val item = adapter.currentList.getOrNull(position)
                return if (item is AlbumPageItem.AlbumCard) 1 else layoutManager.spanCount
            }
        }
        binding.rvAlbums.layoutManager = layoutManager
        binding.rvAlbums.adapter = adapter
        // 悬浮玻璃导航条会盖住列表底部，按导航条 + 手势条实时预留内边距
        binding.rvAlbums.applyFloatingNavBottomInset()
    }

    /** 回忆卡片对应的本地时区时间范围：那年今日 = 当天 0 点到次日 0 点，月度回忆 = 整月 */
    private fun memoryRange(memory: Memory): Pair<Long, Long> {
        val zone = ZoneId.systemDefault()
        return when (memory.kind) {
            Memory.Kind.ON_THIS_DAY -> {
                val date = LocalDate.of(memory.year, memory.month, memory.day)
                date.atStartOfDay(zone).toInstant().toEpochMilli() to
                    date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            }
            Memory.Kind.MONTH -> {
                val month = YearMonth.of(memory.year, memory.month)
                month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli() to
                    month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            }
        }
    }

    /** 竖屏手机 2 列；横屏/平板按可用宽度增到 3~4 列 */
    private fun computeSpanCount(): Int {
        val widthDp = resources.configuration.screenWidthDp
        return ((widthDp - 20) / 172).coerceIn(2, 4)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (_binding == null) return
        val layoutManager = binding.rvAlbums.layoutManager as? GridLayoutManager ?: return
        val newSpan = computeSpanCount()
        if (layoutManager.spanCount != newSpan) {
            layoutManager.spanCount = newSpan
            adapter.notifyDataSetChanged()
        }
    }

    private fun observeData() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    render(state)
                }
            }
        }
    }

    private fun render(state: AlbumsUiState) {
        val numberFormat = NumberFormat.getIntegerInstance()
        val searching = !state.searchQuery.isNullOrEmpty()
        binding.tvSubtitle.text = if (state.isLoading && state.albums.isEmpty() && state.memories.isEmpty()) {
            getString(R.string.albums_loading)
        } else {
            getString(R.string.albums_subtitle, state.albums.size, numberFormat.format(state.totalPhotoCount))
        }
        binding.tvAlbumSearchSubtitle.text = if (searching) {
            getString(R.string.albums_search_result, state.searchQuery, state.albums.size)
        } else ""

        val items = buildList {
            if (!searching && state.memories.isNotEmpty()) {
                add(AlbumPageItem.MemorySection(state.memories))
            }
            if (state.albums.isNotEmpty()) {
                add(AlbumPageItem.SectionHeader(state.sortMode))
                state.albums.forEach { album -> add(AlbumPageItem.AlbumCard(album)) }
            }
            if (!searching && state.excludedCount > 0) {
                add(AlbumPageItem.ExcludedEntry(state.excludedCount))
            }
            if (!state.isLoading && state.albums.isEmpty() && (searching || state.excludedCount == 0)) {
                add(AlbumPageItem.Empty)
            }
        }
        adapter.submitList(items)
    }

    override fun onDestroyView() {
        // 返回栈场景 Fragment 不会销毁，但 view 已销毁：主动清理在途封面请求，
        // 避免请求 target 持有旧 itemView 触发 Fragment#onDestroyView 泄漏
        _binding?.let { b -> clearCoverRequests(b.root) }
        coverRequestManager = null
        if (isSearchMode) {
            isSearchMode = false
            viewModel.setSearchQuery(null)
        }
        searchBackCallback.isEnabled = false
        (activity as? MainActivity)?.unbindBottomSearch(this)
        binding.rvAlbums.adapter = null
        binding.rvAlbums.layoutManager = null
        _binding = null
        super.onDestroyView()
    }

    private fun clearCoverRequests(view: View) {
        val manager = coverRequestManager ?: return
        if (view is ImageView) {
            manager.clear(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                clearCoverRequests(view.getChildAt(i))
            }
        }
    }
}
