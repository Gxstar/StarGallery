package com.gxstar.stargallery.ui.editor.render

import android.graphics.Bitmap
import android.graphics.BitmapShader
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.util.Log
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.ui.editor.crop.CropGeometryOps
import com.gxstar.stargallery.ui.editor.lut.Lut3D
import com.gxstar.stargallery.ui.editor.lut.LutAtlasData
import com.gxstar.stargallery.ui.editor.model.EditState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.OutputStream

/**
 * 导出器：统一输出 8-bit sRGB JPEG（质量 95）。
 *
 * 主路径：GPU 离屏（HardwareRenderer + RenderNode + ImageReader），几何与调色在同一次 GPU pass 内完成
 *        （直接复用预览那份 AGSL；对应尺寸 ≤4096 且 ≤16MP）。
 * 兜底：CPU 分块逐像素实现（与 shader 等价的 [ColorMath]），用于 GPU 失败或超大尺寸。
 */
object EditExporter {

    private const val TAG = "EditExporter"
    const val JPEG_QUALITY = 95

    private const val GPU_MAX_DIM = 4096
    private const val GPU_MAX_PIXELS = 16_000_000L

    private const val MAX_SYNC_ATTEMPTS = 5
    private const val MAX_IMAGE_POLLS = 60
    private const val IMAGE_POLL_INTERVAL_MS = 16L

    data class ExportOutput(val width: Int, val height: Int, val usedCpu: Boolean)

    /**
     * @return 成功返回输出尺寸与路径信息；任何失败返回 null（调用方负责删除占位）。
     */
    suspend fun exportJpeg(
        context: android.content.Context,
        photo: Photo,
        state: EditState,
        lut: Lut3D?,
        lutAtlas: LutAtlasData?,
        outputStream: OutputStream,
        onProgress: (Int) -> Unit = {}
    ): ExportOutput? = withContext(Dispatchers.IO) {
        val full = EditImageDecoder.decodeFull(context, photo) ?: return@withContext null
        try {
            onProgress(30)
            currentCoroutineContext().ensureActive()

            val outSize = CropGeometryOps.outputSize(full.width, full.height, state.geometry)
            val outW = outSize.width
            val outH = outSize.height
            val lutStrength = state.lut?.strength ?: 0f

            // 选了 LUT 但图集尚未就绪时不能走 GPU（否则会丢 LUT），交给 CPU 兜底
            val lutAtlasReady = state.lut == null || lutAtlas != null
            val canUseGpu = lutAtlasReady &&
                outW <= GPU_MAX_DIM && outH <= GPU_MAX_DIM &&
                outW.toLong() * outH.toLong() <= GPU_MAX_PIXELS

            var result: ExportOutput? = null
            if (canUseGpu) {
                result = tryGpuExport(full, state, lutAtlas, lutStrength, outW, outH, outputStream, onProgress)
                if (result == null) Log.w(TAG, "GPU export failed, fallback to CPU (${outW}x$outH)")
            }
            if (result == null) {
                currentCoroutineContext().ensureActive()
                result = cpuExport(full, state, lut, lutStrength, outW, outH, outputStream, onProgress)
            }
            onProgress(100)
            result
        } finally {
            full.recycle()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // GPU 路径
    // ---------------------------------------------------------------------------------------------

    private fun tryGpuExport(
        full: Bitmap,
        state: EditState,
        lutAtlas: LutAtlasData?,
        lutStrength: Float,
        outW: Int,
        outH: Int,
        outputStream: OutputStream,
        onProgress: (Int) -> Unit
    ): ExportOutput? {
        var renderer: HardwareRenderer? = null
        var reader: ImageReader? = null
        var node: RenderNode? = null
        var image: android.media.Image? = null
        var pixelsBitmap: Bitmap? = null
        try {
            // 1) RenderNode：把源图通过几何矩阵绘制到输出尺寸
            val rn = RenderNode("PhotoEditorExport")
            rn.setPosition(0, 0, outW, outH)
            val canvas = rn.beginRecording(outW, outH)
            canvas.drawColor(Color.WHITE)
            val matrix = EditorBitmapOps.composeSourceToOutput(full.width, full.height, state.geometry, outW, outH)
            canvas.drawBitmap(full, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
            rn.endRecording()
            node = rn

            // 2) 调色 shader 挂到 RenderNode 上（与预览同一份 AGSL）
            val shader: RuntimeShader = EditorShader.createRuntimeShader()
            val fallback = createFallbackLutShader()
            EditorShader.bind(shader, state.adjustments, lutAtlas, lutStrength, fallback)
            if (!rn.setRenderEffect(EditorShader.createEffect(shader))) {
                Log.w(TAG, "RenderNode.setRenderEffect returned false")
                return null
            }

            // 3) 离屏渲染到 ImageReader
            val ir = ImageReader.newInstance(
                outW, outH, PixelFormat.RGBA_8888, 2,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                    HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or
                    HardwareBuffer.USAGE_CPU_READ_OFTEN
            )
            reader = ir

            val hr = HardwareRenderer()
            hr.setName("PhotoEditorExport")
            hr.setOpaque(true)
            hr.setSurface(ir.surface)
            hr.setContentRoot(rn)
            renderer = hr

            onProgress(45)
            var status = HardwareRenderer.SYNC_FRAME_DROPPED
            for (attempt in 0 until MAX_SYNC_ATTEMPTS) {
                val request = hr.createRenderRequest()
                request.setWaitForPresent(true)
                status = request.syncAndDraw()
                if (status == HardwareRenderer.SYNC_OK) break
                Log.d(TAG, "syncAndDraw status=$status attempt=$attempt")
                // FRAME_DROPPED 通常代表本 vsync 槽已被占用：等下一帧再试，避免连续空转
                Thread.sleep(IMAGE_POLL_INTERVAL_MS)
            }
            if (status != HardwareRenderer.SYNC_OK) {
                Log.w(TAG, "GPU render failed: status=$status")
                return null
            }

            onProgress(65)
            var poll = 0
            while (image == null && poll < MAX_IMAGE_POLLS) {
                image = ir.acquireNextImage()
                if (image == null) Thread.sleep(IMAGE_POLL_INTERVAL_MS)
                poll++
            }
            val img = image ?: run {
                Log.w(TAG, "acquireNextImage timed out")
                return null
            }

            // 4) Image → Bitmap（RGBA_8888 与 ARGB_8888 内存布局一致）
            val plane = img.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * outW
            val bmpWidth = outW + rowPadding / pixelStride
            val bmp = createBitmap(bmpWidth, outH, Bitmap.Config.ARGB_8888)
            pixelsBitmap = bmp
            bmp.copyPixelsFromBuffer(buffer)

            val finalBmp: Bitmap = if (bmpWidth != outW) {
                Bitmap.createBitmap(bmp, 0, 0, outW, outH)
            } else {
                bmp
            }

            onProgress(85)
            val ok = finalBmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, outputStream)
            if (finalBmp != bmp) finalBmp.recycle()
            if (!ok) {
                Log.w(TAG, "JPEG compress returned false")
                return null
            }
            return ExportOutput(outW, outH, usedCpu = false)
        } catch (e: Exception) {
            Log.w(TAG, "GPU export exception", e)
            return null
        } finally {
            try { image?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            try { renderer?.destroy() } catch (_: Exception) {}
            try { pixelsBitmap?.recycle() } catch (_: Exception) {}
            try { node?.discardDisplayList() } catch (_: Exception) {}
        }
    }

    private fun createFallbackLutShader(): Shader {
        val bmp = createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        bmp[0, 0] = Color.BLACK
        return BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }

    // ---------------------------------------------------------------------------------------------
    // CPU 兜底路径
    // ---------------------------------------------------------------------------------------------

    private suspend fun cpuExport(
        full: Bitmap,
        state: EditState,
        lut: Lut3D?,
        lutStrength: Float,
        outW: Int,
        outH: Int,
        outputStream: OutputStream,
        onProgress: (Int) -> Unit
    ): ExportOutput? {
        var out: Bitmap? = null
        try {
            currentCoroutineContext().ensureActive()
            val bmp = createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            out = bmp
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val matrix = EditorBitmapOps.composeSourceToOutput(full.width, full.height, state.geometry, outW, outH)
            canvas.drawBitmap(full, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
            onProgress(45)

            CpuEditRenderer.applyInPlace(
                bmp,
                state.adjustments,
                lut,
                if (lut != null) lutStrength else 0f
            )
            currentCoroutineContext().ensureActive()
            onProgress(85)

            val ok = bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, outputStream)
            if (!ok) {
                Log.w(TAG, "CPU JPEG compress returned false")
                return null
            }
            return ExportOutput(outW, outH, usedCpu = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "CPU export exception", e)
            return null
        } finally {
            try { out?.recycle() } catch (_: Exception) {}
        }
    }
}
