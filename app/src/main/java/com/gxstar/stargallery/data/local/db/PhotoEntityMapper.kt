package com.gxstar.stargallery.data.local.db

import androidx.core.net.toUri
import com.gxstar.stargallery.data.model.Photo

/**
 * [PhotoEntity] -> 领域模型 [Photo] 的唯一映射。
 *
 * 所有 ViewModel 必须使用此映射，禁止各自复制一份字段列表——
 * 历史上三处复制曾导致 HiddenViewModel 漏掉 displayName，
 * 进而让隐藏页 Photo 的扩展名/格式判断失效。
 *
 * 注意：Photo.dateExpiration 在 PhotoEntity 中暂无对应列，保留默认值 0。
 */
fun PhotoEntity.toPhoto(): Photo = Photo(
    id = id,
    uri = uri.toUri(),
    dateTaken = dateTaken,
    dateModified = dateModified,
    dateAdded = dateAdded,
    mimeType = mimeType,
    width = width,
    height = height,
    size = size,
    bucketId = bucketId,
    bucketName = bucketName,
    latitude = latitude,
    longitude = longitude,
    orientation = orientation,
    isFavorite = isFavorite,
    isHidden = isHidden,
    isHdr = isHdr,
    thumbnailPath = thumbnailPath,
    displayName = displayName
)
