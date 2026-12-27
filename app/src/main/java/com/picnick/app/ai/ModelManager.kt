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
    val approxSizeMb: Int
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
     * 預設使用 HuggingFace 公開託管的 SigLIP 2 ViT-B/16 (224px) INT8 拆分式 ONNX 模型，
     * 原生支援繁體中文、簡體中文、英文、日文等多語系，且 Vision / Text 可獨立按需載入。
     */
    val specs: List<ModelArtifactSpec> = listOf(
        ModelArtifactSpec(
            id = "vision",
            fileName = "vision_model_int8.onnx",
            downloadUrl = "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/main/onnx/vision_model_int8.onnx",
            approxSizeMb = 90
        ),
        ModelArtifactSpec(
            id = "text",
            fileName = "text_model_int8.onnx",
            downloadUrl = "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/main/onnx/text_model_int8.onnx",
            approxSizeMb = 270
        ),
        ModelArtifactSpec(
            id = "tokenizer",
            fileName = "tokenizer.json",
            downloadUrl = "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/main/tokenizer.json",
            approxSizeMb = 33
        )
    )

    private val _state = MutableStateFlow(checkCurrentState())
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    val visionModelFile: File get() = File(modelDir, "vision_model_int8.onnx")
    val textModelFile: File get() = File(modelDir, "text_model_int8.onnx")
    val tokenizerFile: File get() = File(modelDir, "tokenizer.json")
    val categoryPrototypesCacheFile: File get() = File(modelDir, "category_prototypes_v2.bin")
    val configFile: File get() = File(modelDir, "model_config.json")
    val tradToSimpFile: File get() = File(modelDir, "t2s.tsv")

    fun loadModelConfig(): ModelConfig = ModelConfig.loadOrDefault(configFile)

    fun isVisionReady(): Boolean =
        visionModelFile.exists() && visionModelFile.length() > 0L

    fun isTextReady(): Boolean =
        textModelFile.exists() && textModelFile.length() > 0L &&
            tokenizerFile.exists() && tokenizerFile.length() > 0L

    fun isModelReady(): Boolean = isVisionReady() && isTextReady()

    fun totalApproxSizeMb(): Int = specs.sumOf { it.approxSizeMb }

    private fun checkCurrentState(): ModelDownloadState =
        if (isModelReady()) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded

    suspend fun downloadAllModels(): Result<Unit> = withContext(Dispatchers.IO) {
        cleanupLegacyModels()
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
                val specWeight = spec.approxSizeMb.toFloat()
                if (target.exists() && target.length() > 0L) {
                    completedWeight += specWeight
                    return@forEach
                }

                _state.value = ModelDownloadState.Downloading(
                    progress = (completedWeight / totalWeight).coerceIn(0f, 1f),
                    currentFile = spec.fileName
                )
                downloadSingleFile(spec, target) { fileProgress ->
                    val overall = (completedWeight + specWeight * fileProgress) / totalWeight
                    _state.value = ModelDownloadState.Downloading(
                        progress = overall.coerceIn(0f, 1f),
                        currentFile = spec.fileName
                    )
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

    private fun downloadSingleFile(
        spec: ModelArtifactSpec,
        target: File,
        onProgress: (Float) -> Unit
    ) {
        val tempFile = File(modelDir, "${spec.fileName}.part")
        val request = Request.Builder().url(spec.downloadUrl).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 404) {
                    error("找不到遠端模型檔（HTTP 404），請確認 HuggingFace 下載路徑是否可用")
                }
                error("下載 ${spec.fileName} 失敗（HTTP ${response.code}）")
            }
            val body = response.body ?: error("伺服器回傳空白內容")
            val contentLength = body.contentLength()
            val digest = MessageDigest.getInstance("SHA-256")

            body.byteStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        if (contentLength > 0) {
                            onProgress(downloaded.toFloat() / contentLength.toFloat())
                        }
                    }
                }
            }

            spec.expectedSha256?.let { expected ->
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expected, ignoreCase = true)) {
                    tempFile.delete()
                    error("${spec.fileName} 校驗碼不相符")
                }
            }

            if (target.exists()) target.delete()
            if (!tempFile.renameTo(target)) {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
            }
        }
    }
}
