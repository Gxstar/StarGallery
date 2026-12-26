package com.gxstar.stargallery.data.local

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import com.bumptech.glide.Glide
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ThumbnailManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "ThumbnailManager"
        // 旧缓存目录（缩略图被压成正方形的那版），升级后一次性清理
        private const val THUMBNAIL_DIR_OLD = "thumbnails"
        private const val THUMBNAIL_DIR = "thumbnails_v2"
        private const val THUMBNAIL_SIZE = 512   // 长边目标尺寸（保持原图比例，不再压成正方形）
        private const val THUMBNAIL_QUALITY = 85

        /**
         * 按 photoId 确定性推导缓存文件（存在才返回）。
         * 供 UI 层（网格/胶片条/预加载）直接判断缩略图是否已就绪，不再依赖数据库 thumbnailPath 列。
         */
        fun cachedFile(context: Context, photoId: Long): File? {
            val file = File(File(context.cacheDir, THUMBNAIL_DIR), "$photoId.jpg")
            return if (file.exists()) file else null
        }
    }

    init {
        migrateOldCache()
    }

    private val cacheDir: File
        get() = File(context.cacheDir, THUMBNAIL_DIR).also { it.mkdirs() }

    // 清理旧版本缓存目录（缩略图被拉伸变形那一版），避免旧畸形图继续被读取
    private fun migrateOldCache() {
        val old = File(context.cacheDir, THUMBNAIL_DIR_OLD)
        if (old.exists() && old.isDirectory) {
            old.deleteRecursively()
        }
    }

    fun getThumbnailFile(photoId: Long): File? {
        val file = thumbnailFileFor(photoId)
        return if (file.exists()) file else null
    }

    /** 当前版本下某照片的缩略图文件（不论是否存在），用于判断是否需要重新生成 */
    fun thumbnailFileFor(photoId: Long): File = File(cacheDir, "$photoId.jpg")

    /** 同一 photoId 的生成互斥（后台批量与 UI 按需可能同时命中同一张） */
    private val generationLocks = ConcurrentHashMap<Long, Mutex>()

    /** UI 按需生成的并发上限（快速滑动时避免大量解码同时开跑） */
    private val uiGate = Semaphore(2)

    /**
     * 生成缩略图缓存（已存在直接复用；同一 photoId 串行，避免重复解码与并发写同一文件）
     */
    suspend fun generateThumbnail(
        uri: Uri,
        photoId: Long,
        mimeType: String,
        displayName: String? = null
    ): String? = withContext(Dispatchers.IO) {
        val existing = thumbnailFileFor(photoId)
        if (existing.exists()) return@withContext existing.absolutePath
        val lock = generationLocks.computeIfAbsent(photoId) { Mutex() }
        lock.withLock {
            if (existing.exists()) return@withLock existing.absolutePath
            generateThumbnailLocked(uri, photoId, mimeType, displayName)
        }
    }

    /**
     * UI（网格/胶片条）按需生成：无缓存时优先补齐当前可见照片。
     * 并发上限 2，等待闸门期间可随本次绑定取消；与后台批量生成共用 per-id 互斥。
     */
    suspend fun generateThumbnailForUi(
        uri: Uri,
        photoId: Long,
        mimeType: String,
        displayName: String? = null
    ): String? = uiGate.withPermit {
        generateThumbnail(uri, photoId, mimeType, displayName)
    }

    private fun generateThumbnailLocked(uri: Uri, photoId: Long, mimeType: String, displayName: String?): String? {
        val ext = displayName?.substringAfterLast('.', "")?.lowercase() ?: ""
        // 使用与 Photo.isJxl 一致的双重判断：MIME + 扩展名兜底
        // MediaStore 不识别 .jxl，其 MIME 可能为 null/"image/*"/"image/x-jxl"，必须扩展名兜底
        val isJxl = mimeType == "image/jxl" || ext == "jxl"
        // AVIF 直连 libavif（原生/Glide 对 4:2:2/4:4:4 与 12-bit 失败，同 JXL 模式）
        val isAvif = mimeType == "image/avif" || ext == "avif"
        // 仅跳过 RAW 格式（image/x-*）；JXL/AVIF 例外（避免 image/x-jxl 被误拦）
        if (!isJxl && !isAvif && mimeType.startsWith("image/x-")) {
            return null
        }

        return try {
            val bitmap = when {
                isJxl -> decodeJxlThumbnail(uri)
                isAvif -> decodeAvifThumbnail(uri)
                else -> {
                    // 统一走 Glide 解码，使缩略图生成与图片加载共用同一解码链
                    Glide.with(context)
                        .asBitmap()
                        .load(uri)
                        .submit(THUMBNAIL_SIZE, THUMBNAIL_SIZE)
                        .get()
                }
            } ?: return null

            val file = thumbnailFileFor(photoId)
            val ok = file.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_QUALITY, out)
            }
            bitmap.recycle()

            if (!ok) {
                file.delete()
                null
            } else {
                file.absolutePath
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to generate thumbnail for $uri", e)
            null
        }
    }

    @androidx.annotation.WorkerThread
    private fun decodeJxlThumbnail(uri: Uri): android.graphics.Bitmap? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bytes = stream.readBytes()
                // DEFAULT：自动选择位深（RGBA_8888 对 16-bit JXL 源可能失败，同 AVIF 情况）
                val bmp = com.awxkee.jxlcoder.JxlCoder.decodeSampled(
                    bytes,
                    THUMBNAIL_SIZE,
                    THUMBNAIL_SIZE,
                    com.awxkee.jxlcoder.PreferredColorConfig.DEFAULT,
                    com.awxkee.jxlcoder.ScaleMode.FIT,
                    com.awxkee.jxlcoder.JxlResizeFilter.CATMULL_ROM
                )
                // 16-bit 源输出 RGBA_F16，统一转 ARGB_8888（F16 不支持 JPEG compress）
                if (bmp.config != android.graphics.Bitmap.Config.ARGB_8888) {
                    val converted = bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    bmp.recycle()
                    converted
                } else {
                    bmp
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "JXL decode failed for $uri", e)
            null
        }
    }

    @androidx.annotation.WorkerThread
    private fun decodeAvifThumbnail(uri: Uri): android.graphics.Bitmap? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bytes = stream.readBytes()
                // DEFAULT：自动选择色彩配置。RGBA_8888 对 10-bit HDR 源（4:2:2/4:4:4）
                // 会抛 CorruptedBitDepthException，导致无缩略图；DEFAULT 输出 RGBA_F16 后统一转 8-bit
                val bmp = com.radzivon.bartoshyk.avif.coder.HeifCoder().decodeSampled(
                    bytes,
                    THUMBNAIL_SIZE,
                    THUMBNAIL_SIZE,
                    com.radzivon.bartoshyk.avif.coder.PreferredColorConfig.DEFAULT,
                    com.radzivon.bartoshyk.avif.coder.ScaleMode.FIT,
                    com.radzivon.bartoshyk.avif.coder.ScalingQuality.DEFAULT
                )
                // 10-bit 源输出 RGBA_F16，缩略图统一转 ARGB_8888（F16 不支持 JPEG compress）
                if (bmp.config != android.graphics.Bitmap.Config.ARGB_8888) {
                    val converted = bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    bmp.recycle()
                    converted
                } else {
                    bmp
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "AVIF decode failed for $uri", e)
            null
        }
    }

    fun deleteThumbnail(photoId: Long) {
        thumbnailFileFor(photoId).delete()
    }

    fun deleteThumbnails(photoIds: Collection<Long>) {
        photoIds.forEach { deleteThumbnail(it) }
    }

    fun cleanupOrphanedThumbnails(validIds: Set<Long>) {
        cacheDir.listFiles()?.forEach { file ->
            val name = file.nameWithoutExtension
            val id = name.toLongOrNull()
            if (id == null || id !in validIds) {
                file.delete()
            }
        }
    }

    fun getThumbnailCount(): Int {
        return cacheDir.listFiles()?.size ?: 0
    }
}

/** 无注入点的 UI 层（网格 ViewHolder 等）获取 ThumbnailManager 的 Hilt 入口 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ThumbnailEntryPoint {
    fun thumbnailManager(): ThumbnailManager
}

fun Context.thumbnailManager(): ThumbnailManager =
    EntryPointAccessors.fromApplication(applicationContext, ThumbnailEntryPoint::class.java).thumbnailManager()
