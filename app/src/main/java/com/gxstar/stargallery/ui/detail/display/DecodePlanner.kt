package com.gxstar.stargallery.ui.detail.display

import com.gxstar.stargallery.data.model.Photo

/**
 * 详情页图片解码路径（只决定怎么解码，不决定窗口色彩模式）。
 */
enum class DecodePlan {
    /** AVIF：原生 ImageDecoder 优先，不支持时回退 libavif 直连（现有实现） */
    AVIF_ADAPTIVE,
    /** JPEG / HEIC 的 HDR 候选：先 200px 探测，再原生整图或普通回退（现有实现） */
    HDR_PROBE,
    /** JXL：jxl-coder 字节流直连（现有实现） */
    JXL_DIRECT,
    /** Glide 子采样大图（GlideZoomImageView + AvifRegionDecoder） */
    SUBSAMPLED,
    /** Glide 整图 */
    FULL_IMAGE
}

/** 解码规划的纯数据输入（可脱离 Android 单测）。 */
data class PhotoDecodeTraits(
    val isAvif: Boolean,
    val isJxl: Boolean,
    val isHeic: Boolean,
    val isJpeg: Boolean,
    val isRaw: Boolean,
    val isKnownHdr: Boolean
)

/**
 * 解码路径选择器（纯逻辑）。
 *
 * 与旧逻辑唯一的刻意差异：HDR 开关关闭时，JPEG/HEIC 不再走 [DecodePlan.HDR_PROBE]，
 * 直接按 SDR 常规路径加载（大图子采样 / 整图），由 DisplayModeResolver 保证窗口不为 HDR。
 * AVIF / JXL 仍需按格式走各自的专用解码器，但窗口模式同样会被策略过滤。
 */
object DecodePlanner {

    /** 与 PhotoPageViewHolder 中 needSubsampling 判定保持一致 */
    const val SUBSAMPLING_THRESHOLD = 2000

    fun traitsOf(photo: Photo): PhotoDecodeTraits = PhotoDecodeTraits(
        isAvif = photo.isAvif,
        isJxl = photo.isJxl,
        isHeic = photo.isHeic,
        isJpeg = photo.isJpeg,
        isRaw = photo.isRaw,
        isKnownHdr = photo.isHdr
    )

    fun plan(photo: Photo, maxDimension: Int, hdrEnabled: Boolean): DecodePlan =
        plan(traitsOf(photo), maxDimension, hdrEnabled)

    fun plan(traits: PhotoDecodeTraits, maxDimension: Int, hdrEnabled: Boolean): DecodePlan {
        val needSubsampling =
            !traits.isJxl && (maxDimension >= SUBSAMPLING_THRESHOLD || traits.isRaw)
        val isHdrCandidate = traits.isKnownHdr || traits.isJpeg || traits.isHeic
        return when {
            traits.isAvif -> DecodePlan.AVIF_ADAPTIVE
            hdrEnabled && isHdrCandidate -> DecodePlan.HDR_PROBE
            traits.isJxl -> DecodePlan.JXL_DIRECT
            needSubsampling -> DecodePlan.SUBSAMPLED
            else -> DecodePlan.FULL_IMAGE
        }
    }
}
