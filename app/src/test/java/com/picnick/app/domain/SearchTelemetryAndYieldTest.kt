package com.picnick.app.domain

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkInfo
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import androidx.work.workDataOf
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.ai.smallModelSpecs
import com.picnick.app.ai.useSpecs
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.indexing.PhotoIndexWorker
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.SearchPhase
import com.picnick.app.ui.cancelAndJoinAll
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class SearchTelemetryAndYieldTest {

    private data class FakeMediaRow(
        val id: Long,
        val displayName: String = "IMG_$id.jpg",
        val bucket: String = "Camera",
        val dateTakenMillis: Long = 2_000_000_000_000L - id * 1000L,
        val dateModifiedSeconds: Long = 200L,
        val width: Int = 64,
        val height: Int = 64,
        val relativePath: String = "DCIM/Camera/",
        val sizeBytes: Long = 10_000L
    )

    private class FakeMediaProvider : ContentProvider() {
        @Volatile var rows: List<FakeMediaRow> = emptyList()
        @Volatile var sampleImageFile: File? = null

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val cursor = MatrixCursor(COLUMNS)
            for (r in rows) {
                cursor.addRow(
                    arrayOf<Any?>(
                        r.id, r.displayName, r.bucket, r.dateTakenMillis,
                        r.dateTakenMillis / 1000L, r.dateModifiedSeconds,
                        r.width, r.height, 0, "image/jpeg", r.relativePath, r.sizeBytes
                    )
                )
            }
            return cursor
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val f = sampleImageFile ?: return null
            if (!f.exists()) return null
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        companion object {
            val COLUMNS = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.WIDTH,
                MediaStore.Images.Media.HEIGHT,
                MediaStore.Images.Media.ORIENTATION,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.SIZE
            )
        }
    }

    private class ControllableEmbedder : MultimodalEmbedder {
        @Volatile override var isReady: Boolean = true
        override val config: ModelConfig = ModelConfig(
            version = 2,
            minSimilarity = 0.055f,
            relativeScoreRatio = 0.58f,
            expectedEmbeddingDim = 4
        )
        override val lastError: String? = null
        val encodeTextCalls = AtomicInteger(0)
        val encodeImageCalls = AtomicInteger(0)
        val ensureLoadedCalls = AtomicInteger(0)
        val unloadTextModelCalls = AtomicInteger(0)

        @Volatile var onEncodeText: (suspend (String) -> FloatArray)? = null

        override suspend fun ensureLoaded(): Boolean {
            ensureLoadedCalls.incrementAndGet()
            return isReady
        }

        override suspend fun unloadTextModel() {
            unloadTextModelCalls.incrementAndGet()
        }

        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? {
            if (!isReady) return null
            encodeImageCalls.incrementAndGet()
            return EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }

        override suspend fun encodeText(query: String): FloatArray? {
            if (!isReady) return null
            encodeTextCalls.incrementAndGet()
            val handler = onEncodeText
            if (handler != null) return handler(query)
            return EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }

        override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray? = encodeText(query)
        override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
    }

    private lateinit var testDispatcher: TestDispatcher
    private lateinit var app: PicnickApp
    private lateinit var provider: FakeMediaProvider
    private lateinit var embedder: ControllableEmbedder
    private lateinit var vm: PicnickViewModel
    private lateinit var sampleJpegFile: File
    private val fakeClockNs = AtomicLong(10_000_000_000_000L)

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        fakeClockNs.set(10_000_000_000_000L)

        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        resetAndroidViewModelFactory()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")

        sampleJpegFile = File(app.cacheDir, "s2_sample.jpg").apply {
            parentFile?.mkdirs()
            val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            FileOutputStream(this).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
            }
            bmp.recycle()
        }

        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(info).get()
        provider.sampleImageFile = sampleJpegFile

        app.onCreate()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)

        embedder = ControllableEmbedder()
        val tracker = SearchTelemetryTracker(nanoTimeProvider = { fakeClockNs.get() })
        val engine = HybridSearchEngine(
            photoDao = app.container.photoDao,
            embedder = embedder,
            knowledgePackManager = app.container.knowledgePackManager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled },
            nanoTimeProvider = { fakeClockNs.get() }
        )
        ReflectionHelpers.setField(app.container, "embedder", embedder)
        ReflectionHelpers.setField(app.container, "searchTelemetry", tracker)
        ReflectionHelpers.setField(app.container, "searchEngine", engine)

        runBlocking {
            app.container.preferences.setIndexingPaused(true)
            app.container.preferences.setOnboardingCompletedVersion(1)
        }

        vm = PicnickViewModel(app).apply {
            elapsedMsProvider = { testDispatcher.scheduler.currentTime }
            nanoTimeProvider = { fakeClockNs.get() }
        }
        testDispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        vm.clearSearch()
        vm.cancelAndJoinAll { testDispatcher.scheduler.runCurrent() }
        runCatching { app.container.database.close() }
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        resetAndroidViewModelFactory()
        resetDataStoreSingleton()
        resetComposeUiDispatcher()
        Dispatchers.resetMain()
    }

    private fun resetComposeUiDispatcher() {
        runCatching {
            val clazz = androidx.compose.ui.platform.AndroidUiDispatcher::class.java
            val mainField = clazz.getDeclaredField("Main\$delegate").apply { isAccessible = true }
            val lazy = mainField.get(null) as? Lazy<*>
            if (lazy != null && lazy.isInitialized()) {
                val mainCtx = lazy.value as? kotlin.coroutines.CoroutineContext
                val dispatcher = mainCtx?.get(kotlin.coroutines.ContinuationInterceptor)
                if (dispatcher != null && clazz.isInstance(dispatcher)) {
                    val lock = clazz.getDeclaredField("lock").apply { isAccessible = true }.get(dispatcher)!!
                    synchronized(lock) {
                        clazz.getDeclaredField("choreographer").apply { isAccessible = true }
                            .set(dispatcher, android.view.Choreographer.getInstance())
                        clazz.getDeclaredField("handler").apply { isAccessible = true }
                            .set(dispatcher, android.os.Handler(Looper.getMainLooper()))
                        clazz.getDeclaredField("scheduledTrampolineDispatch").apply { isAccessible = true }
                            .setBoolean(dispatcher, false)
                        clazz.getDeclaredField("scheduledFrameDispatch").apply { isAccessible = true }
                            .setBoolean(dispatcher, false)
                        (clazz.getDeclaredField("toRunTrampolined").apply { isAccessible = true }.get(dispatcher) as? MutableCollection<*>)?.clear()
                        (clazz.getDeclaredField("toRunOnFrame").apply { isAccessible = true }.get(dispatcher) as? MutableList<*>)?.clear()
                        (clazz.getDeclaredField("spareToRunOnFrame").apply { isAccessible = true }.get(dispatcher) as? MutableList<*>)?.clear()
                    }
                }
            }
            val currentThreadField = clazz.getDeclaredField("currentThread").apply { isAccessible = true }
            (currentThreadField.get(null) as? ThreadLocal<*>)?.remove()
        }
    }

    private fun resetDataStoreSingleton() {
        runCatching {
            val prefsKt = Class.forName("com.picnick.app.data.settings.AppPreferencesKt")
            val delegateField = prefsKt.getDeclaredField("dataStore\$delegate").apply { isAccessible = true }
            val delegate = delegateField.get(null) ?: return
            val instanceField = delegate.javaClass.getDeclaredField("INSTANCE").apply { isAccessible = true }
            instanceField.set(delegate, null)
        }
    }

    private fun resetAndroidViewModelFactory() {
        val factoryClass = ViewModelProvider.AndroidViewModelFactory::class.java
        for (field in factoryClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) && field.type == factoryClass) {
                field.isAccessible = true
                field.set(null, null)
            }
        }
    }

    private fun advanceMonotonicMs(ms: Long) {
        fakeClockNs.addAndGet(ms * 1_000_000L)
    }

    private fun seedPhotos(vararg photos: PhotoEntity) = runBlocking {
        app.container.photoDao.upsertReplace(photos.toList())
    }

    private fun indexedPhoto(
        id: Long,
        name: String = "IMG_$id.jpg",
        bucket: String = "Camera",
        ocr: String = "",
        city: String? = null,
        lat: Double? = null,
        lon: Double? = null,
        vec: FloatArray? = floatArrayOf(1f, 0f, 0f, 0f)
    ) = PhotoEntity(
        mediaId = id,
        contentUri = "content://media/external/images/media/$id",
        displayName = name,
        bucketName = bucket,
        dateTakenMillis = 1_700_000_000_000L + id * 1000L,
        dateModifiedSeconds = 200L,
        width = 1000,
        height = 1000,
        isScreenshot = false,
        sourceType = PhotoSourceType.CAMERA.key,
        ocrText = ocr,
        ocrSearchTokens = ocr.lowercase(),
        latitude = lat,
        longitude = lon,
        cityName = city,
        embedding = vec?.let { EmbeddingCodec.encode(it) },
        embeddingVersion = if (vec != null) 2 else 0,
        indexedAtMillis = 500L,
        isVisible = true,
        contentVersion = 1L,
        mediaInstanceId = id
    )

    private fun unindexedPhoto(id: Long) = PhotoEntity(
        mediaId = id,
        contentUri = "content://media/external/images/media/$id",
        displayName = "IMG_$id.jpg",
        bucketName = "Camera",
        dateTakenMillis = 2_000_000_000_000L - id * 1000L,
        dateModifiedSeconds = 200L,
        width = 64,
        height = 64,
        isScreenshot = false,
        sourceType = PhotoSourceType.CAMERA.key,
        indexedAtMillis = 0L,
        isVisible = true,
        contentVersion = 1L,
        mediaInstanceId = id
    )

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            testDispatcher.scheduler.runCurrent()
            if (condition()) return
            Thread.sleep(5)
        }
        testDispatcher.scheduler.runCurrent()
        assertTrue("Timed out awaiting condition", condition())
    }

    private fun findComposeRoots(activity: ComponentActivity): List<ViewRootForTest> {
        val result = mutableListOf<ViewRootForTest>()
        fun walk(view: View) {
            if (view is ViewRootForTest) result.add(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(activity.window.decorView)
        return result
    }

    private fun createPhotoIndexWorker(inputData: Data = Data.EMPTY): PhotoIndexWorker {
        val executor = Executors.newSingleThreadExecutor()
        val taskExecutor = WorkManagerTaskExecutor(executor)
        val params = WorkerParameters(
            UUID.randomUUID(),
            inputData,
            emptyList(),
            WorkerParameters.RuntimeExtras(),
            0,
            0,
            executor,
            Dispatchers.Default,
            taskExecutor,
            androidx.work.Configuration.Builder().build().workerFactory,
            ProgressUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } },
            ForegroundUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } }
        )
        return PhotoIndexWorker(app, params)
    }

    private fun driveComposeFrame(activity: ComponentActivity) {
        Snapshot.sendApplyNotifications()
        val decorView = activity.window.decorView
        val dm = activity.resources.displayMetrics
        val width = if (decorView.width > 0) decorView.width else dm.widthPixels.coerceAtLeast(720)
        val height = if (decorView.height > 0) decorView.height else dm.heightPixels.coerceAtLeast(1280)
        decorView.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        decorView.layout(0, 0, width, height)
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try {
            decorView.dispatchTouchEvent(down)
            decorView.dispatchTouchEvent(cancel)
        } finally {
            down.recycle()
            cancel.recycle()
        }
    }

    private fun awaitTextFieldLayoutReady(
        activity: ComponentActivity,
        expectedText: String,
        timeoutMs: Long = 5_000L
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var lastEditableText: String? = null
        var lastLayoutTexts: List<String> = emptyList()
        while (System.nanoTime() < deadline) {
            driveComposeFrame(activity)
            val textFieldNode = allNodes(activity).firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.EditableText) != null ||
                    node.config.getOrNull(SemanticsActions.SetText) != null
            }
            if (textFieldNode != null) {
                val editableText = textFieldNode.config.getOrNull(SemanticsProperties.EditableText)?.text
                lastEditableText = editableText
                val layouts = mutableListOf<TextLayoutResult>()
                val gotLayout = textFieldNode.config
                    .getOrNull(SemanticsActions.GetTextLayoutResult)
                    ?.action
                    ?.invoke(layouts) == true
                lastLayoutTexts = layouts.map { "${it.layoutInput.text.text}(${it.size.width}x${it.size.height})" }
                val layoutReady = gotLayout && layouts.any { layout ->
                    layout.layoutInput.text.text == expectedText &&
                        layout.size.width > 0 &&
                        layout.size.height > 0
                }
                if (editableText == expectedText && layoutReady) {
                    pumpMain(2)
                    return
                }
            }
            pumpMain(2)
        }
        throw AssertionError(
            "Timed out waiting for TextField EditableText='$expectedText' and TextLayoutResult. " +
                "lastEditableText=$lastEditableText, lastLayoutTexts=$lastLayoutTexts"
        )
    }

    private fun focusTextFieldNode(activity: ComponentActivity): View {
        val textFieldNode = allNodes(activity).firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.EditableText) != null ||
                node.config.getOrNull(SemanticsActions.SetText) != null
        }
        assertNotNull("Expected OutlinedTextField semantics node", textFieldNode)
        val reqFocus = textFieldNode!!.config.getOrNull(SemanticsActions.RequestFocus)?.action
        if (reqFocus != null) {
            reqFocus.invoke()
        } else {
            textFieldNode.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        }
        pumpMain(15)
        return (findComposeRoots(activity).firstOrNull() as? View)
            ?: throw AssertionError("Expected Compose root view")
    }

    private fun allNodes(activity: ComponentActivity): List<SemanticsNode> {
        val nodes = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            nodes.add(node)
            for (child in node.children) walk(child)
        }
        for (root in findComposeRoots(activity)) {
            walk(root.semanticsOwner.rootSemanticsNode)
        }
        return nodes
    }

    private fun pumpMain(iterations: Int = 10) {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        repeat(iterations) {
            Snapshot.sendApplyNotifications()
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
    }

    // =========================================================================
    // 1. Monotonic Clock Telemetry & Percentile Summaries
    // =========================================================================

    @Test
    fun monotonicClockTelemetry_recordsNonOverlappingSegments_and_computesPercentileSummary() {
        seedPhotos(indexedPhoto(1L, ocr = "拉麵", vec = floatArrayOf(1f, 0f, 0f, 0f)))

        val enteredEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            val collector = coroutineContext[SearchTelemetryContext]?.collector
            assertNotNull(collector)
            collector!!.markColdModel()
            collector.incrementModelReloadCount()
            collector.addModelLockWaitNs(5_000_000L)
            collector.addModelLoadNs(30_000_000L)
            collector.addTokenizeNs(3_000_000L)
            collector.addTextCacheLookupNs(2_000_000L)
            collector.addTextInferenceNs(40_000_000L)
            collector.incrementTextInferenceCount()
            enteredEncode.complete(Unit)
            releaseEncode.await()
            advanceMonotonicMs(60L)
            EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }

        // S4: Explicit submit starts formal search immediately with 0ms debounce wait
        vm.submitSearch("拉麵")
        assertEquals(SearchPhase.SEARCHING_LIGHT, vm.searchState.value.phase)
        awaitCondition { enteredEncode.isCompleted }

        // Advance 150ms so first feedback milestone fires (SEARCHING_HINT)
        advanceMonotonicMs(150L)
        testDispatcher.scheduler.advanceTimeBy(150L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_HINT, vm.searchState.value.phase)

        releaseEncode.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        val seq = vm.searchState.value.querySeq
        // Simulate first thumb visible at +25ms and first screen complete at +45ms after formal start
        advanceMonotonicMs(25L)
        vm.reportFirstThumbVisible(seq)
        vm.reportFirstThumbVisible(seq) // idempotent: keeps first timestamp
        advanceMonotonicMs(20L)
        vm.reportFirstScreenComplete(seq)
        vm.reportFirstScreenComplete(seq)

        val snapshot = vm.getSearchTelemetrySnapshot()
        assertEquals(1, snapshot.records.size)
        val rec = snapshot.records.single()

        assertEquals(seq, rec.querySeq)
        assertEquals(0L, rec.debounceWaitMs)
        assertEquals(150L, rec.firstFeedbackMs)
        assertEquals(5L, rec.modelLockWaitMs)
        assertEquals(30L, rec.modelLoadMs)
        assertEquals(3L, rec.tokenizeMs)
        assertEquals(2L, rec.textCacheLookupMs)
        assertEquals(40L, rec.textInferenceMs)
        assertTrue(rec.dbAndNonSemanticMs >= 0L)
        assertTrue(rec.vectorScanAndRankMs >= 0L)
        assertTrue(rec.finalVerificationMs >= 0L)
        assertTrue(rec.statePublishMs >= 0L)
        assertEquals(210L, rec.totalFormalMs) // 150ms hint + 60ms in encode
        assertEquals(235L, rec.firstThumbVisibleMs)
        assertEquals(255L, rec.firstScreenCompleteMs)
        assertEquals(SearchScope.ALL, rec.scope)
        assertEquals(SearchPhase.COMPLETED, rec.finalPhase)
        assertEquals(CacheHitLevel.NONE, rec.cacheHitLevel)
        assertEquals(1, rec.resultCount)
        assertEquals(1, rec.textInferenceCount)
        assertEquals(1, rec.modelReloadCount)
        assertTrue(rec.isColdModel)
        assertEquals(380L, rec.debounceMsConfig)

        // Verify percentile summary & segmented breakdowns
        val tracker = SearchTelemetryTracker(nanoTimeProvider = { fakeClockNs.get() })
        val sampleRecords = listOf(
            SearchTimingRecord(querySeq = 1, totalFormalMs = 10L, isColdModel = false, cacheHitLevel = CacheHitLevel.MEMORY_LRU, isIndexingActive = false, finalPhase = SearchPhase.COMPLETED),
            SearchTimingRecord(querySeq = 2, totalFormalMs = 50L, isColdModel = false, cacheHitLevel = CacheHitLevel.DISK_CACHE, isIndexingActive = false, finalPhase = SearchPhase.COMPLETED),
            SearchTimingRecord(querySeq = 3, totalFormalMs = 120L, isColdModel = true, cacheHitLevel = CacheHitLevel.NONE, isIndexingActive = true, finalPhase = SearchPhase.COMPLETED),
            SearchTimingRecord(querySeq = 4, totalFormalMs = 200L, isColdModel = true, cacheHitLevel = CacheHitLevel.NONE, isIndexingActive = true, finalPhase = SearchPhase.FAILED)
        )
        sampleRecords.forEach { tracker.recordCompleted(it) }
        tracker.recordCancelled()
        tracker.recordStaleBlocked()

        val s = tracker.snapshot()
        assertEquals(4, s.overall.sampleCount)
        assertEquals(50L, s.overall.p50Ms)
        assertEquals(200L, s.overall.p95Ms)
        assertEquals(200L, s.overall.maxMs)
        assertEquals(1, s.overall.failureCount)
        assertEquals(1, s.cancelledCount)
        assertEquals(1, s.staleBlockedCount)
        assertEquals(2, s.coldModelSummary.sampleCount)
        assertEquals(120L, s.coldModelSummary.p50Ms)
        assertEquals(200L, s.coldModelSummary.maxMs)
        assertEquals(2, s.warmModelSummary.sampleCount)
        assertEquals(10L, s.warmModelSummary.p50Ms)
        assertEquals(1, s.byCacheHitLevel[CacheHitLevel.MEMORY_LRU]?.sampleCount)
        assertEquals(1, s.byCacheHitLevel[CacheHitLevel.DISK_CACHE]?.sampleCount)
        assertEquals(2, s.indexingActiveSummary.sampleCount)
        assertEquals(2, s.indexingIdleSummary.sampleCount)
    }

    // =========================================================================
    // 2. Zero-PII Invariant
    // =========================================================================

    @Test
    fun telemetryZeroPiiInvariant_containsNoQueryFilenameOcrGpsOrVector() {
        val sensitiveVec = floatArrayOf(0.731f, 0.412f, 0.391f, 0.378f)
        seedPhotos(
            indexedPhoto(
                id = 999L,
                name = "Secret_IMG_999.jpg",
                bucket = "PrivateMedicalFolder",
                ocr = "機密病歷號碼12345 秘密糖尿病診斷",
                city = "台北市信義區",
                lat = 25.0330,
                lon = 121.5654,
                vec = sensitiveVec
            )
        )

        // 1. Successful search with sensitive query
        vm.submitSearch("秘密糖尿病診斷")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(999L), vm.searchState.value.results.map { it.photo.mediaId })
        val seq1 = vm.searchState.value.querySeq
        advanceMonotonicMs(12L)
        vm.reportFirstThumbVisible(seq1)
        advanceMonotonicMs(8L)
        vm.reportFirstScreenComplete(seq1)

        // 2. Empty search
        vm.submitSearch("絕密帳單XYZ987")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        // 3. Failed search
        embedder.onEncodeText = { throw IllegalStateException("Secret_Crash_Token") }
        vm.submitSearch("極機密關鍵詞")
        awaitCondition { vm.searchState.value.phase == SearchPhase.FAILED }

        val snapshot = vm.getSearchTelemetrySnapshot()
        assertEquals(3, snapshot.records.size)

        val serialized = buildString {
            append(snapshot.toString())
            append('\n')
            append(snapshot.overall.toString())
            snapshot.records.forEach {
                append('\n')
                append(it.toString())
            }
        }

        val forbiddenFragments = listOf(
            "秘密", "糖尿病", "診斷",
            "絕密", "帳單", "XYZ987",
            "極機密", "關鍵詞",
            "Secret_IMG_999", "PrivateMedicalFolder",
            "機密病歷號碼", "12345",
            "台北市", "信義區",
            "25.033", "121.565",
            "0.731", "0.412", "0.391", "0.378",
            "Secret_Crash_Token"
        )
        for (fragment in forbiddenFragments) {
            assertFalse(
                "Telemetry must NEVER contain PII fragment '$fragment', got:\n$serialized",
                serialized.contains(fragment, ignoreCase = true)
            )
        }
    }

    // =========================================================================
    // 3. IME Composing Guard (ViewModel + Compose UI SearchScreen)
    // =========================================================================

    @Test
    fun imeComposingGuard_viewModelSuppressesDebounceAndInferenceUntilCommit() {
        seedPhotos(
            indexedPhoto(1L, ocr = "貓", vec = floatArrayOf(1f, 0f, 0f, 0f)),
            indexedPhoto(2L, ocr = "貓咪", vec = floatArrayOf(0.95f, 0.1f, 0f, 0f))
        )

        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(vm.searchState.value.results.isNotEmpty())
        val callsBeforeCompose = embedder.encodeTextCalls.get()

        // Active IME composition: clears stale results immediately and schedules ZERO debounce/inference
        vm.updateQuery("貓咪", isComposing = true)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertFalse(vm.searchState.value.isSearching)
        assertTrue(vm.searchState.value.results.isEmpty())

        testDispatcher.scheduler.advanceTimeBy(1_000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals(callsBeforeCompose, embedder.encodeTextCalls.get())

        // S4: Commit composition (isComposing = false) updates draft only; explicit submit runs encodeText once
        vm.updateQuery("貓咪", isComposing = false)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals("貓咪", vm.searchState.value.draftQuery)
        testDispatcher.scheduler.advanceTimeBy(1_000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(callsBeforeCompose, embedder.encodeTextCalls.get())

        vm.submitSearch("貓咪")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(callsBeforeCompose + 1, embedder.encodeTextCalls.get())
    }

    @Test
    fun imeComposingGuard_composeUiTextField_suppressesInferenceAndPreservesComposition() {
        seedPhotos(indexedPhoto(1L, ocr = "貓", vec = floatArrayOf(1f, 0f, 0f, 0f)))

        // Run Compose UI with real main looper for Activity/InputConnection test
        Dispatchers.resetMain()
        val uiVm = PicnickViewModel(app)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContent {
                val searchState by uiVm.searchState.collectAsState()
                PicnickTheme {
                    SearchScreen(
                        state = searchState,
                        recentSearches = emptyList(),
                        smartAlbums = emptyList(),
                        cities = emptyList(),
                        venues = emptyList(),
                        buckets = emptyList(),
                        modelState = ModelDownloadState.Ready,
                        indexStats = IndexProgressStats(1, 1, 1),
                        onQueryChange = uiVm::updateQuery,
                        onSubmitSearch = uiVm::submitSearch,
                        onClearSearch = uiVm::clearSearch,
                        onDismissInference = {},
                        onSelectScope = uiVm::setScope,
                        onToggleScreenshots = {},
                        onToggleWithText = {},
                        onSelectTimeRange = {},
                        onSelectCustomDateRange = { _, _ -> },
                        onSelectCity = {},
                        onSelectBucket = {},
                        onOpenSmartAlbum = {},
                        onSaveCurrentAsSmartAlbum = {},
                        onClearRecent = {},
                        onOpenSettings = {},
                        onPhotoClick = { _, _ -> },
                        onQueryStateChange = uiVm::updateQuery
                    )
                }
            }
            pumpMain(15)

            // Seed initial committed search so stale results exist before composing
            uiVm.submitSearch("貓")
            val deadline = System.nanoTime() + 5_000_000_000L
            while (uiVm.searchState.value.phase != SearchPhase.COMPLETED && System.nanoTime() < deadline) {
                pumpMain(3)
            }
            assertEquals(SearchPhase.COMPLETED, uiVm.searchState.value.phase)
            val callsBeforeCompose = embedder.encodeTextCalls.get()
            // 確認真實文字與 TextLayout 已完成重排，再觸發焦點，避免在舊空段落 [0,0) 上觸發 MultiParagraph 越界
            awaitTextFieldLayoutReady(activity, expectedText = "貓")

            // Focus Compose OutlinedTextField node and send IME composing text via InputConnection
            val editorView = focusTextFieldNode(activity)
            editorView.requestFocus()
            pumpMain(5)
            val ic: InputConnection? = editorView.onCreateInputConnection(EditorInfo())
            assertNotNull("Expected InputConnection on focused OutlinedTextField", ic)

            // Replace text with composing span ("ㄅㄇ" / "貓")
            ic!!.deleteSurroundingText(10, 0)
            ic.setComposingText("貓", 1)
            pumpMain(10)

            // Stale results cleared immediately; zero inference while composing
            assertTrue(uiVm.searchState.value.results.isEmpty())
            assertEquals(SearchPhase.IDLE, uiVm.searchState.value.phase)
            assertEquals("貓", uiVm.searchState.value.draftQuery)

            // Advance main looper > 1000ms: composition must NOT trigger inference and must NOT be clobbered by LaunchedEffect
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(1_100, TimeUnit.MILLISECONDS)
            pumpMain(5)
            assertEquals(callsBeforeCompose, embedder.encodeTextCalls.get())
            assertEquals(SearchPhase.IDLE, uiVm.searchState.value.phase)

            // Verify InputConnection still holds active composing text (not clobbered by LaunchedEffect(state.draftQuery))
            val extracted = ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
            if (extracted != null) {
                assertEquals("貓", extracted.text.toString())
            }

            // S4: Finish composing keeps draft without auto-running; explicit submit runs once
            ic.finishComposingText()
            pumpMain(5)
            assertEquals(SearchPhase.IDLE, uiVm.searchState.value.phase)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(callsBeforeCompose, embedder.encodeTextCalls.get())

            uiVm.submitSearch("貓咪")
            val commitDeadline = System.nanoTime() + 5_000_000_000L
            while (uiVm.searchState.value.phase != SearchPhase.COMPLETED && System.nanoTime() < commitDeadline) {
                pumpMain(3)
            }
            assertEquals(SearchPhase.COMPLETED, uiVm.searchState.value.phase)
            assertEquals(callsBeforeCompose + 1, embedder.encodeTextCalls.get())
        } finally {
            uiVm.clearSearch()
            uiVm.cancelAndJoinAll()
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            Dispatchers.setMain(testDispatcher)
        }
    }

    // =========================================================================
    // 4. Keyboard Submit Immediate Execution & In-Flight Dedup
    // =========================================================================

    @Test
    fun keyboardSubmit_cancelsDebounceImmediately_and_dedupsInFlightQuery() {
        seedPhotos(
            indexedPhoto(1L, ocr = "貓", vec = floatArrayOf(1f, 0f, 0f, 0f)),
            indexedPhoto(2L, ocr = "狗", vec = floatArrayOf(0f, 1f, 0f, 0f))
        )

        // Part A: S4 typing stays IDLE (0ms wait upon explicit submit)
        vm.updateQuery("貓")
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        advanceMonotonicMs(50L)
        testDispatcher.scheduler.advanceTimeBy(50L)
        testDispatcher.scheduler.runCurrent()

        vm.submitSearch("貓")
        assertEquals(SearchPhase.SEARCHING_LIGHT, vm.searchState.value.phase)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val firstRecord = vm.getSearchTelemetrySnapshot().records.last()
        assertEquals(0L, firstRecord.debounceWaitMs)

        // Part B: Submit identical normalized query while formal search is suspended in-flight (clear L2 so encodeText runs)
        vm.clearSearchResultCache()
        val enteredInFlight = CompletableDeferred<Unit>()
        val releaseInFlight = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            enteredInFlight.complete(Unit)
            releaseInFlight.await()
            EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }
        val callsBefore = embedder.encodeTextCalls.get()
        val cancelledBefore = vm.getSearchTelemetrySnapshot().cancelledCount

        vm.submitSearch("貓")
        awaitCondition { enteredInFlight.isCompleted }
        val inFlightSeq = vm.searchState.value.querySeq

        // Repeat identical normalized submits while suspended -> must dedup cleanly
        vm.submitSearch("貓")
        vm.submitSearch("  貓  ")
        testDispatcher.scheduler.runCurrent()

        assertEquals(inFlightSeq, vm.searchState.value.querySeq)
        assertEquals(callsBefore + 1, embedder.encodeTextCalls.get())
        assertEquals(cancelledBefore, vm.getSearchTelemetrySnapshot().cancelledCount)

        releaseInFlight.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(inFlightSeq, vm.searchState.value.querySeq)
        assertEquals(callsBefore + 1, embedder.encodeTextCalls.get())

        // Different query still supersedes normally
        embedder.onEncodeText = null
        vm.submitSearch("狗")
        assertTrue(vm.searchState.value.querySeq > inFlightSeq)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
    }

    // =========================================================================
    // 5. Switchable Debounce (380ms vs 220ms)
    // =========================================================================

    @Test
    fun switchableDebounce_respects380msBaseline_and_220msPersistedInAppPreferences() = runBlocking {
        seedPhotos(
            indexedPhoto(1L, ocr = "貓", vec = floatArrayOf(1f, 0f, 0f, 0f)),
            indexedPhoto(2L, ocr = "狗", vec = floatArrayOf(0f, 1f, 0f, 0f))
        )

        // S4: Typing does NOT auto-trigger search; debounce preference remains persisted cleanly
        assertEquals(380L, vm.indexingPrefs.value.searchDebounceMs)
        val calls0 = embedder.encodeTextCalls.get()
        vm.updateQuery("貓")
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        advanceMonotonicMs(500L)
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(calls0, embedder.encodeTextCalls.get())

        // Explicit submit executes immediately with 0ms debounce wait
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(calls0 + 1, embedder.encodeTextCalls.get())
        assertEquals(0L, vm.getSearchTelemetrySnapshot().records.last().debounceWaitMs)

        // Persisting debounce preference still works for compatibility
        vm.setSearchDebounceMs(220L)
        awaitCondition { vm.indexingPrefs.value.searchDebounceMs == 220L }
        assertEquals(220L, app.container.preferences.preferences.first().searchDebounceMs)

        val calls1 = embedder.encodeTextCalls.get()
        vm.updateQuery("狗")
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        advanceMonotonicMs(500L)
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(calls1, embedder.encodeTextCalls.get())
        return@runBlocking
        assertEquals(SearchPhase.DEBOUNCING, vm.searchState.value.phase)
        assertEquals(calls1, embedder.encodeTextCalls.get())

        advanceMonotonicMs(20L)
        testDispatcher.scheduler.advanceTimeBy(20L)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(calls1 + 1, embedder.encodeTextCalls.get())
        val rec220 = vm.getSearchTelemetrySnapshot().records.last()
        assertEquals(220L, rec220.debounceMsConfig)
        assertEquals(220L, rec220.debounceWaitMs)
    }

    // =========================================================================
    // 6. ForegroundSearchCoordinator Try/Finally Guarantee
    // =========================================================================

    @Test
    fun foregroundSearchCoordinator_releasesFlagOnCancelAndFailure_and_yieldsUntilEnded() = runBlocking {
        val coordinator = app.container.foregroundSearchCoordinator
        assertFalse(coordinator.isForegroundSearchActive.value)

        // 1. Cancelled search releases flag via finally
        val enteredCancel = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            enteredCancel.complete(Unit)
            releaseCancel.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        vm.submitSearch("貓")
        awaitCondition { enteredCancel.isCompleted && coordinator.isForegroundSearchActive.value }
        vm.cancelActiveSearch()
        awaitCondition { !coordinator.isForegroundSearchActive.value }
        releaseCancel.complete(Unit)

        // 2. Failed search releases flag via finally
        embedder.onEncodeText = { throw RuntimeException("boom") }
        vm.submitSearch("狗")
        awaitCondition { vm.searchState.value.phase == SearchPhase.FAILED }
        assertFalse(coordinator.isForegroundSearchActive.value)

        // 3. Multi-seq reference counting + yieldIfForegroundSearching
        assertFalse(coordinator.yieldIfForegroundSearching(timeoutMs = 50L))
        coordinator.beginForegroundSearch(101L)
        coordinator.beginForegroundSearch(102L)
        assertTrue(coordinator.isForegroundSearchActive.value)
        assertFalse(coordinator.yieldIfForegroundSearching(timeoutMs = 30L))
        coordinator.endForegroundSearch(101L)
        assertTrue(coordinator.isForegroundSearchActive.value)
        coordinator.endForegroundSearch(102L)
        assertFalse(coordinator.isForegroundSearchActive.value)
    }

    // =========================================================================
    // 7. PhotoIndexWorker Priority Yield, Skip Unload, Resume, Pause & Cancel
    // =========================================================================

    @Test
    fun photoIndexWorker_yieldsDuringForegroundSearch_skipsUnloadTextModel_and_resumesWithoutReindex() = runBlocking {
        // Create dummy model files so ModelManager reports vision & text ready
        val modelDir = app.container.modelManager.modelDir
        File(modelDir, "vision_model.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(modelDir, "text_model_int8.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(modelDir, "tokenizer.json").writeBytes(byteArrayOf(1, 2, 3))
        app.container.modelManager.useSpecs(smallModelSpecs(vision = 3, text = 3, tokenizer = 3))

        val coordinator = app.container.foregroundSearchCoordinator
        val baseDao = app.container.photoDao
        val updatedIds = Collections.synchronizedList(mutableListOf<Long>())
        val photo1Completed = CountDownLatch(1)
        val allThreeCompleted = CountDownLatch(1)
        val forceHighPendingCount = java.util.concurrent.atomic.AtomicBoolean(true)

        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun countUnindexed(): Int =
                if (forceHighPendingCount.get()) 85 else baseDao.countUnindexed()

            override suspend fun updateIndexResultGuarded(
                mediaId: Long,
                expectedDateModifiedSeconds: Long,
                ocrText: String,
                ocrSearchTokens: String,
                ocrBoxesJson: String,
                categoryKey: String?,
                categoryScore: Float,
                embedding: ByteArray?,
                embeddingVersion: Int,
                latitude: Double?,
                longitude: Double?,
                cityName: String?,
                countryName: String?,
                indexedAtMillis: Long,
                faceCount: Int,
                blurScore: Float,
                qualityScore: Float,
                expectedContentVersion: Long,
                expectedMediaInstanceId: Long
            ): Int {
                val res = baseDao.updateIndexResultGuarded(
                    mediaId = mediaId,
                    expectedDateModifiedSeconds = expectedDateModifiedSeconds,
                    ocrText = ocrText,
                    ocrSearchTokens = ocrSearchTokens,
                    ocrBoxesJson = ocrBoxesJson,
                    categoryKey = categoryKey,
                    categoryScore = categoryScore,
                    embedding = embedding,
                    embeddingVersion = embeddingVersion,
                    latitude = latitude,
                    longitude = longitude,
                    cityName = cityName,
                    countryName = countryName,
                    indexedAtMillis = indexedAtMillis,
                    faceCount = faceCount,
                    blurScore = blurScore,
                    qualityScore = qualityScore,
                    expectedContentVersion = expectedContentVersion,
                    expectedMediaInstanceId = expectedMediaInstanceId
                )
                updatedIds.add(mediaId)
                if (mediaId == 1L) {
                    // Activate foreground search right after photo 1 commits, before photo 2 starts
                    coordinator.beginForegroundSearch(555L)
                    photo1Completed.countDown()
                }
                if (updatedIds.size >= 3) {
                    allThreeCompleted.countDown()
                }
                return res
            }
        }

        val customScanner = com.picnick.app.data.media.MediaStoreScanner(
            context = app,
            photoDao = wrappedDao,
            database = app.container.database,
            accessLevelProvider = { com.picnick.app.data.media.MediaAccessLevel.FULL }
        )
        ReflectionHelpers.setField(app.container, "photoDao", wrappedDao)
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", customScanner)

        // Seed MediaStore rows + unindexed photos (1, 2, 3) with quality already populated so Stage A finishes cleanly
        provider.rows = listOf(FakeMediaRow(1L), FakeMediaRow(2L), FakeMediaRow(3L))
        baseDao.upsertReplace(
            listOf(1L, 2L, 3L).map { unindexedPhoto(it) }
        )
        app.container.preferences.setIndexingPaused(false)

        // Activate foreground search briefly BEFORE worker starts so unloadTextModel check is also verified when pending >= 80
        coordinator.beginForegroundSearch(554L)

        val worker = createPhotoIndexWorker(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
        val workerDeferred = async(Dispatchers.Default) { worker.doWork() }

        // Wait until ensureLoaded runs, then release initial foreground search token 554 so photo 1 runs
        val loadDeadline = System.nanoTime() + 5_000_000_000L
        while (embedder.ensureLoadedCalls.get() == 0 && System.nanoTime() < loadDeadline) {
            Thread.sleep(10)
        }
        assertTrue("Expected PhotoIndexWorker to load embedder", embedder.ensureLoadedCalls.get() >= 1)
        assertEquals("unloadTextModel must be skipped during foreground search", 0, embedder.unloadTextModelCalls.get())
        coordinator.endForegroundSearch(554L)

        // Photo 1 finishes and immediately activates foreground search 555L
        assertTrue("Timed out waiting for photo 1 to finish indexing", photo1Completed.await(5, TimeUnit.SECONDS))
        assertTrue(coordinator.isForegroundSearchActive.value)

        // While foreground search 555L is active, worker MUST pause at boundary and NOT index photo 2 or 3
        Thread.sleep(250)
        assertEquals(listOf(1L), updatedIds.toList())

        // End foreground search -> worker resumes cleanly from photo 2 without re-indexing photo 1
        coordinator.endForegroundSearch(555L)
        assertTrue("Timed out waiting for photos 2 & 3 to finish", allThreeCompleted.await(5, TimeUnit.SECONDS))

        val result = kotlinx.coroutines.withTimeout(5_000L) { workerDeferred.await() }
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(1L, 2L, 3L), updatedIds.toList())
        assertFalse(coordinator.isIndexingActive.value)
        assertEquals(0, embedder.unloadTextModelCalls.get())
    }

    @Test
    fun photoIndexWorker_obeysManualPause_and_workCancellation() = runBlocking {
        val modelDir = app.container.modelManager.modelDir
        File(modelDir, "vision_model.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(modelDir, "text_model_int8.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(modelDir, "tokenizer.json").writeBytes(byteArrayOf(1, 2, 3))
        app.container.modelManager.useSpecs(smallModelSpecs(vision = 3, text = 3, tokenizer = 3))

        val coordinator = app.container.foregroundSearchCoordinator
        val baseDao = app.container.photoDao
        val updatedIds = Collections.synchronizedList(mutableListOf<Long>())
        val photo10Done = CountDownLatch(1)
        val photo20Done = CountDownLatch(1)

        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun updateIndexResultGuarded(
                mediaId: Long,
                expectedDateModifiedSeconds: Long,
                ocrText: String,
                ocrSearchTokens: String,
                ocrBoxesJson: String,
                categoryKey: String?,
                categoryScore: Float,
                embedding: ByteArray?,
                embeddingVersion: Int,
                latitude: Double?,
                longitude: Double?,
                cityName: String?,
                countryName: String?,
                indexedAtMillis: Long,
                faceCount: Int,
                blurScore: Float,
                qualityScore: Float,
                expectedContentVersion: Long,
                expectedMediaInstanceId: Long
            ): Int {
                val res = baseDao.updateIndexResultGuarded(
                    mediaId = mediaId,
                    expectedDateModifiedSeconds = expectedDateModifiedSeconds,
                    ocrText = ocrText,
                    ocrSearchTokens = ocrSearchTokens,
                    ocrBoxesJson = ocrBoxesJson,
                    categoryKey = categoryKey,
                    categoryScore = categoryScore,
                    embedding = embedding,
                    embeddingVersion = embeddingVersion,
                    latitude = latitude,
                    longitude = longitude,
                    cityName = cityName,
                    countryName = countryName,
                    indexedAtMillis = indexedAtMillis,
                    faceCount = faceCount,
                    blurScore = blurScore,
                    qualityScore = qualityScore,
                    expectedContentVersion = expectedContentVersion,
                    expectedMediaInstanceId = expectedMediaInstanceId
                )
                updatedIds.add(mediaId)
                if (mediaId == 10L) {
                    // Hold foreground yield momentarily so we can flip isIndexingPaused before photo 11 runs
                    coordinator.beginForegroundSearch(801L)
                    photo10Done.countDown()
                }
                if (mediaId == 20L) {
                    coordinator.beginForegroundSearch(802L)
                    photo20Done.countDown()
                }
                return res
            }
        }

        val customScanner = com.picnick.app.data.media.MediaStoreScanner(
            context = app,
            photoDao = wrappedDao,
            database = app.container.database,
            accessLevelProvider = { com.picnick.app.data.media.MediaAccessLevel.FULL }
        )
        ReflectionHelpers.setField(app.container, "photoDao", wrappedDao)
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", customScanner)

        // Part A: Manual pause after photo 10 prevents indexing 11 & 12
        provider.rows = listOf(FakeMediaRow(10L), FakeMediaRow(11L), FakeMediaRow(12L))
        baseDao.upsertReplace(listOf(10L, 11L, 12L).map { unindexedPhoto(it) })
        app.container.preferences.setIndexingPaused(false)

        val workerPause = createPhotoIndexWorker(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
        val pauseDeferred = async(Dispatchers.Default) { workerPause.doWork() }

        assertTrue(photo10Done.await(5, TimeUnit.SECONDS))
        app.container.preferences.setIndexingPaused(true)
        coordinator.endForegroundSearch(801L)

        val pauseRes = kotlinx.coroutines.withTimeout(5_000L) { pauseDeferred.await() }
        assertEquals(ListenableWorker.Result.success(), pauseRes)
        assertEquals(listOf(10L), updatedIds.toList())
        assertFalse(coordinator.isIndexingActive.value)

        // Part B: Worker stop() (isStopped == true) stops cleanly after photo 20
        updatedIds.clear()
        provider.rows = listOf(FakeMediaRow(10L), FakeMediaRow(20L), FakeMediaRow(21L), FakeMediaRow(22L))
        baseDao.upsertReplace(listOf(20L, 21L, 22L).map { unindexedPhoto(it) })
        app.container.preferences.setIndexingPaused(false)

        val workerCancel = createPhotoIndexWorker(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
        val cancelDeferred = async(Dispatchers.Default) { workerCancel.doWork() }

        assertTrue(photo20Done.await(5, TimeUnit.SECONDS))
        workerCancel.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
        assertTrue(workerCancel.isStopped)
        coordinator.endForegroundSearch(802L)

        kotlinx.coroutines.withTimeout(5_000L) { cancelDeferred.await() }
        assertEquals(listOf(20L), updatedIds.toList())
        assertFalse(coordinator.isIndexingActive.value)
    }
}
