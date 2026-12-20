package com.gxstar.stargallery.ui.editor.model

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** 调整面板分类：明度 / 色彩 */
enum class AdjustCategory { TONE, COLOR }

/** 全部可调参数及取值范围 */
enum class AdjustParam(
    val category: AdjustCategory,
    val min: Float,
    val max: Float,
    val step: Float,
    val default: Float,
    val isEv: Boolean = false
) {
    EXPOSURE(AdjustCategory.TONE, -2f, 2f, 0.1f, 0f, isEv = true),
    CONTRAST(AdjustCategory.TONE, -100f, 100f, 1f, 0f),
    HIGHLIGHTS(AdjustCategory.TONE, -100f, 100f, 1f, 0f),
    SHADOWS(AdjustCategory.TONE, -100f, 100f, 1f, 0f),
    WHITES(AdjustCategory.TONE, -100f, 100f, 1f, 0f),
    BLACKS(AdjustCategory.TONE, -100f, 100f, 1f, 0f),
    SATURATION(AdjustCategory.COLOR, -100f, 100f, 1f, 0f),
    VIBRANCE(AdjustCategory.COLOR, -100f, 100f, 1f, 0f),
    TEMPERATURE(AdjustCategory.COLOR, -100f, 100f, 1f, 0f),
    TINT(AdjustCategory.COLOR, -100f, 100f, 1f, 0f)
}

enum class EditorTool { CROP, ADJUST, LUT }

@Parcelize
data class EditAdjustments(
    val exposureEv: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val whites: Float = 0f,
    val blacks: Float = 0f,
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f
) : Parcelable {

    val isDefault: Boolean get() = this == EditAdjustments()

    fun valueOf(param: AdjustParam): Float = when (param) {
        AdjustParam.EXPOSURE -> exposureEv
        AdjustParam.CONTRAST -> contrast
        AdjustParam.HIGHLIGHTS -> highlights
        AdjustParam.SHADOWS -> shadows
        AdjustParam.WHITES -> whites
        AdjustParam.BLACKS -> blacks
        AdjustParam.SATURATION -> saturation
        AdjustParam.VIBRANCE -> vibrance
        AdjustParam.TEMPERATURE -> temperature
        AdjustParam.TINT -> tint
    }

    fun with(param: AdjustParam, value: Float): EditAdjustments = when (param) {
        AdjustParam.EXPOSURE -> copy(exposureEv = value)
        AdjustParam.CONTRAST -> copy(contrast = value)
        AdjustParam.HIGHLIGHTS -> copy(highlights = value)
        AdjustParam.SHADOWS -> copy(shadows = value)
        AdjustParam.WHITES -> copy(whites = value)
        AdjustParam.BLACKS -> copy(blacks = value)
        AdjustParam.SATURATION -> copy(saturation = value)
        AdjustParam.VIBRANCE -> copy(vibrance = value)
        AdjustParam.TEMPERATURE -> copy(temperature = value)
        AdjustParam.TINT -> copy(tint = value)
    }
}

/**
 * 几何变换约定（归一化坐标系均以显示方向为准）：
 * upright 源图 → flipH / flipV → 顺时针 rotate(90° × quarterTurns) → 裁剪框（裁剪框的坐标系就是旋转后的显示坐标系）
 */
@Parcelize
data class EditGeometry(
    val cropLeft: Float = 0f,
    val cropTop: Float = 0f,
    val cropRight: Float = 1f,
    val cropBottom: Float = 1f,
    val quarterTurns: Int = 0,
    val flipH: Boolean = false,
    val flipV: Boolean = false
) : Parcelable {

    val cropWidth: Float get() = cropRight - cropLeft
    val cropHeight: Float get() = cropBottom - cropTop

    val isDefault: Boolean get() = this == EditGeometry()

    fun withCrop(left: Float, top: Float, right: Float, bottom: Float): EditGeometry =
        copy(
            cropLeft = left.coerceIn(0f, 1f),
            cropTop = top.coerceIn(0f, 1f),
            cropRight = right.coerceIn(0f, 1f),
            cropBottom = bottom.coerceIn(0f, 1f)
        )
}

@Parcelize
data class LutSelection(
    val id: String,
    val name: String,
    val strength: Float = 1f
) : Parcelable

@Parcelize
data class EditState(
    val geometry: EditGeometry = EditGeometry(),
    val adjustments: EditAdjustments = EditAdjustments(),
    val lut: LutSelection? = null
) : Parcelable {
    val isDirty: Boolean get() = !geometry.isDefault || !adjustments.isDefault || lut != null
}
