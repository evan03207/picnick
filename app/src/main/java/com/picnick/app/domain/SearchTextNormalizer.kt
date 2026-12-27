package com.picnick.app.domain

import com.picnick.app.ai.TradToSimpConverter
import java.text.Normalizer
import java.util.Locale

/**
 * 搜尋與 OCR 索引正規化工具：
 * 1. NFKC 正規化（全形英數轉半形、相容字元統一）
 * 2. 小寫化（Locale.ROOT）
 * 3. 繁體→簡體字元統一（如 臺/台、發/发、灣/湾）
 * 4. 連續空白摺疊與頭尾修剪
 */
object SearchTextNormalizer {
    private val tradToSimp = TradToSimpConverter()
    private val multiWhitespaceRegex = Regex("\\s+")

    fun normalize(text: String): String {
        if (text.isBlank()) return ""
        val nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val lower = nfkc.lowercase(Locale.ROOT)
        val simplified = tradToSimp.convert(lower)
        return multiWhitespaceRegex.replace(simplified, " ").trim()
    }
}
