package com.gxstar.stargallery.data.repository

import com.gxstar.stargallery.data.model.SortType
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import com.gxstar.stargallery.data.model.Album
import com.gxstar.stargallery.data.model.AlbumPageData
import com.gxstar.stargallery.data.model.Memory
import com.gxstar.stargallery.data.model.Photo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MediaRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val contentResolver = context.contentResolver

    suspend fun getPhotoById(id: Long): Photo? = withContext(Dispatchers.IO) {
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.BUCKET_ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.LATITUDE,
            MediaStore.Images.Media.LONGITUDE,
            MediaStore.Images.Media.ORIENTATION,
            MediaStore.Images.Media.IS_FAVORITE,
            MediaStore.Images.Media.DISPLAY_NAME
        )

        contentResolver.query(
            uri,
            projection,
            "${MediaStore.Images.Media._ID} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.IS_TRASHED} = 0",
            arrayOf(id.toString()),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.toPhoto()
            } else null
        }
    }

    suspend fun getAlbums(): List<Album> = getAlbumPageData().albums

    /**
     * 相册页一次扫描产出两类数据：
     * 1. 相册列表（图片 + 视频，与相册详情页数据范围一致；封面优先选最新图片）
     * 2. 顶部「回忆」：往年今日（按年份）+ 近几个月的高光月份，最多 4 张卡片
     */
    suspend fun getAlbumPageData(): AlbumPageData = withContext(Dispatchers.IO) {
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.BUCKET_ID,
            MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )
        val selection = "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
            "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
            "AND ${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.IS_TRASHED} = 0"

        class AlbumBuilder(val id: Long, val name: String) {
            var count = 0
            var lastTakenAt = 0L
            var imageCoverUri: Uri? = null
            var imageCoverDate = -1L
            var videoCoverUri: Uri? = null
            var videoCoverDate = -1L
            fun coverUri(): Uri? = imageCoverUri ?: videoCoverUri
        }

        class MemoryBuilder(val year: Int, val month: Int, val day: Int) {
            var count = 0
            var newestDate = -1L
            var anchorPhotoId = -1L
            var anchorBucketId = -1L
            val imageUris = ArrayList<Uri>(4)
            val videoUris = ArrayList<Uri>(4)

            fun add(id: Long, bucketId: Long, uri: Uri, date: Long, isVideo: Boolean) {
                count++
                if (isVideo) {
                    if (videoUris.size < 4) videoUris.add(uri)
                } else {
                    if (imageUris.size < 4) imageUris.add(uri)
                }
                if (date > newestDate) {
                    newestDate = date
                    anchorPhotoId = id
                    anchorBucketId = bucketId
                }
            }

            fun coverUris(): List<Uri> = if (imageUris.isNotEmpty()) imageUris else videoUris
        }

        val albumMap = HashMap<Long, AlbumBuilder>()
        val today = LocalDate.now()
        val onThisDayMap = HashMap<Int, MemoryBuilder>()
        val monthMap = HashMap<YearMonth, MemoryBuilder>()

        contentResolver.query(uri, projection, selection, null, "${MediaStore.Files.FileColumns.DATE_TAKEN} DESC")?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val bucketIdIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_ID)
            val bucketNameIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)
            val dateTakenIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_TAKEN)
            val dateModifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)
            val dateAddedIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)
            val mediaTypeIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIndex)
                val bucketId = cursor.getLong(bucketIdIndex)
                val bucketName = cursor.getString(bucketNameIndex) ?: "Unknown"
                val mediaType = cursor.getInt(mediaTypeIndex)
                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val date = Photo.normalizeDateTaken(
                    cursor.getLong(dateTakenIndex),
                    cursor.getLong(dateModifiedIndex),
                    cursor.getLong(dateAddedIndex)
                )
                val contentUri = ContentUris.withAppendedId(uri, id)

                // 相册聚合
                val album = albumMap.getOrPut(bucketId) { AlbumBuilder(bucketId, bucketName) }
                album.count++
                if (date > album.lastTakenAt) album.lastTakenAt = date
                if (isVideo) {
                    if (date > album.videoCoverDate) {
                        album.videoCoverDate = date
                        album.videoCoverUri = contentUri
                    }
                } else {
                    if (date > album.imageCoverDate) {
                        album.imageCoverDate = date
                        album.imageCoverUri = contentUri
                    }
                }

                // 回忆聚合（按本地时区日程归类）
                val localDate = Instant.ofEpochMilli(date).atZone(ZoneId.systemDefault()).toLocalDate()
                if (localDate.year < today.year &&
                    localDate.monthValue == today.monthValue &&
                    localDate.dayOfMonth == today.dayOfMonth
                ) {
                    onThisDayMap.getOrPut(localDate.year) {
                        MemoryBuilder(localDate.year, localDate.monthValue, localDate.dayOfMonth)
                    }.add(id, bucketId, contentUri, date, isVideo)
                }

                val month = YearMonth.of(localDate.year, localDate.monthValue)
                val currentMonth = YearMonth.from(today)
                if (month < currentMonth) {
                    monthMap.getOrPut(month) {
                        MemoryBuilder(localDate.year, localDate.monthValue, 0)
                    }.add(id, bucketId, contentUri, date, isVideo)
                }
            }
        }

        val albums = albumMap.values.map { builder ->
            Album(
                id = builder.id,
                name = builder.name,
                coverUri = builder.coverUri(),
                photoCount = builder.count,
                lastTakenAt = builder.lastTakenAt
            )
        }.sortedByDescending { it.photoCount }

        val memories = mutableListOf<Memory>()
        onThisDayMap.values
            .sortedByDescending { it.year }
            .take(MAX_ON_THIS_DAY_MEMORIES)
            .forEach { builder ->
                memories.add(
                    Memory(
                        key = "today-${builder.year}",
                        kind = Memory.Kind.ON_THIS_DAY,
                        year = builder.year,
                        month = builder.month,
                        day = builder.day,
                        photoCount = builder.count,
                        coverUris = builder.coverUris(),
                        anchorPhotoId = builder.anchorPhotoId,
                        anchorBucketId = builder.anchorBucketId
                    )
                )
            }

        val remaining = MAX_MEMORIES - memories.size
        if (remaining > 0) {
            monthMap.entries
                .filter { it.value.count >= MIN_MONTH_MEMORY_PHOTOS }
                .sortedByDescending { it.key }
                .take(remaining)
                .forEach { (month, builder) ->
                    memories.add(
                        Memory(
                            key = "month-${month.year}-${month.monthValue}",
                            kind = Memory.Kind.MONTH,
                            year = month.year,
                            month = month.monthValue,
                            day = 0,
                            photoCount = builder.count,
                            coverUris = builder.coverUris(),
                            anchorPhotoId = builder.anchorPhotoId,
                            anchorBucketId = builder.anchorBucketId
                        )
                    )
                }
        }

        AlbumPageData(albums = albums, memories = memories)
    }

    suspend fun getPhotosByBucket(bucketId: Long, sortType: SortType = SortType.DATE_TAKEN): List<Photo> = withContext(Dispatchers.IO) {
        val photos = mutableListOf<Photo>()
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.WIDTH,
            MediaStore.Files.FileColumns.HEIGHT,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.BUCKET_ID,
            MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Files.FileColumns.ORIENTATION,
            MediaStore.Files.FileColumns.IS_FAVORITE,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME
        )

        val selection = "${MediaStore.Files.FileColumns.BUCKET_ID} = ? " +
            "AND (${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
            "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
            "AND ${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.IS_TRASHED} = 0"
        val selectionArgs = arrayOf(bucketId.toString())

        val sortColumn = when (sortType) {
            SortType.DATE_TAKEN -> MediaStore.Files.FileColumns.DATE_TAKEN
            SortType.DATE_ADDED -> MediaStore.Files.FileColumns.DATE_ADDED
        }
        val sortOrder = "$sortColumn DESC"

        contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
            while (cursor.moveToNext()) {
                photos.add(cursor.toMediaPhoto())
            }
        }

        photos
    }

    /**
     * 批量设置照片收藏状态 - 返回 IntentSender 供用户确认
     */
    fun setFavorite(photos: List<Photo>, isFavorite: Boolean): android.content.IntentSender? {
        if (photos.isEmpty()) return null

        return try {
            val uris = photos.map { it.uri }
            val favoriteRequest = MediaStore.createFavoriteRequest(contentResolver, uris, isFavorite)
            favoriteRequest.intentSender
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * 删除单张照片 - 返回 IntentSender 供用户确认
     */
    fun deletePhoto(photo: Photo): android.content.IntentSender? {
        return try {
            val deleteRequest = MediaStore.createDeleteRequest(
                contentResolver,
                listOf(photo.uri)
            )
            deleteRequest.intentSender
        } catch (e: Exception) {
            Log.w(TAG, "createDeleteRequest failed: uri=${photo.uri}", e)
            null
        }
    }

    /**
     * 将单张照片移至回收站 - 返回 IntentSender 供用户确认
     */
    fun trashPhoto(photo: Photo): android.content.IntentSender? {
        return try {
            val trashRequest = MediaStore.createTrashRequest(
                contentResolver,
                listOf(photo.uri),
                true  // true = 移至回收站, false = 从回收站恢复
            )
            trashRequest.intentSender
        } catch (e: Exception) {
            Log.w(TAG, "createTrashRequest failed: uri=${photo.uri}", e)
            null
        }
    }

    /**
     * 获取媒体总数（图片+视频）
     */
    suspend fun getPhotoCount(): Int = withContext(Dispatchers.IO) {
        val uri = MediaStore.Files.getContentUri("external")
        val selection = "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
                "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
                "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val bundle = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
        }
        contentResolver.query(uri, arrayOf(MediaStore.Files.FileColumns._ID), bundle, null)?.use { cursor ->
            cursor.count
        } ?: 0
    }

    /**
     * 批量删除照片 - 返回 IntentSender 供用户确认
     */
    fun deletePhotos(photos: List<Photo>): android.content.IntentSender? {
        if (photos.isEmpty()) return null

        return try {
            val uris = photos.map { it.uri }
            val deleteRequest = MediaStore.createDeleteRequest(contentResolver, uris)
            deleteRequest.intentSender
        } catch (e: Exception) {
            Log.w(TAG, "createDeleteRequest failed for ${photos.size} items: uris=${photos.map { it.uri }}", e)
            null
        }
    }

    /**
     * 批量将照片移至回收站 - 返回 IntentSender 供用户确认
     */
    fun trashPhotos(photos: List<Photo>): android.content.IntentSender? {
        if (photos.isEmpty()) return null

        return try {
            val uris = photos.map { it.uri }
            val trashRequest = MediaStore.createTrashRequest(contentResolver, uris, true)
            trashRequest.intentSender
        } catch (e: Exception) {
            Log.w(TAG, "createTrashRequest failed for ${photos.size} items: uris=${photos.map { it.uri }}", e)
            null
        }
    }

    /**
     * 从回收站恢复照片 - 返回 IntentSender 供用户确认
     */
    fun restorePhotos(photos: List<Photo>): android.content.IntentSender? {
        if (photos.isEmpty()) return null

        return try {
            val uris = photos.map { it.uri }
            val restoreRequest = MediaStore.createTrashRequest(contentResolver, uris, false)
            restoreRequest.intentSender
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * 获取回收站中的媒体（图片+视频）
     * 仅在 Android 11+ (API 30+) 支持系统级回收站
     */
    suspend fun getTrashedMedia(): List<Photo> = withContext(Dispatchers.IO) {
        val photos = mutableListOf<Photo>()
        val uri = MediaStore.Files.getContentUri("external")

        val bundle = Bundle().apply {
            // 将模式调整为 MATCH_INCLUDE 以包含回收站项
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)

            // 明确增加过滤条件：is_trashed = 1 且必须是图片或视频
            val selection = "(${MediaStore.MediaColumns.IS_TRASHED} = 1) AND " +
                    "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
                    "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
                    "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"

            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)

            // 按到期时间降序（最新进入回收站的排最前）
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.MediaColumns.DATE_EXPIRES))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
        }

        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.WIDTH,
            MediaStore.Files.FileColumns.HEIGHT,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.BUCKET_ID,
            MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Files.FileColumns.ORIENTATION,
            MediaStore.Files.FileColumns.IS_FAVORITE,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DATE_EXPIRES
        )

        contentResolver.query(uri, projection, bundle, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                photos.add(cursor.toMediaPhoto())
            }
        }
        photos
    }

    private fun Cursor.toMediaPhoto(): Photo {
        val id = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID))
        val mimeType = getString(getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)) ?: "image/jpeg"

        val uri: Uri = if (mimeType.startsWith("video/")) {
            ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        } else {
            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        }

        val orientationIndex = getColumnIndex(MediaStore.Files.FileColumns.ORIENTATION)
        val orientation = if (orientationIndex >= 0) getInt(orientationIndex) else 0

        val dateTaken = extractDateTaken()
        val dateModified = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED))
        val dateAdded = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED))

        // 优先使用系统返回的 DATE_EXPIRES（回收站自动到期时间）
        // 该字段由系统在文件移入回收站时自动填充，各厂商可能设置不同的天数（如30天/60天）
        // 比用 DATE_MODIFIED + 30天 更准确，因为 DATE_MODIFIED 是文件内容最后修改时间而非移入回收站时间
        val dateExpiration = try {
            val expiresIndex = getColumnIndex(MediaStore.MediaColumns.DATE_EXPIRES)
            if (expiresIndex >= 0) {
                val expires = getLong(expiresIndex)
                if (expires > 0) expires * 1000L // DATE_EXPIRES 为秒级，转毫秒
                else (dateModified + 30 * 24 * 60 * 60) * 1000L // 系统未填充时回退
            } else {
                (dateModified + 30 * 24 * 60 * 60) * 1000L // 旧 ROM 不支持该字段时回退
            }
        } catch (_: Exception) {
            (dateModified + 30 * 24 * 60 * 60) * 1000L
        }

        val displayName = try {
            getString(getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
        } catch (_: Exception) { null }

        return Photo(
            id = id,
            uri = uri,
            dateTaken = dateTaken,
            dateModified = dateModified,
            dateAdded = dateAdded,
            mimeType = mimeType,
            width = getInt(getColumnIndexOrThrow(MediaStore.Files.FileColumns.WIDTH)),
            height = getInt(getColumnIndexOrThrow(MediaStore.Files.FileColumns.HEIGHT)),
            size = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)),
            bucketId = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_ID)),
            bucketName = getString(getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)) ?: "Unknown",
            latitude = null,
            longitude = null,
            orientation = orientation,
            isFavorite = getInt(getColumnIndexOrThrow(MediaStore.Files.FileColumns.IS_FAVORITE)) == 1,
            dateExpiration = dateExpiration,
            displayName = displayName
        )
    }

    private fun Cursor.toPhoto(): Photo {
        val id = getLong(getColumnIndexOrThrow(MediaStore.Images.Media._ID))
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

        val orientationIndex = getColumnIndex(MediaStore.Images.Media.ORIENTATION)
        val orientation = if (orientationIndex >= 0) getInt(orientationIndex) else 0

        val displayName = try {
            getString(getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME))
        } catch (_: Exception) { null }

        return Photo(
            id = id,
            uri = uri,
            dateTaken = getLong(getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)),
            dateModified = getLong(getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)),
            dateAdded = getLong(getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)),
            mimeType = getString(getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)) ?: "image/jpeg",
            width = getInt(getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)),
            height = getInt(getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)),
            size = getLong(getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)),
            bucketId = getLong(getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_ID)),
            bucketName = getString(getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)) ?: "Unknown",
            latitude = getColumnIndex(MediaStore.Images.Media.LATITUDE).takeIf { it >= 0 }?.let { getDouble(it) }?.takeIf { it != 0.0 },
            longitude = getColumnIndex(MediaStore.Images.Media.LONGITUDE).takeIf { it >= 0 }?.let { getDouble(it) }?.takeIf { it != 0.0 },
            orientation = orientation,
            isFavorite = getInt(getColumnIndexOrThrow(MediaStore.Images.Media.IS_FAVORITE)) == 1,
            displayName = displayName
        )
    }

    private fun Cursor.extractDateTaken(): Long {
        val dateTakenRaw = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_TAKEN))
        val dateModified = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED))
        val dateAdded = getLong(getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED))
        return Photo.normalizeDateTaken(dateTakenRaw, dateModified, dateAdded)
    }

    /**
     * 创建空的 MediaStore 条目（IS_PENDING=1），返回 Uri 供外部写入。
     * 供图片编辑结果直接写入 MediaStore（IS_PENDING 占位），避免临时文件。
     */
    suspend fun createImageCopyPlaceholder(photo: Photo): Uri? = withContext(Dispatchers.IO) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "EDIT_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.BUCKET_ID, photo.bucketId)
                put(MediaStore.Images.Media.BUCKET_DISPLAY_NAME, photo.bucketName)
                put(MediaStore.Images.Media.IS_PENDING, 1)
                put(MediaStore.Images.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
                put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000)
            }
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * 将 IS_PENDING 设为 0，完成 MediaStore 条目的发布。
     */
    suspend fun finalizeImageCopy(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            contentResolver.update(uri, values, null, null) > 0
        } catch (e: Exception) {
            Log.w(TAG, "finalizeImageCopy failed: uri=$uri", e)
            false
        }
    }

    /**
     * 删除未完成的 pending 占位条目（裁剪写入失败时回滚，避免本 App 能查到而系统相册看不到的幽灵图）
     */
    suspend fun deletePlaceholder(uri: Uri) = withContext(Dispatchers.IO) {
        try {
            contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "deletePlaceholder failed: uri=$uri", e)
        }
    }

    /**
     * 打开 Uri 用于 EXIF 写入。支持 file:// 和 content:// 两种 URI。
     * file:// 直接用 ParcelFileDescriptor.open(File, MODE_READ_WRITE)，避免 contentResolver 对 file:// 不可靠的问题。
     */
    private fun openFileDescriptorForWrite(uri: Uri): ParcelFileDescriptor? {
        return try {
            if (uri.scheme == "file") {
                val path = uri.path ?: return null
                ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_WRITE)
            } else {
                contentResolver.openFileDescriptor(uri, "rw")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * 从源文件复制所有 EXIF 信息到目标文件。
     * 方向强制设为 1（编辑后旋转/翻转已直接应用到图像数据），尺寸更新为编辑后的值。
     * 支持 file:// 和 content:// 两种 URI。
     */
    fun copyAllExif(sourceUri: Uri, destUri: Uri, newWidth: Int, newHeight: Int) {
        try {
            contentResolver.openInputStream(sourceUri)?.use { sourceStream ->
                val srcExif = ExifInterface(sourceStream)
                val pfd = openFileDescriptorForWrite(destUri) ?: return
                val destExif = ExifInterface(pfd.fileDescriptor)
                copyExifAttributes(srcExif, destExif)
                destExif.setAttribute(ExifInterface.TAG_ORIENTATION, "1")
                destExif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, newWidth.toString())
                destExif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, newHeight.toString())
                destExif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, newWidth.toString())
                destExif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, newHeight.toString())
                destExif.saveAttributes()
                pfd.close()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 逐标签复制 EXIF，跳过缩略图相关标签（编辑后尺寸不匹配）。
     */
    private fun copyExifAttributes(source: ExifInterface, dest: ExifInterface) {
        for (tag in exifTagNames) {
            val value = source.getAttribute(tag) ?: continue
            dest.setAttribute(tag, value)
        }
    }

    companion object {
        private const val TAG = "MediaRepository"
        private const val MAX_MEMORIES = 4
        private const val MAX_ON_THIS_DAY_MEMORIES = 3
        private const val MIN_MONTH_MEMORY_PHOTOS = 3

        /**
         * 所有可用 EXIF 标签（字符串形式），排除缩略图/已修正的标签。
         * TAG_ORIENTATION 和 TAG_IMAGE_WIDTH/LENGTH 由调用方根据编辑结果覆盖。
         */
        private val exifTagNames = listOf(
            ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_ARTIST,
            ExifInterface.TAG_BITS_PER_SAMPLE,
            ExifInterface.TAG_BRIGHTNESS_VALUE,
            ExifInterface.TAG_CFA_PATTERN,
            ExifInterface.TAG_COLOR_SPACE,
            ExifInterface.TAG_COMPONENTS_CONFIGURATION,
            ExifInterface.TAG_COMPRESSED_BITS_PER_PIXEL,
            ExifInterface.TAG_COMPRESSION,
            ExifInterface.TAG_CONTRAST,
            ExifInterface.TAG_COPYRIGHT,
            ExifInterface.TAG_CUSTOM_RENDERED,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DEFAULT_CROP_SIZE,
            ExifInterface.TAG_DEVICE_SETTING_DESCRIPTION,
            ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
            ExifInterface.TAG_DNG_VERSION,
            ExifInterface.TAG_EXIF_VERSION,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_EXPOSURE_INDEX,
            ExifInterface.TAG_EXPOSURE_MODE,
            ExifInterface.TAG_EXPOSURE_PROGRAM,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_FILE_SOURCE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_FLASHPIX_VERSION,
            ExifInterface.TAG_FLASH_ENERGY,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_FOCAL_PLANE_RESOLUTION_UNIT,
            ExifInterface.TAG_FOCAL_PLANE_X_RESOLUTION,
            ExifInterface.TAG_FOCAL_PLANE_Y_RESOLUTION,
            ExifInterface.TAG_GAIN_CONTROL,
            ExifInterface.TAG_GPS_ALTITUDE,
            ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_AREA_INFORMATION,
            ExifInterface.TAG_GPS_DATESTAMP,
            ExifInterface.TAG_GPS_DEST_BEARING,
            ExifInterface.TAG_GPS_DEST_BEARING_REF,
            ExifInterface.TAG_GPS_DEST_DISTANCE,
            ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
            ExifInterface.TAG_GPS_DEST_LATITUDE,
            ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
            ExifInterface.TAG_GPS_DEST_LONGITUDE,
            ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
            ExifInterface.TAG_GPS_DIFFERENTIAL,
            ExifInterface.TAG_GPS_DOP,
            ExifInterface.TAG_GPS_IMG_DIRECTION,
            ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_MAP_DATUM,
            ExifInterface.TAG_GPS_MEASURE_MODE,
            ExifInterface.TAG_GPS_PROCESSING_METHOD,
            ExifInterface.TAG_GPS_SATELLITES,
            ExifInterface.TAG_GPS_SPEED,
            ExifInterface.TAG_GPS_SPEED_REF,
            ExifInterface.TAG_GPS_STATUS,
            ExifInterface.TAG_GPS_TIMESTAMP,
            ExifInterface.TAG_GPS_TRACK,
            ExifInterface.TAG_GPS_TRACK_REF,
            ExifInterface.TAG_GPS_VERSION_ID,
            ExifInterface.TAG_IMAGE_DESCRIPTION,
            ExifInterface.TAG_IMAGE_UNIQUE_ID,
            ExifInterface.TAG_INTEROPERABILITY_INDEX,
            ExifInterface.TAG_ISO_SPEED_RATINGS,
            ExifInterface.TAG_LIGHT_SOURCE,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MAKER_NOTE,
            ExifInterface.TAG_MAX_APERTURE_VALUE,
            ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_OECF,
            ExifInterface.TAG_PHOTOMETRIC_INTERPRETATION,
            ExifInterface.TAG_PLANAR_CONFIGURATION,
            ExifInterface.TAG_PRIMARY_CHROMATICITIES,
            ExifInterface.TAG_REFERENCE_BLACK_WHITE,
            ExifInterface.TAG_RELATED_SOUND_FILE,
            ExifInterface.TAG_RESOLUTION_UNIT,
            ExifInterface.TAG_ROWS_PER_STRIP,
            ExifInterface.TAG_SAMPLES_PER_PIXEL,
            ExifInterface.TAG_SATURATION,
            ExifInterface.TAG_SCENE_CAPTURE_TYPE,
            ExifInterface.TAG_SCENE_TYPE,
            ExifInterface.TAG_SENSING_METHOD,
            ExifInterface.TAG_SHARPNESS,
            ExifInterface.TAG_SHUTTER_SPEED_VALUE,
            ExifInterface.TAG_SOFTWARE,
            ExifInterface.TAG_SPATIAL_FREQUENCY_RESPONSE,
            ExifInterface.TAG_SPECTRAL_SENSITIVITY,
            ExifInterface.TAG_STRIP_BYTE_COUNTS,
            ExifInterface.TAG_STRIP_OFFSETS,
            ExifInterface.TAG_SUBFILE_TYPE,
            ExifInterface.TAG_SUBJECT_AREA,
            ExifInterface.TAG_SUBJECT_DISTANCE,
            ExifInterface.TAG_SUBJECT_DISTANCE_RANGE,
            ExifInterface.TAG_SUBJECT_LOCATION,
            ExifInterface.TAG_SUBSEC_TIME,
            ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_TRANSFER_FUNCTION,
            ExifInterface.TAG_USER_COMMENT,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_WHITE_POINT,
            ExifInterface.TAG_X_RESOLUTION,
            ExifInterface.TAG_Y_CB_CR_COEFFICIENTS,
            ExifInterface.TAG_Y_CB_CR_POSITIONING,
            ExifInterface.TAG_Y_CB_CR_SUB_SAMPLING,
            ExifInterface.TAG_Y_RESOLUTION,
            "LensMake",
            "LensModel",
            "LensSerialNumber",
            "LensSpecification",
            "BodySerialNumber",
            "FocalPlaneXResolution",
            "FocalPlaneYResolution",
            "OwnerName",
            "CameraOwnerName",
            "RecommendedExposureIndex",
            "SensitivityType",
            "StandardOutputSensitivity",
            "OffsetTime",
            "OffsetTimeOriginal",
            "OffsetTimeDigitized",
        )
    }
}