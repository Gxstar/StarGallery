package com.gxstar.stargallery.ui.detail

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.gxstar.stargallery.R
import com.gxstar.stargallery.data.local.db.PhotoDao
import com.gxstar.stargallery.data.local.exif.ExifExtractor
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.databinding.LayoutPhotoInfoBottomSheetBinding
import com.gxstar.stargallery.ui.common.FastBlur
import com.gxstar.stargallery.ui.common.FrostedBackdropDrawable
import com.gxstar.stargallery.ui.common.constrainBottomSheetWidth
import com.gxstar.stargallery.ui.util.CoordinateUtils
import com.gxstar.stargallery.ui.util.DateUtils
import com.gxstar.stargallery.ui.util.ShutterSpeedFormatter
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.location.Geocoder
import java.io.IOException
import java.text.DecimalFormat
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
    @Inject lateinit var exifExtractor: ExifExtractor

    private var _binding: LayoutPhotoInfoBottomSheetBinding? = null
    private val binding get() = _binding!!

    private var photo: Photo? = null
    private var sheetCallback: BottomSheetBehavior.BottomSheetCallback? = null
    private var sheetPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 从 arguments 恢复：切换系统深浅色 / 进程重建时 FragmentManager 会重建弹窗，
        // 若只靠 newInstance 里的字段赋值，重建后的实例 photo 为 null，整张卡会停在 "---" 占位
        @Suppress("DEPRECATION")
        photo = savedInstanceState?.getParcelable(ARG_PHOTO)
            ?: arguments?.getParcelable(ARG_PHOTO)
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

            // 3. 判断是否需要实时提取 EXIF（仅用于展示，不写数据库）
            val needsExif = entity == null || !hasCompleteExif(entity)

            if (needsExif) {
                Log.i(TAG, "EXIF 数据不完整，启动实时提取（仅展示）: photoId=${p.id}")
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
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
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
            val small = Bitmap.createScaledBitmap(full, targetWidth, targetHeight, true)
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
     * 判断 EXIF 数据是否完整
     * 只要相机品牌或型号任一存在即认为有足够信息展示
     */
    private fun hasCompleteExif(entity: com.gxstar.stargallery.data.local.db.PhotoEntity): Boolean {
        val hasCameraData = !entity.cameraMake.isNullOrBlank() || !entity.cameraModel.isNullOrBlank()
        val hasGpsData = entity.latitude != null || entity.longitude != null
        // 只要有相机信息或 GPS 信息即认为足够
        return hasCameraData || hasGpsData
    }

    /**
     * 绑定基本信息（当数据库无记录时）
     * 显示文件名、格式、分辨率等基本信息
     */
    private fun bindBasicInfo(photo: Photo) {
        // 文件名（从 URI 提取）
        val fileName = photo.uri.lastPathSegment?.substringAfterLast("/") ?: ""
        binding.tvTitle.text = fileName

        // 格式徽章
        val formatName = resolveFormatName(photo.mimeType)
        setupFormatBadge(formatName)

        // HDR 徽章
        setupHdrBadge(photo.isHdr)

        // 日期
        val dateMs = if (photo.dateTaken > 0) photo.dateTaken else System.currentTimeMillis()
        val sizeStr = formatFileSize(photo.size)
        binding.tvDate.text = "${DateUtils.formatDate(dateMs)}  ${DateUtils.formatTime(dateMs)}  •  $sizeStr"

        // 分辨率
        if (photo.width > 0 && photo.height > 0) {
            val mp = (photo.width.toLong() * photo.height.toLong()) / 1_000_000.0
            val mpStr = DecimalFormat("0.0").format(mp)
            binding.tvResolutionValue.text = "${photo.width} × ${photo.height}  •  ${mpStr} MP"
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
     * 按左右双栏实际有值的块，决定设备栏 / 竖发丝线 / 曝光矩阵的显隐：
     * 无相机 EXIF 时不会露出空白的相机行，只剩分辨率时左栏只显示分辨率。
     */
    private fun syncSplitVisibility() {
        val hasCamera = binding.tvCameraValue.visibility == View.VISIBLE
        val hasLens = binding.tvLensValue.visibility == View.VISIBLE
        val hasResolution = binding.tvResolutionValue.visibility == View.VISIBLE
        // 位置行已改为 split 下方的全宽行，不再计入左栏内容
        val hasLeft = hasCamera || hasLens || hasResolution
        binding.devNameRow.visibility = if (hasCamera) View.VISIBLE else View.GONE
        binding.devColumn.visibility = if (hasLeft) View.VISIBLE else View.GONE

        val hasExposure = binding.cardExposure.visibility == View.VISIBLE
        binding.vline.visibility = if (hasLeft && hasExposure) View.VISIBLE else View.GONE

        // 没有曝光矩阵时左栏独占整行；有曝光矩阵时固定 132dp（位置行已移出左栏，不再需要更宽），
        // 把余量留给右栏，保证「中央重点」这类四字测光值不被截断
        val density = resources.displayMetrics.density
        val devLp = binding.devColumn.layoutParams
        val desiredWidth =
            if (hasExposure) (132 * density).roundToInt()
            else ViewGroup.LayoutParams.MATCH_PARENT
        if (devLp.width != desiredWidth) {
            devLp.width = desiredWidth
            binding.devColumn.layoutParams = devLp
        }

        // 底栏只剩风格/LUT 胶囊，没有就整段隐藏分隔线与留白
        val hasFooter = binding.cardPhotoStyle.visibility == View.VISIBLE
        binding.footDivider.visibility = if (hasFooter) View.VISIBLE else View.GONE
        binding.footerSection.visibility = if (hasFooter) View.VISIBLE else View.GONE
    }

    /**
     * 实时提取 EXIF（仅用于展示，不写数据库）
     * 在后台扫描进程之外独立运行，不影响扫描
     */
    private fun extractExifForDisplay(photo: Photo) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val exifData = withContext(Dispatchers.IO) {
                    // photo.uri 已经是 Uri 类型，无需再次 parse
                    exifExtractor.extractExif(photo.uri)
                }

                if (exifData != null) {
                    // 仅更新 UI，不写数据库
                    bindExifDataToUi(exifData)
                }
            } catch (e: Exception) {
                Log.e(TAG, "实时 EXIF 提取失败: photoId=${photo.id}", e)
            }
        }
    }

    /**
     * 将实时提取的 EXIF 数据绑定到 UI（仅展示）
     */
    private fun bindExifDataToUi(exifData: com.gxstar.stargallery.data.local.exif.ExifExtractor.ExifData) {
        // 拍摄设备
        val make = exifData.cameraMake?.trim()
        val model = exifData.cameraModel?.trim()
        val cameraDisplay = when {
            model.isNullOrBlank() && make.isNullOrBlank() -> null
            model.isNullOrBlank() -> make
            model?.contains(make ?: "", ignoreCase = true) == true -> model
            !make.isNullOrBlank() -> "$make $model"
            else -> model
        }
        if (!cameraDisplay.isNullOrBlank()) {
            binding.tvCameraValue.text = cameraDisplay
            binding.tvCameraValue.visibility = View.VISIBLE
        }

        // 镜头
        val lens = exifData.lensModel?.trim()
        if (!lens.isNullOrBlank()) {
            binding.tvLensValue.text = lens
            binding.tvLensValue.visibility = View.VISIBLE
        }

        // 分辨率
        val width = exifData.exifImageWidth ?: 0
        val height = exifData.exifImageHeight ?: 0
        if (width > 0 && height > 0) {
            val mp = (width.toLong() * height.toLong()) / 1_000_000.0
            val mpStr = DecimalFormat("0.0").format(mp)
            binding.tvResolutionValue.text = "$width × $height  •  ${mpStr} MP"
            binding.tvResolutionValue.visibility = View.VISIBLE
        }
        // 拍摄参数
        val iso = exifData.isoEquivalent
        val fNumber = exifData.fNumber
        val shutterSpeed = exifData.shutterSpeed
        val focalLength = exifData.focalLength
        val equivFocal = exifData.focalLength35mmEquiv
        val exposureComp = exifData.exposureCompensation
        val meteringMode = exifData.meteringMode

        if (iso != null && iso > 0) {
            binding.tvIsoValue.text = iso.toString()
        }

        if (fNumber != null && fNumber > 0f) {
            binding.tvApertureValue.text = "f/${String.format("%.1f", fNumber)}"
        }

        if (shutterSpeed != null && shutterSpeed > 0f) {
            binding.tvShutterValue.text = ShutterSpeedFormatter.format(shutterSpeed)
        }

        // 焦距
        var showPhysicalFocal = false
        if (focalLength != null && focalLength > 0f) {
            val hasEquiv = equivFocal != null && equivFocal > 0 && focalLength.toInt() != equivFocal
            fun updateFocalDisplay() {
                if (showPhysicalFocal) {
                    binding.tvFocalLabel.text = "物理焦距"
                    binding.tvFocalValue.text = "${focalLength.toInt()} mm"
                } else if (hasEquiv) {
                    binding.tvFocalLabel.text = "等效焦距"
                    binding.tvFocalValue.text = "${equivFocal} mm"
                } else {
                    binding.tvFocalLabel.text = "焦距"
                    binding.tvFocalValue.text = "${focalLength.toInt()} mm"
                }
            }
            updateFocalDisplay()
            binding.tvFocalValue.setOnClickListener {
                showPhysicalFocal = !showPhysicalFocal
                updateFocalDisplay()
            }
        }

        if (exposureComp != null) {
            val sign = if (exposureComp >= 0f) "+" else ""
            binding.tvExposureCompValue.text = "${sign}${String.format("%.2f", exposureComp)} EV"
        }

        if (!meteringMode.isNullOrBlank()) {
            binding.tvMeteringModeValue.text = resolveMeteringMode(meteringMode)
        }

        // 显示曝光参数卡片
        val hasExposure = (iso != null && iso > 0) ||
                (fNumber != null && fNumber > 0f) ||
                (shutterSpeed != null && shutterSpeed > 0f) ||
                (focalLength != null && focalLength > 0f) ||
                exposureComp != null ||
                !meteringMode.isNullOrBlank()
        if (hasExposure) {
            binding.cardExposure.visibility = View.VISIBLE
        }

        // 位置信息（逆地理编码优先）
        val lat = exifData.latitude
        val lng = exifData.longitude
        if (lat != null && lng != null && lat != 0.0 && lng != 0.0) {
            displayLocation(lat, lng, cachedAddress = null)
        }

        // 照片风格 + LUT
        val photoStyle = exifData.photoStyle?.trim()?.takeIf { it.isNotBlank() }
        val lut1Text = formatLutText(exifData.lut1, exifData.lut1opacity)
        val lut2Text = formatLutText(exifData.lut2, exifData.lut2opacity)
        val hasPhotoStyle = photoStyle != null
        val hasLut = lut1Text != null || lut2Text != null
        if (hasPhotoStyle || hasLut) {
            binding.cardPhotoStyle.visibility = View.VISIBLE
            if (photoStyle != null) {
                binding.styleRow.visibility = View.VISIBLE
                binding.tvPhotoStyleLabel.visibility = View.VISIBLE
                binding.tvPhotoStyleValue.visibility = View.VISIBLE
                binding.tvPhotoStyleValue.text = photoStyle
            } else {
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
            }
        }

        // 闪光灯
        if (exifData.flash == true) {
            val currentText = binding.tvDate.text
            if (!currentText.contains("⚡")) {
                binding.tvDate.text = "$currentText  •  ⚡"
            }
        }
        syncSplitVisibility()
    }

    private fun bindData(photo: Photo, entity: com.gxstar.stargallery.data.local.db.PhotoEntity) {
        // 文件名
        binding.tvTitle.text = entity.displayName ?: ""

        // 格式徽章
        val formatName = resolveFormatName(entity.mimeType)
        setupFormatBadge(formatName)

        // HDR 徽章
        setupHdrBadge(entity.isHdr)

        // 日期（优先使用数据库中最新值，而非传入的快照对象）
        val dateMs = when {
            entity.dateTaken > 0 -> entity.dateTaken
            entity.dateModified > 0 -> entity.dateModified * 1000L
            else -> System.currentTimeMillis()
        }
        val sizeStr = formatFileSize(photo.size)
        val flashStr = if (entity.flash == true) "  •  ⚡" else ""
        binding.tvDate.text = "${DateUtils.formatDate(dateMs)}  ${DateUtils.formatTime(dateMs)}  •  $sizeStr$flashStr"

        // 拍摄设备
        val make = entity.cameraMake?.trim()
        val model = entity.cameraModel?.trim()
        val cameraDisplay = when {
            model.isNullOrBlank() && make.isNullOrBlank() -> null
            model.isNullOrBlank() -> make
            model?.contains(make ?: "", ignoreCase = true) == true -> model
            !make.isNullOrBlank() -> "$make $model"
            else -> model
        }
        if (!cameraDisplay.isNullOrBlank()) {
            binding.tvCameraValue.text = cameraDisplay
            binding.tvCameraValue.visibility = View.VISIBLE
        } else {
            binding.tvCameraValue.visibility = View.GONE
        }

        val lens = entity.lensModel?.trim()
        if (!lens.isNullOrBlank()) {
            binding.tvLensValue.text = lens
            binding.tvLensValue.visibility = View.VISIBLE
        } else {
            binding.tvLensValue.visibility = View.GONE
        }

        // 分辨率 + 文件大小
        val exifWidth = entity.exifImageWidth ?: 0
        val exifHeight = entity.exifImageHeight ?: 0
        val dispWidth = if (exifWidth > 0) exifWidth else photo.width
        val dispHeight = if (exifHeight > 0) exifHeight else photo.height
        if (dispWidth > 0 && dispHeight > 0) {
            val mp = (dispWidth.toLong() * dispHeight.toLong()) / 1_000_000.0
            val mpStr = DecimalFormat("0.0").format(mp)
            binding.tvResolutionValue.text = "${dispWidth} × ${dispHeight}  •  ${mpStr} MP"
            binding.tvResolutionValue.visibility = View.VISIBLE
        } else {
            binding.tvResolutionValue.visibility = View.GONE
        }
        // 拍摄参数
        val iso = entity.isoEquivalent
        val fNumber = entity.fNumber
        val shutterSpeed = entity.shutterSpeed
        val focalLength = entity.focalLength
        val equivFocal = entity.focalLength35mmEquiv
        val exposureComp = entity.exposureCompensation
        val meteringMode = entity.meteringMode

        if (iso != null && iso > 0) {
            binding.tvIsoValue.text = iso.toString()
        } else {
            binding.tvIsoValue.text = null
        }

        if (fNumber != null && fNumber > 0f) {
            binding.tvApertureValue.text = "f/${String.format("%.1f", fNumber)}"
        } else {
            binding.tvApertureValue.text = null
        }

        if (shutterSpeed != null && shutterSpeed > 0f) {
            binding.tvShutterValue.text = ShutterSpeedFormatter.format(shutterSpeed)
            // 从 EXIF 读取精确的描述字符串覆盖浮点换算值
            readExposureTimeFromExif(photo)
        } else {
            binding.tvShutterValue.text = null
        }

        // 焦距：默认显示等效焦距，点击切换物理/等效
        var showPhysicalFocal = false
        if (focalLength != null && focalLength > 0f) {
            val hasEquiv = equivFocal != null && equivFocal > 0 && focalLength.toInt() != equivFocal
            fun updateFocalDisplay() {
                if (showPhysicalFocal) {
                    binding.tvFocalLabel.text = "物理焦距"
                    binding.tvFocalValue.text = "${focalLength.toInt()} mm"
                } else if (hasEquiv) {
                    binding.tvFocalLabel.text = "等效焦距"
                    binding.tvFocalValue.text = "${equivFocal} mm"
                } else {
                    binding.tvFocalLabel.text = "焦距"
                    binding.tvFocalValue.text = "${focalLength.toInt()} mm"
                }
            }
            updateFocalDisplay()
            binding.tvFocalValue.setOnClickListener {
                showPhysicalFocal = !showPhysicalFocal
                updateFocalDisplay()
            }
        } else {
            binding.tvFocalLabel.text = "焦距"
            binding.tvFocalValue.text = null
            binding.tvFocalValue.setOnClickListener(null)
        }

        if (exposureComp != null) {
            val sign = if (exposureComp >= 0f) "+" else ""
            binding.tvExposureCompValue.text = "${sign}${String.format("%.2f", exposureComp)} EV"
        } else {
            binding.tvExposureCompValue.text = null
        }

        if (!meteringMode.isNullOrBlank()) {
            binding.tvMeteringModeValue.text = resolveMeteringMode(meteringMode)
        } else {
            binding.tvMeteringModeValue.text = null
        }

        // 如果没有任何曝光参数，隐藏整个卡片
        val hasExposure = (iso != null && iso > 0) ||
                (fNumber != null && fNumber > 0f) ||
                (shutterSpeed != null && shutterSpeed > 0f) ||
                (focalLength != null && focalLength > 0f) ||
                exposureComp != null ||
                !meteringMode.isNullOrBlank()
        if (!hasExposure) {
            binding.cardExposure.visibility = View.GONE
        }

        // 位置信息（逆地理编码优先）
        val lat = entity.latitude
        val lng = entity.longitude
        if (lat != null && lng != null && lat != 0.0 && lng != 0.0) {
            displayLocation(lat, lng, entity.locationAddress)
        } else {
            binding.cardLocation.visibility = View.GONE
        }

        // 照片风格 + LUT
        val photoStyle = entity.photoStyle?.trim()?.takeIf { it.isNotBlank() }
        val lut1Text = formatLutText(entity.lut1, entity.lut1opacity)
        val lut2Text = formatLutText(entity.lut2, entity.lut2opacity)
        val hasPhotoStyle = photoStyle != null
        val hasLut = lut1Text != null || lut2Text != null
        if (hasPhotoStyle || hasLut) {
            binding.cardPhotoStyle.visibility = View.VISIBLE
            if (photoStyle != null) {
                binding.styleRow.visibility = View.VISIBLE
                binding.tvPhotoStyleLabel.visibility = View.VISIBLE
                binding.tvPhotoStyleValue.visibility = View.VISIBLE
                binding.tvPhotoStyleValue.text = photoStyle
            } else {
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
            } else {
                binding.rowLuts.visibility = View.GONE
            }
        } else {
            binding.rowLuts.visibility = View.GONE
            binding.cardPhotoStyle.visibility = View.GONE
        }
        syncSplitVisibility()
    }

    /**
     * 组合 LUT 名称与透明度（0-100 百分比）显示文本
     * 仅有名称时返回原名，名称缺省时返回 null
     */
    private fun formatLutText(name: String?, opacity: Int?): String? {
        val trimmed = name?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val percent = opacity?.takeIf { it in 0..100 }
        return if (percent != null) "$trimmed ($percent%)" else trimmed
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

    private fun resolveMeteringMode(mode: String): String {
        if (!isChineseLocale()) return mode
        return when (mode) {
            "Unknown" -> "未知"
            "Average" -> "平均"
            "Center weighted average" -> "中央重点"
            "Spot" -> "点"
            "Multi-spot" -> "多点"
            "Multi-segment" -> "多分区"
            "Partial" -> "局部"
            "(Other)" -> "其他"
            else -> mode
        }
    }

    private fun resolveFormatName(mimeType: String): String {
        return when {
            mimeType == "image/jpeg" -> "JPG"
            mimeType == "image/png" -> "PNG"
            mimeType == "image/gif" -> "GIF"
            mimeType == "image/webp" -> "WebP"
            mimeType == "image/avif" -> "AVIF"
            mimeType == "image/heic" -> "HEIC"
            mimeType == "image/heif" -> "HEIF"
            mimeType == "image/bmp" || mimeType == "image/x-ms-bmp" -> "BMP"
            mimeType == "image/x-adobe-dng" -> "DNG"
            mimeType == "image/x-sony-arw" -> "ARW"
            mimeType == "image/x-canon-cr2" -> "CR2"
            mimeType == "image/x-canon-cr3" -> "CR3"
            mimeType == "image/x-nikon-nef" -> "NEF"
            mimeType == "image/x-olympus-orf" -> "ORF"
            mimeType == "image/x-panasonic-rw2" -> "RW2"
            mimeType.startsWith("video/") -> "视频"
            mimeType.startsWith("image/x-") -> "RAW"
            else -> mimeType.substringAfterLast("/").uppercase()
        }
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

    private fun decimalToDms(decimal: Double): String {
        val degrees = decimal.toInt()
        val minutesFull = (decimal - degrees) * 60
        val minutes = minutesFull.toInt()
        val seconds = (minutesFull - minutes) * 60
        return "${degrees}°${minutes}'${String.format("%.1f", seconds)}\""
    }

    private fun showLocationText(text: String, lat: Double, lng: Double) {
        binding.tvLocationCoords.text = text
        val openMap = View.OnClickListener { openInMap(lat, lng) }
        binding.tvLocationCoords.setOnClickListener(openMap)
        binding.cardLocation.setOnClickListener(openMap)
    }

    private fun buildDmsText(lat: Double, lng: Double): String {
        val latStr = decimalToDms(lat) + if (lat >= 0) " N" else " S"
        val lngStr = decimalToDms(lng) + if (lng >= 0) " E" else " W"
        return "$latStr  $lngStr"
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
            showLocationText(buildDmsText(lat, lng), lat, lng)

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
                Uri.parse("androidamap://viewMap?lat=$lat&lon=$lng&dev=1")).also {
                it.setPackage("com.autonavi.minimap")
                intents.add(it)
            }

            // 腾讯 — WGS-84（原始值）
            Intent(Intent.ACTION_VIEW,
                Uri.parse("qqmap://map/geocoder?coord=$lat,$lng&referer=StarGallery")).also {
                it.setPackage("com.tencent.map")
                intents.add(it)
            }

            // 百度 — WGS-84（原始值）
            Intent(Intent.ACTION_VIEW,
                Uri.parse("baidumap://map/geocoder?location=$lat,$lng")).also {
                it.setPackage("com.baidu.BaiduMap")
                intents.add(it)
            }

            // 谷歌 — GCJ-02
            Intent(Intent.ACTION_VIEW,
                Uri.parse("geo:$gcjLat,$gcjLng?q=$gcjLat,$gcjLng")).also {
                it.setPackage("com.google.android.apps.maps")
                intents.add(it)
            }

            // 兜底 — WGS-84（RFC geo: URI 标准）
            val fallback = Intent(Intent.ACTION_VIEW,
                Uri.parse("geo:$lat,$lng?q=$lat,$lng"))

            val chooser = Intent.createChooser(fallback, "选择地图")
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, intents.toTypedArray())
            startActivity(chooser)
        } catch (_: Exception) {
            // 没有地图应用
        }
    }

    private fun formatFileSize(size: Long): String {
        if (size <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt()
        return DecimalFormat("#,##0.#").format(size / Math.pow(1024.0, digitGroups.toDouble())) + " " + units[digitGroups]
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
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val sheet = dlg.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        if (sheet != null) {
            val transparent = ColorDrawable(Color.TRANSPARENT)
            sheet.background = null
            sheet.foreground = null
            (sheet.parent as? View)?.background = transparent
        }
        dlg.findViewById<View>(com.google.android.material.R.id.container)
            ?.background = ColorDrawable(Color.TRANSPARENT)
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
    }

    override fun onDestroyView() {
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

        /** 卡片最大宽度（dp）：竖屏保持原样，横屏收窄以免横贯屏幕 */
        private const val PORTRAIT_SHEET_MAX_WIDTH_DP = 640
        private const val LANDSCAPE_SHEET_MAX_WIDTH_DP = 520

        fun newInstance(photo: Photo): PhotoInfoBottomSheet {
            return PhotoInfoBottomSheet().apply {
                arguments = Bundle().apply { putParcelable(ARG_PHOTO, photo) }
            }
        }
    }
}
