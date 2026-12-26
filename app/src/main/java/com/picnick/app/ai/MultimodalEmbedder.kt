package com.picnick.app.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import com.picnick.app.data.local.EmbeddingCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer
import java.nio.LongBuffer

data class CategoryDefinition(
    val key: String,
    val displayName: String,
    val prompts: List<String>
)

/**
 * 預設主題分類與對應中英雙語提示詞，透過圖文向量 zero-shot 自動歸類。
 */
object DefaultCategories {
    val all: List<CategoryDefinition> = listOf(
        CategoryDefinition("food", "美食", listOf("food, meal, restaurant dish, delicious food", "美食 餐點 料理 餐廳 飲料")),
        CategoryDefinition("pet", "寵物", listOf("pet, cute cat, dog, animal", "寵物 貓咪 狗狗 動物")),
        CategoryDefinition("people", "人物", listOf("people, portrait, selfie, friends, family", "人物 自拍 合照 人像 朋友")),
        CategoryDefinition("landscape", "風景", listOf("nature landscape, beach, mountain, sunset, sky", "風景 山景 海邊 日落 天空 自然")),
        CategoryDefinition("document", "文件與收據", listOf("document, receipt, invoice, whiteboard, notes, text", "文件 收據 發票 白板 筆記 名片")),
        CategoryDefinition("screenshot", "截圖", listOf("mobile phone screenshot, chat screen, app interface", "手機截圖 畫面截圖 聊天紀錄")),
        CategoryDefinition("night", "夜景", listOf("night view, city lights, neon, night sky", "夜景 夜晚 城市燈火 霓虹")),
        CategoryDefinition("travel", "旅遊與交通", listOf("travel, street, airport, train, architecture, landmark", "旅遊 街景 建築 地標 交通"))
    )

    fun displayNameFor(key: String?): String =
        all.firstOrNull { it.key == key }?.displayName ?: (key ?: "未分類")
}

interface MultimodalEmbedder {
    val isReady: Boolean
    suspend fun ensureLoaded(): Boolean
    suspend fun encodeImage(bitmap: Bitmap): FloatArray?
    suspend fun encodeText(query: String): FloatArray?
    suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>?
}

/**
 * 基於 ONNX Runtime Mobile 的端側多模態向量推論器（支援 NNAPI / CPU 執行）。
 * 若使用者尚未下載模型，所有推論安全回傳 null，讓 App 先以 OCR ＋ EXIF 正常運作。
 */
class OnnxMultimodalEmbedder(
    private val modelManager: ModelManager
) : MultimodalEmbedder {

    private val loadMutex = Mutex()
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private var visionSession: OrtSession? = null
    private var textSession: OrtSession? = null
    private var vocabMap: Map<String, Long> = emptyMap()
    private var categoryPrototypes: Map<String, FloatArray> = emptyMap()

    override val isReady: Boolean
        get() = visionSession != null && textSession != null

    override suspend fun ensureLoaded(): Boolean = withContext(Dispatchers.IO) {
        if (isReady) return@withContext true
        if (!modelManager.isModelReady()) return@withContext false

        loadMutex.withLock {
            if (isReady) return@withContext true
            try {
                val options = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    runCatching { addNnapi() }
                }
                visionSession = env.createSession(modelManager.visionModelFile.absolutePath, options)
                textSession = env.createSession(modelManager.textModelFile.absolutePath, options)
                vocabMap = loadVocab()
                categoryPrototypes = buildCategoryPrototypes()
                true
            } catch (_: Throwable) {
                visionSession = null
                textSession = null
                false
            }
        }
    }

    override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = withContext(Dispatchers.Default) {
        if (!ensureLoaded()) return@withContext null
        val session = visionSession ?: return@withContext null

        val resized = Bitmap.createScaledBitmap(bitmap, IMAGE_SIZE, IMAGE_SIZE, true)
        val inputBuffer = bitmapToChwFloatBuffer(resized)
        if (resized !== bitmap) resized.recycle()

        val inputName = session.inputNames.first()
        val shape = longArrayOf(1, 3, IMAGE_SIZE.toLong(), IMAGE_SIZE.toLong())
        OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val raw = extractFloatArray(result[0].value) ?: return@withContext null
                EmbeddingCodec.normalize(raw)
            }
        }
    }

    override suspend fun encodeText(query: String): FloatArray? = withContext(Dispatchers.Default) {
        if (query.isBlank() || !ensureLoaded()) return@withContext null
        val session = textSession ?: return@withContext null

        val (ids, mask) = tokenize(query)
        val inputNames = session.inputNames.toList()
        val shape = longArrayOf(1, MAX_TEXT_TOKENS.toLong())

        val idTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape)
        val maskTensor = if (inputNames.size >= 2) {
            OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape)
        } else {
            null
        }

        try {
            val inputs = buildMap<String, OnnxTensor> {
                put(inputNames[0], idTensor)
                if (maskTensor != null) {
                    put(inputNames[1], maskTensor)
                }
            }
            session.run(inputs).use { result ->
                val raw = extractFloatArray(result[0].value) ?: return@withContext null
                EmbeddingCodec.normalize(raw)
            }
        } finally {
            idTensor.close()
            maskTensor?.close()
        }
    }

    override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? {
        if (categoryPrototypes.isEmpty() && !ensureLoaded()) return null
        var bestKey: String? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for ((key, proto) in categoryPrototypes) {
            if (proto.size != imageEmbedding.size) continue
            var dot = 0f
            for (i in proto.indices) {
                dot += proto[i] * imageEmbedding[i]
            }
            if (dot > bestScore) {
                bestScore = dot
                bestKey = key
            }
        }
        return if (bestKey != null && bestScore >= MIN_CATEGORY_SCORE) {
            bestKey to bestScore
        } else {
            null
        }
    }

    private suspend fun buildCategoryPrototypes(): Map<String, FloatArray> {
        val map = mutableMapOf<String, FloatArray>()
        for (cat in DefaultCategories.all) {
            val vectors = cat.prompts.mapNotNull { encodeText(it) }
            if (vectors.isEmpty()) continue
            val dim = vectors.first().size
            val avg = FloatArray(dim)
            for (v in vectors) {
                for (i in 0 until dim) avg[i] += v[i]
            }
            map[cat.key] = EmbeddingCodec.normalize(avg)
        }
        return map
    }

    private fun loadVocab(): Map<String, Long> {
        val file = modelManager.vocabFile
        if (!file.exists()) return emptyMap()
        val result = HashMap<String, Long>(32000)
        file.readLines().forEachIndexed { idx, token ->
            if (token.isNotEmpty()) result[token] = idx.toLong()
        }
        return result
    }

    /**
     * 基礎 WordPiece / CJK 字元分詞器（相容常見 BERT/Chinese-CLIP 詞表）。
     */
    private fun tokenize(text: String): Pair<LongArray, LongArray> {
        val clsId = vocabMap["[CLS]"] ?: vocabMap["<s>"] ?: 101L
        val sepId = vocabMap["[SEP]"] ?: vocabMap["</s>"] ?: 102L
        val unkId = vocabMap["[UNK]"] ?: vocabMap["<unk>"] ?: 100L
        val padId = vocabMap["[PAD]"] ?: vocabMap["<pad>"] ?: 0L

        val tokens = ArrayList<Long>(MAX_TEXT_TOKENS)
        tokens.add(clsId)

        val cleaned = text.trim().lowercase()
        val sb = StringBuilder()
        fun flushLatin() {
            if (sb.isEmpty()) return
            val word = sb.toString()
            sb.clear()
            vocabMap[word]?.let {
                tokens.add(it)
                return
            }
            var start = 0
            while (start < word.length && tokens.size < MAX_TEXT_TOKENS - 1) {
                var end = word.length
                var matched: Long? = null
                while (start < end) {
                    val piece = if (start == 0) word.substring(start, end) else "##${word.substring(start, end)}"
                    val id = vocabMap[piece]
                    if (id != null) {
                        matched = id
                        break
                    }
                    end--
                }
                if (matched != null) {
                    tokens.add(matched)
                    start = end
                } else {
                    tokens.add(unkId)
                    start++
                }
            }
        }

        for (ch in cleaned) {
            if (tokens.size >= MAX_TEXT_TOKENS - 1) break
            when {
                ch.isWhitespace() -> flushLatin()
                ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF -> {
                    flushLatin()
                    tokens.add(vocabMap[ch.toString()] ?: unkId)
                }
                ch.isLetterOrDigit() -> sb.append(ch)
                else -> flushLatin()
            }
        }
        flushLatin()
        tokens.add(sepId)

        val ids = LongArray(MAX_TEXT_TOKENS) { padId }
        val mask = LongArray(MAX_TEXT_TOKENS) { 0L }
        val count = minOf(tokens.size, MAX_TEXT_TOKENS)
        for (i in 0 until count) {
            ids[i] = tokens[i]
            mask[i] = 1L
        }
        return ids to mask
    }

    private fun bitmapToChwFloatBuffer(bitmap: Bitmap): FloatBuffer {
        val pixels = IntArray(IMAGE_SIZE * IMAGE_SIZE)
        bitmap.getPixels(pixels, 0, IMAGE_SIZE, 0, 0, IMAGE_SIZE, IMAGE_SIZE)
        val buffer = FloatBuffer.allocate(3 * IMAGE_SIZE * IMAGE_SIZE)
        val planeSize = IMAGE_SIZE * IMAGE_SIZE

        for (i in pixels.indices) {
            val p = pixels[i]
            val r = ((p shr 16) and 0xFF) / 255f
            val g = ((p shr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f
            buffer.put(i, (r - MEAN_R) / STD_R)
            buffer.put(planeSize + i, (g - MEAN_G) / STD_G)
            buffer.put(planeSize * 2 + i, (b - MEAN_B) / STD_B)
        }
        buffer.rewind()
        return buffer
    }

    private fun extractFloatArray(value: Any?): FloatArray? = when (value) {
        is FloatArray -> value
        is Array<*> -> (value.firstOrNull() as? FloatArray)
        else -> null
    }

    companion object {
        private const val IMAGE_SIZE = 224
        private const val MAX_TEXT_TOKENS = 64
        private const val MIN_CATEGORY_SCORE = 0.18f

        // CLIP / SigLIP 標準化參數
        private const val MEAN_R = 0.48145466f
        private const val MEAN_G = 0.4578275f
        private const val MEAN_B = 0.40821073f
        private const val STD_R = 0.26862954f
        private const val STD_G = 0.26130258f
        private const val STD_B = 0.27577711f
    }
}
