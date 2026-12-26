package com.gxstar.stargallery.ui.detail

import java.text.DecimalFormat
import kotlin.math.log10
import kotlin.math.pow

/**
 * 照片信息面板的纯格式化函数（无 Android 依赖，可 JVM 单测）。
 *
 * 从 PhotoInfoBottomSheet 抽出，供数据库数据源与实时 EXIF 数据源共用同一套展示格式。
 */
object PhotoInfoFormatter {

    /** MIME → 短格式名（JPG / HEIC / RAW / 视频等） */
    fun resolveFormatName(mimeType: String): String = when {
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

    /** 文件体积，如 2.6 MB */
    fun formatFileSize(size: Long): String {
        if (size <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (log10(size.toDouble()) / log10(1024.0)).toInt()
            .coerceIn(0, units.lastIndex)
        return DecimalFormat("#,##0.#").format(size / 1024.0.pow(digitGroups)) + " " + units[digitGroups]
    }

    /** 组合 LUT 名称与 0-100 透明度；名称缺省返回 null */
    fun formatLutText(name: String?, opacity: Int?): String? {
        val trimmed = name?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val percent = opacity?.takeIf { it in 0..100 }
        return if (percent != null) "$trimmed ($percent%)" else trimmed
    }

    /** 相机品牌 + 型号去重拼接（型号已含品牌时不重复显示） */
    fun formatCameraDisplay(make: String?, model: String?): String? {
        val m = make?.trim()
        val md = model?.trim()
        return when {
            md.isNullOrBlank() && m.isNullOrBlank() -> null
            md.isNullOrBlank() -> m
            md.contains(m ?: "", ignoreCase = true) -> md
            !m.isNullOrBlank() -> "$m $md"
            else -> md
        }
    }

    /** 分辨率 + 像素数，如 4096 × 3072  •  12.6 MP */
    fun formatResolution(width: Int, height: Int): String {
        val mp = (width.toLong() * height.toLong()) / 1_000_000.0
        return "$width × $height  •  ${DecimalFormat("0.0").format(mp)} MP"
    }

    fun formatAperture(fNumber: Float): String = "f/${String.format("%.1f", fNumber)}"

    /** 曝光补偿，如 +0.33 EV / -0.67 EV */
    fun formatExposureCompensation(value: Float): String {
        val sign = if (value >= 0f) "+" else ""
        return "${sign}${String.format("%.2f", value)} EV"
    }

    /** 中文环境下把 EXIF 英文测光模式翻译为中文，其余语言原样返回 */
    fun resolveMeteringMode(mode: String, isChinese: Boolean): String {
        if (!isChinese) return mode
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

    /** 十进制度 → 度分秒（绝对值，半球由 [buildDmsText] 追加），如 30°45'0.0" */
    fun decimalToDms(decimal: Double): String {
        val abs = kotlin.math.abs(decimal)
        val degrees = abs.toInt()
        val minutesFull = (abs - degrees) * 60
        val minutes = minutesFull.toInt()
        val seconds = (minutesFull - minutes) * 60
        return "${degrees}°${minutes}'${String.format("%.1f", seconds)}\""
    }

    /** 纬度 + 经度 DMS 文本，如 30°45'12.3" N  106°33'20.1" E */
    fun buildDmsText(lat: Double, lng: Double): String {
        val latStr = decimalToDms(lat) + if (lat >= 0) " N" else " S"
        val lngStr = decimalToDms(lng) + if (lng >= 0) " E" else " W"
        return "$latStr  $lngStr"
    }
}
