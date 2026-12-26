package com.gxstar.stargallery.data.local.hdr

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri

/**
 * 扫描期 HDR 标签检测（轻量实现）。
 *
 * 当前只识别 JPEG 容器里的 Ultra HDR gainmap XMP 标记，供扫描入库写入
 * `PhotoEntity.isHdr`（列表 HDR 角标、信息卡 HDR 徽章使用）。
 * HEIC / AVIF / JXL 的 HDR 内容由详情页按解码后的位图属性判断，不走这里。
 *
 * 说明：此前 MediaScanner 与 ExifExtractor 各有一份相同的 detectUltraHdr 实现，
 * 现统一收敛到本类，行为保持不变（读文件前 128KB 查找 "hdr-gain-map"）。
 */
object HdrDetector {

    private const val XMP_GAINMAP_MARKER = "hdr-gain-map"
    private const val SCAN_BYTES = 128 * 1024

    fun detectJpegGainmap(context: Context, uriString: String): Boolean {
        return try {
            val uri = uriString.toUri()
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArray(SCAN_BYTES)
                val bytesRead = stream.read(buffer)
                bytesRead > 0 && String(buffer, 0, bytesRead, Charsets.ISO_8859_1)
                    .contains(XMP_GAINMAP_MARKER)
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun detectJpegGainmap(context: Context, uri: Uri): Boolean =
        detectJpegGainmap(context, uri.toString())
}
