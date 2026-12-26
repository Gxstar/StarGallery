package com.gxstar.stargallery.ui.editor.render

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlResizeFilter
import com.awxkee.jxlcoder.PreferredColorConfig as JxlColorConfig
import com.awxkee.jxlcoder.ScaleMode as JxlScaleMode
import com.gxstar.stargallery.data.model.Photo
import com.radzivon.bartoshyk.avif.coder.HeifCoder
import com.radzivon.bartoshyk.avif.coder.PreferredColorConfig as AvifColorConfig
import com.radzivon.bartoshyk.avif.coder.ScaleMode as AvifScaleMode
import com.radzivon.bartoshyk.avif.coder.ScalingQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 编辑页专用解码器：产出「upright、sRGB、8-bit ARGB_8888、白底合成（无 alpha）」的静态位图。
 *
 * 路线（复用项目已有解码库，不新增依赖）：
 * - 常规格式（JPEG/PNG/WebP/HEIC/BMP）：`ImageDecoder`，自动应用 EXIF 方向、强制 sRGB（HDR/gainmap 丢弃）；
 * - JXL：`JxlCoder` 字节流直解 + 手动 EXIF 方向补正；
 * - AVIF：`ImageDecoder` 优先（原生可解的 8-bit 4:2:0 走系统 tone-map），失败回退 `HeifCoder`（libavif）。
 *
 * 注意：不触碰详情页渲染管线（PhotoPageViewHolder / DecodePlanner / ZoomImage）。
 */
object EditImageDecoder {

    private const val TAG = "EditImageDecoder"

    /** 预览位图长边上限（内存/实时性平衡） */
    const val PREVIEW_MAX_DIM = 2048

    /** 全尺寸解码长边上限与像素上限（防 OOM；超出即等比缩小） */
    const val FULL_MAX_DIM = 8192
    const val FULL_MAX_PIXELS = 50_000_000L

    suspend fun decodePreview(context: Context, photo: Photo): Bitmap? = withContext(Dispatchers.IO) {
        decode(context, photo, PREVIEW_MAX_DIM, Long.MAX_VALUE)
    }

    suspend fun decodeFull(context: Context, photo: Photo): Bitmap? = withContext(Dispatchers.IO) {
        decode(context, photo, FULL_MAX_DIM, FULL_MAX_PIXELS)
    }

    private fun decode(context: Context, photo: Photo, maxDim: Int, maxPixels: Long): Bitmap? {
        val uri = photo.uri
        val ext = extensionOf(photo)
        val isJxl = photo.isJxl || ext == "jxl"
        val isAvif = photo.isAvif || ext == "avif"
        return try {
            when {
                isJxl -> decodeJxl(context, uri, maxDim, maxPixels)
                isAvif -> decodeAvif(context, uri, maxDim, maxPixels)
                else -> decodeNative(context, uri, maxDim, maxPixels)
            }
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "decode OOM uri=$uri", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "decode failed uri=$uri", e)
            null
        }
    }

    private fun extensionOf(photo: Photo): String {
        val name = photo.displayName ?: photo.uri.lastPathSegment ?: return ""
        return name.substringAfterLast('.', "").lowercase()
    }

    private fun decodeNative(context: Context, uri: Uri, maxDim: Int, maxPixels: Long): Bitmap? {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val raw = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val size = info.size
            val (tw, th) = fitSize(size.width, size.height, maxDim, maxPixels)
            if (tw != size.width || th != size.height) {
                decoder.setTargetSize(tw, th)
            }
        }
        return flattenAndNormalize(raw, context, uri, manualOrientation = false)
    }

    private fun decodeJxl(context: Context, uri: Uri, maxDim: Int, maxPixels: Long): Bitmap? {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val size = JxlCoder.getSize(bytes) ?: return null
        val (tw, th) = fitSize(size.width, size.height, maxDim, maxPixels)
        val raw = if (tw == size.width && th == size.height) {
            JxlCoder.decode(bytes, JxlColorConfig.DEFAULT, JxlScaleMode.FIT)
        } else {
            JxlCoder.decodeSampled(
                bytes, tw, th,
                JxlColorConfig.DEFAULT, JxlScaleMode.FIT, JxlResizeFilter.CATMULL_ROM
            )
        }
        return flattenAndNormalize(raw, context, uri, manualOrientation = true, rawBytesForExif = bytes)
    }

    private fun decodeAvif(context: Context, uri: Uri, maxDim: Int, maxPixels: Long): Bitmap? {
        // 原生 ImageDecoder 能解就优先走系统（自动处理方向与色彩管理）；失败再落 libavif
        try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            val native = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val s = info.size
                val (nw, nh) = fitSize(s.width, s.height, maxDim, maxPixels)
                if (nw != s.width || nh != s.height) decoder.setTargetSize(nw, nh)
            }
            return flattenAndNormalize(native, context, uri, manualOrientation = false)
        } catch (e: Exception) {
            Log.d(TAG, "native AVIF decode failed, fallback libavif: ${e.message}")
        }

        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val coder = HeifCoder()
        val size = coder.getSize(bytes) ?: return null
        val (tw, th) = fitSize(size.width, size.height, maxDim, maxPixels)
        val raw = coder.decodeSampled(
            bytes, tw, th,
            AvifColorConfig.DEFAULT, AvifScaleMode.FIT, ScalingQuality.DEFAULT
        )
        return flattenAndNormalize(raw, context, uri, manualOrientation = true, rawBytesForExif = bytes)
    }

    /** 等比适配到 [maxDim] 与 [maxPixels] 之内，返回目标像素尺寸 */
    fun fitSize(w: Int, h: Int, maxDim: Int, maxPixels: Long): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 1 to 1
        var scale = 1.0
        val longSide = maxOf(w, h)
        if (longSide > maxDim) scale = min(scale, maxDim.toDouble() / longSide)
        if (maxPixels < Long.MAX_VALUE) {
            val pixels = w.toDouble() * h.toDouble()
            if (pixels > maxPixels) scale = min(scale, sqrt(maxPixels.toDouble() / pixels))
        }
        if (scale >= 1.0) return w to h
        return (w * scale).roundToInt().coerceAtLeast(1) to (h * scale).roundToInt().coerceAtLeast(1)
    }

    /**
     * 统一出口：8-bit ARGB_8888、应用方向、白底合成（去掉 alpha）、sRGB。
     */
    private fun flattenAndNormalize(
        raw: Bitmap,
        context: Context,
        uri: Uri,
        manualOrientation: Boolean,
        rawBytesForExif: ByteArray? = null
    ): Bitmap {
        val orientation = if (!manualOrientation) {
            ExifInterface.ORIENTATION_NORMAL
        } else {
            readOrientation(context, uri, rawBytesForExif)
        }
        val needTransform = orientation != ExifInterface.ORIENTATION_NORMAL
        val needConvert = raw.config != Bitmap.Config.ARGB_8888
        val needFlatten = raw.hasAlpha()

        if (!needTransform && !needConvert && !needFlatten) {
            return raw
        }

        val swapDims = orientation in 5..8
        val outW = if (swapDims) raw.height else raw.width
        val outH = if (swapDims) raw.width else raw.height
        val dst = createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(dst)
        canvas.drawColor(Color.WHITE)

        val cm = Matrix()
        cm.postTranslate(-raw.width / 2f, -raw.height / 2f)
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> cm.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> cm.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> cm.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                cm.postRotate(90f); cm.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> cm.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                cm.postRotate(270f); cm.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> cm.postRotate(270f)
        }
        cm.postTranslate(outW / 2f, outH / 2f)
        canvas.drawBitmap(raw, cm, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))

        if (dst != raw) raw.recycle()
        return dst
    }

    private fun readOrientation(context: Context, uri: Uri, rawBytes: ByteArray?): Int {
        return try {
            val exif = if (rawBytes != null) {
                ExifInterface(ByteArrayInputStream(rawBytes))
            } else {
                context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
            }
            exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }
}
