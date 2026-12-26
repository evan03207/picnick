package com.picnick.app.ai

import org.json.JSONObject
import java.io.File

/**
 * 由下載的模型包附帶之 model_config.json 驅動，
 * 避免不同模型（CN-CLIP / Multilingual SigLIP 等）的輸入尺寸、正規化參數與相似度門檻被寫死。
 */
data class ModelConfig(
    val version: Int = 1,
    val imageSize: Int = 224,
    val maxTextTokens: Int = 64,
    val meanR: Float = 0.48145466f,
    val meanG: Float = 0.4578275f,
    val meanB: Float = 0.40821073f,
    val stdR: Float = 0.26862954f,
    val stdG: Float = 0.26130258f,
    val stdB: Float = 0.27577711f,
    val minSimilarity: Float = 0.20f,
    /** 相對最高語意分數的截斷比例（過濾長尾低相關結果） */
    val relativeScoreRatio: Float = 0.72f,
    val minCategoryScore: Float = 0.18f,
    /** 若使用簡體語料為主的模型（如 CN-CLIP），開啟繁→簡轉換可大幅提升繁中搜尋召回率 */
    val convertTraditionalToSimplified: Boolean = true
) {
    companion object {
        fun loadOrDefault(file: File): ModelConfig {
            if (!file.exists()) return ModelConfig()
            return runCatching {
                val obj = JSONObject(file.readText())
                val mean = obj.optJSONArray("mean")
                val std = obj.optJSONArray("std")
                ModelConfig(
                    version = obj.optInt("version", 1),
                    imageSize = obj.optInt("imageSize", 224),
                    maxTextTokens = obj.optInt("maxTextTokens", 64),
                    meanR = mean?.optDouble(0, 0.48145466)?.toFloat() ?: 0.48145466f,
                    meanG = mean?.optDouble(1, 0.4578275)?.toFloat() ?: 0.4578275f,
                    meanB = mean?.optDouble(2, 0.40821073)?.toFloat() ?: 0.40821073f,
                    stdR = std?.optDouble(0, 0.26862954)?.toFloat() ?: 0.26862954f,
                    stdG = std?.optDouble(1, 0.26130258)?.toFloat() ?: 0.26130258f,
                    stdB = std?.optDouble(2, 0.27577711)?.toFloat() ?: 0.27577711f,
                    minSimilarity = obj.optDouble("minSimilarity", 0.20).toFloat(),
                    relativeScoreRatio = obj.optDouble("relativeScoreRatio", 0.72).toFloat(),
                    minCategoryScore = obj.optDouble("minCategoryScore", 0.18).toFloat(),
                    convertTraditionalToSimplified = obj.optBoolean("convertTraditionalToSimplified", true)
                )
            }.getOrDefault(ModelConfig())
        }
    }
}

/**
 * 輕量繁體轉簡體轉換器：
 * 內建高頻搜尋關鍵字常見繁簡對照，並支援從模型目錄的 t2s.tsv 載入完整 OpenCC 字表。
 */
class TradToSimpConverter(extraTableFile: File? = null) {
    private val map: Map<Char, Char> = buildMap {
        putAll(BUILTIN_MAP)
        if (extraTableFile != null && extraTableFile.exists()) {
            runCatching {
                extraTableFile.forEachLine { line ->
                    val parts = line.split('\t')
                    if (parts.size >= 2 && parts[0].length == 1 && parts[1].isNotEmpty()) {
                        put(parts[0][0], parts[1][0])
                    }
                }
            }
        }
    }

    fun convert(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(map[ch] ?: ch)
        }
        return sb.toString()
    }

    companion object {
        private val BUILTIN_MAP: Map<Char, Char> = mapOf(
            '海' to '海', '邊' to '边', '發' to '发', '票' to '票', '收' to '收', '據' to '据',
            '帳' to '账', '單' to '单', '貓' to '猫', '狗' to '狗', '寵' to '宠', '車' to '车',
            '機' to '机', '場' to '场', '鐵' to '铁', '站' to '站', '館' to '馆', '園' to '园',
            '飯' to '饭', '麵' to '面', '飲' to '饮', '廳' to '厅', '咖' to '咖', '啡' to '啡',
            '筆' to '笔', '電' to '电', '腦' to '脑', '書' to '书', '寫' to '写', '畫' to '画',
            '圖' to '图', '截' to '截', '照' to '照', '紅' to '红', '藍' to '蓝', '綠' to '绿',
            '黃' to '黄', '黑' to '黑', '白' to '白', '鳥' to '鸟', '魚' to '鱼', '馬' to '马',
            '風' to '风', '雲' to '云', '陽' to '阳', '陰' to '阴', '燈' to '灯', '橋' to '桥',
            '樓' to '楼', '門' to '门', '窗' to '窗', '飛' to '飞', '船' to '船', '傘' to '伞',
            '學' to '学', '校' to '校', '醫' to '医', '院' to '院', '店' to '店', '銀' to '银',
            '動' to '动', '展' to '展', '覽' to '览', '會' to '会', '議' to '议', '演' to '演',
            '唱' to '唱', '節' to '节', '慶' to '庆', '煙' to '烟', '櫻' to '樱', '樹' to '树',
            '葉' to '叶', '腳' to '脚', '踏' to '踏', '運' to '运', '泳' to '泳', '愛' to '爱',
            '親' to '亲', '友' to '友', '樂' to '乐', '遊' to '游', '旅' to '旅', '臺' to '台',
            '灣' to '湾', '東' to '东', '國' to '国', '際' to '际', '體' to '体', '育' to '育',
            '護' to '护', '證' to '证', '號' to '号', '碼' to '码', '紙' to '纸', '幣' to '币'
        )
    }
}
