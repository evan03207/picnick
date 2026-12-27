package com.picnick.app.ai

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Half
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.domain.SearchTelemetryContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.ShortBuffer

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
    val config: ModelConfig
    val lastError: String?
    suspend fun ensureLoaded(): Boolean
    suspend fun ensureVisionLoaded(): Boolean = ensureLoaded()
    suspend fun ensureTextLoaded(): Boolean = ensureLoaded()
    suspend fun prewarmForSearch(): Boolean = ensureTextLoaded()
    suspend fun unloadTextModel() {}
    suspend fun encodeImage(bitmap: Bitmap): FloatArray?
    suspend fun encodeText(query: String): FloatArray?
    suspend fun encodeText(query: String, cacheNamespace: String): FloatArray? = encodeText(query)
    fun clearTextCache() {}
    suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>?
}

/**
 * 基於 ONNX Runtime Mobile 的 SigLIP 2 端側多模態向量推論器：
 * - 拆分式按需載入 `visionSession` 與 `textSession`（照片索引僅載入 Vision，大幅節省時間與記憶體）。
 * - 複用像素 `IntArray` 與 `FloatBuffer` 降低索引期 GC 壓力。
 * - 預設分類原型向量快取於 `modelDir/category_prototypes_v2.bin`，冷啟動免重算 16 次文字推論。
 * - 若使用者尚未下載模型，所有推論安全回傳 null，讓 App 先以 OCR ＋ EXIF 正常運作。
 */
class OnnxMultimodalEmbedder @JvmOverloads constructor(
    private val modelManager: ModelManager,
    private val nanoTimeProvider: () -> Long = { SystemClock.elapsedRealtimeNanos() }
) : MultimodalEmbedder {

    private val visionLoadMutex = Mutex()
    private val textLoadMutex = Mutex()
    private val prototypeLoadMutex = Mutex()
    private val visionRunMutex = Mutex()
    private val textRunMutex = Mutex()
    private val textCacheLock = Any()
    private val textEmbeddingCache = object : LinkedHashMap<String, FloatArray>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
            size > 96
    }

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    @Volatile
    private var visionSession: OrtSession? = null

    @Volatile
    private var textSession: OrtSession? = null

    @Volatile
    private var tokenizer: SentencePieceTokenizer? = null

    @Volatile
    private var categoryPrototypes: Map<String, FloatArray> = emptyMap()

    @Volatile
    private var t2sConverter: TradToSimpConverter? = null

    // 僅於 visionRunMutex 內存取，避免批次索引照片時反覆配置大陣列造成 GC 停頓
    private var reusablePixels: IntArray? = null
    private var reusableImageBuffer: FloatBuffer? = null
    private var reusableImageHalfBuffer: ShortBuffer? = null
    private var reusableImageSize: Int = 0

    @Volatile
    override var config: ModelConfig = ModelConfig()
        private set

    @Volatile
    override var lastError: String? = null
        private set

    override val isReady: Boolean
        get() = visionSession != null || textSession != null

    /**
     * 確保視覺模型與分類原型向量就緒（供索引啟動與下載完成檢查使用）。
     * 若 `category_prototypes_v2.bin` 已存在，冷啟動不需載入 270MB 的 Text 模型。
     */
    override suspend fun ensureLoaded(): Boolean = withContext(Dispatchers.IO) {
        if (!ensureVisionLoaded()) return@withContext false
        if (categoryPrototypes.isEmpty()) {
            ensureCategoryPrototypesLoaded()
        }
        true
    }

    override suspend fun ensureVisionLoaded(): Boolean = withContext(Dispatchers.IO) {
        if (visionSession != null) return@withContext true
        if (!modelManager.isVisionReady()) return@withContext false

        visionLoadMutex.withLock {
            if (visionSession != null) return@withContext true
            try {
                config = modelManager.loadModelConfig()
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(4)
                    options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    visionSession = env.createSession(modelManager.visionModelFile.absolutePath, options)
                }
                lastError = null
                true
            } catch (t: Throwable) {
                visionSession = null
                lastError = "載入視覺模型失敗：${t.message ?: t.javaClass.simpleName}"
                false
            }
        }
    }

    override suspend fun ensureTextLoaded(): Boolean = withContext(Dispatchers.IO) {
        if (textSession != null && tokenizer != null) return@withContext true
        if (!modelManager.isTextReady()) return@withContext false

        val collector = coroutineContext[SearchTelemetryContext]?.collector
        val lockWaitStart = nanoTimeProvider()
        textLoadMutex.withLock {
            val loadStart = nanoTimeProvider()
            collector?.addModelLockWaitNs(loadStart - lockWaitStart)
            if (textSession != null && tokenizer != null) return@withContext true
            collector?.markColdModel()
            collector?.incrementModelReloadCount()
            try {
                config = modelManager.loadModelConfig()
                if (config.convertTraditionalToSimplified && t2sConverter == null) {
                    t2sConverter = TradToSimpConverter(modelManager.tradToSimpFile)
                }
                if (tokenizer == null) {
                    tokenizer = SentencePieceTokenizer.load(
                        file = modelManager.tokenizerFile,
                        doLowerCase = true,
                        cacheFile = modelManager.tokenizerCacheFile
                    )
                }
                if (textSession == null) {
                    OrtSession.SessionOptions().use { options ->
                        options.setIntraOpNumThreads(4)
                        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                        textSession = env.createSession(modelManager.textModelFile.absolutePath, options)
                    }
                }
                lastError = null
                true
            } catch (t: Throwable) {
                textSession = null
                lastError = "載入文字模型失敗：${t.message ?: t.javaClass.simpleName}"
                false
            } finally {
                collector?.addModelLoadNs(nanoTimeProvider() - loadStart)
            }
        }
    }

    /**
     * 釋放文字編碼器與分詞器記憶體，讓批次索引大量照片時僅保留視覺模型與分類原型向量，避免 OOM。
     * 下次語意搜尋呼叫 [encodeText] 時會透過 [ensureTextLoaded] 自動按需重新載入。
     */
    override suspend fun unloadTextModel(): Unit = withContext(Dispatchers.IO) {
        textLoadMutex.withLock {
            textRunMutex.withLock {
                runCatching { textSession?.close() }
                textSession = null
                tokenizer = null
                t2sConverter = null
                synchronized(textCacheLock) {
                    textEmbeddingCache.clear()
                }
            }
        }
    }

    override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = withContext(Dispatchers.Default) {
        if (!ensureVisionLoaded()) return@withContext null
        val session = visionSession ?: return@withContext null
        val cfg = config

        // 等比縮放後置中裁切（CenterCrop），避免長方形照片直接拉伸扭曲語意
        val cropped = centerCropResize(bitmap, cfg.imageSize)
        val inputName = session.inputNames.firstOrNull { it == "pixel_values" }
            ?: session.inputNames.first()
        val outputName = session.outputNames.firstOrNull {
            it == "pooler_output" || it == "image_embeds" || it.contains("image_embed")
        } ?: session.outputNames.first()
        val shape = longArrayOf(1, 3, cfg.imageSize.toLong(), cfg.imageSize.toLong())
        val expectedInputType = (session.inputInfo[inputName]?.info as? TensorInfo)?.type

        try {
            visionRunMutex.withLock {
                val tensor = if (expectedInputType == OnnxJavaType.FLOAT16) {
                    val halfBuffer = fillReusableChwHalfBuffer(cropped, cfg)
                    OnnxTensor.createTensor(env, halfBuffer, shape, OnnxJavaType.FLOAT16)
                } else {
                    val inputBuffer = fillReusableChwFloatBuffer(cropped, cfg)
                    OnnxTensor.createTensor(env, inputBuffer, shape)
                }
                tensor.use {
                    session.run(mapOf(inputName to it), setOf(outputName)).use { result ->
                        val raw = extractFloatArray(result.get(outputName).orElse(null)?.value ?: result[0].value)
                            ?: return@withLock null
                        lastError = null
                        EmbeddingCodec.normalize(raw)
                    }
                }
            }
        } catch (t: Throwable) {
            lastError = "圖片向量推論失敗：${t.message ?: t.javaClass.simpleName}"
            null
        } finally {
            if (cropped !== bitmap) cropped.recycle()
        }
    }

    override suspend fun encodeText(query: String): FloatArray? =
        encodeText(query, cacheNamespace = "default")

    override fun clearTextCache() {
        synchronized(textCacheLock) {
            textEmbeddingCache.clear()
        }
    }

    override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray? = withContext(Dispatchers.Default) {
        val normalizedKey = query.trim().lowercase()
        if (normalizedKey.isEmpty()) return@withContext null
        val collector = coroutineContext[SearchTelemetryContext]?.collector
        val cacheKey = "${config.version}:$cacheNamespace:$normalizedKey"
        val cacheLookupStart = nanoTimeProvider()
        val cached = synchronized(textCacheLock) {
            textEmbeddingCache[cacheKey]
        }
        collector?.addTextCacheLookupNs(nanoTimeProvider() - cacheLookupStart)
        if (cached != null) {
            collector?.recordMemoryCacheHit()
            return@withContext cached
        }

        for (attempt in 0 until 2) {
            var missingModel = false
            try {
                val runLockWaitStart = nanoTimeProvider()
                val encoded = textRunMutex.withLock {
                    collector?.addModelLockWaitNs(nanoTimeProvider() - runLockWaitStart)
                    val session = textSession
                    val tok = tokenizer
                    if (session == null || tok == null) {
                        missingModel = true
                        return@withLock null
                    }
                    val cfg = config
                    val tokStart = nanoTimeProvider()
                    val preparedText = if (cfg.convertTraditionalToSimplified) {
                        (t2sConverter ?: TradToSimpConverter(modelManager.tradToSimpFile).also { t2sConverter = it })
                            .convert(query)
                    } else {
                        query
                    }

                    val (ids, mask) = tok.encodeWithMask(preparedText, cfg.maxTextTokens)
                    collector?.addTokenizeNs(nanoTimeProvider() - tokStart)

                    val infStart = nanoTimeProvider()
                    val inputNames = session.inputNames
                    val idsInputName = inputNames.firstOrNull { it == "input_ids" } ?: inputNames.first()
                    val hasAttentionMask = "attention_mask" in inputNames
                    val outputName = session.outputNames.firstOrNull {
                        it == "pooler_output" || it == "text_embeds" || it.contains("text_embed")
                    } ?: session.outputNames.first()
                    val shape = longArrayOf(1, cfg.maxTextTokens.toLong())

                    val idTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape)
                    val maskTensor = if (hasAttentionMask) {
                        OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape)
                    } else {
                        null
                    }
                    try {
                        val inputs = buildMap<String, OnnxTensor> {
                            put(idsInputName, idTensor)
                            if (maskTensor != null) put("attention_mask", maskTensor)
                        }
                        session.run(inputs, setOf(outputName)).use { result ->
                            val raw = extractFloatArray(result.get(outputName).orElse(null)?.value ?: result[0].value)
                                ?: return@withLock null
                            lastError = null
                            EmbeddingCodec.normalize(raw)
                        }
                    } finally {
                        idTensor.close()
                        maskTensor?.close()
                        collector?.addTextInferenceNs(nanoTimeProvider() - infStart)
                        collector?.incrementTextInferenceCount()
                    }
                }
                if (!missingModel) {
                    if (encoded != null) {
                        synchronized(textCacheLock) {
                            textEmbeddingCache["${config.version}:$cacheNamespace:$normalizedKey"] = encoded
                        }
                    }
                    return@withContext encoded
                }
            } catch (t: Throwable) {
                lastError = "文字向量推論失敗：${t.message ?: t.javaClass.simpleName}"
                return@withContext null
            }

            if (attempt == 0 && !ensureTextLoaded()) {
                return@withContext null
            }
        }
        null
    }

    override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? {
        if (categoryPrototypes.isEmpty()) {
            ensureCategoryPrototypesLoaded()
        }
        val prototypes = categoryPrototypes
        if (prototypes.isEmpty()) return null

        var bestKey: String? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for ((key, proto) in prototypes) {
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
        return if (bestKey != null && bestScore >= config.minCategoryScore) {
            bestKey to bestScore
        } else {
            null
        }
    }

    private suspend fun ensureCategoryPrototypesLoaded() = withContext(Dispatchers.IO) {
        if (categoryPrototypes.isNotEmpty()) return@withContext
        prototypeLoadMutex.withLock {
            if (categoryPrototypes.isNotEmpty()) return@withLock

            val cfg = modelManager.loadModelConfig().also { config = it }
            val cacheFile = modelManager.categoryPrototypesCacheFile
            val expectedHash = computeCategoriesHash()

            // 1. 優先讀取磁碟二進位快取，冷啟動零文字推論
            val cached = readPrototypesCache(cacheFile, cfg.version, expectedHash)
            if (cached != null && cached.isNotEmpty()) {
                categoryPrototypes = cached
                return@withLock
            }

            // 2. 快取不存在或版本不符時，按需載入文字模型計算原型並寫回快取
            if (!ensureTextLoaded()) return@withLock
            val computed = buildCategoryPrototypes()
            if (computed.isNotEmpty()) {
                categoryPrototypes = computed
                writePrototypesCache(cacheFile, cfg.version, expectedHash, computed)
            }
        }
    }

    private suspend fun buildCategoryPrototypes(): Map<String, FloatArray> {
        val map = LinkedHashMap<String, FloatArray>(DefaultCategories.all.size)
        for (cat in DefaultCategories.all) {
            val vectors = cat.prompts.mapNotNull { encodeText(it) }
            if (vectors.isEmpty()) continue
            val dim = vectors.first().size
            val avg = FloatArray(dim)
            for (v in vectors) {
                if (v.size != dim) continue
                for (i in 0 until dim) avg[i] += v[i]
            }
            map[cat.key] = EmbeddingCodec.normalize(avg)
        }
        return map
    }

    private fun readPrototypesCache(
        file: File,
        expectedVersion: Int,
        expectedHash: Int
    ): Map<String, FloatArray>? {
        if (!file.exists() || file.length() <= 0L) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { dis ->
                val magic = dis.readInt()
                if (magic != PROTOTYPE_CACHE_MAGIC) return null
                val version = dis.readInt()
                if (version != expectedVersion) return null
                val hash = dis.readInt()
                if (hash != expectedHash) return null
                val count = dis.readInt()
                if (count <= 0 || count > 256) return null

                val result = LinkedHashMap<String, FloatArray>(count)
                for (i in 0 until count) {
                    val key = dis.readUTF()
                    val dim = dis.readInt()
                    if (dim <= 0 || dim > 4096) return null
                    val vec = FloatArray(dim) { dis.readFloat() }
                    result[key] = vec
                }
                result
            }
        } catch (t: Throwable) {
            lastError = "讀取分類原型快取失敗（將自動重建）：${t.message ?: t.javaClass.simpleName}"
            runCatching { file.delete() }
            null
        }
    }

    private fun writePrototypesCache(
        file: File,
        version: Int,
        hash: Int,
        prototypes: Map<String, FloatArray>
    ) {
        val tempFile = File(file.parentFile, "${file.name}.tmp")
        try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { dos ->
                dos.writeInt(PROTOTYPE_CACHE_MAGIC)
                dos.writeInt(version)
                dos.writeInt(hash)
                dos.writeInt(prototypes.size)
                for ((key, vec) in prototypes) {
                    dos.writeUTF(key)
                    dos.writeInt(vec.size)
                    for (v in vec) {
                        dos.writeFloat(v)
                    }
                }
            }
            if (file.exists()) file.delete()
            if (!tempFile.renameTo(file)) {
                tempFile.copyTo(file, overwrite = true)
                tempFile.delete()
            }
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            lastError = "寫入分類原型快取失敗：${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun computeCategoriesHash(): Int {
        var h = 17
        for (cat in DefaultCategories.all) {
            h = 31 * h + cat.key.hashCode()
            for (p in cat.prompts) {
                h = 31 * h + p.hashCode()
            }
        }
        return h
    }

    /**
     * 必須於 [visionRunMutex] 鎖定下呼叫，複用 `reusablePixels` 與 `reusableImageBuffer` 減少 GC。
     */
    private fun fillReusableChwFloatBuffer(bitmap: Bitmap, cfg: ModelConfig): FloatBuffer {
        val size = cfg.imageSize
        val planeSize = size * size
        if (reusableImageSize != size || reusablePixels == null || reusableImageBuffer == null) {
            reusablePixels = IntArray(planeSize)
            reusableImageBuffer = ByteBuffer.allocateDirect(3 * planeSize * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            reusableImageSize = size
        }
        val pixels = reusablePixels!!
        val buffer = reusableImageBuffer!!

        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        val inv255 = 1f / 255f
        val invStdR = 1f / cfg.stdR
        val invStdG = 1f / cfg.stdG
        val invStdB = 1f / cfg.stdB

        for (i in 0 until planeSize) {
            val p = pixels[i]
            val r = ((p shr 16) and 0xFF) * inv255
            val g = ((p shr 8) and 0xFF) * inv255
            val b = (p and 0xFF) * inv255
            buffer.put(i, (r - cfg.meanR) * invStdR)
            buffer.put(planeSize + i, (g - cfg.meanG) * invStdG)
            buffer.put(planeSize * 2 + i, (b - cfg.meanB) * invStdB)
        }
        buffer.rewind()
        return buffer
    }

    /**
     * 當視覺模型輸入型別為 `FLOAT16` 時，於 [visionRunMutex] 鎖定下填入 IEEE 754 half-precision [ShortBuffer]。
     */
    private fun fillReusableChwHalfBuffer(bitmap: Bitmap, cfg: ModelConfig): ShortBuffer {
        val size = cfg.imageSize
        val planeSize = size * size
        if (reusableImageSize != size || reusablePixels == null || reusableImageHalfBuffer == null) {
            if (reusableImageSize != size || reusablePixels == null) {
                reusablePixels = IntArray(planeSize)
                reusableImageSize = size
            }
            reusableImageHalfBuffer = ByteBuffer.allocateDirect(3 * planeSize * 2)
                .order(ByteOrder.nativeOrder())
                .asShortBuffer()
        }
        val pixels = reusablePixels!!
        val buffer = reusableImageHalfBuffer!!

        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        val inv255 = 1f / 255f
        val invStdR = 1f / cfg.stdR
        val invStdG = 1f / cfg.stdG
        val invStdB = 1f / cfg.stdB

        for (i in 0 until planeSize) {
            val p = pixels[i]
            val r = ((p shr 16) and 0xFF) * inv255
            val g = ((p shr 8) and 0xFF) * inv255
            val b = (p and 0xFF) * inv255
            buffer.put(i, Half.toHalf((r - cfg.meanR) * invStdR))
            buffer.put(planeSize + i, Half.toHalf((g - cfg.meanG) * invStdG))
            buffer.put(planeSize * 2 + i, Half.toHalf((b - cfg.meanB) * invStdB))
        }
        buffer.rewind()
        return buffer
    }

    private fun centerCropResize(source: Bitmap, targetSize: Int): Bitmap {
        val w = source.width
        val h = source.height
        val side = minOf(w, h)
        val x = (w - side) / 2
        val y = (h - side) / 2
        val square = if (w == h) source else Bitmap.createBitmap(source, x, y, side, side)
        if (side == targetSize) return square
        val scaled = Bitmap.createScaledBitmap(square, targetSize, targetSize, true)
        if (square !== source && square !== scaled) square.recycle()
        return scaled
    }

    private fun extractFloatArray(value: Any?): FloatArray? = when (value) {
        is FloatArray -> value
        is ShortArray -> FloatArray(value.size) { Half.toFloat(value[it]) }
        is Array<*> -> when (val first = value.firstOrNull()) {
            is FloatArray -> first
            is ShortArray -> FloatArray(first.size) { Half.toFloat(first[it]) }
            else -> null
        }
        else -> null
    }

    companion object {
        private const val PROTOTYPE_CACHE_MAGIC = 0x504E4332 // "PNC2"
    }
}
