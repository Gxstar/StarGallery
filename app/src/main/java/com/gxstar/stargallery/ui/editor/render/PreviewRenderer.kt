package com.gxstar.stargallery.ui.editor.render

import android.graphics.Bitmap
import android.graphics.BitmapShader
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import android.graphics.Color
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.widget.ImageView
import com.gxstar.stargallery.ui.editor.lut.LutAtlasData
import com.gxstar.stargallery.ui.editor.model.EditAdjustments

/**
 * 预览渲染：把 [EditorShader] 以 RenderEffect 挂在普通 ImageView 上。
 * 拖动滑杆只更新 uniform 并重建 RenderEffect，不重新解码、不重建位图。
 */
class PreviewRenderer {

    private val shader: RuntimeShader = EditorShader.createRuntimeShader()

    /** 无 LUT 时占位输入（RuntimeShader 要求所有 uniform shader 都有绑定） */
    private val fallbackShader: Shader = run {
        val bmp = createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        bmp[0, 0] = Color.BLACK
        BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }

    fun apply(
        imageView: ImageView,
        adjustments: EditAdjustments,
        lutAtlas: LutAtlasData?,
        lutStrength: Float
    ) {
        EditorShader.bind(shader, adjustments, lutAtlas, lutStrength, fallbackShader)
        imageView.setRenderEffect(EditorShader.createEffect(shader))
    }

    /** 显示未调色的原图（长按对比 / 调色参数全默认且无 LUT 时） */
    fun clear(imageView: ImageView) {
        imageView.setRenderEffect(null)
    }
}
