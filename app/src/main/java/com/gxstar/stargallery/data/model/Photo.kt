package com.gxstar.stargallery.data.model

import android.net.Uri
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class Photo(
    val id: Long,
    val uri: Uri,
    val dateTaken: Long,
    val dateModified: Long,
    val dateAdded: Long,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val size: Long,
    val bucketId: Long,
    val bucketName: String,
    val latitude: Double?,
    val longitude: Double?,
    val orientation: Int = 0,
    val isFavorite: Boolean = false,
    val isHidden: Boolean = false,
    val isHdr: Boolean = false,
    val dateExpiration: Long = 0,
    val thumbnailPath: String? = null,
    val displayName: String? = null
) : Parcelable {
    private val extension: String
        get() = displayName?.substringAfterLast('.', "")?.lowercase()
            ?: uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
            ?: ""

    val isVideo: Boolean
        get() = mimeType.startsWith("video/")

    val isImage: Boolean
        get() = mimeType.startsWith("image/")

    val isGif: Boolean
        get() = mimeType == "image/gif"

    /**
     * 判断是否为 JPEG XL (JXL) 格式
     * 先检查 MIME（MediaStore 识别时），再检查扩展名（MediaStore 不识别 .jxl 时兜底）
     */
    val isJxl: Boolean
        get() = mimeType == "image/jxl" || extension == "jxl"

    /**
     * 判断是否为 AVIF 格式
     * 先检查 MIME（MediaStore 识别时），再检查扩展名（MediaStore 不识别 .avif 时兜底）
     */
    val isAvif: Boolean
        get() = mimeType == "image/avif" || extension == "avif"

    /**
     * 判断是否为 HEIC/HEIF 格式
     * 先检查 MIME（MediaStore 识别时），再检查扩展名（MediaStore 不识别时兜底）
     */
    val isHeic: Boolean
        get() = mimeType in setOf("image/heic", "image/heif") || extension in setOf("heic", "heif")

    /**
     * 判断是否为 RAW 格式图片
     * 常见 RAW 格式 MIME 类型：
     * - image/x-adobe-dng (DNG)
     * - image/x-sony-arw (ARW)
     * - image/x-canon-cr2, image/x-canon-cr3 (CR2/CR3)
     * - image/x-nikon-nef (NEF)
     * - image/x-olympus-orf (ORF)
     * - image/x-fuji-raf (RAF)
     * - image/x-panasonic-rw2 (RW2)
     * - image/x-pentax-pef (PEF)
     * - image/x-raw (通用 RAW)
     */
    val isRaw: Boolean
        get() = mimeType.startsWith("image/x-") && mimeType !in setOf(
            "image/x-icon",      // .ico 图标
            "image/x-ms-bmp",    // .bmp 位图
            "image/x-png",       // .png (某些系统可能用这个)
            "image/x-rgb",       // RGB 图像
            "image/x-xbitmap",   // XBM
            "image/x-xpixmap"    // XPM
        )

    /**
     * 是否为 JPEG 格式（Ultra HDR 的容器格式）。
     * 注意：所有 JPEG 都会返回 true，是否真的是 Ultra HDR 要看位图/文件内容
     * （详情页由 DecodePlanner + DisplayModeResolver 判断；扫描期由 HdrDetector 检测）。
     */
    val isJpeg: Boolean
        get() = mimeType == "image/jpeg" || mimeType == "image/jpg"

    /**
     * 标准化的时间戳（毫秒）
     * dateTaken 可能为 0，此时 fallback 到 dateModified 或 dateAdded（秒级转毫秒）
     * 用于排序和显示
     */
    val normalizedDateTaken: Long
        get() = when {
            dateTaken > 0 -> dateTaken
            dateModified > 0 -> dateModified * 1000L
            dateAdded > 0 -> dateAdded * 1000L
            else -> System.currentTimeMillis()
        }

    companion object {
        /**
         * 从 MediaStore 原始字段规范化日期
         * MediaStore 的 DATE_TAKEN 是毫秒级，DATE_MODIFIED 和 DATE_ADDED 是秒级
         */
        fun normalizeDateTaken(dateTaken: Long, dateModified: Long, dateAdded: Long): Long {
            return when {
                dateTaken > 0 -> dateTaken
                dateModified > 0 -> dateModified * 1000L
                dateAdded > 0 -> dateAdded * 1000L
                else -> System.currentTimeMillis()
            }
        }
    }
}
