package com.picnick.app.ai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ModelArtifactSpec(
    val id: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedSha256: String? = null,
    val approxSizeMb: Int,
    val expectedSizeBytes: Long? = null,
    val externalDataFileName: String? = null,
    val externalDataDownloadUrl: String? = null,
    val expectedExternalDataBytes: Long? = null
)

sealed interface ModelDownloadState {
    data object NotDownloaded : ModelDownloadState
    data class Downloading(val progress: Float, val currentFile: String) : ModelDownloadState
    data object Ready : ModelDownloadState
    data class Error(val message: String) : ModelDownloadState
}

/**
 * 負責下載端側多模態圖文模型（SigLIP 2 拆分式 Vision + Text ONNX + SentencePiece Tokenizer），
 * 下載完成後所有推論皆 100% 離線執行。
 */
class ModelManager(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    val modelDir: File = File(context.filesDir, "models/siglip2_v2").apply { mkdirs() }
    private val legacyModelDir: File get() = File(context.filesDir, "models/multimodal_v1")

    /**
     * 預設使用 HuggingFace `onnx-community/siglip2-base-patch16-224-ONNX` 拆分式 ONNX 模型：
     * - Vision：`onnx/vision_model.onnx`（FP32，約 355 MiB / 371,807,752 bytes），使用標準 Conv + MatMul，
     *   避免 `vision_model_int8.onnx` 的 `ConvInteger(10)` 在 ARM64 ORT 1.20.0 拋出 `ORT_NOT_IMPLEMENTED`。
     * - Text：`onnx/text_model_int8.onnx`（INT8，約 270 MiB / 283,438,275 bytes），純 Transformer 無 Conv 層。
     * - Tokenizer：`tokenizer.json`（約 33 MiB / 34,363,039 bytes）。
     * （HuggingFace 目錄確認皆為單檔 ONNX，無 `.onnx_data` 外部權重；同時保留 `.onnx_data` 相容下載與清理能力。）
     */
    val specs: List<ModelArtifactSpec> = listOf(
        ModelArtifactSpec(
            id = "vision",
            fileName = VISION_MODEL_FILE,
            downloadUrl = "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/main/onnx/vision_model.onnx",
            approxSizeMb = 355,
            expectedSizeBytes = 371_807_752L
        ),
        ModelArtifactSpec(
            id = "text",
            fileName = TEXT_MODEL_FILE,
            downloadUrl = "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/main/onnx/text_model_int8.onnx",
            approxSizeMb = 270,
            expectedSizeBytes = 283_438_275L
        ),
        ModelArtifactSpec(
            id = "tokenizer",
            fileName = TOKENIZER_FILE,
            downloadUrl = "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/main/tokenizer.json",
            approxSizeMb = 33,
            expectedSizeBytes = 34_363_039L
        )
    )

    private val _state = MutableStateFlow(checkCurrentState())
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    init {
        cleanupLegacyModels()
        cleanupStaleModelFiles()
    }

    val visionModelFile: File get() = File(modelDir, VISION_MODEL_FILE)
    val textModelFile: File get() = File(modelDir, TEXT_MODEL_FILE)
    val tokenizerFile: File get() = File(modelDir, TOKENIZER_FILE)
    val tokenizerCacheFile: File get() = File(modelDir, TOKENIZER_CACHE_FILE)
    val categoryPrototypesCacheFile: File get() = File(modelDir, "category_prototypes_v2.bin")
    val conceptTextCacheFile: File get() = File(modelDir, CONCEPT_TEXT_CACHE_FILE)
    val configFile: File get() = File(modelDir, "model_config.json")
    val tradToSimpFile: File get() = File(modelDir, "t2s.tsv")

    fun loadModelConfig(): ModelConfig = ModelConfig.loadOrDefault(configFile)

    private fun isSpecReady(spec: ModelArtifactSpec): Boolean {
        val mainFile = File(modelDir, spec.fileName)
        if (!mainFile.exists() || mainFile.length() <= 0L) return false
        val extName = spec.externalDataFileName
        if (extName != null) {
            val extFile = File(modelDir, extName)
            if (!extFile.exists() || extFile.length() <= 0L) return false
        }
        return true
    }

    fun isVisionReady(): Boolean =
        specs.firstOrNull { it.id == "vision" }?.let(::isSpecReady) == true

    fun isTextReady(): Boolean =
        specs.firstOrNull { it.id == "text" }?.let(::isSpecReady) == true &&
            specs.firstOrNull { it.id == "tokenizer" }?.let(::isSpecReady) == true

    fun isModelReady(): Boolean = isVisionReady() && isTextReady()

    fun totalApproxSizeMb(): Int = specs.sumOf { it.approxSizeMb }

    private fun checkCurrentState(): ModelDownloadState {
        cleanupStaleModelFiles()
        return if (isModelReady()) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded
    }

    suspend fun downloadAllModels(): Result<Unit> = withContext(Dispatchers.IO) {
        cleanupLegacyModels()
        cleanupStaleModelFiles()
        if (isModelReady()) {
            _state.value = ModelDownloadState.Ready
            return@withContext Result.success(Unit)
        }
        try {
            if (!modelDir.exists()) modelDir.mkdirs()
            val totalWeight = specs.sumOf { it.approxSizeMb }.coerceAtLeast(1).toFloat()
            var completedWeight = 0f

            specs.forEach { spec ->
                val target = File(modelDir, spec.fileName)
                val extName = spec.externalDataFileName
                val extUrl = spec.externalDataDownloadUrl
                val extTarget = extName?.let { File(modelDir, it) }
                val specWeight = spec.approxSizeMb.toFloat()

                if (isSpecReady(spec)) {
                    completedWeight += specWeight
                    return@forEach
                }

                val hasExternalData = extTarget != null && extUrl != null
                val mainFraction = if (hasExternalData) 0.5f else 1f

                if (!target.exists() || target.length() <= 0L) {
                    if (spec.id == "tokenizer") {
                        runCatching { tokenizerCacheFile.delete() }
                    }
                    _state.value = ModelDownloadState.Downloading(
                        progress = (completedWeight / totalWeight).coerceIn(0f, 1f),
                        currentFile = spec.fileName
                    )
                    downloadSingleFile(
                        url = spec.downloadUrl,
                        fileName = spec.fileName,
                        expectedSha256 = spec.expectedSha256,
                        expectedSizeBytes = spec.expectedSizeBytes,
                        target = target
                    ) { fileProgress ->
                        val overall = (completedWeight + specWeight * mainFraction * fileProgress) / totalWeight
                        _state.value = ModelDownloadState.Downloading(
                            progress = overall.coerceIn(0f, 1f),
                            currentFile = spec.fileName
                        )
                    }
                }

                if (hasExternalData && (!extTarget!!.exists() || extTarget.length() <= 0L)) {
                    _state.value = ModelDownloadState.Downloading(
                        progress = ((completedWeight + specWeight * mainFraction) / totalWeight).coerceIn(0f, 1f),
                        currentFile = extName!!
                    )
                    downloadSingleFile(
                        url = extUrl!!,
                        fileName = extName,
                        expectedSha256 = null,
                        expectedSizeBytes = spec.expectedExternalDataBytes,
                        target = extTarget
                    ) { fileProgress ->
                        val overall = (completedWeight + specWeight * (mainFraction + (1f - mainFraction) * fileProgress)) / totalWeight
                        _state.value = ModelDownloadState.Downloading(
                            progress = overall.coerceIn(0f, 1f),
                            currentFile = extName
                        )
                    }
                }
                completedWeight += specWeight
            }
            _state.value = ModelDownloadState.Ready
            Result.success(Unit)
        } catch (e: Exception) {
            val msg = e.message ?: "模型下載失敗，請確認網路連線或模型檔 URL"
            _state.value = ModelDownloadState.Error(msg)
            Result.failure(e)
        }
    }

    fun deleteModels() {
        modelDir.listFiles()?.forEach { it.deleteRecursively() }
        cleanupLegacyModels()
        _state.value = ModelDownloadState.NotDownloaded
    }

    private fun cleanupLegacyModels() {
        runCatching {
            val legacy = legacyModelDir
            if (legacy.exists()) {
                legacy.deleteRecursively()
            }
        }
    }

    /**
     * 自動清除 `modelDir` 內不屬於目前 [specs] 清單的過時或不相容 `.onnx`、`.onnx_data` 與殘留 `.part` 檔
     * （例如舊版不相容的 `vision_model_int8.onnx`）。
     */
    private fun cleanupStaleModelFiles() {
        runCatching {
            if (!modelDir.exists()) return@runCatching
            val allowedNames = buildSet {
                specs.forEach { spec ->
                    add(spec.fileName)
                    spec.externalDataFileName?.let(::add)
                }
                add(TOKENIZER_CACHE_FILE)
                add("category_prototypes_v2.bin")
                add(CONCEPT_TEXT_CACHE_FILE)
            }
            modelDir.listFiles()?.forEach { file ->
                val name = file.name
                val isModelOrPart = name.endsWith(".onnx", ignoreCase = true) ||
                    name.endsWith(".onnx_data", ignoreCase = true) ||
                    name.endsWith(".part", ignoreCase = true) ||
                    name.endsWith(".tmp", ignoreCase = true)
                if (isModelOrPart && name !in allowedNames) {
                    file.deleteRecursively()
                }
            }
        }
    }

    private fun downloadSingleFile(
        url: String,
        fileName: String,
        expectedSha256: String?,
        expectedSizeBytes: Long?,
        target: File,
        onProgress: (Float) -> Unit
    ) {
        val tempFile = File(modelDir, "$fileName.part")
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 404) {
                    error("找不到遠端模型檔（HTTP 404），請確認 HuggingFace 下載路徑是否可用")
                }
                error("下載 $fileName 失敗（HTTP ${response.code}）")
            }
            val body = response.body ?: error("伺服器回傳空白內容")
            val contentLength = body.contentLength()
            val totalBytesForProgress = if (contentLength > 0L) contentLength else (expectedSizeBytes ?: -1L)
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L

            body.byteStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        if (totalBytesForProgress > 0L) {
                            onProgress(downloaded.toFloat() / totalBytesForProgress.toFloat())
                        }
                    }
                }
            }

            if (downloaded <= 0L || (contentLength > 0L && downloaded != contentLength)) {
                tempFile.delete()
                error("$fileName 下載不完整（已下載 $downloaded / $contentLength bytes）")
            }

            expectedSha256?.let { expected ->
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expected, ignoreCase = true)) {
                    tempFile.delete()
                    error("$fileName 校驗碼不相符")
                }
            }

            if (target.exists()) target.delete()
            if (!tempFile.renameTo(target)) {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
            }
        }
    }

    companion object {
        const val VISION_MODEL_FILE = "vision_model.onnx"
        const val TEXT_MODEL_FILE = "text_model_int8.onnx"
        const val TOKENIZER_FILE = "tokenizer.json"
        const val TOKENIZER_CACHE_FILE = "tokenizer_cache_v2.bin"
        const val CONCEPT_TEXT_CACHE_FILE = "concept_text_cache_v1.bin"
    }
}
