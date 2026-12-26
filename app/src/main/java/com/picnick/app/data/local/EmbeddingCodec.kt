package com.picnick.app.data.local

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 將 L2 正規化後的向量以 int16（-32767..32767）壓縮儲存，
 * 512 維僅佔 1 KB，10,000 張照片約 10 MB，且內積精準度幾乎無損。
 */
object EmbeddingCodec {
    private const val SCALE = 32767f

    fun normalize(vector: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vector) {
            sumSq += (v * v).toDouble()
        }
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 1e-8f) return vector
        val out = FloatArray(vector.size)
        for (i in vector.indices) {
            out[i] = vector[i] / norm
        }
        return out
    }

    fun encode(vector: FloatArray): ByteArray {
        val normalized = normalize(vector)
        val buffer = ByteBuffer.allocate(normalized.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in normalized) {
            val clamped = v.coerceIn(-1f, 1f)
            buffer.putShort((clamped * SCALE).roundToInt().toShort())
        }
        return buffer.array()
    }

    fun decode(bytes: ByteArray): FloatArray {
        val dim = bytes.size / 2
        val out = FloatArray(dim)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until dim) {
            out[i] = buffer.short / SCALE
        }
        return out
    }

    /** 直接針對已正規化的查詢向量與壓縮後的 ByteArray 計算餘弦相似度，避免額外配置 FloatArray */
    fun cosineSimilarity(normalizedQuery: FloatArray, encodedVector: ByteArray): Float {
        val dim = encodedVector.size / 2
        if (dim != normalizedQuery.size) return 0f
        var dot = 0f
        var byteIndex = 0
        for (i in 0 until dim) {
            val lo = encodedVector[byteIndex].toInt() and 0xFF
            val hi = encodedVector[byteIndex + 1].toInt() shl 8
            val q = (hi or lo).toShort()
            dot += normalizedQuery[i] * (q / SCALE)
            byteIndex += 2
        }
        return dot
    }
}

/**
 * 針對中英文混合 OCR 文字產生 FTS4 友善的檢索 tokens：
 * 英文保留原單詞，CJK 字元額外展開為單字與雙字詞（bigram）以利精準召回。
 */
object CjkTextTokenizer {
    fun buildSearchTokens(text: String): String {
        if (text.isBlank()) return ""
        val sb = StringBuilder(text.length * 2)
        sb.append(text.lowercase()).append(' ')

        val cjkChars = text.filter { isCjk(it) }
        for (i in cjkChars.indices) {
            sb.append(cjkChars[i]).append(' ')
            if (i + 1 < cjkChars.length) {
                sb.append(cjkChars[i]).append(cjkChars[i + 1]).append(' ')
            }
        }
        return sb.toString().trim()
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF)
    }
}
