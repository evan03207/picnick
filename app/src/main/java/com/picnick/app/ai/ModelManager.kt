package com.picnick.app.ai

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * [expectedSizeBytes] 與 [expectedExternalDataBytes] 是完整檔案的確切大小，用來判斷檔案是否可用；
 * 未提供時只能確認檔案不是空的。[expectedSha256] 只在下載時核對。
 */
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
 *
 * 大小不符的檔案視為尚未就緒，但會保留到完整的新檔可以取代它為止。
 */
class ModelManager(
    private val context: Context,
    val specs: List<ModelArtifactSpec> = DEFAULT_SPECS,
    private val httpClient: Call.Factory = defaultHttpClient()
) {

    private class ActiveDownload(val call: Call, val tempFile: File)

    val modelDir: File = File(context.filesDir, "models/siglip2_v2").apply { mkdirs() }
    private val legacyModelDir: File get() = File(context.filesDir, "models/multimodal_v1")

    /** 同時只進行一次下載；後到的呼叫會等待，再補上仍缺少的檔案。 */
    private val downloadMutex = Mutex()

    /** 保護啟用新檔、移除模型與狀態更新，避免移除後又出現檔案或「已就緒」。 */
    private val fileLock = Any()

    /** 移除模型的次數。下載期間若改變，該次下載不得再啟用檔案或更新狀態。只在 [fileLock] 內寫入。 */
    @Volatile
    private var removals = 0

    /** 只在 [fileLock] 內存取。 */
    private var activeDownload: ActiveDownload? = null

    private val _state = MutableStateFlow(currentState())
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    init {
        cleanupLegacyModels()
        cleanupStaleModelFiles(includeCacheTemps = true)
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

    /** 只查詢檔案大小而不讀取內容，可以在主執行緒呼叫。 */
    private fun isFileReady(file: File, expectedSizeBytes: Long?): Boolean {
        if (!file.isFile) return false
        val length = file.length()
        return if (expectedSizeBytes != null) length == expectedSizeBytes else length > 0L
    }

    private fun isSpecReady(spec: ModelArtifactSpec): Boolean =
        isFileReady(File(modelDir, spec.fileName), spec.expectedSizeBytes) &&
            (spec.externalDataFileName == null ||
                isFileReady(File(modelDir, spec.externalDataFileName), spec.expectedExternalDataBytes))

    fun isVisionReady(): Boolean =
        specs.firstOrNull { it.id == "vision" }?.let(::isSpecReady) == true

    fun isTextReady(): Boolean =
        specs.firstOrNull { it.id == "text" }?.let(::isSpecReady) == true &&
            specs.firstOrNull { it.id == "tokenizer" }?.let(::isSpecReady) == true

    fun isModelReady(): Boolean = isVisionReady() && isTextReady()

    fun totalApproxSizeMb(): Int = specs.sumOf { it.approxSizeMb }

    private fun currentState(): ModelDownloadState =
        if (isModelReady()) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded

    /** 只下載缺少或大小不符的檔案，已完整的檔案不會重新下載。 */
    suspend fun downloadAllModels(): Result<Unit> {
        val session = removals
        return withContext(Dispatchers.IO) {
            downloadMutex.withLock {
                try {
                    ensureNotRemoved(session)
                    cleanupLegacyModels()
                    // 其他工作可能正在寫入快取的暫存檔，這裡只清除下載殘留
                    cleanupStaleModelFiles(includeCacheTemps = false)
                    downloadMissingFiles(session)
                    synchronized(fileLock) {
                        ensureNotRemoved(session)
                        check(isModelReady()) { "模型檔案不完整，請重試下載" }
                        _state.value = ModelDownloadState.Ready
                    }
                    Result.success(Unit)
                } catch (e: Exception) {
                    // 取消時中斷的連線會以 IOException 結束，不能當成下載失敗
                    if (e is CancellationException || !isActive) {
                        updateState(session, currentState())
                        ensureActive()
                        throw e
                    }
                    val msg = e.message ?: "模型下載失敗，請確認網路連線或模型檔 URL"
                    updateState(session, ModelDownloadState.Error(msg))
                    Result.failure(e)
                }
            }
        }
    }

    private suspend fun downloadMissingFiles(session: Int) {
        if (!modelDir.exists()) modelDir.mkdirs()
        val totalWeight = specs.sumOf { it.approxSizeMb }.coerceAtLeast(1).toFloat()
        var completedWeight = 0f

        for (spec in specs) {
            val specWeight = spec.approxSizeMb.toFloat()
            if (isSpecReady(spec)) {
                completedWeight += specWeight
                continue
            }

            val target = File(modelDir, spec.fileName)
            val extName = spec.externalDataFileName
            val extUrl = spec.externalDataDownloadUrl
            val hasExternalData = extName != null && extUrl != null
            val mainFraction = if (hasExternalData) 0.5f else 1f
            val specStart = completedWeight

            fun reportProgress(fileName: String, specProgress: Float) = updateState(
                session,
                ModelDownloadState.Downloading(
                    progress = ((specStart + specWeight * specProgress) / totalWeight).coerceIn(0f, 1f),
                    currentFile = fileName
                )
            )

            if (!isFileReady(target, spec.expectedSizeBytes)) {
                reportProgress(spec.fileName, 0f)
                downloadSingleFile(
                    session = session,
                    url = spec.downloadUrl,
                    fileName = spec.fileName,
                    expectedSha256 = spec.expectedSha256,
                    expectedSizeBytes = spec.expectedSizeBytes,
                    target = target
                ) { fileProgress -> reportProgress(spec.fileName, mainFraction * fileProgress) }
            }

            if (extName != null && extUrl != null) {
                val extTarget = File(modelDir, extName)
                if (!isFileReady(extTarget, spec.expectedExternalDataBytes)) {
                    reportProgress(extName, mainFraction)
                    downloadSingleFile(
                        session = session,
                        url = extUrl,
                        fileName = extName,
                        expectedSha256 = null,
                        expectedSizeBytes = spec.expectedExternalDataBytes,
                        target = extTarget
                    ) { fileProgress -> reportProgress(extName, mainFraction + (1f - mainFraction) * fileProgress) }
                }
            }
            completedWeight += specWeight
        }
    }

    /** 移除所有模型與快取，並停止進行中的下載；下載中的暫存檔由該次下載自行清除。 */
    fun deleteModels() {
        val interrupted = synchronized(fileLock) {
            removals++
            val inFlight = activeDownload
            modelDir.listFiles()?.forEach { file ->
                if (file != inFlight?.tempFile) file.deleteRecursively()
            }
            _state.value = ModelDownloadState.NotDownloaded
            inFlight
        }
        interrupted?.call?.cancel()
        cleanupLegacyModels()
    }

    private fun ensureNotRemoved(session: Int) {
        check(session == removals) { "模型已移除，下載已停止" }
    }

    private fun updateState(session: Int, state: ModelDownloadState) {
        synchronized(fileLock) {
            if (session == removals) _state.value = state
        }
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
     * （例如舊版不相容的 `vision_model_int8.onnx`）。只能在沒有下載進行時呼叫；
     * [includeCacheTemps] 另外清除快取殘留的 `.tmp`，只適合在啟動時使用。
     */
    private fun cleanupStaleModelFiles(includeCacheTemps: Boolean) {
        runCatching {
            if (!modelDir.exists()) return@runCatching
            val allowedNames = buildSet {
                specs.forEach { spec ->
                    add(spec.fileName)
                    spec.externalDataFileName?.let(::add)
                }
            }
            modelDir.listFiles()?.forEach { file ->
                val name = file.name
                val isModelOrPart = name.endsWith(".onnx", ignoreCase = true) ||
                    name.endsWith(".onnx_data", ignoreCase = true) ||
                    name.endsWith(".part", ignoreCase = true) ||
                    (includeCacheTemps && name.endsWith(".tmp", ignoreCase = true))
                if (isModelOrPart && name !in allowedNames) {
                    file.deleteRecursively()
                }
            }
        }
    }

    /** 先寫入暫存檔，確認完整後才取代 [target]；失敗、取消或模型已移除時，[target] 維持原狀。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun downloadSingleFile(
        session: Int,
        url: String,
        fileName: String,
        expectedSha256: String?,
        expectedSizeBytes: Long?,
        target: File,
        onProgress: (Float) -> Unit
    ): Unit = coroutineScope {
        val download = ActiveDownload(
            call = httpClient.newCall(Request.Builder().url(url).build()),
            tempFile = File(modelDir, "$fileName.part")
        )
        synchronized(fileLock) {
            ensureNotRemoved(session)
            activeDownload = download
        }
        // 等待網路的執行緒不會察覺取消，須由另一個協程中斷連線
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                download.call.cancel()
            }
        }
        try {
            download.call.execute().use { response ->
                saveCompleteFile(
                    response = response,
                    fileName = fileName,
                    expectedSha256 = expectedSha256,
                    expectedSizeBytes = expectedSizeBytes,
                    tempFile = download.tempFile,
                    ensureRunning = {
                        ensureActive()
                        ensureNotRemoved(session)
                    },
                    onProgress = onProgress
                )
            }
            ensureActive()
            synchronized(fileLock) {
                ensureNotRemoved(session)
                replaceFile(download.tempFile, target)
            }
        } finally {
            canceller.cancel()
            synchronized(fileLock) { activeDownload = null }
            download.tempFile.delete()
        }
    }

    private fun saveCompleteFile(
        response: Response,
        fileName: String,
        expectedSha256: String?,
        expectedSizeBytes: Long?,
        tempFile: File,
        ensureRunning: () -> Unit,
        onProgress: (Float) -> Unit
    ) {
        if (!response.isSuccessful) {
            if (response.code == 404) {
                error("找不到遠端模型檔（HTTP 404），請確認 HuggingFace 下載路徑是否可用")
            }
            error("下載 $fileName 失敗（HTTP ${response.code}）")
        }
        val body = response.body ?: error("伺服器回傳空白內容")
        val contentLength = body.contentLength()
        if (expectedSizeBytes != null && contentLength > 0L && contentLength != expectedSizeBytes) {
            error("遠端的 $fileName 與此版本需要的檔案不同（$contentLength / $expectedSizeBytes bytes）")
        }
        val totalBytes = expectedSizeBytes ?: contentLength
        val digest = expectedSha256?.let { MessageDigest.getInstance("SHA-256") }
        var downloaded = 0L

        body.byteStream().use { input ->
            FileOutputStream(tempFile).use { output ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    ensureRunning()
                    val read = input.read(buffer)
                    if (read == -1) break
                    downloaded += read
                    if (totalBytes > 0L && downloaded > totalBytes) {
                        error("$fileName 超過應有大小（$totalBytes bytes）")
                    }
                    output.write(buffer, 0, read)
                    digest?.update(buffer, 0, read)
                    if (totalBytes > 0L) {
                        onProgress(downloaded.toFloat() / totalBytes.toFloat())
                    }
                }
                if (downloaded <= 0L || (totalBytes > 0L && downloaded != totalBytes)) {
                    error("$fileName 下載不完整（已下載 $downloaded / $totalBytes bytes）")
                }
                // 確定寫入儲存空間後才能啟用，否則斷電可能留下大小正確但內容不完整的檔案
                output.fd.sync()
            }
        }

        if (digest != null) {
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                error("$fileName 校驗碼不相符")
            }
        }
    }

    /** 以同目錄的單一步驟取代，不退回逐段複製，因此不會出現寫到一半的模型檔。 */
    private fun replaceFile(source: File, target: File) {
        if (target.name == TOKENIZER_FILE) tokenizerCacheFile.delete()
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: IOException) {
            throw IOException("無法啟用下載完成的 ${target.name}，請重試", e)
        }
    }

    companion object {
        const val VISION_MODEL_FILE = "vision_model.onnx"
        const val TEXT_MODEL_FILE = "text_model_int8.onnx"
        const val TOKENIZER_FILE = "tokenizer.json"
        const val TOKENIZER_CACHE_FILE = "tokenizer_cache_v2.bin"
        const val CONCEPT_TEXT_CACHE_FILE = "concept_text_cache_v1.bin"

        /**
         * 預設使用 HuggingFace `onnx-community/siglip2-base-patch16-224-ONNX` 拆分式 ONNX 模型：
         * - Vision：`onnx/vision_model.onnx`（FP32，約 355 MiB / 371,807,752 bytes），使用標準 Conv + MatMul，
         *   避免 `vision_model_int8.onnx` 的 `ConvInteger(10)` 在 ARM64 ORT 1.20.0 拋出 `ORT_NOT_IMPLEMENTED`。
         * - Text：`onnx/text_model_int8.onnx`（INT8，約 270 MiB / 283,438,275 bytes），純 Transformer 無 Conv 層。
         * - Tokenizer：`tokenizer.json`（約 33 MiB / 34,363,039 bytes）。
         * （HuggingFace 目錄確認皆為單檔 ONNX，無 `.onnx_data` 外部權重；同時保留 `.onnx_data` 相容下載與清理能力。）
         *
         * 更換模型版本時，網址與大小必須一起更新；照片向量也須以相同版本產生才能比對。
         */
        val DEFAULT_SPECS: List<ModelArtifactSpec> = listOf(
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

        private fun defaultHttpClient(): Call.Factory = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
