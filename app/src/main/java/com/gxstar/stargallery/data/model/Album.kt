package com.gxstar.stargallery.data.model

import android.net.Uri

data class Album(
    val id: Long,
    val name: String,
    val coverUri: Uri?,
    val photoCount: Int,
    val isExcluded: Boolean = false,
    val lastTakenAt: Long = 0L
)

/**
 * 相册页顶部的「回忆」卡片数据。
 * 由 MediaStore 全量扫描时顺带聚合，不额外查询。
 */
data class Memory(
    val key: String,
    val kind: Kind,
    val year: Int,
    val month: Int,
    val day: Int,
    val photoCount: Int,
    val coverUris: List<Uri>,
    val anchorPhotoId: Long,
    val anchorBucketId: Long
) {
    enum class Kind {
        /** 往年同月同日 */
        ON_THIS_DAY,
        /** 过去某个自然月 */
        MONTH
    }
}

data class AlbumPageData(
    val albums: List<Album>,
    val memories: List<Memory>
)
