package com.picnick.app.ai

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 模型檔的完整性、修復、取消與移除。所有回應都由 [FakeServer] 產生，不會連上網路。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ModelManagerTest {

    /** 讓下載停在寫入一半時，直到放行或連線被中斷。 */
    private class Gate {
        private val reached = CountDownLatch(1)
        private val opened = CountDownLatch(1)

        fun awaitReached() = assertTrue("下載沒有開始", reached.await(10, TimeUnit.SECONDS))
        fun open() = opened.countDown()

        fun pause(call: Call) {
            reached.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!opened.await(5, TimeUnit.MILLISECONDS)) {
                if (call.isCanceled()) throw IOException("Canceled")
                check(System.nanoTime() < deadline) { "下載沒有被中斷或放行" }
            }
        }
    }

    private class Reply(
        val bytes: ByteArray,
        val contentLength: Long = bytes.size.toLong(),
        val code: Int = 200,
        val gate: Gate? = null,
        val breaksMidway: Boolean = false
    )

    /** 分兩段送出內容，並可在兩段之間停住或斷線。 */
    private class ReplySource(private val call: Call, private val reply: Reply) : Source {
        private val data = Buffer().write(reply.bytes)
        private var started = false

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (!started) {
                started = true
                return data.read(sink, minOf(byteCount, (reply.bytes.size / 2).coerceAtLeast(1).toLong()))
            }
            reply.gate?.pause(call)
            if (reply.breaksMidway) throw IOException("連線中斷")
            return data.read(sink, byteCount)
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    private class FakeServer : Interceptor {
        val requests = CopyOnWriteArrayList<String>()

        @Volatile
        var reply: (String) -> Reply = { Reply(remoteContent(it)) }

        override fun intercept(chain: Interceptor.Chain): Response {
            val name = chain.request().url.pathSegments.last()
            requests += name
            val reply = reply(name)
            return Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(reply.code)
                .message("fake")
                .body(ReplySource(chain.call(), reply).buffer().asResponseBody(null, reply.contentLength))
                .build()
        }
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val server = FakeServer()
    private val client = OkHttpClient.Builder().addInterceptor(server).build()
    private val specs = smallModelSpecs(vision = 40, text = 30, tokenizer = 20)
    private lateinit var context: Context
    private lateinit var modelDir: File

    @Before
    fun setUp() {
        val filesDir = folder.newFolder("files")
        context = object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
            override fun getFilesDir(): File = filesDir
        }
        modelDir = File(filesDir, "models/siglip2_v2").apply { mkdirs() }
    }

    private fun createManager(specs: List<ModelArtifactSpec> = this.specs) = ModelManager(context, specs, client)

    private fun file(name: String) = File(modelDir, name)

    /** 內容與遠端不同，才能看出檔案是否被重新下載。 */
    private fun installedContent(name: String) = ByteArray(remoteContent(name).size) { 7 }

    private fun install(vararg names: String) = names.forEach { file(it).writeBytes(installedContent(it)) }

    private fun assertNoPartialFiles() =
        assertEquals(emptyList<String>(), modelDir.list().orEmpty().filter { it.endsWith(".part") })

    /** 立即開始，直到第一次等待才返回，因此呼叫的先後順序是固定的。 */
    private fun CoroutineScope.startDownload(manager: ModelManager): Deferred<Result<Unit>> =
        async(start = CoroutineStart.UNDISPATCHED) { manager.downloadAllModels() }

    @Test
    fun defaultSpecsRequireTheExactSizeOfEachModelFile() {
        assertEquals(
            mapOf(VISION to 371_807_752L, TEXT to 283_438_275L, TOKENIZER to 34_363_039L),
            ModelManager.DEFAULT_SPECS.associate { it.fileName to it.expectedSizeBytes }
        )
        ALL.forEach { file(it).writeBytes(byteArrayOf(1)) }
        val manager = createManager(ModelManager.DEFAULT_SPECS)
        assertFalse(manager.isVisionReady())
        assertFalse(manager.isTextReady())
        assertEquals(ModelDownloadState.NotDownloaded, manager.state.value)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun eachIncompleteFileIsNotReady_butIsKept() {
        install(*ALL)
        assertEquals(ModelDownloadState.Ready, createManager().state.value)

        ALL.forEach { name ->
            listOf(0, 1, remoteContent(name).size - 1, remoteContent(name).size + 1).forEach { size ->
                install(*ALL)
                file(name).writeBytes(ByteArray(size))
                val manager = createManager()
                assertFalse("$name：$size bytes", manager.isModelReady())
                assertEquals("視覺模型只受自己的檔案影響", name != VISION, manager.isVisionReady())
                assertEquals("文字模型只受自己的檔案影響", name == VISION, manager.isTextReady())
                assertEquals(ModelDownloadState.NotDownloaded, manager.state.value)
                assertEquals(size.toLong(), file(name).length())
            }
        }
    }

    @Test
    fun completeInstallationIsKeptWithoutAnyRequest(): Unit = runBlocking {
        install(*ALL)
        file(ModelManager.TOKENIZER_CACHE_FILE).writeBytes(byteArrayOf(5))
        val manager = createManager()
        assertTrue(manager.downloadAllModels().isSuccess)
        assertEquals(ModelDownloadState.Ready, manager.state.value)
        assertTrue(server.requests.isEmpty())
        ALL.forEach { assertArrayEquals(installedContent(it), file(it).readBytes()) }
        assertTrue(file(ModelManager.TOKENIZER_CACHE_FILE).exists())
    }

    @Test
    fun retryReplacesOnlyTheDamagedFile(): Unit = runBlocking {
        ALL.forEach { damaged ->
            server.requests.clear()
            install(*ALL)
            file(damaged).writeBytes(byteArrayOf(1))
            file(ModelManager.TOKENIZER_CACHE_FILE).writeBytes(byteArrayOf(5))

            val manager = createManager()
            assertTrue(manager.downloadAllModels().isSuccess)
            assertEquals(ModelDownloadState.Ready, manager.state.value)
            assertEquals(listOf(damaged), server.requests.toList())
            ALL.forEach { name ->
                val expected = if (name == damaged) remoteContent(name) else installedContent(name)
                assertArrayEquals(name, expected, file(name).readBytes())
            }
            assertEquals(
                "只有換掉分詞器時才清除它的快取",
                damaged != TOKENIZER,
                file(ModelManager.TOKENIZER_CACHE_FILE).exists()
            )
            assertNoPartialFiles()
        }
    }

    @Test
    fun unusableDownloadsNeverReplaceTheExistingFile(): Unit = runBlocking {
        val complete = remoteContent(TEXT)
        val unusable = mapOf(
            "內容短少" to Reply(complete.copyOf(10), contentLength = -1L),
            "遠端大小不同" to Reply(complete.copyOf(10)),
            "內容過長" to Reply(complete + byteArrayOf(9), contentLength = -1L),
            "空白內容" to Reply(ByteArray(0)),
            "伺服器錯誤" to Reply(complete, code = 503),
            "中途斷線" to Reply(complete, breaksMidway = true)
        )
        install(VISION, TOKENIZER)
        file(TEXT).writeBytes(byteArrayOf(1))
        val manager = createManager()

        unusable.forEach { (problem, reply) ->
            server.reply = { reply }
            assertTrue(problem, manager.downloadAllModels().isFailure)
            assertTrue(problem, manager.state.value is ModelDownloadState.Error)
            assertFalse(problem, manager.isTextReady())
            assertTrue(problem, manager.isVisionReady())
            assertArrayEquals(problem, byteArrayOf(1), file(TEXT).readBytes())
            assertNoPartialFiles()
        }

        server.reply = { Reply(remoteContent(it)) }
        assertTrue(manager.downloadAllModels().isSuccess)
        assertEquals(ModelDownloadState.Ready, manager.state.value)
        assertEquals(setOf(TEXT), server.requests.toSet())
        assertArrayEquals(complete, file(TEXT).readBytes())
    }

    @Test
    fun checksumMismatchIsNotInstalled(): Unit = runBlocking {
        install(VISION, TEXT)
        val manager = createManager(
            specs.map { if (it.fileName == TOKENIZER) it.copy(expectedSha256 = "00".repeat(32)) else it }
        )
        assertTrue(manager.downloadAllModels().isFailure)
        assertFalse(file(TOKENIZER).exists())
        assertNoPartialFiles()
    }

    @Test
    fun filesFinishedBeforeAFailureAreNotDownloadedAgain(): Unit = runBlocking {
        val manager = createManager()
        server.reply = { if (it == TEXT) Reply(ByteArray(0), code = 503) else Reply(remoteContent(it)) }
        assertTrue(manager.downloadAllModels().isFailure)
        assertTrue(manager.isVisionReady())

        server.requests.clear()
        server.reply = { Reply(remoteContent(it)) }
        assertTrue(manager.downloadAllModels().isSuccess)
        assertEquals(listOf(TEXT, TOKENIZER), server.requests.toList())
    }

    @Test
    fun cancellingStopsABlockedDownload_andIsNotReportedAsAFailure(): Unit = runBlocking {
        val gate = Gate()
        install(VISION, TOKENIZER)
        file(TEXT).writeBytes(byteArrayOf(1))
        val manager = createManager()
        server.reply = { Reply(remoteContent(it), gate = gate) }

        val download = startDownload(manager)
        gate.awaitReached()
        assertTrue(manager.state.value is ModelDownloadState.Downloading)
        withTimeout(5_000L) { download.cancelAndJoin() }

        assertEquals(ModelDownloadState.NotDownloaded, manager.state.value)
        assertArrayEquals(byteArrayOf(1), file(TEXT).readBytes())
        assertNoPartialFiles()

        server.reply = { Reply(remoteContent(it)) }
        assertTrue(manager.downloadAllModels().isSuccess)
        assertEquals(ModelDownloadState.Ready, manager.state.value)
    }

    @Test
    fun simultaneousRequestsShareOneDownloadOfEachFile(): Unit = runBlocking {
        val gate = Gate()
        val manager = createManager()
        server.reply = { Reply(remoteContent(it), gate = if (it == VISION) gate else null) }

        val first = startDownload(manager)
        gate.awaitReached()
        val second = startDownload(manager)
        Thread.sleep(50)
        assertTrue("後到的呼叫不得刪除下載中的檔案", file("$VISION.part").exists())
        gate.open()

        withTimeout(10_000L) {
            assertTrue(first.await().isSuccess)
            assertTrue(second.await().isSuccess)
        }
        assertEquals(ALL.toList(), server.requests.toList())
        ALL.forEach { assertArrayEquals(remoteContent(it), file(it).readBytes()) }
        assertEquals(ModelDownloadState.Ready, manager.state.value)
    }

    @Test
    fun cancellingOneRequestLetsTheWaitingOneFinish(): Unit = runBlocking {
        val gate = Gate()
        val manager = createManager()
        server.reply = { Reply(remoteContent(it), gate = gate) }
        val first = startDownload(manager)
        gate.awaitReached()
        val second = startDownload(manager)

        server.reply = { Reply(remoteContent(it)) }
        withTimeout(10_000L) {
            first.cancelAndJoin()
            assertTrue(second.await().isSuccess)
        }
        assertEquals(ModelDownloadState.Ready, manager.state.value)
        assertNoPartialFiles()
    }

    @Test
    fun removingModelsStopsRunningAndWaitingDownloads(): Unit = runBlocking {
        val gate = Gate()
        install(VISION)
        val manager = createManager()
        server.reply = { Reply(remoteContent(it), gate = gate) }
        val running = startDownload(manager)
        gate.awaitReached()
        val waiting = startDownload(manager)

        manager.deleteModels()
        withTimeout(10_000L) {
            assertTrue(running.await().isFailure)
            assertTrue(waiting.await().isFailure)
        }
        assertEquals(ModelDownloadState.NotDownloaded, manager.state.value)
        assertEquals(emptyList<String>(), modelDir.list().orEmpty().toList())
        assertEquals("等待中的下載不得重新開始", listOf(TEXT), server.requests.toList())

        server.reply = { Reply(remoteContent(it)) }
        assertTrue(manager.downloadAllModels().isSuccess)
        assertEquals(ModelDownloadState.Ready, manager.state.value)
    }

    @Test
    fun startupClearsLeftovers_butDownloadingKeepsCacheFilesBeingWritten(): Unit = runBlocking {
        file("$TEXT.part").writeBytes(byteArrayOf(1))
        file("stale.tmp").writeBytes(byteArrayOf(1))
        val manager = createManager()
        assertEquals(emptyList<String>(), modelDir.list().orEmpty().toList())

        val cacheTemp = file("${ModelManager.CONCEPT_TEXT_CACHE_FILE}.tmp").apply { writeBytes(byteArrayOf(1)) }
        assertTrue(manager.downloadAllModels().isSuccess)
        assertTrue(cacheTemp.exists())
    }

    private companion object {
        const val VISION = ModelManager.VISION_MODEL_FILE
        const val TEXT = ModelManager.TEXT_MODEL_FILE
        const val TOKENIZER = ModelManager.TOKENIZER_FILE
        val ALL = arrayOf(VISION, TEXT, TOKENIZER)

        fun remoteContent(name: String): ByteArray = when (name) {
            VISION -> ByteArray(40) { it.toByte() }
            TEXT -> ByteArray(30) { (it + 1).toByte() }
            TOKENIZER -> ByteArray(20) { (it + 2).toByte() }
            else -> error("未知的檔案：$name")
        }
    }
}
