package com.gxstar.stargallery.ui.detail

import android.content.res.Configuration
import android.app.Activity
import android.content.Intent
import android.content.IntentSender
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts

import android.app.WallpaperManager
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.setFragmentResultListener
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.gxstar.stargallery.R
import com.gxstar.stargallery.data.repository.MediaRepository
import com.gxstar.stargallery.util.HdrDisplayManager
import com.gxstar.stargallery.databinding.FragmentPhotoDetailBinding
import com.gxstar.stargallery.ui.common.DeleteOptionsBottomSheet
import com.gxstar.stargallery.ui.common.ExitAnimationFlashGuard
import com.gxstar.stargallery.ui.common.GlassStyler
import com.gxstar.stargallery.ui.detail.display.DetailColorModeController
import com.gxstar.stargallery.ui.photos.PhotosFragment
import com.yalantis.ucrop.UCrop
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class PhotoDetailFragment : Fragment() {

    private var _binding: FragmentPhotoDetailBinding? = null
    private val binding get() = _binding!!

    private val viewModel: PhotoDetailViewModel by viewModels()
    private lateinit var pagerAdapter: PhotoPagerAdapter
    private lateinit var filmstripAdapter: DetailFilmstripAdapter
    private lateinit var dockFilmstripAdapter: DetailFilmstripAdapter
    private var hasFilmstripItems = false
    private lateinit var colorModeController: DetailColorModeController
    private var lastObservedHdrEnabled: Boolean? = null

    @Inject
    lateinit var mediaRepository: MediaRepository

    @Inject
    lateinit var hdrDisplayManager: HdrDisplayManager

    private var startY = 0f
    private var isDragging = false
    private var imageWasZoomedOnDown = false

    // 是否处于全屏模式
    private var isFullscreen = false

    // 当前页面是否可以左右滑动切换
    private var canSwipeToSwitch = true

    // 是否已设置过初始位置（用于避免删除后重置位置）
    private var hasInitialPositionBeenSet = false

    // 待操作的照片 ID，用于删除/回收站操作后将 ID 传回 PhotosFragment
    private var pendingActionPhotoId: Long? = null

    private val deleteRequestLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Toast.makeText(requireContext(), R.string.deleted, Toast.LENGTH_SHORT).show()
            setFragmentResult(PhotosFragment.REQUEST_KEY_PHOTO_DELETED, Bundle().apply {
                putLongArray("photo_ids", pendingActionPhotoId?.let { longArrayOf(it) })
                putBoolean("is_remove", true)
            })
            handlePhotoDeleted()
        }
    }

    private val trashRequestLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Toast.makeText(requireContext(), R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
            setFragmentResult(PhotosFragment.REQUEST_KEY_PHOTO_DELETED, Bundle().apply {
                putLongArray("photo_ids", pendingActionPhotoId?.let { longArrayOf(it) })
                putBoolean("is_remove", true)
            })
            handlePhotoDeleted()
        }
    }

    private val favoriteRequestLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.onFavoriteConfirmed()
        }
    }

    private var cropTempFile: java.io.File? = null

    private val cropLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val tempFile = cropTempFile
        cropTempFile = null
        if (result.resultCode == Activity.RESULT_OK && tempFile?.exists() == true) {
            showCropConfirmDialog(tempFile)
        } else {
            tempFile?.delete()
        }
    }

    private fun handlePhotoDeleted() {
        val currentPosition = binding.viewPager.currentItem
        pagerAdapter.removePhotoAt(currentPosition)
        val hasMorePhotos = viewModel.removeCurrentPhoto(currentPosition)
        if (!hasMorePhotos) {
            findNavController().navigateUp()
        } else {
            syncActivePageForColorMode()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentPhotoDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ExitAnimationFlashGuard.attach(view)
        setupBackPressedCallback()
        // 窗口色彩模式状态机：必须先于 ViewPager/Adapter 初始化，解码回调统一汇总到这里
        colorModeController = DetailColorModeController(
            activityProvider = { activity },
            hdrManager = hdrDisplayManager
        )
        lastObservedHdrEnabled = hdrDisplayManager.isHdrDisplayEnabled
        setupGlassOverlays()
        setupWindowInsets()
        setupViewPager()
        setupFilmstrip()
        setupViews()
        updateBottomVisibility()
        setupSwipeToDismiss()
        applyDetailOverlayWidth()
        observeData()

        setFragmentResultListener("photo_edited") { _, _ ->
            viewModel.refreshCurrentPhoto()
        }

        // 初始状态下应用状态栏图标颜色
        updateSystemBarIcons(!isFullscreen)
    }

    private fun setupBackPressedCallback() {
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    findNavController().navigateUp()
                }
            }
        )
    }

    /**
     * 顶/底悬浮玻璃块的采样配置。
     *
     * `enableDynamicBackground` 没有 XML 属性，只能代码开启；详情页背景是翻页大图，
     * 不开的话玻璃只在首帧采样一次，翻页后仍停在上一张画面上。
     *
     * 现在顶部三块独立玻璃（返回圆钮 / 日期胶囊 / 更多圆钮）、竖屏底部三块
     * （分享圆钮 / 三键胶囊 / 删除圆钮）以及横屏专属的单行 Dock，都要逐块开启动态采样；
     * 任何一块都不能漏，否则拖动时会看到其中一块「卡住」。Dock 竖屏 GONE，不会参与绘制。
     */
    private fun setupGlassOverlays() {
        val density = resources.displayMetrics.density
        listOf(
            binding.glassBack, binding.glassDateCapsule, binding.glassMore,
            binding.glassShare, binding.glassActions, binding.glassDelete, binding.bottomDock
        ).forEach { glass ->
            glass.enableDynamicBackground = true
            // 关键：库默认捕获「直接父容器」——玻璃块挂在透明的 topOverlay/bottomBar 里，
            // 不指定采样源的话拍到的是空面板，玻璃永远是一块死灰。
            // 指到 rootContainer（ViewPager 所在的根容器）才能真正透出照片
            glass.backdropSource = binding.rootContainer
            // adaptiveTint 负责浅底变白变实/深底提亮（对齐 iOS 自适应材质）；
            // enableShadow 实测按 View 矩形边界画灰块，圆形按钮外圈会露出方形边角，必须关
            glass.enableShadow = false
            // 2026-12 A/B：按 QWEA0 官方 demo 配方对齐（控制中心 80f / 小胶囊 14dp+7dp+3dp）
            glass.enableEdgeHighlight = true
            glass.edgeHighlightOpacity = 80f
            glass.enableSensorHighlight = true
            glass.dispersionStrength = 0.10f
            glass.saturation = 150f
            glass.bevelWidth = 14f * density
            glass.refractionHeight = 7f * density
            glass.edgeSoftness = 3f * density

            // 方案 A：库的 enableShadow 是矩形灰块不可用，改用系统 elevation 按圆角 outline
            // 投柔和阴影——白底上玻璃显形靠的就是它 + sheen 的下缘暗线
            glass.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height,
                        minOf(view.width, view.height) / 2f
                    )
                }
            }
            glass.elevation = 6f * density
            // 手写配方未走 GlassStyler.apply，这里显式注册，窗口色彩模式切换后统一重建 lensRenderer
            GlassStyler.register(glass)
        }
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

            // 玻璃层接管系统栏避让：状态栏/手势条高度一律做成**容器**的 padding，
            // 玻璃块自身保持 46dp 原尺寸——若把 inset 塞进玻璃内部 padding，
            // 胶囊圆角会和变高的外框失配（历来踩过的坑）。
            binding.topOverlay.setPadding(0, systemBars.top, 0, 0)

            val baseMargin = (12 * resources.displayMetrics.density).toInt()
            binding.bottomOverlay.setPadding(0, 0, 0, baseMargin + systemBars.bottom)

            windowInsets
        }

        // root 宽度变化（首次布局 / 旋转 / 分屏）后重新分发 insets，才能按新屏宽重算底栏间距
        binding.root.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left
            if (width > 0 && width != oldRight - oldLeft) {
                binding.bottomOverlay.requestApplyInsets()
            }
        }
    }

    /**
     * 胶片条：横向 RecyclerView，点击直接跳到对应页；滚动位置由 [centerFilmstripOn] 维护。
     *
     * 竖屏用原 filmstrip（44dp），横屏用 Dock 内的 dockFilmstrip（32dp）；
     * 两个 Adapter 各自持有同一份 Photo 列表，由同一套 submitList / 选中态 / 居中逻辑驱动。
     */
    private fun setupFilmstrip() {
        filmstripAdapter = DetailFilmstripAdapter().apply {
            onItemClick = { position -> binding.viewPager.setCurrentItem(position, true) }
        }
        binding.filmstrip.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.filmstrip.adapter = filmstripAdapter
        // 快速翻页时禁止条目动画，否则胶片条会「追着跑」
        binding.filmstrip.itemAnimator = null

        dockFilmstripAdapter = DetailFilmstripAdapter(DetailFilmstripAdapter.DOCK_ITEM_HEIGHT_DP).apply {
            onItemClick = { position -> binding.viewPager.setCurrentItem(position, true) }
        }
        binding.dockFilmstrip.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.dockFilmstrip.adapter = dockFilmstripAdapter
        binding.dockFilmstrip.itemAnimator = null

        // Dock 胶片带两端 18dp 渐隐：按条目到可视边界的距离调 alpha，不改缩略图本身绘制
        binding.dockFilmstrip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                applyDockEdgeFade()
            }
        })
        binding.dockFilmstrip.addOnChildAttachStateChangeListener(
            object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(view: View) {
                    binding.dockFilmstrip.post { applyDockEdgeFade() }
                }

                override fun onChildViewDetachedFromWindow(view: View) = Unit
            }
        )

        // 旋转切换可见性后 RecyclerView 宽度从 0 变正，补一次选中居中（横竖屏都需要）
        val syncOnWidthChange = View.OnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left
            if (width > 0 && width != oldRight - oldLeft) {
                v.post {
                    if (_binding != null) syncFilmstripToPager()
                }
            }
        }
        binding.filmstrip.addOnLayoutChangeListener(syncOnWidthChange)
        binding.dockFilmstrip.addOnLayoutChangeListener(syncOnWidthChange)
    }

    /**
     * 按当前方向切换底部栏：
     * - 竖屏：原 filmstrip + bottomBar（与改动前完全一致），Dock 始终 GONE
     * - 横屏：隐藏 filmstrip + bottomBar，只显示单行玻璃 Dock
     * 两张图以下不显示胶片带，Dock 自动收窄为仅 5 个操作键。
     */
    private fun updateBottomVisibility() {
        if (_binding == null) return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        binding.filmstrip.visibility = if (!landscape && hasFilmstripItems) View.VISIBLE else View.GONE
        binding.bottomBar.visibility = if (landscape) View.GONE else View.VISIBLE
        binding.bottomDock.visibility = if (landscape) View.VISIBLE else View.GONE
        binding.dockFilmstrip.visibility = if (landscape && hasFilmstripItems) View.VISIBLE else View.GONE
        binding.dockDivider.visibility = if (landscape && hasFilmstripItems) View.VISIBLE else View.GONE

        binding.bottomOverlay.post { syncFilmstripToPager() }
    }

    /**
     * Dock 胶片带两端渐隐：距左右边界 18dp 内线性降到 0，其他条目保持不透明。
     *
     * 已滚到最左 / 最右时，该侧不再渐隐——否则贴边显示的第一张（或最后一张）
     * 因为 leftGap/rightGap 为 0 会被整张 alpha=0 隐藏，连选中环也一起消失。
     */
    private fun applyDockEdgeFade() {
        if (_binding == null) return
        val recycler = binding.dockFilmstrip
        if (recycler.width == 0 || recycler.childCount == 0) return
        val fadePx = DOCK_EDGE_FADE_DP * resources.displayMetrics.density
        val fadeLeft = recycler.canScrollHorizontally(-1)
        val fadeRight = recycler.canScrollHorizontally(1)
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i)
            val leftGap = (child.left - recycler.paddingLeft).toFloat()
            val rightGap = (recycler.width - recycler.paddingRight - child.right).toFloat()
            val leftAlpha = if (fadeLeft) (leftGap / fadePx).coerceIn(0f, 1f) else 1f
            val rightAlpha = if (fadeRight) (rightGap / fadePx).coerceIn(0f, 1f) else 1f
            child.alpha = minOf(leftAlpha, rightAlpha)
        }
    }

    /**
     * 底栏尺寸变化后重新分发 insets，刷新贴底间距。
     */
    private fun applyDetailOverlayWidth() {
        binding.bottomOverlay.requestApplyInsets()
    }

    private fun setupViewPager() {
        pagerAdapter = PhotoPagerAdapter(
            lifecycleOwner = this,
            modeController = colorModeController,
            onEdgeSwipe = { canSwipeToSwitch = true },
            viewPagerSwipeController = { canSwipe -> canSwipeToSwitch = canSwipe },
            onSingleTap = { toggleFullscreen() }
        )

        binding.viewPager.adapter = pagerAdapter
        // 预加载左右各 1 页，大图场景下减少并行解码的内存和 CPU 竞争
        binding.viewPager.offscreenPageLimit = 1

        var lastPosition = -1

        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (lastPosition >= 0 && lastPosition != position) {
                    pagerAdapter.getViewHolder(lastPosition)?.resetZoom()
                    ExoPlayerManager.pause()
                }
                lastPosition = position
                pagerAdapter.activePosition = position
                viewModel.setPosition(position)
                canSwipeToSwitch = true
                // 胶片条跟着翻页：换描边 + 把当前项滚到屏幕中央
                syncFilmstripToPager()
            }
        })
    }

    private fun setupViews() {
        binding.btnBack.setOnClickListener {
            findNavController().navigateUp()
        }

        binding.btnFavorite.setOnClickListener { toggleFavorite() }
        binding.btnDockFavorite.setOnClickListener { toggleFavorite() }

        binding.btnDelete.setOnClickListener { showDeleteOptionsDialog() }
        binding.btnDockDelete.setOnClickListener { showDeleteOptionsDialog() }

        binding.btnSend.setOnClickListener { shareMedia() }
        binding.btnDockShare.setOnClickListener { shareMedia() }

        binding.btnInfo.setOnClickListener { showPhotoInfo() }
        binding.btnDockInfo.setOnClickListener { showPhotoInfo() }

        binding.btnEdit.setOnClickListener { startEditCurrentPhoto() }
        binding.btnDockEdit.setOnClickListener { startEditCurrentPhoto() }

        binding.btnMore.setOnClickListener {
            showPopupMenu(it)
        }
    }

    private fun toggleFavorite() {
        val intentSender = viewModel.prepareToggleFavorite()
        if (intentSender != null) {
            try {
                favoriteRequestLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            } catch (e: Exception) {
                Toast.makeText(requireContext(), R.string.add_to_favorite_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showPhotoInfo() {
        viewModel.currentPhoto.value?.let { photo ->
            PhotoInfoBottomSheet.newInstance(photo).show(childFragmentManager, PhotoInfoBottomSheet.TAG)
        }
    }

    private fun startEditCurrentPhoto() {
        val photo = viewModel.currentPhoto.value ?: return
        if (photo.isRaw) {
            Toast.makeText(requireContext(), R.string.edit_raw_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        if (photo.isVideo) {
            Toast.makeText(requireContext(), R.string.edit_video_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        startCrop(photo)
    }

    private fun startCrop(photo: com.gxstar.stargallery.data.model.Photo) {
        val tempFile = java.io.File(requireContext().cacheDir, "crop_${System.currentTimeMillis()}.jpg")
        cropTempFile = tempFile
        val options = UCrop.Options().apply {
            setCompressionFormat(Bitmap.CompressFormat.JPEG)
            setCompressionQuality(95)
            setToolbarColor(Color.WHITE)
            setToolbarWidgetColor(Color.BLACK)
            setHideBottomControls(false)
            setFreeStyleCropEnabled(true)
        }
        UCrop.of(photo.uri, android.net.Uri.fromFile(tempFile))
            .withOptions(options)
            .start(requireContext(), cropLauncher)
    }

    private fun showCropConfirmDialog(tempFile: java.io.File) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.edit)
            .setMessage(R.string.save_crop_confirm)
            .setPositiveButton(R.string.save) { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val photo = viewModel.currentPhoto.value
                    if (photo == null) {
                        tempFile.delete()
                        return@launch
                    }
                    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(tempFile.absolutePath, opts)
                    mediaRepository.copyAllExif(
                        photo.uri,
                        android.net.Uri.fromFile(tempFile),
                        opts.outWidth,
                        opts.outHeight
                    )
                    var destUri: android.net.Uri? = null
                    var saved = false
                    try {
                        destUri = mediaRepository.createImageCopyPlaceholder(photo)
                        if (destUri != null) {
                            requireContext().contentResolver.openOutputStream(destUri)?.use { output ->
                                tempFile.inputStream().use { input -> input.copyTo(output) }
                            } ?: throw java.io.IOException("openOutputStream returned null")
                            // finalize 失败会留下 IS_PENDING=1 的幽灵图：本 App 能查到，系统相册看不到
                            saved = mediaRepository.finalizeImageCopy(destUri)
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("PhotoDetailFragment", "Save cropped image failed", e)
                    } finally {
                        if (!saved && destUri != null) {
                            mediaRepository.deletePlaceholder(destUri)
                        }
                        tempFile.delete()
                    }
                    withContext(Dispatchers.Main) {
                        if (saved) {
                            Toast.makeText(requireContext(), R.string.saved, Toast.LENGTH_SHORT).show()
                            viewModel.refreshCurrentPhoto()
                        } else {
                            Toast.makeText(requireContext(), R.string.save_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                tempFile.delete()
            }
            .show()
    }

    private fun showPopupMenu(view: View) {
        val popupMenu = android.widget.PopupMenu(requireContext(), view)
        popupMenu.menuInflater.inflate(R.menu.menu_photo_detail, popupMenu.menu)
        popupMenu.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_set_wallpaper -> {
                    setWallpaper()
                    true
                }
                R.id.action_hide -> {
                    confirmHidePhoto()
                    true
                }
                else -> false
            }
        }
        popupMenu.show()
    }

    private fun confirmHidePhoto() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.hide)
            .setMessage(getString(R.string.hide_selected_confirm, 1))
            .setPositiveButton(R.string.hide) { _, _ ->
                viewModel.hideCurrentPhoto()
                Toast.makeText(requireContext(), R.string.hidden_success, Toast.LENGTH_SHORT).show()
                findNavController().navigateUp()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun setWallpaper() {
        val photo = viewModel.currentPhoto.value ?: return
        try {
            val intent = WallpaperManager.getInstance(requireContext())
                .getCropAndSetWallpaperIntent(photo.uri)
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(requireContext(), R.string.set_wallpaper_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showDeleteOptionsDialog() {
        DeleteOptionsBottomSheet.newInstance(
            onMoveToTrash = { moveToTrash() },
            onDeletePermanently = { deletePermanently() }
        ).show(childFragmentManager, DeleteOptionsBottomSheet.TAG)
    }
    
    private fun moveToTrash() {
        viewModel.currentPhoto.value?.let { photo ->
            mediaRepository.trashPhoto(photo)?.let { intentSender ->
                try {
                    pendingActionPhotoId = photo.id
                    trashRequestLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                } catch (e: Exception) {
                    Toast.makeText(requireContext(), R.string.move_to_trash_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    
    private fun deletePermanently() {
        viewModel.deletePhoto { intentSender ->
            if (intentSender != null) {
                try {
                    pendingActionPhotoId = viewModel.currentPhoto.value?.id
                    deleteRequestLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                } catch (e: Exception) {
                    Toast.makeText(requireContext(), R.string.delete_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    
    /**
     * 切换全屏模式
     * 采用平滑的 Alpha 动画切换工具栏可见性
     */
    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        
        val controller = WindowCompat.getInsetsController(requireActivity().window, requireActivity().window.decorView)
        
        if (isFullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            binding.rootContainer.setBackgroundColor(Color.BLACK)
            fadeView(binding.topOverlay, false)
            fadeView(binding.bottomOverlay, false)
            updateSystemBarIcons(!isFullscreen)
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())

            val typedValue = TypedValue()
            requireActivity().theme.resolveAttribute(
                com.google.android.material.R.attr.colorSurface, typedValue, true
            )
            binding.rootContainer.setBackgroundColor(typedValue.data)
            fadeView(binding.topOverlay, true)
            fadeView(binding.bottomOverlay, true)

            // 全屏期间底部栏是 GONE（宽度 0），居中滚动会被跳过；退出全屏后补一次对齐
            binding.bottomOverlay.post { syncFilmstripToPager() }

            val isLightTheme = resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK !=
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            updateSystemBarIcons(isLightTheme)
        }
    }

    private fun fadeView(view: View, show: Boolean) {
        view.animate()
            .alpha(if (show) 1f else 0f)
            .setDuration(200)
            .withStartAction { if (show) view.visibility = View.VISIBLE }
            .withEndAction { if (!show) view.visibility = View.GONE }
            .start()
    }

    private fun updateSystemBarIcons(lightBars: Boolean) {
        val window = requireActivity().window
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
    }
    
    private fun setupSwipeToDismiss() {
        binding.viewPager.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = event.rawY
                    isDragging = false
                    val pos = binding.viewPager.currentItem
                    imageWasZoomedOnDown = pagerAdapter.getViewHolder(pos)?.isImageZoomed() == true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (imageWasZoomedOnDown) return@setOnTouchListener false
                    val deltaY = event.rawY - startY
                    if (kotlin.math.abs(deltaY) > 50) isDragging = true
                    if (isDragging) {
                        val alpha = 1f - kotlin.math.abs(deltaY) / 500f
                        binding.viewPager.alpha = alpha.coerceIn(0.3f, 1f)
                        binding.viewPager.translationY = deltaY * 0.5f
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!imageWasZoomedOnDown && isDragging) {
                        val deltaY = event.rawY - startY
                        if (kotlin.math.abs(deltaY) > 200) {
                            findNavController().navigateUp()
                        } else {
                            binding.viewPager.animate()
                                .translationY(0f)
                                .alpha(1f)
                                .setDuration(200)
                                .start()
                        }
                    }
                    isDragging = false
                    imageWasZoomedOnDown = false
                }
            }
            false
        }
    }
    
    private fun observeData() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.photos.collect { photos ->
                    if (photos.isNotEmpty()) {
                        val previousCount = pagerAdapter.getPhotoCount()
                        if (!hasInitialPositionBeenSet) {
                            val initialPosition = viewModel.getInitialPosition()
                            pagerAdapter.submitList(photos) {
                                if (binding.viewPager.currentItem != initialPosition) {
                                    binding.viewPager.setCurrentItem(initialPosition, false)
                                }
                                hasInitialPositionBeenSet = true
                                syncActivePageForColorMode()
                            }
                        } else if (previousCount == 1 && photos.size > 1) {
                            pagerAdapter.submitList(photos) {
                                binding.viewPager.setCurrentItem(binding.viewPager.currentItem, false)
                                syncActivePageForColorMode()
                            }
                        } else {
                            pagerAdapter.submitList(photos) {
                                syncActivePageForColorMode()
                            }
                        }
                    }
                }
            }
        }

        // HDR 开关实时生效：值真正变化时清空旧策略结果、立即退出 HDR（若开启中），
        // 并按新策略重载当前已创建的页面（当前页 + 预加载邻页）
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                hdrDisplayManager.enabled.collect { enabled ->
                    val previous = lastObservedHdrEnabled
                    lastObservedHdrEnabled = enabled
                    if (previous != null && previous != enabled) {
                        colorModeController.onPolicyChanged()
                        pagerAdapter.reloadAllLoadedPages()
                    }
                }
            }
        }

        // 胶片条数据源与 pager 独立订阅：列表变化（删除/收藏/筛选）后可独立刷新，
        // 不掺进上面 pager 的三段式初始位置逻辑。
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.photos.collect { photos ->
                    val list = photos.toList()
                    // 只有一张（如单张「那年今日」）时不显示胶片带，避免暗示还能左右滑；
                    // 竖屏隐藏 filmstrip，横屏则把 Dock 收窄成纯操作条。
                    hasFilmstripItems = list.size > 1
                    updateBottomVisibility()
                    filmstripAdapter.submitList(list)
                    dockFilmstripAdapter.submitList(list) {
                        syncFilmstripToPager()
                        applyDockEdgeFade()
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.currentPhoto.collect { photo ->
                    photo?.let { updateFavoriteIcon(it.isFavorite) }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.dateText.collect { date -> binding.tvDate.text = date }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.infoText.collect { info -> binding.tvInfo.text = info }
            }
        }
    }
    
    /**
     * 让胶片条与 ViewPager 对齐：换当前项描边 + 把该项滚到可视区中央。
     * 只在 pager 位置是胶片条有效索引时生效（列表加载中可能短暂错位）。
     */
    private fun syncFilmstripToPager() {
        if (!::filmstripAdapter.isInitialized || !::dockFilmstripAdapter.isInitialized) return
        val position = binding.viewPager.currentItem
        // 两个 Adapter 同源：用任一列表取出当前照片 id，同时刷新竖屏条与横屏 Dock 的选中环
        val selectedPhoto = filmstripAdapter.currentList.getOrNull(position)
            ?: dockFilmstripAdapter.currentList.getOrNull(position)
        selectedPhoto?.let {
            filmstripAdapter.setSelected(it.id)
            dockFilmstripAdapter.setSelected(it.id)
        }
        // 列表刚 submit / 旋转后还没量宽度时跳过；宽度变化监听会再补一次；
        // 位置在 post 里重新取，避免快速连翻时按旧下标滚回去
        binding.filmstrip.post {
            if (_binding == null) return@post
            centerFilmstripOn(
                binding.filmstrip, filmstripAdapter,
                DetailFilmstripAdapter.ITEM_HEIGHT_DP, binding.viewPager.currentItem
            )
        }
        val dockRecycler = binding.dockFilmstrip
        dockRecycler.post {
            if (_binding == null) return@post
            centerFilmstripOn(
                dockRecycler, dockFilmstripAdapter,
                DetailFilmstripAdapter.DOCK_ITEM_HEIGHT_DP, binding.viewPager.currentItem
            )
            // 滚动请求要等下一帧布局才生效，布局后再算一次两端渐隐（含边界侧是否可滚）
            dockRecycler.post { applyDockEdgeFade() }
        }
    }

    private fun centerFilmstripOn(
        recycler: RecyclerView,
        adapter: DetailFilmstripAdapter,
        itemHeightDp: Float,
        position: Int
    ) {
        if (recycler.width == 0) return
        val layoutManager = recycler.layoutManager as? LinearLayoutManager ?: return
        val photo = adapter.currentList.getOrNull(position) ?: return

        val heightPx = (itemHeightDp * resources.displayMetrics.density).toInt()
        val itemWidth = layoutManager.findViewByPosition(position)?.width
            ?: DetailFilmstripAdapter.widthFor(photo, heightPx)

        // scrollToPositionWithOffset 的 offset 是相对「padding start」的距离，
        // 所以居中偏移要再减掉 paddingStart，否则整体会偏一个 18dp（竖屏）
        val offset = (recycler.width - itemWidth) / 2 - recycler.paddingStart
        layoutManager.scrollToPositionWithOffset(position, offset)
    }

    private fun shareMedia() {
        val photo = viewModel.currentPhoto.value ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = photo.mimeType
            putExtra(Intent.EXTRA_STREAM, photo.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.send)))
    }

    private fun updateFavoriteIcon(isFavorite: Boolean) {
        val iconRes = if (isFavorite) R.drawable.ic_favorite_filled else R.drawable.ic_favorite
        // 底栏图标在 XML 里统一 tint 成前景色，会覆盖 ic_favorite_filled 自带的红色，
        // 所以收藏态在这一处单独把色调回红心
        // 详情页统一深色底：未收藏状态用白色图标（原 nav_item_active 在浅色主题是黑色，黑底上看不见）
        val tint = ContextCompat.getColor(
            requireContext(),
            if (isFavorite) R.color.heart_red else R.color.nav_item_active
        )
        // 竖屏底栏与横屏 Dock 的收藏键保持同一状态
        listOf(binding.ivFavorite, binding.ivDockFavorite).forEach { icon ->
            icon.setImageResource(iconRes)
            icon.imageTintList = ColorStateList.valueOf(tint)
        }
    }
    
    /** 把 ViewPager 当前页同步给 Adapter 与色彩模式控制器（初次提交、删除、恢复时兜底） */
    private fun syncActivePageForColorMode() {
        if (!::pagerAdapter.isInitialized || !::colorModeController.isInitialized || _binding == null) return
        val position = binding.viewPager.currentItem
        pagerAdapter.activePosition = position
        colorModeController.setActivePage(pagerAdapter.getPhoto(position)?.id)
    }

    override fun onResume() {
        super.onResume()
        // 恢复当前页的窗口色彩模式：控制器会按已缓存的解析结果重新应用（经开关策略过滤）
        syncActivePageForColorMode()
        colorModeController.onResumed()
        if (isFullscreen) {
            val controller = WindowCompat.getInsetsController(requireActivity().window, requireActivity().window.decorView)
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        updateSystemBarIcons(!isFullscreen)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 屏幕旋转时重置缩放状态
        pagerAdapter.getCurrentViewHolder()?.resetZoom()
        // 旋转后按新屏宽重算 overlay 工具栏限宽
        applyDetailOverlayWidth()
        // 横竖屏切换底部栏：竖屏 filmstrip + bottomBar / 横屏单行玻璃 Dock
        updateBottomVisibility()
        binding.bottomOverlay.post {
            syncFilmstripToPager()
            applyDockEdgeFade()
        }
    }

    override fun onPause() {
        super.onPause()
        // 只暂停色彩模式状态机：窗口色彩模式的复位推迟到 onDestroyView（退出转场结束后），
        // 避免在详情页仍可见时切换色彩模式造成整屏/工具栏闪一帧白
        if (::colorModeController.isInitialized) {
            colorModeController.onPaused()
        }
    }

    override fun onDestroyView() {
        // 退出时确保恢复系统栏显示
        val controller = WindowCompat.getInsetsController(requireActivity().window, requireActivity().window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())

        pagerAdapter.clear()
        // 退出转场结束后详情页已不可见，此时才复位窗口色彩模式并重建玻璃渲染器：
        // 既不会在详情页上闪白，也不会让列表玻璃在 HDR/WIDE 窗口下渲染成白色
        if (::colorModeController.isInitialized) {
            colorModeController.release()
        }
        ExoPlayerManager.release()
        _binding = null
        super.onDestroyView()
    }

    private companion object {
        /** 横屏 Dock 胶片带两端渐隐宽度（dp） */
        const val DOCK_EDGE_FADE_DP = 18f
    }
}
