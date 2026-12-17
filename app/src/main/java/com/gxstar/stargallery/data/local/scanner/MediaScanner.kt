package com.gxstar.stargallery.data.local.scanner

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import com.gxstar.stargallery.data.local.db.AppDatabase
import com.gxstar.stargallery.data.local.db.PhotoDao
import com.gxstar.stargallery.data.local.db.PhotoEntity
import com.gxstar.stargallery.data.local.ThumbnailManager
import com.gxstar.stargallery.data.local.exif.ExifExtractor
import com.gxstar.stargallery.data.local.preferences.ScanPreferences
import com.gxstar.stargallery.data.model.Photo
import com.gxstar.stargallery.util.MediaAccessHelper
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 媒体数据库扫描器
 * 负责将 MediaStore 中的媒体信息同步到 Room 数据库
 * 支持全量扫描和增量扫描
 * EXIF 信息在扫描完成后后台提取
 */
@Singleton
class MediaScanner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val photoDao: PhotoDao,
    private val scanPreferences: ScanPreferences,
    private val exifExtractor: ExifExtractor,
    private val appDatabase: AppDatabase,
    private val thumbnailManager: ThumbnailManager
) {
    companion object {
        private const val TAG = "MediaScanner"
        private const val EXIF_BATCH_SIZE = 20
        private const val SYNC_BATCH_SIZE = 200
    }

    private val mutex = Mutex()

    // 扫描状态流
    private val _scanState = MutableSharedFlow<ScanState>(replay = 1)
    val scanState: SharedFlow<ScanState> = _scanState.asSharedFlow()

    sealed class ScanState {
        object Idle : ScanState()
        data class Scanning(val current: Int, val total: Int, val progress: Float) : ScanState()
        data class Completed(val totalScanned: Int, val durationMs: Long) : ScanState()
        data class Error(val message: String) : ScanState()
    }

    // 是否正在扫描
    @Volatile
    private var isScanning = false

    // EXIF 提取任务引用，用于取消/感知状态
    private var exifJob: Job? = null

    // EXIF 提取是否在进行中（独立状态流，避免 StateFlow conflate 导致 UI 感知延迟）
    private val _isExtractingExif = MutableStateFlow(false)
    val isExtractingExifFlow: StateFlow<Boolean> = _isExtractingExif.asStateFlow()

    // EXIF 提取进度 (0f ~ 1f)
    private val _exifProgress = MutableStateFlow(0f)
    val exifProgress: StateFlow<Float> = _exifProgress.asStateFlow()

    // 缩略图生成任务引用
    private var thumbnailJob: Job? = null

    // 缩略图生成是否在进行中
    private val _isGeneratingThumbnails = MutableStateFlow(false)
    val isGeneratingThumbnailsFlow: StateFlow<Boolean> = _isGeneratingThumbnails.asStateFlow()

    // 缩略图生成进度 (0f ~ 1f)
    private val _thumbnailProgress = MutableStateFlow(0f)
    val thumbnailProgress: StateFlow<Float> = _thumbnailProgress.asStateFlow()

    /**
     * 执行全量扫描
     * 扫描所有图片和视频，写入 Room 数据库
     */
    suspend fun performFullScan() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (isScanning) {
                Log.w(TAG, "Scan already in progress")
                return@withContext
            }
            isScanning = true
        }

        val startTime = System.currentTimeMillis()

        try {
            _scanState.emit(ScanState.Scanning(0, 0, 0f))

            // 1. 查询所有可见媒体（已过滤 IS_PENDING 未发布项与回收站项）
            val allMedia = queryAllMediaFromMediaStore()
            val total = allMedia.size
            Log.i(TAG, "Found $total media files to scan")

            if (total > 0) {
                // 2. 批量写入 Room
                var processedCount = 0
                val batchSize = 100
                val batches = allMedia.chunked(batchSize)
                val hiddenIds = photoDao.getHiddenPhotoIds().toSet()
                val existingExif = photoDao.getExifSnapshots().associateBy { it.id }

                appDatabase.withTransaction {
                    for (batch in batches) {
                        val entities = batch.map { item ->
                            val exif = existingExif[item.id]
                            PhotoEntity(
                                id = item.id,
                                uri = item.uri,
                                displayName = item.displayName,
                                dateTaken = item.dateTaken,
                                dateModified = item.dateModified,
                                dateAdded = item.dateAdded,
                                mimeType = item.mimeType,
                                width = item.width,
                                height = item.height,
                                size = item.size,
                                bucketId = item.bucketId,
                                bucketName = item.bucketName,
                                latitude = exif?.latitude,
                                longitude = exif?.longitude,
                                orientation = item.orientation,
                                isFavorite = item.isFavorite,
                                isHidden = item.id in hiddenIds,
                                isTrashed = false,
                                cameraMake = exif?.cameraMake,
                                cameraModel = exif?.cameraModel,
                                lensModel = exif?.lensModel,
                                isoEquivalent = exif?.isoEquivalent,
                                focalLength = exif?.focalLength,
                                focalLength35mmEquiv = exif?.focalLength35mmEquiv,
                                fNumber = exif?.fNumber,
                                shutterSpeed = exif?.shutterSpeed,
                                exifImageWidth = exif?.exifImageWidth,
                                exifImageHeight = exif?.exifImageHeight,
                                lut1 = exif?.lut1,
                                lut2 = exif?.lut2,
                                flash = exif?.flash,
                                exposureCompensation = exif?.exposureCompensation,
                                meteringMode = exif?.meteringMode,
                                photoStyle = exif?.photoStyle,
                                isHdr = detectUltraHdr(item.uri)
                            )
                        }
                        photoDao.insertAll(entities)

                        processedCount += batch.size
                        val progress = processedCount.toFloat() / total
                        _scanState.emit(ScanState.Scanning(processedCount, total, progress))
                    }
                }
            }

            // 3. 对账：同步回收站标记、清理已彻底不存在的记录（含未发布 pending 残留）、补回缺失媒体
            reconcileTrashedAndStale()

            val duration = System.currentTimeMillis() - startTime
            Log.i(TAG, "Full scan completed: $total media in ${duration}ms")

            _scanState.emit(ScanState.Completed(total, duration))
            scanPreferences.lastScanTime = System.currentTimeMillis() / 1000
            scanPreferences.isScanCompleted = true
            scanPreferences.isExifExtractionCompleted = false

            // 全量扫描完成后，后台提取 EXIF 信息
            extractExifForAllPhotos()
        } catch (e: Exception) {
            Log.e(TAG, "Full scan failed", e)
            _scanState.emit(ScanState.Error(e.message ?: "Unknown error"))
        } finally {
            isScanning = false
        }
    }

    /**
     * 后台批量提取 EXIF 信息（优化版：批量查询+并行处理）
     * 在全量扫描完成后异步执行
     * 使用托管 Job 避免多次全量扫描并发，且不被 ViewModel 生命周期打断
     */
    private fun extractExifForAllPhotos() {
        exifJob?.cancel()
        _exifProgress.value = 0f
        _isExtractingExif.value = true
        exifJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val allPhotoIds = photoDao.getVisiblePhotoIds()
                if (allPhotoIds.isEmpty()) {
                    _exifProgress.value = 1f
                    _isExtractingExif.value = false
                    scanPreferences.isExifExtractionCompleted = true
                    generateThumbnailsForAllPhotos()
                    return@launch
                }

                Log.i(TAG, "Starting EXIF extraction for ${allPhotoIds.size} photos")

                // 批量预加载照片，过滤已有完整EXIF的照片（修复N+1查询）
                val photosNeedingExif = mutableListOf<PhotoEntity>()
                allPhotoIds.chunked(100).forEach { batchIds ->
                    val photos = photoDao.getPhotosByIds(batchIds)
                    photos.forEach { photo ->
                        val hasCameraData = photo.cameraMake != null || photo.cameraModel != null
                        val hasGpsData = photo.latitude != null || photo.longitude != null
                        if (!hasCameraData || !hasGpsData) {
                            photosNeedingExif.add(photo)
                        }
                    }
                }

                val totalToProcess = photosNeedingExif.size
                if (totalToProcess == 0) {
                    _exifProgress.value = 1f
                    _isExtractingExif.value = false
                    scanPreferences.isExifExtractionCompleted = true
                    generateThumbnailsForAllPhotos()
                    return@launch
                }

                Log.i(TAG, "Actually need EXIF extraction for $totalToProcess photos")

                // 并行处理，限制并发数为CPU核心数（最多4个）
                val processed = AtomicInteger(0)
                val concurrency = minOf(Runtime.getRuntime().availableProcessors(), 4)

                coroutineScope {
                    photosNeedingExif.chunked(EXIF_BATCH_SIZE)
                        .chunked(concurrency)
                        .forEach { batchGroup ->
                            val results = batchGroup.map { batch ->
                                async {
                                    processExifBatch(batch)
                                }
                            }.awaitAll()
                            val batchProcessed = results.sum()
                            val current = processed.addAndGet(batchProcessed)
                            _exifProgress.value = (current.toFloat() / totalToProcess).coerceIn(0f, 1f)
                        }
                }

                _exifProgress.value = 1f
                Log.i(TAG, "EXIF extraction completed")
            } catch (e: Exception) {
                Log.e(TAG, "EXIF extraction failed", e)
            } finally {
                _isExtractingExif.value = false
                scanPreferences.isExifExtractionCompleted = true
                fixLegacyHdrLabels()
                generateThumbnailsForAllPhotos()
            }
        }
    }

    /**
     * 处理一批照片的EXIF提取
     * @return 本批处理的照片数量（含跳过的）
     */
    private suspend fun processExifBatch(batch: List<PhotoEntity>): Int {
        val batchUpdates = mutableListOf<PhotoEntity>()
        var processed = 0

        batch.forEach { photo ->
            val uri = try {
                android.net.Uri.parse(photo.uri)
            } catch (e: Exception) {
                processed++
                return@forEach
            }

            val exifData = exifExtractor.extractExif(uri)
            if (exifData != null) {
                batchUpdates.add(ExifExtractor.applyToEntity(photo, exifData))
            }
            processed++
        }

        if (batchUpdates.isNotEmpty()) {
            photoDao.updateAll(batchUpdates)
        }

        return processed
    }

    /**
     * 恢复被中断的 EXIF 提取
     * 当 isScanCompleted = true 但 isExifExtractionCompleted = false 时由 ViewModel 调用
     */
    fun recoverExifExtraction() {
        if (_isExtractingExif.value) {
            Log.i(TAG, "EXIF extraction already in progress, skipping recovery")
            return
        }
        exifJob?.cancel()
        exifJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                extractExifForAllPhotos()
            } catch (e: Exception) {
                Log.e(TAG, "EXIF recovery failed", e)
            }
        }
    }

    /**
     * 执行增量扫描
     * 只扫描新增或修改的媒体
     * @return 是否有数据变化
     */
    suspend fun performIncrementalScan(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (isScanning) {
                Log.w(TAG, "Scan already in progress")
                return@withContext false
            }
            isScanning = true
        }

        val startTime = System.currentTimeMillis()

        try {
            val lastScanTime = scanPreferences.lastScanTime
            val changedMedia = queryMediaModifiedAfter(lastScanTime)

            // H2 修复：时间戳不再于查询后立即推进。
            // 原逻辑在查询后立刻写入新时间戳，若后续 insertAll / EXIF / 缩略图任一环节
            // 抛异常（catch 吞掉且不回滚），这批媒体的 DATE_MODIFIED 已小于新时间戳，
            // 下次增量扫描永远查不到 → 永久漏扫。现改为仅在整个流程成功后推进（见下方）。
            if (changedMedia.isNotEmpty()) {
                val hiddenIds = photoDao.getHiddenPhotoIds().toSet()
                val existingExif = photoDao.getExifSnapshots().associateBy { it.id }

                val entities = changedMedia.map { item ->
                    val exif = existingExif[item.id]
                    PhotoEntity(
                        id = item.id,
                        uri = item.uri,
                        displayName = item.displayName,
                        dateTaken = item.dateTaken,
                        dateModified = item.dateModified,
                        dateAdded = item.dateAdded,
                        mimeType = item.mimeType,
                        width = item.width,
                        height = item.height,
                        size = item.size,
                        bucketId = item.bucketId,
                        bucketName = item.bucketName,
                        latitude = exif?.latitude,
                        longitude = exif?.longitude,
                        orientation = item.orientation,
                        isFavorite = item.isFavorite,
                        isHidden = item.id in hiddenIds,
                        cameraMake = exif?.cameraMake,
                        cameraModel = exif?.cameraModel,
                        lensModel = exif?.lensModel,
                        isoEquivalent = exif?.isoEquivalent,
                        focalLength = exif?.focalLength,
                        focalLength35mmEquiv = exif?.focalLength35mmEquiv,
                        fNumber = exif?.fNumber,
                        shutterSpeed = exif?.shutterSpeed,
                        exifImageWidth = exif?.exifImageWidth,
                        exifImageHeight = exif?.exifImageHeight,
                        lut1 = exif?.lut1,
                        lut2 = exif?.lut2,
                        flash = exif?.flash,
                        exposureCompensation = exif?.exposureCompensation,
                        meteringMode = exif?.meteringMode,
                        photoStyle = exif?.photoStyle,
                        isHdr = detectUltraHdr(item.uri)
                    )
                }
                photoDao.insertAll(entities)

                CoroutineScope(Dispatchers.IO).launch {
                    extractExifForPhotos(changedMedia.map { it.id })
                }

                generateThumbnailsForPhotos(changedMedia.map { it.id })
            }

            // 每次增量扫描都做轻量对账（只查 _ID / IS_TRASHED 两列）：
            // - 外部移入/移出回收站不改变 DATE_MODIFIED，时间戳增量查不到，必须靠对账同步 isTrashed
            // - 外部永久删除/未发布 pending 残留靠对账清理，不再依赖「每 50 次」的节流（用户等不到）
            // - 补回缺失可见媒体（外部新增、回收站恢复、裁剪保存完成等）
            val reconciled = reconcileTrashedAndStale()

            val duration = System.currentTimeMillis() - startTime
            Log.i(TAG, "Incremental scan completed: ${changedMedia.size} media found, ${reconciled} reconciled in ${duration}ms")

            // H2 + M1 修复：仅在全流程成功后推进时间戳。
            // - H2：异常时不推进，下次扫描用旧时间点重查，避免失败媒体永久漏扫
            // - M1：推进到「本次处理媒体的最大 DATE_MODIFIED + 1」而非当前时间，
            //       避免查询条件 >= 在边界秒反复重扫同一批媒体；
            //       无变更时推进到扫描开始秒，覆盖扫描期间的写入。
            val nextScanTime = if (changedMedia.isNotEmpty()) {
                maxOf(changedMedia.maxOf { it.dateModified } + 1, startTime / 1000)
            } else {
                startTime / 1000
            }
            scanPreferences.lastScanTime = maxOf(lastScanTime, nextScanTime)

            _scanState.emit(ScanState.Completed(changedMedia.size, duration))
            return@withContext true
        } catch (e: Exception) {
            Log.e(TAG, "Incremental scan failed", e)
            _scanState.emit(ScanState.Error(e.message ?: "Unknown error"))
            return@withContext false
        } finally {
            isScanning = false
        }
    }

    /**
     * 根据 ID 列表从 MediaStore 精确同步指定照片到 Room
     * 用于恢复/外部变更后精确回写，不依赖时间戳
     */
    suspend fun syncSpecificPhotos(photoIds: List<Long>) = withContext(Dispatchers.IO) {
        if (photoIds.isEmpty()) return@withContext

        val items = queryMediaByIds(photoIds)
        if (items.isEmpty()) return@withContext

        syncItems(items)
    }

    /**
     * 将 MediaStore 查询结果分批写入 Room（每批 200），逐批发射进度。
     * 避免 5900 条一次性 insertAll 造成的长事务卡顿（实测 60s 无反馈）。
     */
    private suspend fun syncItems(items: List<MediaStoreItem>, withPostProcess: Boolean = true) {
        if (items.isEmpty()) return

        val hiddenIds = photoDao.getHiddenPhotoIds().toSet()
        val existingExif = photoDao.getExifSnapshots().associateBy { it.id }
        val total = items.size
        var processed = 0

        items.chunked(SYNC_BATCH_SIZE).forEach { batch ->
            val entities = batch.map { item ->
                val exif = existingExif[item.id]
                PhotoEntity(
                    id = item.id,
                    uri = item.uri,
                    displayName = item.displayName,
                    dateTaken = item.dateTaken,
                    dateModified = item.dateModified,
                    dateAdded = item.dateAdded,
                    mimeType = item.mimeType,
                    width = item.width,
                    height = item.height,
                    size = item.size,
                    bucketId = item.bucketId,
                    bucketName = item.bucketName,
                    latitude = exif?.latitude,
                    longitude = exif?.longitude,
                    orientation = item.orientation,
                    isFavorite = item.isFavorite,
                    isHidden = item.id in hiddenIds,
                    isTrashed = false,
                    cameraMake = exif?.cameraMake,
                    cameraModel = exif?.cameraModel,
                    lensModel = exif?.lensModel,
                    isoEquivalent = exif?.isoEquivalent,
                    focalLength = exif?.focalLength,
                    focalLength35mmEquiv = exif?.focalLength35mmEquiv,
                    fNumber = exif?.fNumber,
                    shutterSpeed = exif?.shutterSpeed,
                    exifImageWidth = exif?.exifImageWidth,
                    exifImageHeight = exif?.exifImageHeight,
                    lut1 = exif?.lut1,
                    lut2 = exif?.lut2,
                    flash = exif?.flash,
                    exposureCompensation = exif?.exposureCompensation,
                    meteringMode = exif?.meteringMode,
                    photoStyle = exif?.photoStyle,
                    isHdr = detectUltraHdr(item.uri)
                )
            }
            photoDao.insertAll(entities)
            processed += batch.size
            _scanState.emit(ScanState.Scanning(processed, total, processed.toFloat() / total))
        }

        if (withPostProcess) {
            val ids = items.map { it.id }
            generateThumbnailsForPhotos(ids)
            CoroutineScope(Dispatchers.IO).launch {
                extractExifForPhotos(ids)
            }
        }
    }

    /**
     * 媒体数量对账（H4）：对比 MediaStore 可见媒体与 Room 记录，补回缺失媒体。
     *
     * 触发场景：权限从「部分访问」升级为「完整访问」后，增量扫描按时间戳查不到
     * 旧媒体，导致 app 永远只显示之前授权的少数照片。此前的差集补扫被埋在
     * 「每 50 次增量扫描」的删除检查节流里，用户几乎不可能等到。
     *
     * 对账使用「包含回收站」的全量 ID 查询，避免把移入回收站的照片误判为已删除（H3）。
     *
     * @return 补回的媒体数量
     */
    suspend fun reconcileMediaStore(): Int = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (isScanning) {
                Log.w(TAG, "Reconcile skipped: scan in progress")
                return@withContext 0
            }
            isScanning = true
        }

        val startTime = System.currentTimeMillis()
        try {
            val restored = reconcileTrashedAndStale()
            val duration = System.currentTimeMillis() - startTime
            Log.i(TAG, "Reconcile completed: $restored media synced in ${duration}ms")
            _scanState.emit(ScanState.Completed(restored, duration))
            if (restored > 0) {
                scanPreferences.lastScanTime = System.currentTimeMillis() / 1000
            }
            restored
        } catch (e: Exception) {
            Log.e(TAG, "Reconcile failed", e)
            _scanState.emit(ScanState.Error(e.message ?: "Unknown error"))
            0
        } finally {
            isScanning = false
        }
    }

    /**
     * 对账 MediaStore（过滤未发布 pending）与 Room：
     * 1) 清理 MediaStore 中已彻底不存在的残留记录（永久删除、pending 占位残留）
     * 2) 同步回收站状态 isTrashed —— 回收站条目保留 Room 记录（收藏/隐藏/EXIF）但从 UI 隐藏
     * 3) 补回缺失的可见媒体（新增、从回收站恢复、裁剪生成、权限升级）
     *
     * 部分授权时 MediaStore 可见集合不完整，只允许补回缺失项，不做清理与回收站标记，避免误删。
     * @return 本次同步的媒体数量
     */
    private suspend fun reconcileTrashedAndStale(): Int {
        // null 表示查询失败（不要误删）；空列表表示确实没有任何媒体（FULL 权限下应清空残留）
        val states = queryAllMediaIdAndTrashStates() ?: return 0

        val visibleIds = HashSet<Long>(states.size)
        val trashedIds = HashSet<Long>()
        states.forEach { (id, trashed) ->
            if (trashed) trashedIds.add(id) else visibleIds.add(id)
        }

        val roomStates = photoDao.getAllTrashStates()
        val roomIds = roomStates.map { it.id }.toSet()
        var synced = 0

        if (MediaAccessHelper.getAccessLevel(context) == MediaAccessHelper.AccessLevel.FULL) {
            // 1) 彻底不存在 → 清理
            val existingIds = visibleIds + trashedIds
            val staleIds = roomIds - existingIds
            if (staleIds.isNotEmpty()) {
                Log.i(TAG, "Removing ${staleIds.size} stale records")
                staleIds.chunked(500).forEach { batch ->
                    thumbnailManager.deleteThumbnails(batch.toSet())
                    photoDao.deleteByIds(batch)
                }
                synced += staleIds.size
            }

            // 2) 回收站状态同步
            val nowTrashed = roomStates
                .filter { !it.isTrashed && it.id in trashedIds }
                .map { it.id }
            if (nowTrashed.isNotEmpty()) {
                Log.i(TAG, "Marking ${nowTrashed.size} records as trashed")
                nowTrashed.chunked(500).forEach { batch ->
                    photoDao.updateTrashedBatch(batch, true)
                }
                synced += nowTrashed.size
            }

            val restoredIds = roomStates
                .filter { it.isTrashed && it.id in visibleIds }
                .map { it.id }
            if (restoredIds.isNotEmpty()) {
                Log.i(TAG, "Restoring ${restoredIds.size} records from trash")
                restoredIds.chunked(500).forEach { batch ->
                    photoDao.updateTrashedBatch(batch, false)
                }
                syncSpecificPhotos(restoredIds)
                synced += restoredIds.size
            }
        }

        // 3) 补回缺失的可见媒体
        val missingVisible = visibleIds - roomIds
        if (missingVisible.isNotEmpty()) {
            Log.i(TAG, "Adding ${missingVisible.size} missing visible records")
            missingVisible.toList().chunked(400).forEach { batch ->
                syncSpecificPhotos(batch)
            }
            synced += missingVisible.size
        }

        return synced
    }

    /**
     * 删除单条媒体记录
     */
    suspend fun deletePhoto(photoId: Long) = withContext(Dispatchers.IO) {
        thumbnailManager.deleteThumbnail(photoId)
        mutex.withLock { photoDao.deleteById(photoId) }
    }

    /**
     * 批量删除媒体记录（单次事务，避免逐条删除触发多次 Room Flow 重新查询）
     */
    suspend fun deletePhotos(photoIds: List<Long>) = withContext(Dispatchers.IO) {
        if (photoIds.isEmpty()) return@withContext
        thumbnailManager.deleteThumbnails(photoIds)
        mutex.withLock { photoDao.deleteByIds(photoIds) }
    }

    /**
     * 批量更新收藏状态
     */
    suspend fun updateFavorite(photoIds: List<Long>, isFavorite: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock { photoDao.updateFavoriteBatch(photoIds, isFavorite) }
    }

    /**
     * 为指定照片批量提取 EXIF 信息
     * 全量扫描仍在提取时不重复工作（最终会被全量覆盖）
     * 失败的照片 5 秒后重试一次（覆盖相机后处理未完成的场景）
     */
    private suspend fun extractExifForPhotos(photoIds: List<Long>) = withContext(Dispatchers.IO) {
        val batchUpdates = mutableListOf<PhotoEntity>()
        val failedIds = mutableListOf<Long>()

        photoIds.forEach { id ->
            val photo = photoDao.getPhotoById(id) ?: return@forEach
            val uri = android.net.Uri.parse(photo.uri)
            val exifData = exifExtractor.extractExif(uri)
            if (exifData != null) {
                batchUpdates.add(ExifExtractor.applyToEntity(photo, exifData))
            } else {
                failedIds.add(id)
            }
        }
        if (batchUpdates.isNotEmpty()) {
            photoDao.updateAll(batchUpdates)
        }

        // 失败的照片延迟重试，给相机后处理留出完成时间
        if (failedIds.isNotEmpty()) {
            Log.w(TAG, "EXIF extraction failed for ${failedIds.size} photos, retrying in 5s")
            delay(5000)
            retryExtractExif(failedIds)
        }
    }

    /**
     * 重试失败的 EXIF 提取
     * 通常发生在照片文件尚未完全写入或后处理未完成时
     */
    private suspend fun retryExtractExif(photoIds: List<Long>) = withContext(Dispatchers.IO) {
        val batchUpdates = mutableListOf<PhotoEntity>()
        photoIds.forEach { id ->
            val photo = photoDao.getPhotoById(id) ?: return@forEach
            val uri = android.net.Uri.parse(photo.uri)
            val exifData = exifExtractor.extractExif(uri)
            if (exifData != null) {
                batchUpdates.add(ExifExtractor.applyToEntity(photo, exifData))
            }
        }
        if (batchUpdates.isNotEmpty()) {
            Log.i(TAG, "Retry EXIF succeeded for ${batchUpdates.size}/${photoIds.size} photos")
            photoDao.updateAll(batchUpdates)
        } else {
            Log.w(TAG, "Retry EXIF still failed for all ${photoIds.size} photos")
        }
    }

    /**
     * 检测 Ultra HDR — 读取 JPEG 文件前 128KB 搜索 gainmap XMP 命名空间
     * Google Ultra HDR 规范要求 XMP 中包含 "http://ns.adobe.com/hdr-gain-map/1.0/"
     * 仅对 JPEG 格式做检测，HEIC/AVIF/其他格式直接返回 false
     */
    private fun detectUltraHdr(uriString: String): Boolean {
        return try {
            val uri = Uri.parse(uriString)
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArray(128 * 1024)
                val bytesRead = stream.read(buffer)
                bytesRead > 0 && String(buffer, 0, bytesRead, Charsets.ISO_8859_1)
                    .contains("hdr-gain-map")
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 修正旧数据：全量扫描结束后，重新检测所有 isHdr=0 的 JPEG 照片
     * 仅在全量扫描末尾执行，不在增量扫描或启动时执行
     */
    private suspend fun fixLegacyHdrLabels() = withContext(Dispatchers.IO) {
        try {
            val ids = photoDao.getNonHdrJpegIds()
            if (ids.isEmpty()) return@withContext

            Log.i(TAG, "Fixing legacy HDR labels for ${ids.size} JPEG photos")
            val updates = mutableListOf<PhotoEntity>()
            ids.forEach { id ->
                val photo = photoDao.getPhotoById(id) ?: return@forEach
                if (detectUltraHdr(photo.uri)) {
                    updates.add(photo.copy(isHdr = true))
                }
            }
            if (updates.isNotEmpty()) {
                photoDao.updateAll(updates)
                Log.i(TAG, "Fixed HDR labels: ${updates.size} photos updated")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Legacy HDR label fix failed", e)
        }
    }

    // ==================== 缩略图生成 ====================

    /**
     * 为所有照片生成缩略图（优化版：并行处理）
     * 在 EXIF 提取完成后异步执行
     */
    private fun generateThumbnailsForAllPhotos() {
        thumbnailJob?.cancel()
        _thumbnailProgress.value = 0f
        _isGeneratingThumbnails.value = true
        thumbnailJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val allPhotos = photoDao.getAllPhotos()
                if (allPhotos.isEmpty()) {
                    _thumbnailProgress.value = 1f
                    _isGeneratingThumbnails.value = false
                    return@launch
                }

                Log.i(TAG, "Starting thumbnail generation for ${allPhotos.size} photos")

                // 过滤出需要生成缩略图的照片
                val photosNeedingThumbnail = allPhotos.filter { photo ->
                    val expected = thumbnailManager.thumbnailFileFor(photo.id)
                    photo.thumbnailPath != expected.absolutePath || !expected.exists()
                }

                val totalToProcess = photosNeedingThumbnail.size

                if (totalToProcess == 0) {
                    _thumbnailProgress.value = 1f
                    _isGeneratingThumbnails.value = false
                    return@launch
                }

                Log.i(TAG, "Actually need thumbnail generation for $totalToProcess photos")

                // 并行处理，限制并发数为CPU核心数（最多4个）
                val processed = AtomicInteger(0)
                val thumbnailBatchSize = 50
                val concurrency = minOf(Runtime.getRuntime().availableProcessors(), 4)

                coroutineScope {
                    photosNeedingThumbnail.chunked(thumbnailBatchSize)
                        .chunked(concurrency)
                        .forEach { batchGroup ->
                            val results = batchGroup.map { batch ->
                                async {
                                    processThumbnailBatch(batch)
                                }
                            }.awaitAll()
                            val batchProcessed = results.sum()
                            val current = processed.addAndGet(batchProcessed)
                            _thumbnailProgress.value = (current.toFloat() / totalToProcess).coerceIn(0f, 1f)
                        }
                }

                _thumbnailProgress.value = 1f
                Log.i(TAG, "Thumbnail generation completed")
            } catch (e: Exception) {
                Log.e(TAG, "Thumbnail generation failed", e)
            } finally {
                _isGeneratingThumbnails.value = false
            }
        }
    }

    /**
     * 处理一批照片的缩略图生成
     * @return 本批处理的照片数量（含跳过的）
     */
    private suspend fun processThumbnailBatch(batch: List<PhotoEntity>): Int {
        val batchUpdates = mutableListOf<PhotoEntity>()
        var processed = 0

        batch.forEach { photo ->
            val uri = try {
                android.net.Uri.parse(photo.uri)
            } catch (e: Exception) {
                processed++
                return@forEach
            }

            val path = thumbnailManager.generateThumbnail(uri, photo.id, photo.mimeType, photo.displayName)
            if (path != null) {
                batchUpdates.add(photo.copy(thumbnailPath = path))
            }
            processed++
        }

        // 批量更新数据库
        if (batchUpdates.isNotEmpty()) {
            photoDao.updateAll(batchUpdates)
        }

        return processed
    }

    /**
     * 为指定照片列表生成缩略图（优化版：批量查询+并行处理）
     * 用于增量扫描后为新照片生成缩略图
     */
    private fun generateThumbnailsForPhotos(photoIds: List<Long>) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // 批量查询照片（避免N+1查询）
                val allPhotos = photoDao.getPhotosByIds(photoIds)

                // 过滤出需要生成缩略图的照片
                val photosNeedingThumbnail = allPhotos.filter { photo ->
                    val expected = thumbnailManager.thumbnailFileFor(photo.id)
                    photo.thumbnailPath != expected.absolutePath || !expected.exists()
                }

                if (photosNeedingThumbnail.isEmpty()) {
                    Log.i(TAG, "Incremental thumbnail generation: all thumbnails exist")
                    return@launch
                }

                Log.i(TAG, "Incremental thumbnail generation for ${photosNeedingThumbnail.size} photos")

                // 并行处理
                coroutineScope {
                    photosNeedingThumbnail.chunked(10).map { batch ->
                        async {
                            processThumbnailBatch(batch)
                        }
                    }.awaitAll()
                }

                Log.i(TAG, "Incremental thumbnail generation completed")
            } catch (e: Exception) {
                Log.e(TAG, "Incremental thumbnail generation failed", e)
            }
        }
    }

    // ==================== MediaStore 查询 ====================

    private fun queryAllMediaFromMediaStore(): List<MediaStoreItem> {
        val items = mutableListOf<MediaStoreItem>()
        val uri = MediaStore.Files.getContentUri("external")

        val selection = "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
                "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
                "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"

        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.WIDTH,
            MediaStore.Files.FileColumns.HEIGHT,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.BUCKET_ID,
            MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Files.FileColumns.ORIENTATION,
            MediaStore.Files.FileColumns.IS_FAVORITE,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )

        val bundle = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
            putStringArray(
                ContentResolver.QUERY_ARG_SORT_COLUMNS,
                arrayOf(MediaStore.Files.FileColumns.DATE_MODIFIED)
            )
            putInt(
                ContentResolver.QUERY_ARG_SORT_DIRECTION,
                ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
            )
        }

        context.contentResolver.query(uri, projection, bundle, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID))
                val mediaType = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE))
                // MediaStore 对 .jxl/.avif 等新格式可能返回 null MIME，不能直接跳过。
                // 保留 displayName，后续通过扩展名在 Photo.isJxl/isAvif 中兜底识别。
                val mimeType = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE))
                    ?: "image/*"

                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO

                val photoUri: Uri = if (isVideo) {
                    ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                }

                val dateTaken = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_TAKEN))
                val dateModified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED))
                val dateAdded = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED))

                val finalDateTaken = when {
                    dateTaken > 0 -> dateTaken
                    dateModified > 0 -> dateModified * 1000L
                    dateAdded > 0 -> dateAdded * 1000L
                    else -> System.currentTimeMillis()
                }

                items.add(
                    MediaStoreItem(
                        id = id,
                        uri = photoUri.toString(),
                        displayName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                        mimeType = mimeType,
                        dateTaken = finalDateTaken,
                        dateModified = dateModified,
                        dateAdded = dateAdded,
                        width = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.WIDTH)),
                        height = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.HEIGHT)),
                        size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)),
                        bucketId = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_ID)),
                        bucketName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)) ?: "Unknown",
                        orientation = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.ORIENTATION)),
                        isFavorite = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.IS_FAVORITE)) == 1,
                        isVideo = isVideo
                    )
                )
            }
        }

        return items
    }

    private fun queryMediaModifiedAfter(modifiedAfter: Long): List<MediaStoreItem> {
        val items = mutableListOf<MediaStoreItem>()
        val uri = MediaStore.Files.getContentUri("external")

        val selection = "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
                "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
                "AND ${MediaStore.Files.FileColumns.DATE_MODIFIED} >= $modifiedAfter " +
                "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"

        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.WIDTH,
            MediaStore.Files.FileColumns.HEIGHT,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.BUCKET_ID,
            MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Files.FileColumns.ORIENTATION,
            MediaStore.Files.FileColumns.IS_FAVORITE,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )

        val bundle = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
        }

        context.contentResolver.query(uri, projection, bundle, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID))
                val mediaType = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE))
                // MediaStore 对 .jxl/.avif 等新格式可能返回 null MIME，不能直接跳过
                val mimeType = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE))
                    ?: "image/*"

                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO

                val photoUri: Uri = if (isVideo) {
                    ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                }

                val dateTaken = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_TAKEN))
                val dateModified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED))
                val dateAdded = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED))

                val finalDateTaken = when {
                    dateTaken > 0 -> dateTaken
                    dateModified > 0 -> dateModified * 1000L
                    dateAdded > 0 -> dateAdded * 1000L
                    else -> System.currentTimeMillis()
                }

                items.add(
                    MediaStoreItem(
                        id = id,
                        uri = photoUri.toString(),
                        displayName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                        mimeType = mimeType,
                        dateTaken = finalDateTaken,
                        dateModified = dateModified,
                        dateAdded = dateAdded,
                        width = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.WIDTH)),
                        height = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.HEIGHT)),
                        size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)),
                        bucketId = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_ID)),
                        bucketName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)) ?: "Unknown",
                        orientation = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.ORIENTATION)),
                        isFavorite = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.IS_FAVORITE)) == 1,
                        isVideo = isVideo
                    )
                )
            }
        }

        return items
    }

    private fun queryMediaByIds(photoIds: List<Long>): List<MediaStoreItem> {
        if (photoIds.isEmpty()) return emptyList()
        val items = mutableListOf<MediaStoreItem>()
        val uri = MediaStore.Files.getContentUri("external")

        val idList = photoIds.joinToString(",")
        val selection = "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
                "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
                "AND ${MediaStore.Files.FileColumns._ID} IN ($idList) " +
                "AND ${MediaStore.MediaColumns.IS_TRASHED} = 0 " +
                "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"

        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.WIDTH,
            MediaStore.Files.FileColumns.HEIGHT,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.BUCKET_ID,
            MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Files.FileColumns.ORIENTATION,
            MediaStore.Files.FileColumns.IS_FAVORITE,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )

        context.contentResolver.query(uri, projection, selection, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID))
                val mediaType = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE))
                // MediaStore 对 .jxl/.avif 等新格式可能返回 null MIME，不能直接跳过
                val mimeType = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE))
                    ?: "image/*"

                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO

                val photoUri: Uri = if (isVideo) {
                    ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                }

                val dateTaken = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_TAKEN))
                val dateModified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED))
                val dateAdded = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED))

                val finalDateTaken = when {
                    dateTaken > 0 -> dateTaken
                    dateModified > 0 -> dateModified * 1000L
                    dateAdded > 0 -> dateAdded * 1000L
                    else -> System.currentTimeMillis()
                }

                items.add(
                    MediaStoreItem(
                        id = id,
                        uri = photoUri.toString(),
                        displayName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                        mimeType = mimeType,
                        dateTaken = finalDateTaken,
                        dateModified = dateModified,
                        dateAdded = dateAdded,
                        width = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.WIDTH)),
                        height = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.HEIGHT)),
                        size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)),
                        bucketId = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_ID)),
                        bucketName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)) ?: "Unknown",
                        orientation = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.ORIENTATION)),
                        isFavorite = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.IS_FAVORITE)) == 1,
                        isVideo = isVideo
                    )
                )
            }
        }

        return items
    }

    /**
     * 查询 MediaStore 中所有非 pending 媒体的 (_ID, IS_TRASHED)。
     * 只查两列，性能轻量，用于回收站状态同步与残留记录清理。
     */
    private fun queryAllMediaIdAndTrashStates(): List<Pair<Long, Boolean>>? {
        val result = mutableListOf<Pair<Long, Boolean>>()
        val uri = MediaStore.Files.getContentUri("external")
        val selection = "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} " +
                "OR ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) " +
                "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.IS_TRASHED
        )
        val bundle = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
        }
        val cursor = try {
            context.contentResolver.query(uri, projection, bundle, null)
        } catch (e: Exception) {
            Log.e(TAG, "queryAllMediaIdAndTrashStates failed", e)
            null
        } ?: return null
        cursor.use { c ->
            val idIndex = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val trashedIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_TRASHED)
            while (c.moveToNext()) {
                result.add(c.getLong(idIndex) to (c.getInt(trashedIndex) == 1))
            }
        }
        return result
    }

    /**
     * MediaStore 查询结果的内部数据类
     */
    private data class MediaStoreItem(
        val id: Long,
        val uri: String,
        val displayName: String?,
        val mimeType: String,
        val dateTaken: Long,
        val dateModified: Long,
        val dateAdded: Long,
        val width: Int,
        val height: Int,
        val size: Long,
        val bucketId: Long,
        val bucketName: String,
        val orientation: Int,
        val isFavorite: Boolean,
        val isVideo: Boolean
    )
}