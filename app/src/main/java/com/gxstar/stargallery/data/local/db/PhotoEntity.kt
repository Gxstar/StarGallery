package com.gxstar.stargallery.data.local.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room 数据库实体，对应 MediaStore 中的一张照片/视频
 */
@Entity(
    tableName = "photos",
    indices = [
        Index("dateTaken"),
        Index("dateAdded"),
        Index("isHidden"),
        Index("isFavorite"),
        Index("cameraMake"),
        Index("cameraModel"),
        Index("lensModel"),
        Index("bucketId"),
        Index("isHidden", "dateTaken"),
        Index("isHidden", "isFavorite"),
    ]
)
data class PhotoEntity(
    @PrimaryKey
    val id: Long,

    // MediaStore 基础字段
    val uri: String,
    val displayName: String? = null,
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
    // 是否处于系统回收站（MediaStore IS_TRASHED=1）。
    // 回收站里的条目仍保留在 Room 里以保存收藏/隐藏/EXIF 状态（见 MediaScanner H3 说明），
    // 但所有面向用户的查询必须过滤 isTrashed=0，否则会出现「系统相册没有、App 里还在」的幽灵照片。
    val isTrashed: Boolean = false,

    // EXIF 扩展字段（扫描时填充）
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    val lensModel: String? = null,
    val isoEquivalent: Int? = null,
    val focalLength: Float? = null,
    val focalLength35mmEquiv: Int? = null,
    val fNumber: Float? = null,
    val shutterSpeed: Float? = null,
    val exifImageWidth: Int? = null,
    val exifImageHeight: Int? = null,
    val lut1: String? = null,
    val lut1opacity: Int? = null,
    val lut2: String? = null,
    val lut2opacity: Int? = null,
    val flash: Boolean? = null,
    val exposureCompensation: Float? = null,
    val meteringMode: String? = null,
    val photoStyle: String? = null,

    // 缩略图缓存路径（扫描时填充）
    val thumbnailPath: String? = null,

    // 逆地理编码地址（用户查看详情时懒加载写入）
    val locationAddress: String? = null
)