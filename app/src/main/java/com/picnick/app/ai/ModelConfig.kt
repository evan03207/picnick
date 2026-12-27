package com.picnick.app.ai

import org.json.JSONObject
import java.io.File

/**
 * 由下載的模型包附帶之 model_config.json 驅動；
 * 若未附帶，則採用已針對 SigLIP 2 (`onnx-community/siglip2-base-patch16-224-ONNX`) 校準的預設值。
 *
 * SigLIP 2 採用 sigmoid 對比損失，圖文餘弦相似度分佈約落在 0.08~0.22，
 * 輸出為 768 維向量（version = 2），且原生支援繁體中文、簡體中文、英文、日文等多語系，不需繁轉簡。
 * 視覺編碼器採用 FP32 `onnx/vision_model.onnx` 以避免 ARM64 ORT 1.20.0 不支援 `ConvInteger(10)` 的問題。
 */
data class ModelConfig(
    val version: Int = 2,
    val imageSize: Int = 224,
    val maxTextTokens: Int = 64,
    val meanR: Float = 0.5f,
    val meanG: Float = 0.5f,
    val meanB: Float = 0.5f,
    val stdR: Float = 0.5f,
    val stdG: Float = 0.5f,
    val stdB: Float = 0.5f,
    val minSimilarity: Float = 0.055f,
    /** 相對最高語意分數的截斷比例（過濾長尾低相關結果） */
    val relativeScoreRatio: Float = 0.58f,
    val minCategoryScore: Float = 0.08f,
    /** SigLIP 2 原生支援繁體中文，預設關閉繁→簡轉換 */
    val convertTraditionalToSimplified: Boolean = false,
    val expectedEmbeddingDim: Int = 768
) {
    companion object {
        fun loadOrDefault(file: File): ModelConfig {
            val defaults = ModelConfig()
            if (!file.exists()) return defaults
            return runCatching {
                val obj = JSONObject(file.readText())
                val mean = obj.optJSONArray("mean")
                val std = obj.optJSONArray("std")
                ModelConfig(
                    version = obj.optInt("version", defaults.version),
                    imageSize = obj.optInt("imageSize", defaults.imageSize),
                    maxTextTokens = obj.optInt("maxTextTokens", defaults.maxTextTokens),
                    meanR = mean?.optDouble(0, defaults.meanR.toDouble())?.toFloat() ?: defaults.meanR,
                    meanG = mean?.optDouble(1, defaults.meanG.toDouble())?.toFloat() ?: defaults.meanG,
                    meanB = mean?.optDouble(2, defaults.meanB.toDouble())?.toFloat() ?: defaults.meanB,
                    stdR = std?.optDouble(0, defaults.stdR.toDouble())?.toFloat() ?: defaults.stdR,
                    stdG = std?.optDouble(1, defaults.stdG.toDouble())?.toFloat() ?: defaults.stdG,
                    stdB = std?.optDouble(2, defaults.stdB.toDouble())?.toFloat() ?: defaults.stdB,
                    minSimilarity = obj.optDouble("minSimilarity", defaults.minSimilarity.toDouble()).toFloat(),
                    relativeScoreRatio = obj.optDouble("relativeScoreRatio", defaults.relativeScoreRatio.toDouble()).toFloat(),
                    minCategoryScore = obj.optDouble("minCategoryScore", defaults.minCategoryScore.toDouble()).toFloat(),
                    convertTraditionalToSimplified = obj.optBoolean(
                        "convertTraditionalToSimplified",
                        defaults.convertTraditionalToSimplified
                    ),
                    expectedEmbeddingDim = obj.optInt("expectedEmbeddingDim", defaults.expectedEmbeddingDim)
                )
            }.getOrDefault(defaults)
        }
    }
}

/**
 * 輕量繁體轉簡體轉換器（保留供舊版或自訂簡體模型設定啟用）：
 * 內建常用搜尋詞彙 260+ 字繁簡對照表，並支援額外載入 t2s.tsv。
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
            // 自然／風景／天候
            '邊' to '边', '風' to '风', '雲' to '云', '陽' to '阳', '陰' to '阴', '燈' to '灯',
            '橋' to '桥', '樓' to '楼', '門' to '门', '飛' to '飞', '島' to '岛', '灘' to '滩',
            '灣' to '湾', '溪' to '溪', '樹' to '树', '葉' to '叶', '櫻' to '樱', '煙' to '烟',
            '霧' to '雾', '電' to '电', '閃' to '闪', '熱' to '热', '涼' to '凉', '乾' to '干',
            '濕' to '湿', '景' to '景', '區' to '区', '廣' to '广', '場' to '场', '園' to '园',
            // 人物／情緒／服裝／Cosplay 攝影
            '親' to '亲', '愛' to '爱', '歡' to '欢', '樂' to '乐', '團' to '团', '聚' to '聚',
            '頭' to '头', '髮' to '发', '臉' to '脸', '眼' to '眼', '腳' to '脚', '手' to '手',
            '穿' to '穿', '裝' to '装', '服' to '服', '飾' to '饰', '裙' to '裙', '褲' to '裤',
            '襯' to '衬', '襪' to '袜', '帽' to '帽', '鞋' to '鞋', '鏡' to '镜', '袋' to '袋',
            '包' to '包', '傘' to '伞', '紅' to '红', '藍' to '蓝', '綠' to '绿', '黃' to '黄',
            '紫' to '紫', '粉' to '粉', '灰' to '灰', '銀' to '银', '金' to '金', '雙' to '双',
            '對' to '对', '個' to '个', '們' to '们', '她' to '她', '男' to '男', '女' to '女',
            '師' to '师', '長' to '长', '齡' to '龄', '歲' to '岁', '兒' to '儿', '童' to '童',
            '畫' to '画', '繪' to '绘', '漫' to '漫', '動' to '动', '角' to '角', '色' to '色',
            '攝' to '摄', '影' to '影', '相' to '相', '機' to '机', '拍' to '拍', '館' to '馆',
            // 食物／飲料／聚餐
            '飯' to '饭', '麵' to '面', '飲' to '饮', '廳' to '厅', '餐' to '餐', '館' to '馆',
            '鍋' to '锅', '湯' to '汤', '烤' to '烤', '燒' to '烧', '炸' to '炸', '炒' to '炒',
            '蒸' to '蒸', '滷' to '卤', '醬' to '酱', '鹽' to '盐', '糖' to '糖', '醋' to '醋',
            '餅' to '饼', '糕' to '糕', '點' to '点', '冰' to '冰', '茶' to '茶', '酒' to '酒',
            '牛' to '牛', '豬' to '猪', '雞' to '鸡', '鴨' to '鸭', '魚' to '鱼', '蝦' to '虾',
            '貝' to '贝', '蟹' to '蟹', '蔬' to '蔬', '蔥' to '葱', '蒜' to '蒜', '辣' to '辣',
            '酸' to '酸', '甜' to '甜', '鹹' to '咸', '鮮' to '鲜', '碗' to '碗', '盤' to '盘',
            // 動物／寵物
            '貓' to '猫', '寵' to '宠', '鳥' to '鸟', '馬' to '马', '龜' to '龟', '鼠' to '鼠',
            '兔' to '兔', '鹿' to '鹿', '熊' to '熊', '鯨' to '鲸', '鯊' to '鲨', '蟲' to '虫',
            // 活動／場所／旅遊／交通
            '展' to '展', '覽' to '览', '會' to '会', '議' to '议', '節' to '节', '慶' to '庆',
            '演' to '演', '唱' to '唱', '舞' to '舞', '臺' to '台', '賽' to '赛', '獎' to '奖',
            '遊' to '游', '戲' to '戏', '旅' to '旅', '行' to '行', '觀' to '观', '買' to '买',
            '賣' to '卖', '貨' to '货', '櫃' to '柜', '市' to '市', '鋪' to '铺', '攤' to '摊',
            '車' to '车', '鐵' to '铁', '站' to '站', '線' to '线', '路' to '路', '街' to '街',
            '巷' to '巷', '港' to '港', '航' to '航', '艙' to '舱', '護' to '护', '證' to '证',
            '學' to '学', '校' to '校', '課' to '课', '醫' to '医', '藥' to '药', '院' to '院',
            '銀' to '银', '郵' to '邮', '體' to '体', '育' to '育', '運' to '运', '踏' to '踏',
            '華' to '华', '東' to '东', '國' to '国', '際' to '际', '處' to '处', '裡' to '里',
            '裏' to '里', '邊' to '边', '頂' to '顶', '側' to '侧', '後' to '后', '開' to '开',
            '關' to '关', '進' to '进', '來' to '来', '過' to '过', '遠' to '远', '近' to '近',
            // 裝置／文件／截圖／日常
            '發' to '发', '據' to '据', '帳' to '账', '單' to '单', '錢' to '钱', '幣' to '币',
            '價' to '价', '費' to '费', '稅' to '税', '號' to '号', '碼' to '码', '條' to '条',
            '筆' to '笔', '腦' to '脑', '書' to '书', '寫' to '写', '圖' to '图', '紙' to '纸',
            '報' to '报', '訊' to '讯', '話' to '话', '說' to '说', '讀' to '读', '記' to '记',
            '錄' to '录', '時' to '时', '間' to '间', '週' to '周', '曆' to '历', '鐘' to '钟',
            '點' to '点', '數' to '数', '量' to '量', '級' to '级', '類' to '类', '種' to '种',
            '業' to '业', '務' to '务', '產' to '产', '經' to '经', '營' to '营', '網' to '网',
            '頁' to '页', '鍵' to '键', '鼠' to '鼠', '線' to '线', '源' to '源', '充' to '充',
            '軟' to '软', '硬' to '硬', '件' to '件', '檔' to '档', '案' to '案', '資' to '资',
            '傳' to '传', '輸' to '输', '選' to '选', '擇' to '择', '確' to '确', '認' to '认',
            '簽' to '签', '名' to '名', '約' to '约', '請' to '请', '問' to '问', '題' to '题',
            '還' to '还', '沒' to '没', '為' to '为', '與' to '与', '從' to '从', '這' to '这',
            '那' to '那', '著' to '着', '樣' to '样', '應' to '应', '該' to '该', '現' to '现',
            '實' to '实', '際' to '际', '準' to '准', '備' to '备', '萬' to '万', '億' to '亿',
            '兩' to '两', '幾' to '几', '歲' to '岁', '給' to '给', '讓' to '让', '幫' to '帮'
        )
    }
}
