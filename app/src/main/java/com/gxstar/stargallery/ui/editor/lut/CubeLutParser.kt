package com.gxstar.stargallery.ui.editor.lut

import kotlin.math.floor
import kotlin.math.min

class LutParseException(message: String) : Exception(message)

/**
 * 3D LUT 数据。
 * [data] 按 3 个 float 一组存 R,G,B 输出值；索引顺序为 r 变化最快 → g → b：
 * idx = (r + g * size + b * size * size) * 3。
 */
class Lut3D(val size: Int, val data: FloatArray) {
    init {
        require(size >= 2) { "LUT size must be >= 2" }
        require(data.size == size * size * size * 3) { "LUT data length mismatch" }
    }

    /** 三线性采样（输入为 sRGB 0..1），用于缩略图 / 校验 */
    fun sample(r: Float, g: Float, b: Float, out: FloatArray) {
        val n = size
        val cr = r.coerceIn(0f, 1f) * (n - 1)
        val cg = g.coerceIn(0f, 1f) * (n - 1)
        val cb = b.coerceIn(0f, 1f) * (n - 1)
        val r0 = floor(cr).toInt().coerceIn(0, n - 1)
        val g0 = floor(cg).toInt().coerceIn(0, n - 1)
        val b0 = floor(cb).toInt().coerceIn(0, n - 1)
        val r1 = min(r0 + 1, n - 1)
        val g1 = min(g0 + 1, n - 1)
        val b1 = min(b0 + 1, n - 1)
        val fr = cr - r0
        val fg = cg - g0
        val fb = cb - b0
        for (c in 0..2) {
            val c000 = data[(r0 + g0 * n + b0 * n * n) * 3 + c]
            val c100 = data[(r1 + g0 * n + b0 * n * n) * 3 + c]
            val c010 = data[(r0 + g1 * n + b0 * n * n) * 3 + c]
            val c110 = data[(r1 + g1 * n + b0 * n * n) * 3 + c]
            val c001 = data[(r0 + g0 * n + b1 * n * n) * 3 + c]
            val c101 = data[(r1 + g0 * n + b1 * n * n) * 3 + c]
            val c011 = data[(r0 + g1 * n + b1 * n * n) * 3 + c]
            val c111 = data[(r1 + g1 * n + b1 * n * n) * 3 + c]
            val c00 = c000 + (c100 - c000) * fr
            val c10 = c010 + (c110 - c010) * fr
            val c01 = c001 + (c101 - c001) * fr
            val c11 = c011 + (c111 - c011) * fr
            val c0 = c00 + (c10 - c00) * fg
            val c1 = c01 + (c11 - c01) * fg
            out[c] = c0 + (c1 - c0) * fb
        }
    }
}

/**
 * Adobe `.cube` 解析器（3D 为主，兼容 1D）。
 *
 * - 标准顺序：R 变化最快，其次 G，最后 B；
 * - 支持 `TITLE`、`LUT_3D_SIZE`、`LUT_1D_SIZE`、`DOMAIN_MIN`、`DOMAIN_MAX`、`#` 注释；
 * - 输出值钳制到 [0,1]；
 * - 1D LUT 会重采样成 33³ 的等效 3D LUT；
 * - 超过 65³ 的 3D LUT 会重采样到 33³（移动端纹理与显存预算）。
 */
object CubeLutParser {

    const val FALLBACK_SIZE = 33
    const val MAX_3D_SIZE_INPUT = 128
    const val MAX_1D_SIZE_INPUT = 65536

    fun parse(text: String): Lut3D {
        var size3d = -1
        var size1d = -1
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        var dataStarted = false

        // 第一遍：解析头部（size/domain 必须在数据行之前）
        for (raw in text.lineSequence()) {
            val line = stripComment(raw).trim()
            if (line.isEmpty()) continue
            val upper = line.uppercase()
            when {
                upper.startsWith("TITLE") -> Unit
                upper.startsWith("LUT_3D_SIZE") -> {
                    size3d = parseIntArg(line, "LUT_3D_SIZE")
                    if (size3d < 2 || size3d > MAX_3D_SIZE_INPUT) {
                        throw LutParseException("Unsupported LUT_3D_SIZE: $size3d")
                    }
                }
                upper.startsWith("LUT_1D_SIZE") -> {
                    size1d = parseIntArg(line, "LUT_1D_SIZE")
                    if (size1d < 2 || size1d > MAX_1D_SIZE_INPUT) {
                        throw LutParseException("Unsupported LUT_1D_SIZE: $size1d")
                    }
                }
                upper.startsWith("DOMAIN_MIN") -> domainMin = parseVec3Arg(line, "DOMAIN_MIN")
                upper.startsWith("DOMAIN_MAX") -> domainMax = parseVec3Arg(line, "DOMAIN_MAX")
                upper.startsWith("LUT_") -> Unit
                else -> {
                    // 第一个非头部行就是数据开始
                    dataStarted = true
                }
            }
            if (dataStarted) break
        }

        if (size3d < 2 && size1d < 2) throw LutParseException("Missing LUT_3D_SIZE / LUT_1D_SIZE")
        if (size3d >= 2 && size1d >= 2) throw LutParseException("Both LUT_3D_SIZE and LUT_1D_SIZE present")

        if (size3d >= 2) {
            val total = size3d * size3d * size3d
            val data = FloatArray(total * 3)
            var row = 0
            var inData = false
            for (raw in text.lineSequence()) {
                val line = stripComment(raw).trim()
                if (line.isEmpty()) continue
                if (!inData) {
                    if (isHeaderLine(line)) continue
                    inData = true
                }
                if (row >= total) throw LutParseException("Too many LUT rows (expected $total)")
                writeVec3(line, data, row * 3)
                row++
            }
            if (row != total) throw LutParseException("LUT row count mismatch: got $row, expected $total")
            val lut = Lut3D(size3d, data)
            return normalizeDomain(lut, domainMin, domainMax)
        } else {
            val n = size1d
            val rTab = FloatArray(n)
            val gTab = FloatArray(n)
            val bTab = FloatArray(n)
            var row = 0
            var inData = false
            for (raw in text.lineSequence()) {
                val line = stripComment(raw).trim()
                if (line.isEmpty()) continue
                if (!inData) {
                    if (isHeaderLine(line)) continue
                    inData = true
                }
                if (row >= n) throw LutParseException("Too many 1D LUT rows (expected $n)")
                val tmp = FloatArray(3)
                writeVec3(line, tmp, 0)
                rTab[row] = tmp[0]; gTab[row] = tmp[1]; bTab[row] = tmp[2]
                row++
            }
            if (row != n) throw LutParseException("1D LUT row count mismatch: got $row, expected $n")
            return build3DFrom1D(rTab, gTab, bTab, domainMin, domainMax)
        }
    }

    private fun stripComment(raw: String): String {
        val idx = raw.indexOf('#')
        return if (idx >= 0) raw.substring(0, idx) else raw
    }

    private fun isHeaderLine(line: String): Boolean {
        val upper = line.uppercase()
        return upper.startsWith("TITLE") || upper.startsWith("LUT_") || upper.startsWith("DOMAIN_")
    }

    private fun parseIntArg(line: String, keyword: String): Int {
        val rest = line.substring(keyword.length).trim()
        return rest.toIntOrNull() ?: throw LutParseException("Invalid $keyword value: $rest")
    }

    private fun parseVec3Arg(line: String, keyword: String): FloatArray {
        val rest = line.substring(keyword.length).trim().split(Regex("\\s+"))
        if (rest.size < 3) throw LutParseException("Invalid $keyword value")
        return floatArrayOf(
            rest[0].toFloatOrNull() ?: throw LutParseException("Invalid $keyword value"),
            rest[1].toFloatOrNull() ?: throw LutParseException("Invalid $keyword value"),
            rest[2].toFloatOrNull() ?: throw LutParseException("Invalid $keyword value")
        )
    }

    private fun writeVec3(line: String, out: FloatArray, offset: Int) {
        val parts = line.split(Regex("\\s+"))
        if (parts.size < 3) throw LutParseException("Invalid LUT data row: $line")
        for (c in 0..2) {
            val v = parts[c].toFloatOrNull() ?: throw LutParseException("Invalid LUT number: ${parts[c]}")
            if (v.isNaN() || v.isInfinite()) throw LutParseException("Non-finite LUT value")
            out[offset + c] = v.coerceIn(0f, 1f)
        }
    }

    /** 把带输入域 [domainMin, domainMax] 的 LUT 重采样成标准 [0,1] 域 */
    private fun normalizeDomain(lut: Lut3D, domainMin: FloatArray, domainMax: FloatArray): Lut3D {
        val isStandardDomain = (0..2).all {
            kotlin.math.abs(domainMin[it]) < 1e-5f && kotlin.math.abs(domainMax[it] - 1f) < 1e-5f
        }
        if (isStandardDomain) {
            return if (lut.size > 65) resample(lut, 33) else lut
        }
        return resampleWithDomain(lut, 33, domainMin, domainMax)
    }

    private fun build3DFrom1D(
        rTab: FloatArray,
        gTab: FloatArray,
        bTab: FloatArray,
        domainMin: FloatArray,
        domainMax: FloatArray
    ): Lut3D {
        val s = FALLBACK_SIZE
        val data = FloatArray(s * s * s * 3)
        for (b in 0 until s) {
            val tb = b.toFloat() / (s - 1)
            for (g in 0 until s) {
                val tg = g.toFloat() / (s - 1)
                for (r in 0 until s) {
                    val tr = r.toFloat() / (s - 1)
                    val idx = (r + g * s + b * s * s) * 3
                    val ir = mapDomainToTableIndex(tr, domainMin[0], domainMax[0], rTab.size)
                    val ig = mapDomainToTableIndex(tg, domainMin[1], domainMax[1], gTab.size)
                    val ib = mapDomainToTableIndex(tb, domainMin[2], domainMax[2], bTab.size)
                    data[idx] = sampleTable(rTab, ir)
                    data[idx + 1] = sampleTable(gTab, ig)
                    data[idx + 2] = sampleTable(bTab, ib)
                }
            }
        }
        return Lut3D(s, data)
    }

    private fun mapDomainToTableIndex(v: Float, min: Float, max: Float, tableSize: Int): Float {
        val span = (max - min)
        if (span == 0f) return 0f
        val t = ((v - min) / span).coerceIn(0f, 1f)
        return t * (tableSize - 1)
    }

    private fun sampleTable(table: FloatArray, pos: Float): Float {
        val i0 = floor(pos).toInt().coerceIn(0, table.size - 1)
        val i1 = min(i0 + 1, table.size - 1)
        val f = pos - i0
        return table[i0] + (table[i1] - table[i0]) * f
    }

    /** 通用三线性重采样到 [newSize]³，输入输出都按 [0,1] 解释 */
    fun resample(lut: Lut3D, newSize: Int): Lut3D {
        val data = FloatArray(newSize * newSize * newSize * 3)
        val tmp = FloatArray(3)
        for (b in 0 until newSize) {
            val tb = b.toFloat() / (newSize - 1)
            for (g in 0 until newSize) {
                val tg = g.toFloat() / (newSize - 1)
                for (r in 0 until newSize) {
                    val tr = r.toFloat() / (newSize - 1)
                    lut.sample(tr, tg, tb, tmp)
                    val idx = (r + g * newSize + b * newSize * newSize) * 3
                    data[idx] = tmp[0].coerceIn(0f, 1f)
                    data[idx + 1] = tmp[1].coerceIn(0f, 1f)
                    data[idx + 2] = tmp[2].coerceIn(0f, 1f)
                }
            }
        }
        return Lut3D(newSize, data)
    }

    private fun resampleWithDomain(lut: Lut3D, newSize: Int, min: FloatArray, max: FloatArray): Lut3D {
        val data = FloatArray(newSize * newSize * newSize * 3)
        val tmp = FloatArray(3)
        for (b in 0 until newSize) {
            val tb = mapToDomain(b.toFloat() / (newSize - 1), min[2], max[2])
            for (g in 0 until newSize) {
                val tg = mapToDomain(g.toFloat() / (newSize - 1), min[1], max[1])
                for (r in 0 until newSize) {
                    val tr = mapToDomain(r.toFloat() / (newSize - 1), min[0], max[0])
                    lut.sample(tr, tg, tb, tmp)
                    val idx = (r + g * newSize + b * newSize * newSize) * 3
                    data[idx] = tmp[0].coerceIn(0f, 1f)
                    data[idx + 1] = tmp[1].coerceIn(0f, 1f)
                    data[idx + 2] = tmp[2].coerceIn(0f, 1f)
                }
            }
        }
        return Lut3D(newSize, data)
    }

    private fun mapToDomain(v: Float, min: Float, max: Float): Float {
        val span = max - min
        return if (span == 0f) 0f else ((v - min) / span).coerceIn(0f, 1f)
    }

    /** 测试/校验用：生成恒等 3D LUT */
    fun identity(size: Int): Lut3D {
        val data = FloatArray(size * size * size * 3)
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val idx = (r + g * size + b * size * size) * 3
                    data[idx] = r.toFloat() / (size - 1)
                    data[idx + 1] = g.toFloat() / (size - 1)
                    data[idx + 2] = b.toFloat() / (size - 1)
                }
            }
        }
        return Lut3D(size, data)
    }
}
