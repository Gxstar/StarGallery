package com.gxstar.stargallery.ui.editor.lut

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.net.Uri
import android.util.Log
import android.util.LruCache
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.toColorInt
import com.gxstar.stargallery.R
import com.gxstar.stargallery.ui.editor.render.CpuEditRenderer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class LutEntry(
    val id: String,
    val name: String,
    val builtin: Boolean
)

sealed class LutImportResult {
    data class Success(val entry: LutEntry) : LutImportResult()
    data class Failure(val message: String) : LutImportResult()
}

/**
 * 内置 LUT（assets/luts 下的 .cube，自研生成）+ 用户导入的 .cube（filesDir/luts）。
 * 解析结果与图集都进 LruCache，重复切换不重复解析/上传纹理。
 */
@Singleton
class LutRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lutsDir: File
        get() = File(context.filesDir, "luts").apply { if (!exists()) mkdirs() }

    private val lutCache = LruCache<String, Lut3D>(8)
    private val atlasCache = LruCache<String, LutAtlasData>(12)
    private val thumbCache = LruCache<String, Bitmap>(24)

    private val _entries = MutableStateFlow<List<LutEntry>>(emptyList())
    val entries: StateFlow<List<LutEntry>> = _entries.asStateFlow()

    @Volatile
    private var sampleBitmap: Bitmap? = null

    /** 当前照片的中心方图小样（96px）；存在时 LUT 缩略图用它而不是程序化小样 */
    @Volatile
    private var thumbSource: Bitmap? = null

    private val builtins: List<Pair<String, Int>> = listOf(
        "autumn_warm.cube" to R.string.editor_lut_autumn_warm,
        "teal_orange.cube" to R.string.editor_lut_teal_orange,
        "vintage_film.cube" to R.string.editor_lut_vintage_film,
        "cool_clear.cube" to R.string.editor_lut_cool_clear,
        "mono.cube" to R.string.editor_lut_mono,
        "cream.cube" to R.string.editor_lut_cream,
        "morandi.cube" to R.string.editor_lut_morandi
    )

    fun builtinCount(): Int = builtins.size

    /** 扫描内置 + 自定义，刷新列表 */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        val list = ArrayList<LutEntry>()
        builtins.forEach { (asset, nameRes) ->
            list.add(LutEntry("builtin:$asset", context.getString(nameRes), builtin = true))
        }
        val files = lutsDir.listFiles { f -> f.isFile && f.name.endsWith(".cube", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        files.forEach { f ->
            val id = idForFile(f)
            val name = prefs.getString(id, null) ?: f.nameWithoutExtension.take(8)
            list.add(LutEntry(id, name, builtin = false))
        }
        _entries.value = list
    }

    /** 读取并解析 LUT（带缓存） */
    suspend fun loadLut(entry: LutEntry): Lut3D? = withContext(Dispatchers.IO) {
        lutCache.get(entry.id)?.let { return@withContext it }
        val text = readSourceText(entry) ?: return@withContext null
        try {
            val lut = CubeLutParser.parse(text)
            lutCache.put(entry.id, lut)
            lut
        } catch (e: Exception) {
            Log.w(TAG, "parse lut failed id=${entry.id}: ${e.message}")
            null
        }
    }

    private fun readSourceText(entry: LutEntry): String? {
        return try {
            if (entry.builtin) {
                val asset = entry.id.removePrefix("builtin:")
                context.assets.open("luts/$asset").bufferedReader().use { it.readText() }
            } else {
                val file = lutsDir.listFiles()?.firstOrNull { idForFile(it) == entry.id } ?: return null
                if (file.length() > MAX_CUBE_BYTES) return null
                file.readText()
            }
        } catch (e: Exception) {
            Log.w(TAG, "read lut source failed id=${entry.id}", e)
            null
        }
    }

    /** 生成/获取 GPU 图集（切 LUT 时用） */
    suspend fun atlasFor(entry: LutEntry): LutAtlasData? = withContext(Dispatchers.Default) {
        atlasCache.get(entry.id)?.let { return@withContext it }
        val lut = loadLut(entry) ?: return@withContext null
        val atlas = LutAtlas.create(lut)
        atlasCache.put(entry.id, atlas)
        atlas
    }

    /**
     * 用当前照片生成缩略图小样（居中裁方 → 96px），并清空旧缩略图缓存。
     * 需在后台线程调用；传 null 可清空改回程序化小样。
     */
    fun setThumbnailSource(source: Bitmap?) {
        thumbSource = source?.let { makeSquareSample(it) }
        thumbCache.evictAll()
    }

    /** 生成/获取缩略图（当前照片小样 + 该 LUT；无照片时退回程序化小样） */
    suspend fun thumbnailFor(entry: LutEntry): Bitmap? = withContext(Dispatchers.Default) {
        thumbCache.get(entry.id)?.let { return@withContext it }
        val lut = loadLut(entry) ?: return@withContext null
        val base = sampleBitmapCopy() ?: return@withContext null
        CpuEditRenderer.applyLutInPlace(base, lut, 1f)
        thumbCache.put(entry.id, base)
        base
    }

    /** 「无」选项使用的原图小样 */
    fun originalThumbnail(): Bitmap = sampleBitmapCopy() ?: createSampleBitmap()

    private fun sampleBitmapCopy(): Bitmap? {
        val base = thumbSource ?: sampleBitmap ?: createSampleBitmap().also { sampleBitmap = it }
        return base.copy(Bitmap.Config.ARGB_8888, true)
    }

    /** 居中裁成正方形并缩到 SAMPLE_SIZE；不修改源图 */
    private fun makeSquareSample(src: Bitmap): Bitmap {
        val side = minOf(src.width, src.height).coerceAtLeast(1)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val square = Bitmap.createBitmap(src, x, y, side, side)
        if (side == SAMPLE_SIZE && square.width == SAMPLE_SIZE) return square
        val scaled = square.scale(SAMPLE_SIZE, SAMPLE_SIZE, true)
        if (square !== src && square !== scaled) square.recycle()
        return scaled
    }

    /**
     * 导入 `.cube`：读取（≤64MB）→ 解析校验 → 按内容 SHA-1 落盘到 filesDir/luts → 刷新列表。
     */
    suspend fun importCube(uri: Uri, suggestedName: String?): LutImportResult = withContext(Dispatchers.IO) {
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_CUBE_BYTES) throw LutParseException("File too large (max 64MB)")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: throw LutParseException("Cannot open file")

            val text = String(bytes, Charsets.UTF_8)
            CubeLutParser.parse(text) // 校验；结果丢弃，后续按需解析

            val sha = sha1(bytes)
            val dest = File(lutsDir, "$sha.cube")
            if (!dest.exists()) dest.writeBytes(bytes)

            val id = "custom:$sha"
            val displayName = suggestedName?.trim()?.takeIf { it.isNotEmpty() }
                ?: dest.nameWithoutExtension.take(8)
            prefs.edit { putString(id, displayName) }

            val entry = LutEntry(id, displayName, builtin = false)
            lutCache.remove(id)
            atlasCache.remove(id)
            thumbCache.remove(id)
            refresh()
            LutImportResult.Success(entry)
        } catch (e: Exception) {
            Log.w(TAG, "import cube failed", e)
            LutImportResult.Failure(e.message ?: "Invalid .cube file")
        }
    }

    /** 删除自定义 LUT（内置不可删） */
    suspend fun deleteCustom(entry: LutEntry): Boolean = withContext(Dispatchers.IO) {
        if (entry.builtin) return@withContext false
        val file = lutsDir.listFiles()?.firstOrNull { idForFile(it) == entry.id } ?: return@withContext false
        val removed = file.delete()
        lutCache.remove(entry.id)
        atlasCache.remove(entry.id)
        thumbCache.remove(entry.id)
        prefs.edit { remove(entry.id) }
        refresh()
        removed
    }

    private fun idForFile(file: File): String = "custom:${file.nameWithoutExtension}"

    private fun sha1(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 程序化生成的固定缩略图小样（96px）：天空 + 山 + 肤色/绿色块，方便看出 LUT 风格差异 */
    private fun createSampleBitmap(): Bitmap {
        val size = SAMPLE_SIZE
        val bmp = createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // 天空渐变
        p.shader = LinearGradient(
            0f, 0f, 0f, size * 0.62f,
            intArrayOf("#6FA8DC".toColorInt(), "#F3D9B1".toColorInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, size.toFloat(), size * 0.62f, p)

        // 太阳
        p.shader = RadialGradient(
            size * 0.72f, size * 0.34f, size * 0.16f,
            intArrayOf("#FFF1CC".toColorInt(), "#FFD37A00".toColorInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(size * 0.72f, size * 0.34f, size * 0.16f, p)

        // 远山
        p.shader = null
        p.color = "#7C8FA6".toColorInt()
        val path = android.graphics.Path()
        path.moveTo(0f, size * 0.66f)
        path.lineTo(size * 0.28f, size * 0.44f)
        path.lineTo(size * 0.52f, size * 0.62f)
        path.lineTo(size * 0.78f, size * 0.40f)
        path.lineTo(size.toFloat(), size * 0.60f)
        path.lineTo(size.toFloat(), size * 0.72f)
        path.lineTo(0f, size * 0.72f)
        path.close()
        canvas.drawPath(path, p)

        // 地面
        p.shader = LinearGradient(
            0f, size * 0.62f, 0f, size.toFloat(),
            intArrayOf("#6E8B5B".toColorInt(), "#33452F".toColorInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, size * 0.66f, size.toFloat(), size.toFloat(), p)

        // 肤色 / 红色 / 蓝色色块，检验饱和度与色偏
        p.shader = null
        p.color = "#E8B08A".toColorInt()
        canvas.drawCircle(size * 0.24f, size * 0.80f, size * 0.11f, p)
        p.color = "#C8553D".toColorInt()
        canvas.drawCircle(size * 0.50f, size * 0.82f, size * 0.09f, p)
        p.color = "#3D6FB8".toColorInt()
        canvas.drawCircle(size * 0.74f, size * 0.80f, size * 0.09f, p)

        return bmp
    }

    companion object {
        private const val TAG = "LutRepository"
        const val MAX_CUBE_BYTES = 64L * 1024 * 1024
        private const val PREFS_NAME = "photo_editor_luts"
        private const val SAMPLE_SIZE = 96
    }
}
