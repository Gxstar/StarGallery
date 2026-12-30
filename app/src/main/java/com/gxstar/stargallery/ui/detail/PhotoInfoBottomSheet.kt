package com.gxstar.stargallery.ui.detail

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.core.view.doOnLayout
import androidx.core.net.toUri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.scale
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.gxstar.stargallery.R
import com.gxstar.stargallery.data.local.db.PhotoDao
import com.gxstar.stargallery.data.local.scanner.MediaScanner
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.databinding.LayoutPhotoInfoBottomSheetBinding
import com.gxstar.stargallery.ui.common.FastBlur
import com.gxstar.stargallery.ui.common.FrostedBackdropDrawable
import com.gxstar.stargallery.ui.common.constrainBottomSheetWidth
import com.gxstar.stargallery.ui.util.CoordinateUtils
import com.gxstar.stargallery.ui.util.ShutterSpeedFormatter
import com.gxstar.stargallery.util.FocalDisplayManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.location.Geocoder
import java.io.IOException
import java.util.Locale
import javax.inject.Inject
import androidx.lifecycle.lifecycleScope
import kotlin.math.roundToInt

/**
 * 图片信息详情弹窗
 * 数据来源：Room 数据库（由全量扫描 + EXIF 批量提取预先填充）
 */
@AndroidEntryPoint
class PhotoInfoBottomSheet : BottomSheetDialogFragment() {

    @Inject lateinit var photoDao: PhotoDao
    @Inject lateinit var mediaScanner: MediaScanner
    @Inject lateinit var focalDisplayManager: FocalDisplayManager

    private var _binding: LayoutPhotoInfoBottomSheetBinding? = null
    private val binding get() = _binding!!

    private var photo: Photo? = null
    private var sheetCallback: BottomSheetBehavior.BottomSheetCallback? = null
    private var sheetPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null

    /** 是否由详情页「上滑手势」以跟手交互方式打开（区别于点信息按钮的常规弹出） */
    private var interactiveEntry = false

    /** 跟手拖拽进度 0..1：0 = 完全藏在屏幕下方，1 = 完全展开 */
    private var dragProgress = 1f
    private var defaultDimAmount = 0.32f
    private var lastAppliedDim = -1f
    private var settleAnimator: ValueAnimator? = null
    private var pendingDismiss = false
    private var exitAnimating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 从 arguments 恢复：切换系统深浅色 / 进程重建时 FragmentManager 会重建弹窗，
        // 若只靠 newInstance 里的字段赋值，重建后的实例 photo 为 null，整张卡会停在 "---" 占位
        @Suppress("DEPRECATION")
        photo = savedInstanceState?.getParcelable(ARG_PHOTO)
            ?: arguments?.getParcelable(ARG_PHOTO)
        interactiveEntry = arguments?.getBoolean(ARG_INTERACTIVE) == true
    }

    /**
     * 由详情页上滑手势驱动卡片跟手位移。
     * [progress] 0..1，越小越贴近屏幕底部之外。
     */
    fun setDragProgress(progress: Float) {
        pendingDismiss = false
        settleAnimator?.cancel()
        applyDragVisual(progress)
        // 首帧 panel 可能还没测量高度，布局完成后按当前进度再校准一次，避免「闪一下全展开」
        if (_binding != null && binding.infoPanel.height == 0) {
            binding.infoPanel.doOnLayout { applyDragVisual(dragProgress) }
        }
    }

    /** 松手判定为展开：平滑归位到完全可见 */
    fun settleExpanded() {
        animateDragTo(1f, dismissAtEnd = false)
    }

    /** 松手判定为取消：平滑滑回屏幕下方并关闭卡片 */
    fun settleDismiss() {
        animateDragTo(0f, dismissAtEnd = true)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        // 拦截对话框关闭：让卡片先「向下滑出 + 淡出 + 背景压暗退场」，动画结束后再真正关闭窗口
        return object : BottomSheetDialog(requireContext(), theme) {
            override fun cancel() {
                if (playExitThen { performCancel() }) return
                performCancel()
            }

            override fun dismiss() {
                if (playExitThen { performDismiss() }) return
                performDismiss()
            }

            fun performCancel() {
                super.cancel()
            }

            fun performDismiss() {
                super.dismiss()
            }
        }
    }

    override fun dismiss() {
        if (playExitThen { performDismiss() }) return
        performDismiss()
    }

    override fun dismissAllowingStateLoss() {
        if (playExitThen { performDismissAllowingStateLoss() }) return
        performDismissAllowingStateLoss()
    }

    private fun performDismiss() {
        super.dismiss()
    }

    private fun performDismissAllowingStateLoss() {
        super.dismissAllowingStateLoss()
    }

    /**
     * 播放退出动画（卡片向下滑出 + 淡出 + 背景压暗淡出），结束后执行 [action] 真正关闭。
     * 返回 true 表示已接管本次关闭；false 表示应立即关闭（无视图、已滑出到底、或正在退出中）。
     */
    private fun playExitThen(action: () -> Unit): Boolean {
        if (exitAnimating) return true
        val panel = _binding?.infoPanel ?: return false
        if (!isAdded || panel.height <= 0) return false
        // 拖拽收起动画已把卡片滑到底（dragProgress=0），无需再播一遍
        if (dragProgress <= 0f) return false
        exitAnimating = true
        settleAnimator?.cancel()
        panel.animate().cancel()
        val start = dragProgress.coerceIn(0f, 1f)
        settleAnimator = ValueAnimator.ofFloat(start, 0f).apply {
            duration = 200L
            interpolator = AccelerateInterpolator()
            addUpdateListener { applyDragVisual(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    exitAnimating = false
                }

                override fun onAnimationEnd(animation: Animator) {
                    exitAnimating = false
                    action()
                }
            })
            start()
        }
        return true
    }

    private fun animateDragTo(target: Float, dismissAtEnd: Boolean) {
        val start = dragProgress
        settleAnimator?.cancel()
        pendingDismiss = dismissAtEnd
        settleAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = if (dismissAtEnd) 180L else 240L
            interpolator = DecelerateInterpolator()
            addUpdateListener { applyDragVisual(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    pendingDismiss = false
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (pendingDismiss) {
                        pendingDismiss = false
                        dismiss()
                    }
                }
            })
            start()
        }
    }

    /**
     * 按进度同步卡片位移、透明度与背景压暗。
     * 只平移内容层 infoPanel（不动 design_bottom_sheet），避免与 BottomSheetBehavior 抢位置；
     * FrostedBackdropDrawable 会随新坐标重采样底层画面，卡片始终与照片对齐。
     */
    private fun applyDragVisual(progress: Float) {
        val panel = _binding?.infoPanel ?: return
        val p = progress.coerceIn(0f, 1f)
        dragProgress = p
        val height = panel.height.takeIf { it > 0 } ?: return
        panel.translationY = height * (1f - p)
        panel.alpha = (p * 1.6f).coerceIn(0f, 1f)
        panel.invalidate()

        val targetDim = defaultDimAmount * p
        if (kotlin.math.abs(targetDim - lastAppliedDim) < 0.01f) return
        lastAppliedDim = targetDim
        val window = dialog?.window ?: return
        val lp = window.attributes
        lp.dimAmount = targetDim
        window.attributes = lp
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = LayoutPhotoInfoBottomSheetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupFrostedPanel()
        setupInsets()
        val p = photo ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            // 1. 先从数据库加载已有数据
            val entity = withContext(Dispatchers.IO) {
                photoDao.getPhotoById(p.id)
            }

            // 2. 绑定已有数据（无论完整与否都先显示）
            if (entity != null) {
                bindData(p, entity)
            } else {
                bindBasicInfo(p)
            }

            // 3. 判断是否需要实时兜底提取（结果会写回数据库，下次直接读取）
            val needsExif = entity == null || !hasCompleteExif(entity)

            if (needsExif) {
                Log.i(TAG, "EXIF 尚未提取，启动实时兜底并写回数据库: photoId=${p.id}")
                extractExifForDisplay(p)
            }
        }
    }

    /**
     * 毛玻璃信息卡：不用 LiquidGlass 着色器，也不用不透明纯色衬底。
     *
     * Dialog 是独立 window，拿不到实时 backdrop；打开时抓一张底层详情页的缩略截图，
     * 离屏做真实高斯模糊（3 趟盒式模糊近似），通过 [FrostedBackdropDrawable] 按屏幕坐标
     * 画在卡片背景里：模糊后的画面 + 30% 压暗 + 76% 白/深色染色，既有透底感又保证小字清晰。
     * 面板拖动时每次重绘都会按新的屏幕位置取背景区域，和下方照片始终对齐。
     */
    private fun setupFrostedPanel() {
        val panel = binding.infoPanel
        val density = resources.displayMetrics.density
        val radiusPx = 36f * density
        val context = requireContext()

        val backdropDrawable = FrostedBackdropDrawable(panel, radiusPx).apply {
            setColors(
                tint = ContextCompat.getColor(context, R.color.info_card_tint),
                dim = ContextCompat.getColor(context, R.color.info_card_dim),
                border = ContextCompat.getColor(context, R.color.info_card_border),
                borderWidth = 1f * density
            )
        }
        panel.background = backdropDrawable
        panel.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        panel.elevation = 10f * density

        // 入场动画（view 层级，不用 window 动画）
        // 交互上滑时位置与透明度由手指进度驱动，禁用默认入场动画以免「先弹全再跳回手指处」
        if (interactiveEntry) {
            panel.post { applyDragVisual(dragProgress) }
        } else {
            panel.alpha = 0f
            panel.translationY = 28f * density
            panel.post {
                panel.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(260L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }

        captureBlurredBackdrop(backdropDrawable)
    }

    /**
     * PixelCopy 抓取底层 Activity 窗口画面 → 下采样到约 260px 宽 → 后台高斯模糊 → 交给背板 drawable。
     * 只截一次：详情页的照片是静态的，面板里滚动/拖动都不需要重新模糊。
     */
    private fun captureBlurredBackdrop(drawable: FrostedBackdropDrawable) {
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

        val full = try {
            createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            Log.w(TAG, "创建背景截图失败，信息卡退化为半透明染色", t)
            return
        }

        PixelCopy.request(window, full, { result ->
            if (result != PixelCopy.SUCCESS) {
                full.recycle()
                Log.w(TAG, "PixelCopy 抓取底层画面失败: $result，信息卡退化为半透明染色")
                return@request
            }
            if (_binding == null) {
                full.recycle()
                return@request
            }
            val small = full.scale(targetWidth, targetHeight, true)
            if (small !== full) full.recycle()
            viewLifecycleOwner.lifecycleScope.launch {
                val blurred = withContext(Dispatchers.Default) {
                    try {
                        FastBlur.blur(small, radius = 10)
                    } catch (t: Throwable) {
                        Log.w(TAG, "背景模糊失败，信息卡退化为半透明染色", t)
                        null
                    } finally {
                        if (!small.isRecycled) small.recycle()
                    }
                }
                if (blurred != null && _binding != null) {
                    drawable.setBackdrop(blurred, scale, origin[0], origin[1])
                    binding.infoPanel.invalidate()
                }
            }
        }, Handler(Looper.getMainLooper()))
    }

    /**
     * 信息卡片限宽：竖屏沿用 640dp（手机竖屏实际由屏宽决定）；
     * 横屏高度只有 375dp、宽度富余，收到 520dp，避免卡片横贯屏幕、抢走照片注意力。
     */
    private fun applySheetWidth(orientation: Int = resources.configuration.orientation) {
        val maxWidthDp = if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            LANDSCAPE_SHEET_MAX_WIDTH_DP
        } else {
            PORTRAIT_SHEET_MAX_WIDTH_DP
        }
        constrainBottomSheetWidth(maxWidthDp)
    }

    /**
     * 面板四周留白 = 10dp 基础留白 + 系统栏安全区，避免手势条压住面板下缘。
     */
    private fun setupInsets() {
        val density = resources.displayMetrics.density
        val baseH = (12 * density).roundToInt()
        // 底部只留 12dp：BottomSheetDialog 已把设计成底部安全区垫在 sheet 上，
        // 与详情页底部工具栏「12dp + 手势条」的贴底位置对齐，卡片下缘不再悬空一截
        val baseB = (12 * density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.infoSheetRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(
                left = baseH + bars.left,
                right = baseH + bars.right,
                bottom = baseB
            )
            insets
        }
    }

    /**
     * 判断 EXIF 是否已提取完成，以数据库 exifAttempted 为准。
     *
     * 旧逻辑用 hasCameraData || hasGpsData 判定「完整」，只要残留任一字段就跳过兜底，
     * 导致扫描中断造成的部分填充（如仅有 GPS、缺镜头/曝光）永远显示不出；
     * 现在以「是否已完成一次提取尝试」为准，未尝试即触发兜底并写回数据库。
     */
    private fun hasCompleteExif(entity: com.gxstar.stargallery.data.local.db.PhotoEntity): Boolean {
        return entity.exifAttempted
    }

    /**
     * 绑定基本信息（当数据库无记录时）
     * 显示文件名、格式、分辨率等基本信息
     */
    private fun bindBasicInfo(photo: Photo) {
        // 文件名（从 URI 提取）
        val fileName = photo.uri.lastPathSegment?.substringAfterLast("/") ?: ""
        binding.tvFileName.text = fileName

        // 格式徽章
        setupFormatBadge(PhotoInfoFormatter.resolveFormatName(photo.mimeType))

        // HDR 徽章
        setupHdrBadge(photo.isHdr)

        // 文件大小（拍摄时间详情页顶部已有，卡片内不再重复）
        binding.tvFileSize.text = PhotoInfoFormatter.formatFileSize(photo.size)
        binding.ivFlash.visibility = View.GONE

        // 分辨率
        if (photo.width > 0 && photo.height > 0) {
            binding.tvResolutionValue.text = PhotoInfoFormatter.formatResolution(photo.width, photo.height)
            binding.tvResolutionValue.visibility = View.VISIBLE
        }

        // 其他 EXIF 信息暂时隐藏（等待实时提取）
        binding.tvCameraValue.visibility = View.GONE
        binding.tvLensValue.visibility = View.GONE
        binding.cardExposure.visibility = View.GONE
        binding.cardLocation.visibility = View.GONE
        binding.cardPhotoStyle.visibility = View.GONE
        syncSplitVisibility()
    }

    /**
     * 对齐 iOS 分组卡片结构：按各节实际有值的内容决定行与细分隔线的显隐，
     * 避免出现孤立的空行或悬空的分隔线。
     */
    private fun syncSplitVisibility() {
        val hasCamera = binding.tvCameraValue.isVisible
        val hasBadge = binding.badgeFormat.isVisible || binding.badgeHdr.isVisible
        val hasDevice = hasCamera || hasBadge
        binding.deviceRow.visibility = if (hasDevice) View.VISIBLE else View.GONE

        val hasLens = binding.tvLensValue.isVisible
        val hasResolution = binding.tvResolutionValue.isVisible
        val hasSpec = hasLens || hasResolution
        binding.devColumn.visibility = if (hasSpec) View.VISIBLE else View.GONE

        val hasExposure = binding.cardExposure.isVisible
        val hasBody = hasDevice || hasSpec || hasExposure

        // 每条分隔线仅在其下方仍有内容时出现
        binding.dividerIdentity.visibility = if (hasBody) View.VISIBLE else View.GONE
        binding.dividerDevice.visibility =
            if (hasDevice && (hasSpec || hasExposure)) View.VISIBLE else View.GONE
        binding.dividerLens.visibility =
            if (hasSpec && hasExposure) View.VISIBLE else View.GONE
        // 曝光五格与位置行之间：仅当两者都有内容时出现
        binding.dividerExposureLocation.visibility =
            if (hasExposure && binding.cardLocation.isVisible) View.VISIBLE else View.GONE

        // 底栏只剩风格/LUT 胶囊，没有就整段隐藏分隔线与留白
        val hasFooter = binding.cardPhotoStyle.isVisible
        binding.footDivider.visibility = if (hasFooter) View.VISIBLE else View.GONE
        binding.footerSection.visibility = if (hasFooter) View.VISIBLE else View.GONE

        // 无位置行时 footDivider 直接位于曝光条下方：去掉其 5dp 上边距，让竖线抵拢横线
        val footLp = binding.footDivider.layoutParams as ViewGroup.MarginLayoutParams
        val desiredTopMargin =
            if (hasExposure && !binding.cardLocation.isVisible) 0
            else (5 * resources.displayMetrics.density).roundToInt()
        if (footLp.topMargin != desiredTopMargin) {
            footLp.topMargin = desiredTopMargin
            binding.footDivider.layoutParams = footLp
        }
    }

    /**
     * 实时兜底提取 EXIF，由 MediaScanner 提取并写回数据库后再渲染 UI。
     * 兜底只是临时补救：一旦落库，下次打开卡片/EXIF 筛选面板可直接读取，不再实时提取。
     */
    private fun extractExifForDisplay(photo: Photo) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val exifData = withContext(Dispatchers.IO) {
                    mediaScanner.extractExifForDisplay(photo.id)
                }

                if (exifData != null) {
                    Log.i(TAG, "实时 EXIF 兜底成功并已写回数据库: photoId=${photo.id}")
                    bindExifDataToUi(exifData, photo)
                } else {
                    Log.w(TAG, "实时 EXIF 兜底无结果（文件无 EXIF 或读取失败）: photoId=${photo.id}")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "实时 EXIF 提取失败: photoId=${photo.id}", e)
            }
        }
    }

    /**
     * 统一 EXIF 展示字段：数据库实体与实时 EXIF 提取结果字段一一对应，
     * 由 [bindExifFields] 共用同一套渲染逻辑，避免两套绑定代码漂移。
     */
    private data class ExifFields(
        val cameraMake: String?,
        val cameraModel: String?,
        val lensModel: String?,
        val exifWidth: Int?,
        val exifHeight: Int?,
        val iso: Int?,
        val fNumber: Float?,
        val shutterSpeed: Float?,
        val focalLength: Float?,
        val equivFocal: Int?,
        val exposureComp: Float?,
        val meteringMode: String?,
        val latitude: Double?,
        val longitude: Double?,
        val photoStyle: String?,
        val lut1: String?,
        val lut1opacity: Int?,
        val lut2: String?,
        val lut2opacity: Int?,
        val flash: Boolean?
    ) {
        companion object {
            fun from(entity: com.gxstar.stargallery.data.local.db.PhotoEntity) = ExifFields(
                cameraMake = entity.cameraMake, cameraModel = entity.cameraModel,
                lensModel = entity.lensModel, exifWidth = entity.exifImageWidth,
                exifHeight = entity.exifImageHeight, iso = entity.isoEquivalent,
                fNumber = entity.fNumber, shutterSpeed = entity.shutterSpeed,
                focalLength = entity.focalLength, equivFocal = entity.focalLength35mmEquiv,
                exposureComp = entity.exposureCompensation, meteringMode = entity.meteringMode,
                latitude = entity.latitude, longitude = entity.longitude,
                photoStyle = entity.photoStyle, lut1 = entity.lut1,
                lut1opacity = entity.lut1opacity, lut2 = entity.lut2,
                lut2opacity = entity.lut2opacity, flash = entity.flash
            )

            fun from(exif: com.gxstar.stargallery.data.local.exif.ExifExtractor.ExifData) = ExifFields(
                cameraMake = exif.cameraMake, cameraModel = exif.cameraModel,
                lensModel = exif.lensModel, exifWidth = exif.exifImageWidth,
                exifHeight = exif.exifImageHeight, iso = exif.isoEquivalent,
                fNumber = exif.fNumber, shutterSpeed = exif.shutterSpeed,
                focalLength = exif.focalLength, equivFocal = exif.focalLength35mmEquiv,
                exposureComp = exif.exposureCompensation, meteringMode = exif.meteringMode,
                latitude = exif.latitude, longitude = exif.longitude,
                photoStyle = exif.photoStyle, lut1 = exif.lut1,
                lut1opacity = exif.lut1opacity, lut2 = exif.lut2,
                lut2opacity = exif.lut2opacity, flash = exif.flash
            )
        }
    }

    /**
     * 渲染 EXIF 字段到 UI。
     *
     * @param clearEmpty 完整绑定（数据库）时显式清空无值的字段；实时 EXIF 增量更新时保留已有值
     * @param readExactShutter 是否异步从 EXIF 读取精确快门描述覆盖浮点换算值
     */
    private fun bindExifFields(
        fields: ExifFields,
        fallbackWidth: Int,
        fallbackHeight: Int,
        cachedAddress: String?,
        photo: Photo,
        clearEmpty: Boolean,
        readExactShutter: Boolean
    ) {
        // 拍摄设备
        val cameraDisplay = PhotoInfoFormatter.formatCameraDisplay(fields.cameraMake, fields.cameraModel)
        if (!cameraDisplay.isNullOrBlank()) {
            binding.tvCameraValue.text = cameraDisplay
            binding.tvCameraValue.visibility = View.VISIBLE
        } else if (clearEmpty) {
            binding.tvCameraValue.visibility = View.GONE
        }

        // 镜头
        val lens = fields.lensModel?.trim()
        if (!lens.isNullOrBlank()) {
            binding.tvLensValue.text = lens
            binding.tvLensValue.visibility = View.VISIBLE
        } else if (clearEmpty) {
            binding.tvLensValue.visibility = View.GONE
        }

        // 闪光灯：统一矢量图标（放在文件名后），取代旧 emoji 文本
        if (fields.flash == true) {
            binding.ivFlash.visibility = View.VISIBLE
        } else if (clearEmpty) {
            binding.ivFlash.visibility = View.GONE
        }

        // 测光模式并入规格行末尾（无通用符号，不单独占行）
        val meteringText = fields.meteringMode?.trim()?.takeIf { it.isNotBlank() }
            ?.let { PhotoInfoFormatter.resolveMeteringMode(it, isChineseLocale()) }

        // 分辨率（EXIF 尺寸优先，回退到媒体库尺寸）+ 末尾测光模式
        val dispWidth = fields.exifWidth?.takeIf { it > 0 } ?: fallbackWidth
        val dispHeight = fields.exifHeight?.takeIf { it > 0 } ?: fallbackHeight
        if (dispWidth > 0 && dispHeight > 0) {
            val resolutionText = PhotoInfoFormatter.formatResolution(dispWidth, dispHeight)
            binding.tvResolutionValue.text = if (meteringText != null) {
                "$resolutionText  •  $meteringText"
            } else {
                resolutionText
            }
            binding.tvResolutionValue.visibility = View.VISIBLE
        } else if (clearEmpty) {
            binding.tvResolutionValue.visibility = View.GONE
        }

        // 拍摄参数
        val iso = fields.iso
        val fNumber = fields.fNumber
        val shutterSpeed = fields.shutterSpeed
        val focalLength = fields.focalLength
        val equivFocal = fields.equivFocal
        val exposureComp = fields.exposureComp

        if (iso != null && iso > 0) {
            binding.tvIsoValue.text = iso.toString()
        } else if (clearEmpty) {
            binding.tvIsoValue.text = null
        }

        if (fNumber != null && fNumber > 0f) {
            binding.tvApertureValue.text = PhotoInfoFormatter.formatAperture(fNumber)
        } else if (clearEmpty) {
            binding.tvApertureValue.text = null
        }

        if (shutterSpeed != null && shutterSpeed > 0f) {
            binding.tvShutterValue.text = ShutterSpeedFormatter.format(shutterSpeed)
            if (readExactShutter) readExposureTimeFromExif(photo)
        } else if (clearEmpty) {
            binding.tvShutterValue.text = null
        }

        // 焦距：由设置项决定显示等效/物理焦距，卡片内不再点击切换
        if (focalLength != null && focalLength > 0f) {
            val hasEquiv = equivFocal != null && equivFocal > 0
            binding.tvFocalValue.text = if (focalDisplayManager.isShowEquivalentFocal && hasEquiv) {
                "${equivFocal} mm"
            } else {
                "${focalLength.toInt()} mm"
            }
        } else if (clearEmpty) {
            binding.tvFocalValue.text = null
        }

        if (exposureComp != null) {
            binding.tvExposureCompValue.text = PhotoInfoFormatter.formatExposureCompensation(exposureComp)
        } else if (clearEmpty) {
            binding.tvExposureCompValue.text = null
        }

        val hasExposure = (iso != null && iso > 0) ||
                (fNumber != null && fNumber > 0f) ||
                (shutterSpeed != null && shutterSpeed > 0f) ||
                (focalLength != null && focalLength > 0f) ||
                exposureComp != null
        when {
            hasExposure -> binding.cardExposure.visibility = View.VISIBLE
            clearEmpty -> binding.cardExposure.visibility = View.GONE
        }

        // 位置信息（逆地理编码优先）
        val lat = fields.latitude
        val lng = fields.longitude
        if (lat != null && lng != null && lat != 0.0 && lng != 0.0) {
            displayLocation(lat, lng, cachedAddress)
        } else if (clearEmpty) {
            binding.cardLocation.visibility = View.GONE
        }

        // 照片风格 + LUT
        val photoStyle = fields.photoStyle?.trim()?.takeIf { it.isNotBlank() }
        val lut1Text = PhotoInfoFormatter.formatLutText(fields.lut1, fields.lut1opacity)
        val lut2Text = PhotoInfoFormatter.formatLutText(fields.lut2, fields.lut2opacity)
        val hasPhotoStyle = photoStyle != null
        val hasLut = lut1Text != null || lut2Text != null
        if (hasPhotoStyle || hasLut) {
            binding.cardPhotoStyle.visibility = View.VISIBLE
            if (photoStyle != null) {
                binding.styleRow.visibility = View.VISIBLE
                binding.tvPhotoStyleLabel.visibility = View.VISIBLE
                binding.tvPhotoStyleValue.visibility = View.VISIBLE
                binding.tvPhotoStyleValue.text = photoStyle
            } else if (clearEmpty) {
                binding.styleRow.visibility = View.GONE
                binding.tvPhotoStyleValue.visibility = View.GONE
                binding.tvPhotoStyleValue.text = null
            }
            if (hasLut) {
                binding.rowLuts.visibility = View.VISIBLE
                if (lut1Text != null) {
                    binding.chipLut1.text = lut1Text
                    binding.chipLut1.visibility = View.VISIBLE
                    applyTintedPill(binding.chipLut1, 0xFFAF52DE.toInt())
                } else {
                    binding.chipLut1.visibility = View.GONE
                }
                if (lut2Text != null) {
                    binding.chipLut2.text = lut2Text
                    binding.chipLut2.visibility = View.VISIBLE
                    applyTintedPill(binding.chipLut2, 0xFFFF9500.toInt())
                } else {
                    binding.chipLut2.visibility = View.GONE
                }
            } else if (clearEmpty) {
                binding.rowLuts.visibility = View.GONE
            }
        } else if (clearEmpty) {
            binding.rowLuts.visibility = View.GONE
            binding.cardPhotoStyle.visibility = View.GONE
        }

        syncSplitVisibility()
    }

    /**
     * 将实时提取的 EXIF 数据绑定到 UI（仅展示，增量更新）
     */
    private fun bindExifDataToUi(exifData: com.gxstar.stargallery.data.local.exif.ExifExtractor.ExifData, photo: Photo) {
        bindExifFields(
            fields = ExifFields.from(exifData),
            fallbackWidth = photo.width,
            fallbackHeight = photo.height,
            cachedAddress = null,
            photo = photo,
            clearEmpty = false,
            readExactShutter = false
        )
    }

    /**
     * 完整绑定数据库数据（含文件基本信息 + EXIF 展示字段）
     */
    private fun bindData(photo: Photo, entity: com.gxstar.stargallery.data.local.db.PhotoEntity) {
        binding.tvFileName.text = entity.displayName ?: ""
        setupFormatBadge(PhotoInfoFormatter.resolveFormatName(entity.mimeType))
        setupHdrBadge(entity.isHdr)

        binding.tvFileSize.text = PhotoInfoFormatter.formatFileSize(photo.size)

        bindExifFields(
            fields = ExifFields.from(entity),
            fallbackWidth = photo.width,
            fallbackHeight = photo.height,
            cachedAddress = entity.locationAddress,
            photo = photo,
            clearEmpty = true,
            readExactShutter = true
        )
    }

    private fun isChineseLocale(): Boolean {
        val locale = resources.configuration.locales.get(0)
        return locale.language == "zh"
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

    /**
     * 低饱和 tinted 胶囊（格式 / HDR / LUT 标签共用）：
     * 底色用基色 15%（夜间 26%）透明度，文字用基色向黑/白偏移后的墨色，
     * 既保留颜色语义，又不会像实心高饱和色块那样压过玻璃材质。
     */
    private fun applyTintedPill(tv: android.widget.TextView, baseColor: Int) {
        val night = isNightMode()
        val ink = if (night) {
            ColorUtils.blendARGB(baseColor, Color.WHITE, 0.24f)
        } else {
            ColorUtils.blendARGB(baseColor, Color.BLACK, 0.18f)
        }
        val alpha = ((if (night) 0.26f else 0.15f) * 255f).roundToInt()
        tv.setTextColor(ink)
        ViewCompat.setBackgroundTintList(
            tv,
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(baseColor, alpha))
        )
    }

    private fun setupFormatBadge(format: String) {
        if (format.isBlank()) {
            binding.badgeFormat.visibility = View.GONE
            return
        }
        binding.badgeFormat.visibility = View.VISIBLE
        binding.badgeFormat.text = format

        val baseColor = when (format) {
            "JPG", "JPEG" -> 0xFF007AFF.toInt()
            "PNG" -> 0xFF8E8E93.toInt()
            "GIF" -> 0xFFFF9500.toInt()
            "WebP" -> 0xFF00BFA5.toInt()
            "AVIF" -> 0xFF34C759.toInt()
            "HEIC", "HEIF" -> 0xFFAF52DE.toInt()
            "BMP" -> 0xFF8E8E93.toInt()
            "DNG", "ARW", "CR2", "CR3", "NEF", "ORF", "RW2", "RAW" -> 0xFFFF9500.toInt()
            "视频" -> 0xFFFF3B30.toInt()
            else -> 0xFF007AFF.toInt()
        }
        applyTintedPill(binding.badgeFormat, baseColor)
    }

    private fun setupHdrBadge(isHdr: Boolean) {
        if (!isHdr) {
            binding.badgeHdr.visibility = View.GONE
            return
        }
        binding.badgeHdr.visibility = View.VISIBLE
        applyTintedPill(binding.badgeHdr, 0xFFFF9500.toInt())
    }

    private fun readExposureTimeFromExif(photo: Photo) {
        viewLifecycleOwner.lifecycleScope.launch {
            val desc = withContext(Dispatchers.IO) {
                try {
                    val originalUri = try {
                        MediaStore.setRequireOriginal(photo.uri)
                    } catch (_: Exception) {
                        photo.uri
                    }
                    requireContext().contentResolver.openInputStream(originalUri)?.use { stream ->
                        val metadata = com.drew.imaging.ImageMetadataReader.readMetadata(stream)
                        val subIFD = metadata.getFirstDirectoryOfType(com.drew.metadata.exif.ExifSubIFDDirectory::class.java)
                        subIFD?.getDescription(com.drew.metadata.exif.ExifSubIFDDirectory.TAG_EXPOSURE_TIME)
                    }
                } catch (_: Exception) { null }
            }
            // 8333/500000 这类近似有理数统一归一化为「1/60 s」或小数秒，不再直接显示原始分数
            ShutterSpeedFormatter.normalizeDescription(desc)?.let {
                binding.tvShutterValue.text = it
            }
        }
    }

    private fun showLocationText(text: String, lat: Double, lng: Double) {
        binding.tvLocationCoords.text = text
        val openMap = View.OnClickListener { openInMap(lat, lng) }
        binding.tvLocationCoords.setOnClickListener(openMap)
        binding.cardLocation.setOnClickListener(openMap)
    }

    private suspend fun resolveAddress(lat: Double, lng: Double): String? {
        return withContext(Dispatchers.IO) {
            try {
                val geocoder = Geocoder(requireContext(), Locale.getDefault())
                if (!Geocoder.isPresent()) return@withContext null
                val addresses = geocoder.getFromLocation(lat, lng, 1)
                addresses?.firstOrNull()?.getAddressLine(0)?.takeIf { it.isNotBlank() }
            } catch (_: IOException) { null }
        }
    }

    private fun displayLocation(lat: Double, lng: Double, cachedAddress: String?) {
        binding.cardLocation.visibility = View.VISIBLE

        if (!cachedAddress.isNullOrBlank()) {
            showLocationText(cachedAddress, lat, lng)
        } else {
            showLocationText(PhotoInfoFormatter.buildDmsText(lat, lng), lat, lng)

            viewLifecycleOwner.lifecycleScope.launch {
                val address = resolveAddress(lat, lng)
                if (address != null) {
                    showLocationText(address, lat, lng)
                    withContext(Dispatchers.IO) {
                        photoDao.updateLocationAddress(photo!!.id, address)
                    }
                }
            }
        }
    }

    private fun openInMap(lat: Double, lng: Double) {
        try {
            val (gcjLat, gcjLng) = CoordinateUtils.wgs84ToGcj02(lat, lng)

            val intents = mutableListOf<Intent>()

            // 高德 — WGS-84 + dev=1（由高德内部转换 GCJ-02）
            Intent(Intent.ACTION_VIEW,
                "androidamap://viewMap?lat=$lat&lon=$lng&dev=1".toUri()).also {
                it.setPackage("com.autonavi.minimap")
                intents.add(it)
            }

            // 腾讯 — WGS-84（原始值）
            Intent(Intent.ACTION_VIEW,
                "qqmap://map/geocoder?coord=$lat,$lng&referer=StarGallery".toUri()).also {
                it.setPackage("com.tencent.map")
                intents.add(it)
            }

            // 百度 — WGS-84（原始值）
            Intent(Intent.ACTION_VIEW,
                "baidumap://map/geocoder?location=$lat,$lng".toUri()).also {
                it.setPackage("com.baidu.BaiduMap")
                intents.add(it)
            }

            // 谷歌 — GCJ-02
            Intent(Intent.ACTION_VIEW,
                "geo:$gcjLat,$gcjLng?q=$gcjLat,$gcjLng".toUri()).also {
                it.setPackage("com.google.android.apps.maps")
                intents.add(it)
            }

            // 兜底 — WGS-84（RFC geo: URI 标准）
            val fallback = Intent(Intent.ACTION_VIEW,
                "geo:$lat,$lng?q=$lat,$lng".toUri())

            val chooser = Intent.createChooser(fallback, "选择地图")
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, intents.toTypedArray())
            startActivity(chooser)
        } catch (_: Exception) {
            // 没有地图应用
        }
    }

    /**
     * 在每一帧绘制前检查 design_bottom_sheet 背景，有则清掉。
     * Material 会在首次 layout 阶段写回白色 MaterialShapeDrawable，而 root.post 要等下一两条消息，
     * 中间会露出 1~2 帧白底（打开弹窗时"闪一下"）——preDraw 发生在同一帧 draw 之前，能卡住这 1~2 帧。
     */
    private fun installSheetPreDrawCleaner(sheet: View?) {
        if (sheet == null || sheetPreDrawListener != null) return
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (sheet.background != null) {
                sheet.background = null
            }
            true
        }
        sheetPreDrawListener = listener
        binding.infoSheetRoot.viewTreeObserver.addOnPreDrawListener(listener)
    }

    /** 清掉 BottomSheetDialog 各层底色（window / container / coordinator / design_bottom_sheet）。 */
    private fun clearSheetBackgrounds() {
        val dlg = dialog ?: return
        dlg.window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        val sheet = dlg.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        if (sheet != null) {
            val transparent = Color.TRANSPARENT.toDrawable()
            sheet.background = null
            sheet.foreground = null
            (sheet.parent as? View)?.background = transparent
        }
        dlg.findViewById<View>(com.google.android.material.R.id.container)
            ?.background = Color.TRANSPARENT.toDrawable()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 卡片打开时旋转也要按新方向重新限宽（MainActivity 自行处理 configChanges）
        applySheetWidth(newConfig.orientation)
    }

    override fun onStart() {
        super.onStart()
        val dlg = dialog ?: return

        // BottomSheetDialog 有独立 window：把 window 背景、动画与 sheet 各层底色全部清空，
        // 悬浮胶囊外只应露出 dim 后的照片，不能有一层白色底板
        dlg.window?.setWindowAnimations(0)
        // 记下主题默认压暗值，交互上滑时按拖拽进度从 0 渐变到它
        defaultDimAmount = dlg.window?.attributes?.dimAmount?.takeIf { it > 0f } ?: 0.32f
        lastAppliedDim = -1f
        clearSheetBackgrounds()

        // 平板限宽居中，避免参数卡片被拉伸到全宽；横屏单独收窄
        applySheetWidth()

        val sheet = dlg.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        // Material 会在 sheet 首次测量/布局时把 MaterialShapeDrawable 写回 design_bottom_sheet，
        // onStart 里清完不够，等布局完成再清一次；post 可能晚一两帧，再挂 preDraw 在首帧绘制前兜底清掉
        binding.root.post { clearSheetBackgrounds() }
        installSheetPreDrawCleaner(sheet)

        if (sheet != null) {
            val behavior = BottomSheetBehavior.from(sheet)
            behavior.isFitToContents = true
            behavior.skipCollapsed = true
            behavior.state = BottomSheetBehavior.STATE_EXPANDED

            // 拖动时 BottomSheet 用 offsetTopAndBottom 移动容器、不重录子视图，
            // 玻璃会按旧位置采样 → 逐帧 invalidate 强制重绘重新采样
            sheetCallback?.let { behavior.removeBottomSheetCallback(it) }
            val callback = object : BottomSheetBehavior.BottomSheetCallback() {
                override fun onStateChanged(bottomSheet: View, newState: Int) = Unit
                override fun onSlide(bottomSheet: View, slideOffset: Float) {
                    _binding?.infoPanel?.invalidate()
                }
            }
            sheetCallback = callback
            behavior.addBottomSheetCallback(callback)
        }

        // 交互打开时第一帧就落在手指对应的位置，避免露出完整卡片再跳回去
        if (interactiveEntry) applyDragVisual(dragProgress)
    }

    override fun onDestroyView() {
        pendingDismiss = false
        exitAnimating = false
        settleAnimator?.cancel()
        settleAnimator = null
        sheetPreDrawListener?.let { listener ->
            _binding?.infoSheetRoot?.viewTreeObserver?.removeOnPreDrawListener(listener)
        }
        sheetPreDrawListener = null
        sheetCallback?.let { cb ->
            dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.let { BottomSheetBehavior.from(it).removeBottomSheetCallback(cb) }
        }
        sheetCallback = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "PhotoInfoBottomSheet"
        private const val ARG_PHOTO = "arg_photo"
        private const val ARG_INTERACTIVE = "arg_interactive"

        /** 卡片最大宽度（dp）：竖屏保持原样，横屏收窄以免横贯屏幕 */
        private const val PORTRAIT_SHEET_MAX_WIDTH_DP = 640
        private const val LANDSCAPE_SHEET_MAX_WIDTH_DP = 520

        fun newInstance(photo: Photo, interactive: Boolean = false): PhotoInfoBottomSheet {
            return PhotoInfoBottomSheet().apply {
                arguments = Bundle().apply {
                    putParcelable(ARG_PHOTO, photo)
                    putBoolean(ARG_INTERACTIVE, interactive)
                }
            }
        }
    }
}
