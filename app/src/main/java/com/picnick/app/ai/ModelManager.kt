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
 * 負責首次啟動時下載端側多模態圖文模型（Vision + Text ONNX + Vocab），
 * 下載完成後所有推論皆 100% 離線執行。
 */
class ModelManager(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    val modelDir: File = File(context.filesDir, "models/multimodal_v1").apply { mkdirs() }

    /**
     * 預設使用 HuggingFace 公開託管的 Chinese-CLIP ViT-B/16 量化 ONNX 模型（中英雙語、免公開主專案 repo）。
     */
    val specs: List<ModelArtifactSpec> = listOf(
        ModelArtifactSpec(
            id = "combined",
            fileName = "model_quantized.onnx",
            downloadUrl = "https://huggingface.co/Xenova/chinese-clip-vit-base-patch16/resolve/main/onnx/model_quantized.onnx",
            approxSizeMb = 182
        ),
        ModelArtifactSpec(
            id = "vocab",
            fileName = "vocab.txt",
            downloadUrl = "https://huggingface.co/Xenova/chinese-clip-vit-base-patch16/resolve/main/vocab.txt",
            approxSizeMb = 1
        )
    )

    private val _state = MutableStateFlow(checkCurrentState())
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    val combinedModelFile: File get() = File(modelDir, "model_quantized.onnx")
    val visionModelFile: File get() = File(modelDir, "vision_encoder_int8.onnx")
    val textModelFile: File get() = File(modelDir, "text_encoder_int8.onnx")
    val vocabFile: File get() = File(modelDir, "vocab.txt")
    val configFile: File get() = File(modelDir, "model_config.json")
    val tradToSimpFile: File get() = File(modelDir, "t2s.tsv")

    fun loadModelConfig(): ModelConfig = ModelConfig.loadOrDefault(configFile)

    fun isModelReady(): Boolean {
        val hasVocab = vocabFile.exists() && vocabFile.length() > 0L
        val hasCombined = combinedModelFile.exists() && combinedModelFile.length() > 0L
        val hasSplit = visionModelFile.exists() && visionModelFile.length() > 0L &&
            textModelFile.exists() && textModelFile.length() > 0L
        return hasVocab && (hasCombined || hasSplit)
    }

    fun totalApproxSizeMb(): Int = specs.sumOf { it.approxSizeMb }

    private fun checkCurrentState(): ModelDownloadState =
        if (isModelReady()) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded

    suspend fun downloadAllModels(): Result<Unit> = withContext(Dispatchers.IO) {
        if (isModelReady()) {
            _state.value = ModelDownloadState.Ready
            return@withContext Result.success(Unit)
        }
        try {
            val totalFiles = specs.size.toFloat()
            specs.forEachIndexed { index, spec ->
                val target = File(modelDir, spec.fileName)
                if (target.exists() && target.length() > 0L) return@forEachIndexed

                _state.value = ModelDownloadState.Downloading(
                    progress = index / totalFiles,
                    currentFile = spec.fileName
                )
                downloadSingleFile(spec, target) { fileProgress ->
                    val overall = (index + fileProgress) / totalFiles
                    _state.value = ModelDownloadState.Downloading(
                        progress = overall.coerceIn(0f, 1f),
                        currentFile = spec.fileName
                    )
                }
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
        modelDir.listFiles()?.forEach { it.delete() }
        _state.value = ModelDownloadState.NotDownloaded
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
                    error("尚未上傳端側 ONNX 模型至 GitHub Releases（models-v1）；目前可先使用離線 OCR、節日與地標搜尋")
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
