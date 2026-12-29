package com.gxstar.stargallery.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Photo 数据访问对象
 */
@Dao
interface PhotoDao {

    // ==================== 基础 CRUD ====================

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(photo: PhotoEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(photos: List<PhotoEntity>)

    @Update
    suspend fun update(photo: PhotoEntity)

    @Update
    suspend fun updateAll(photos: List<PhotoEntity>)

    // ==================== 列级更新（后台任务并发安全） ====================

    /** 仅写回 EXIF 相关列，避免覆盖缩略图路径等其它字段 */
    @Query(
        """UPDATE photos SET
            width = :width, height = :height, size = :size,
            cameraMake = :cameraMake, cameraModel = :cameraModel, lensModel = :lensModel,
            isoEquivalent = :isoEquivalent, focalLength = :focalLength,
            focalLength35mmEquiv = :focalLength35mmEquiv,
            fNumber = :fNumber, shutterSpeed = :shutterSpeed,
            exifImageWidth = :exifImageWidth, exifImageHeight = :exifImageHeight,
            lut1 = :lut1, lut1opacity = :lut1opacity,
            lut2 = :lut2, lut2opacity = :lut2opacity,
            latitude = :latitude, longitude = :longitude, flash = :flash,
            exposureCompensation = :exposureCompensation, meteringMode = :meteringMode,
            photoStyle = :photoStyle, isHdr = :isHdr, dateTaken = :dateTaken,
            exifAttempted = :exifAttempted
        WHERE id = :id"""
    )
    suspend fun updateExifFields(
        id: Long,
        width: Int,
        height: Int,
        size: Long,
        cameraMake: String?,
        cameraModel: String?,
        lensModel: String?,
        isoEquivalent: Int?,
        focalLength: Float?,
        focalLength35mmEquiv: Int?,
        fNumber: Float?,
        shutterSpeed: Float?,
        exifImageWidth: Int?,
        exifImageHeight: Int?,
        lut1: String?,
        lut1opacity: Int?,
        lut2: String?,
        lut2opacity: Int?,
        latitude: Double?,
        longitude: Double?,
        flash: Boolean?,
        exposureCompensation: Float?,
        meteringMode: String?,
        photoStyle: String?,
        isHdr: Boolean,
        dateTaken: Long,
        exifAttempted: Boolean
    )

    /** 标记指定照片已完成一次 EXIF 提取尝试（含文件本身无 EXIF 的情况），避免反复重提 */
    @Query("UPDATE photos SET exifAttempted = 1 WHERE id IN (:photoIds)")
    suspend fun markExifAttempted(photoIds: List<Long>)

    /** 查询尚未尝试过 EXIF 提取的可见照片 ID（数据驱动补提的依据） */
    @Query("SELECT id FROM photos WHERE isTrashed = 0 AND exifAttempted = 0")
    suspend fun getUnattemptedExifPhotoIds(): List<Long>

    /** 仅标记 HDR（旧数据修正用） */
    @Query("UPDATE photos SET isHdr = 1 WHERE id = :photoId")
    suspend fun markHdr(photoId: Long)

    @Query("DELETE FROM photos WHERE id = :photoId")
    suspend fun deleteById(photoId: Long)

    @Query("DELETE FROM photos WHERE id IN (:photoIds)")
    suspend fun deleteByIds(photoIds: List<Long>)

    @Query("DELETE FROM photos")
    suspend fun deleteAll()

    // ==================== 单条查询 ====================

    @Query("SELECT * FROM photos WHERE id = :photoId")
    suspend fun getPhotoById(photoId: Long): PhotoEntity?

    @Query("SELECT * FROM photos WHERE id = :photoId")
    fun getPhotoByIdFlow(photoId: Long): Flow<PhotoEntity?>

    @Query("SELECT * FROM photos WHERE id IN (:photoIds)")
    suspend fun getPhotosByIds(photoIds: List<Long>): List<PhotoEntity>

    // ==================== 统计 ====================

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0")
    fun getPhotoCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0 AND isFavorite = 1")
    fun getFavoriteCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0")
    suspend fun getPhotoCount(): Int

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0 AND isFavorite = 1")
    suspend fun getFavoriteCount(): Int

    // ==================== 全量 Flow 查询 ====================

    @Query("SELECT * FROM photos WHERE isTrashed = 0 ORDER BY dateTaken DESC")
    fun getAllPhotosFlow(): Flow<List<PhotoEntity>>

    @Query("SELECT * FROM photos WHERE isTrashed = 0")
    suspend fun getAllPhotos(): List<PhotoEntity>

    /** 与默认网格排序一致（dateTaken DESC）：缩略图后台生成按此顺序优先处理首屏可见照片 */
    @Query("SELECT * FROM photos WHERE isTrashed = 0 ORDER BY dateTaken DESC")
    suspend fun getAllPhotosByDateDesc(): List<PhotoEntity>

    // ==================== 手动分页查询 ====================

    @Query("SELECT * FROM photos WHERE isTrashed = 0 ORDER BY dateTaken DESC LIMIT :limit OFFSET :offset")
    suspend fun getPhotosByDateTakenPaged(offset: Int, limit: Int): List<PhotoEntity>

    @Query("SELECT * FROM photos WHERE isTrashed = 0 ORDER BY dateAdded DESC LIMIT :limit OFFSET :offset")
    suspend fun getPhotosByDateAddedPaged(offset: Int, limit: Int): List<PhotoEntity>

    @Query("SELECT * FROM photos WHERE isTrashed = 0 AND isFavorite = 1 ORDER BY dateTaken DESC LIMIT :limit OFFSET :offset")
    suspend fun getFavoritePhotosByDateTakenPaged(offset: Int, limit: Int): List<PhotoEntity>

    @Query("SELECT * FROM photos WHERE isTrashed = 0 AND isFavorite = 1 ORDER BY dateAdded DESC LIMIT :limit OFFSET :offset")
    suspend fun getFavoritePhotosByDateAddedPaged(offset: Int, limit: Int): List<PhotoEntity>

    // ==================== 相册/bucket 查询 ====================

    // ==================== 隐藏照片 ====================

    @Query("SELECT id FROM photos WHERE isHidden = 1")
    suspend fun getHiddenPhotoIds(): List<Long>

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0 AND isHidden = 1")
    fun getHiddenCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0 AND isHidden = 1")
    suspend fun getHiddenCount(): Int

    @Query("UPDATE photos SET isHidden = :isHidden WHERE id = :photoId")
    suspend fun updateHidden(photoId: Long, isHidden: Boolean)

    @Query("UPDATE photos SET isHidden = :isHidden WHERE id IN (:photoIds)")
    suspend fun updateHiddenBatch(photoIds: List<Long>, isHidden: Boolean)

    // ==================== 批量操作 ====================

    @Query("UPDATE photos SET isFavorite = :isFavorite WHERE id = :photoId")
    suspend fun updateFavorite(photoId: Long, isFavorite: Boolean)

    @Query("UPDATE photos SET isFavorite = :isFavorite WHERE id IN (:photoIds)")
    suspend fun updateFavoriteBatch(photoIds: List<Long>, isFavorite: Boolean)

    // ==================== 可见照片 / EXIF 完成度统计 ====================

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0 AND isHidden = 0")
    fun getVisiblePhotoCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM photos WHERE isTrashed = 0 AND (cameraMake IS NOT NULL OR cameraModel IS NOT NULL)")
    fun getExifCompletedCountFlow(): Flow<Int>

    // ==================== HDR 修正 ====================

    /**
     * 查询 isHdr=0 的 JPEG 照片 ID 列表（用于全量扫描后修正旧数据）
     */
    @Query("SELECT id FROM photos WHERE isTrashed = 0 AND isHdr = 0 AND mimeType IN ('image/jpeg', 'image/jpg')")
    suspend fun getNonHdrJpegIds(): List<Long>

    // ==================== EXIF 快照 ====================

    data class ExifSnapshot(
        val id: Long,
        val cameraMake: String?,
        val cameraModel: String?,
        val lensModel: String?,
        val isoEquivalent: Int?,
        val focalLength: Float?,
        val focalLength35mmEquiv: Int?,
        val fNumber: Float?,
        val shutterSpeed: Float?,
        val exifImageWidth: Int?,
        val exifImageHeight: Int?,
        val lut1: String?,
        val lut1opacity: Int?,
        val lut2: String?,
        val lut2opacity: Int?,
        val latitude: Double?,
        val longitude: Double?,
        val flash: Boolean?,
        val exposureCompensation: Float?,
        val meteringMode: String?,
        val photoStyle: String?,
        val isHdr: Boolean? = null,
        val exifAttempted: Boolean = false
    )

    @Query("SELECT id, cameraMake, cameraModel, lensModel, isoEquivalent, focalLength, focalLength35mmEquiv, fNumber, shutterSpeed, exifImageWidth, exifImageHeight, lut1, lut1opacity, lut2, lut2opacity, latitude, longitude, flash, exposureCompensation, meteringMode, photoStyle, isHdr, exifAttempted FROM photos")
    suspend fun getExifSnapshots(): List<ExifSnapshot>

    // ==================== 缩略图 ====================

    @Query("UPDATE photos SET thumbnailPath = :path WHERE id = :photoId")
    suspend fun updateThumbnailPath(photoId: Long, path: String?)

    @Query("UPDATE photos SET thumbnailPath = NULL WHERE id IN (:photoIds)")
    suspend fun clearThumbnailPaths(photoIds: List<Long>)

    @Query("UPDATE photos SET locationAddress = :address WHERE id = :photoId")
    suspend fun updateLocationAddress(photoId: Long, address: String)

    // ==================== 完整性检查 ====================

    @Query("SELECT id FROM photos")
    suspend fun getAllPhotoIds(): List<Long>

    @Query("SELECT id FROM photos WHERE isTrashed = 0")
    suspend fun getVisiblePhotoIds(): List<Long>

    data class PhotoTrashState(
        val id: Long,
        val isTrashed: Boolean
    )

    @Query("SELECT id, isTrashed FROM photos")
    suspend fun getAllTrashStates(): List<PhotoTrashState>

    @Query("UPDATE photos SET isTrashed = :isTrashed WHERE id IN (:photoIds)")
    suspend fun updateTrashedBatch(photoIds: List<Long>, isTrashed: Boolean)

    /**
     * 检查指定 ID 列表中哪些在数据库中存在
     */
    @Query("SELECT id FROM photos WHERE id IN (:photoIds)")
    suspend fun getExistingIds(photoIds: List<Long>): List<Long>

    /**
     * 删除所有不在指定 ID 列表中的记录（用于同步后清理已删除的媒体）
     */
    @Query("DELETE FROM photos WHERE id NOT IN (:validIds)")
    suspend fun deleteRemovedPhotos(validIds: List<Long>)
}