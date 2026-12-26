package com.gxstar.stargallery.ui.common

import android.graphics.Bitmap
import android.util.Log
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlResizeFilter
import com.awxkee.jxlcoder.PreferredColorConfig
import com.awxkee.jxlcoder.ScaleMode
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.gxstar.stargallery.R
import com.gxstar.stargallery.data.local.ThumbnailManager
import com.gxstar.stargallery.data.local.thumbnailManager
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.databinding.ItemPhotoBinding
import com.radzivon.bartoshyk.avif.coder.HeifCoder
import com.radzivon.bartoshyk.avif.coder.PreferredColorConfig as AvifColorConfig
import com.radzivon.bartoshyk.avif.coder.ScaleMode as AvifScaleMode
import com.radzivon.bartoshyk.avif.coder.ScalingQuality as AvifScalingQuality
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Unified ViewHolder for displaying photos in a grid.
 *
 * Supports:
 * - Item size configuration
 * - Selection mode (multi-select with visual feedback)
 * - Optional indicators: video, favorite, RAW format
 * - Click/long-click handling with selection mode support
 */
class PhotoGridViewHolder(
    private val binding: ItemPhotoBinding,
    private val itemSizeProvider: () -> Int,
    private val onPhotoClick: (Photo) -> Unit,
    private val onPhotoLongClick: (Int) -> Unit,
    private val isSelectionModeProvider: () -> Boolean,
    private val isSelectedProvider: (Int) -> Boolean,
    private val config: ViewHolderConfig = ViewHolderConfig.DEFAULT
) : RecyclerView.ViewHolder(binding.root) {

    private var currentPhoto: Photo? = null
    private var isClickProcessing = false
    private var directThumbJob: Job? = null
    private var thumbRequestJob: Job? = null

    fun bind(photo: Photo, position: Int) {
        directThumbJob?.cancel()
        thumbRequestJob?.cancel()
        currentPhoto = photo
        isClickProcessing = false

        val isSelectionMode = isSelectionModeProvider()
        val isSelected = isSelectedProvider(position)

        loadImage(photo)
        updateSelectionUI(isSelectionMode, isSelected, photo)

        // Only apply size if parent has not already set it via layout params
        if (config.fixedSize) {
            binding.root.layoutParams.width = config.itemSize
            binding.root.layoutParams.height = config.itemSize
        }

        binding.photoContainer.setOnClickListener {
            if (isClickProcessing && config.useClickProcessing) {
                isClickProcessing = false
                return@setOnClickListener
            }
            onPhotoClick(photo)
        }

        binding.photoContainer.setOnLongClickListener {
            if (config.useClickProcessing) {
                isClickProcessing = true
            }
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onPhotoLongClick(pos)
            }
            true
        }
    }

    fun updateSelectionState(position: Int) {
        val isSelectionMode = isSelectionModeProvider()
        val isSelected = isSelectedProvider(position)
        val photo = currentPhoto ?: return
        updateSelectionUI(isSelectionMode, isSelected, photo)
    }

    private fun loadImage(photo: Photo) {
        thumbRequestJob?.cancel()
        val itemSize = itemSizeProvider()
        val ctx = binding.ivPhoto.context

        // 缩略图缓存按 id 确定性推导（不依赖数据库 thumbnailPath），存在即直接加载
        val thumbFile = ThumbnailManager.cachedFile(ctx, photo.id)
        if (thumbFile != null) {
            loadThumbFile(thumbFile, itemSize)
            return
        }

        // RAW（image/x-*）不生成缩略图，沿用原图加载
        if (!photo.isJxl && !photo.isAvif && photo.mimeType.startsWith("image/x-")) {
            loadOriginal(photo, itemSize)
            return
        }

        // 无缓存：先占位（不再直接解码原图——HEIC/HDR 原图慢且可能失败显示错图），
        // 按需生成缩略图，完成后只替换当前这一格
        Glide.with(ctx).clear(binding.ivPhoto)
        binding.ivPhoto.setImageResource(R.drawable.ic_photo_placeholder)
        thumbRequestJob = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob()).launch {
            val path = try {
                withContext(Dispatchers.IO) {
                    ctx.thumbnailManager().generateThumbnailForUi(
                        photo.uri, photo.id, photo.mimeType, photo.displayName
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("PhotoGrid", "on-demand thumbnail failed ${photo.uri}", e)
                null
            }
            if (currentPhoto?.id != photo.id || bindingAdapterPosition == RecyclerView.NO_POSITION) {
                return@launch
            }
            val file = path?.let { File(it) }
            when {
                file != null && file.exists() -> loadThumbFile(file, itemSize)
                photo.isJxl || photo.isAvif -> loadDirectThumbnail(photo, itemSize)
                else -> Unit
            }
        }
    }

    private fun loadThumbFile(file: File, itemSize: Int) {
        val ctx = binding.ivPhoto.context
        val requestBuilder = Glide.with(ctx)
            .load(file)
            .placeholder(R.drawable.ic_photo_placeholder)
            .error(R.drawable.ic_photo_placeholder)
            .centerCrop()
            .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
            .skipMemoryCache(false)
            .dontAnimate()
        if (itemSize > 0) {
            requestBuilder.override(itemSize, itemSize)
        }
        requestBuilder.into(binding.ivPhoto)
    }

    private fun loadOriginal(photo: Photo, itemSize: Int) {
        val ctx = binding.ivPhoto.context
        val requestBuilder = Glide.with(ctx)
            .load(photo.uri)
            .placeholder(R.drawable.ic_photo_placeholder)
            .error(R.drawable.ic_photo_error)
            .centerCrop()
            .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
            .skipMemoryCache(false)
            .dontAnimate()
        if (itemSize > 0) {
            requestBuilder.override(itemSize, itemSize)
        }
        requestBuilder.into(binding.ivPhoto)
    }

    /**
     * JXL/AVIF 无缩略图缓存时的直连解码兜底（同详情页模式）：
     * 核心库读字节流解码小图，绕开 Glide 对 content:// Uri 的不可靠路径。
     * DEFAULT 配置自动选位深（16-bit JXL / 10-bit AVIF → RGBA_F16），统一转 8-bit 显示。
     */
    private fun loadDirectThumbnail(photo: Photo, targetSize: Int) {
        directThumbJob?.cancel()
        directThumbJob = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob()).launch {
            val size = if (targetSize > 0) targetSize.coerceAtMost(1024) else 256
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    binding.ivPhoto.context.contentResolver.openInputStream(photo.uri)?.use { stream ->
                        val bytes = stream.readBytes()
                        val bmp = if (photo.isJxl) {
                            JxlCoder.decodeSampled(
                                bytes, size, size,
                                PreferredColorConfig.DEFAULT,
                                ScaleMode.FIT,
                                JxlResizeFilter.CATMULL_ROM
                            )
                        } else {
                            HeifCoder().decodeSampled(
                                bytes, size, size,
                                AvifColorConfig.DEFAULT,
                                AvifScaleMode.FIT,
                                AvifScalingQuality.DEFAULT
                            )
                        }
                        if (bmp.config != Bitmap.Config.ARGB_8888) {
                            val converted = bmp.copy(Bitmap.Config.ARGB_8888, false)
                            bmp.recycle()
                            converted
                        } else {
                            bmp
                        }
                    }
                } catch (e: Exception) {
                    Log.e("PhotoGrid", "Direct thumb decode failed ${photo.uri} mime=${photo.mimeType}", e)
                    null
                }
            }
            // 防错位：仅当仍是当前 photo 且 ViewHolder 还在网格中才设置
            if (bitmap != null && currentPhoto?.id == photo.id && bindingAdapterPosition != RecyclerView.NO_POSITION) {
                binding.ivPhoto.setImageBitmap(bitmap)
            } else {
                bitmap?.recycle()
            }
        }
    }

    private fun updateSelectionUI(isSelectionMode: Boolean, isSelected: Boolean, photo: Photo) {
        if (isSelectionMode) {
            binding.ivSelected.visibility = View.VISIBLE
            binding.selectionOverlay.visibility = if (isSelected) View.VISIBLE else View.GONE
            binding.ivSelected.setImageResource(
                if (isSelected) R.drawable.ic_selected_filled else R.drawable.ic_selected
            )
            binding.ivPhoto.alpha = if (isSelected) 0.7f else 1.0f
            // Hide status indicators during selection
            binding.ivFavorite.visibility = View.GONE
            binding.ivVideoIndicator.visibility = View.GONE
            binding.tvFormatTag.visibility = View.GONE
            binding.ivHdrTag.visibility = View.GONE
            binding.tvExpirationTag.visibility = View.GONE
        } else {
            binding.ivSelected.visibility = View.GONE
            binding.selectionOverlay.visibility = View.GONE
            binding.ivPhoto.alpha = 1.0f

            // Show status indicators based on config
            if (config.showFavorite) {
                binding.ivFavorite.visibility = if (photo.isFavorite) View.VISIBLE else View.GONE
            } else {
                binding.ivFavorite.visibility = View.GONE
            }

            if (config.showVideoIndicator) {
                binding.ivVideoIndicator.visibility = if (photo.isVideo) View.VISIBLE else View.GONE
            } else {
                binding.ivVideoIndicator.visibility = View.GONE
            }

            if (config.showFormatTag && photo.isRaw) {
                binding.tvFormatTag.visibility = View.VISIBLE
                binding.tvFormatTag.text = "RAW"
            } else {
                binding.tvFormatTag.visibility = View.GONE
            }

            if (config.showHdrTag && photo.isHdr) {
                binding.ivHdrTag.visibility = View.VISIBLE
            } else {
                binding.ivHdrTag.visibility = View.GONE
            }

            if (config.showExpirationTag && photo.dateExpiration > 0) {
                val remainingDays = (photo.dateExpiration - System.currentTimeMillis()) / (24 * 60 * 60 * 1000)
                when {
                    remainingDays > 1 -> binding.tvExpirationTag.text = "剩${remainingDays}天"
                    remainingDays == 1L -> binding.tvExpirationTag.text = "明天删除"
                    remainingDays == 0L -> binding.tvExpirationTag.text = "今天删除"
                    else -> binding.tvExpirationTag.text = "已过期"
                }
                binding.tvExpirationTag.visibility = View.VISIBLE
            } else {
                binding.tvExpirationTag.visibility = View.GONE
            }
        }
    }

    data class ViewHolderConfig(
        val fixedSize: Boolean = false,
        val itemSize: Int = 0,
        val useClickProcessing: Boolean = true,
        val showFavorite: Boolean = true,
        val showVideoIndicator: Boolean = true,
        val showFormatTag: Boolean = true,
        val showExpirationTag: Boolean = false,
        val showHdrTag: Boolean = true
    ) {
        companion object {
            val DEFAULT = ViewHolderConfig()
        }
    }
}