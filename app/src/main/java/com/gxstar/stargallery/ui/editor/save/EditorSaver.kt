package com.gxstar.stargallery.ui.editor.save

import android.content.Context
import android.content.ContentUris
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.gxstar.stargallery.data.local.scanner.MediaScanner
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.data.repository.MediaRepository
import com.gxstar.stargallery.ui.editor.lut.Lut3D
import com.gxstar.stargallery.ui.editor.lut.LutAtlasData
import com.gxstar.stargallery.ui.editor.model.EditState
import com.gxstar.stargallery.ui.editor.render.EditExporter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 保存编辑结果：完全复用现有的占位 → 写入 → EXIF → finalize → 入库链路。
 *
 * 关键保证：
 * - 永远另存新副本（`EDIT_<ts>.jpg`，同相册），不动原图；
 * - 统一输出 SDR sRGB JPEG（质量 95），EXIF 复制后**强制覆盖** ColorSpace=sRGB、Software；
 * - 失败 / 取消 / 异常一律删除 IS_PENDING 占位，避免幽灵图；
 * - 成功后 `syncSpecificPhotos(newId)` 让新图立即进 Room/网格，并返回新 id 供回传。
 */
@Singleton
class EditorSaver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mediaRepository: MediaRepository,
    private val mediaScanner: MediaScanner
) {

    sealed class Result {
        data class Saved(val newPhotoId: Long, val width: Int, val height: Int) : Result()
        data class Failed(val message: String?) : Result()
        data object Cancelled : Result()
    }

    suspend fun save(
        photo: Photo,
        state: EditState,
        lut: Lut3D?,
        lutAtlas: LutAtlasData?,
        onProgress: (Int) -> Unit = {}
    ): Result = withContext(Dispatchers.IO) {
        saveInternal(photo, state, lut, lutAtlas, onProgress)
    }

    private suspend fun saveInternal(
        photo: Photo,
        state: EditState,
        lut: Lut3D?,
        lutAtlas: LutAtlasData?,
        onProgress: (Int) -> Unit
    ): Result {
        var destUri: Uri? = null
        var finalized = false
        try {
            onProgress(5)
            val uri = mediaRepository.createImageCopyPlaceholder(photo)
                ?: return Result.Failed("create placeholder failed")
            destUri = uri

            var outW = 0
            var outH = 0
            val exported = try {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    val result = EditExporter.exportJpeg(
                        context = context,
                        photo = photo,
                        state = state,
                        lut = lut,
                        lutAtlas = lutAtlas,
                        outputStream = output,
                        onProgress = { p -> onProgress(5 + (p * 75 / 100)) }
                    )
                    if (result != null) {
                        outW = result.width
                        outH = result.height
                    }
                    result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "export write failed", e)
                null
            }
            if (exported == null || outW <= 0 || outH <= 0) {
                return Result.Failed("export failed")
            }

            onProgress(85)
            // 复制源 EXIF（该方法内部会写 ORIENTATION=1 与新的宽高）
            mediaRepository.copyAllExif(photo.uri, uri, outW, outH)
            // 覆盖色彩空间与软件标签：导出是 sRGB，不能沿用源图的 P3/未标定标记
            overrideColorSpaceAndSoftware(uri)

            onProgress(92)
            if (!mediaRepository.finalizeImageCopy(uri)) {
                return Result.Failed("finalize failed")
            }
            finalized = true

            val newId = runCatching { ContentUris.parseId(uri) }.getOrDefault(-1L)
            if (newId > 0) {
                try {
                    mediaScanner.syncSpecificPhotos(listOf(newId))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "syncSpecificPhotos failed newId=$newId", e)
                }
            }
            onProgress(100)
            return if (newId > 0) {
                Result.Saved(newId, outW, outH)
            } else {
                Result.Failed("invalid new photo id")
            }
        } catch (e: CancellationException) {
            Log.d(TAG, "save cancelled")
            return Result.Cancelled
        } catch (e: Exception) {
            Log.w(TAG, "save failed", e)
            return Result.Failed(e.message)
        } finally {
            if (!finalized && destUri != null) {
                withContext(NonCancellable) {
                    try {
                        mediaRepository.deletePlaceholder(destUri)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun overrideColorSpaceAndSoftware(destUri: Uri) {
        try {
            context.contentResolver.openFileDescriptor(destUri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_COLOR_SPACE, "1") // 1 = sRGB
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, SOFTWARE_TAG)
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            Log.w(TAG, "override exif failed", e)
        }
    }

    companion object {
        private const val TAG = "EditorSaver"
        const val SOFTWARE_TAG = "StarGallery Edit"
    }
}
