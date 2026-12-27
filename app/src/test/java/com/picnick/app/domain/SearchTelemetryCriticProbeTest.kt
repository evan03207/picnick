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
import android.provider.MediaStore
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
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import androidx.work.workDataOf
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.indexing.PhotoIndexWorker
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.SearchPhase
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class SearchTelemetryCriticProbeTest {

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
    private val fakeClockNs = AtomicLong(20_000_000_000_000L)

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        fakeClockNs.set(20_000_000_000_000L)

        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        resetAndroidViewModelFactory()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")

        sampleJpegFile = File(app.cacheDir, "s2_probe_sample.jpg").apply {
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
        ReflectionHelpers.callInstanceMethod<Unit>(vm, "onCleared")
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
        ocr: String = "",
        city: String? = null,
        vec: FloatArray? = floatArrayOf(1f, 0f, 0f, 0f),
        embeddingVersion: Int = if (vec != null) 2 else 0,
        faceCount: Int = 0,
        blurScore: Float = 0.5f,
        qualityScore: Float = 0.5f
    ) = PhotoEntity(
        mediaId = id,
        contentUri = "content://media/external/images/media/$id",
        displayName = "IMG_$id.jpg",
        bucketName = "Camera",
        dateTakenMillis = 1_700_000_000_000L + id * 1000L,
        dateModifiedSeconds = 200L,
        width = 64,
        height = 64,
        isScreenshot = false,
        sourceType = PhotoSourceType.CAMERA.key,
        ocrText = ocr,
        ocrSearchTokens = ocr.lowercase(),
        cityName = city,
        embedding = vec?.let { EmbeddingCodec.encode(it) },
        embeddingVersion = embeddingVersion,
        indexedAtMillis = 500L,
        faceCount = faceCount,
        blurScore = blurScore,
        qualityScore = qualityScore,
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

    // -------------------------------------------------------------------------
    // Probe 1: firstThumbVisibleMs / firstScreenCompleteMs stale-seq rejection
    // -------------------------------------------------------------------------
    @Test
    fun probe_firstThumbAndScreenReport_rejectsStaleQuerySeq() {
        seedPhotos(
            indexedPhoto(1L, ocr = "貓"),
            indexedPhoto(2L, ocr = "狗")
        )

        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val seq1 = vm.searchState.value.querySeq

        // Start seq2 (or clearSearch) before seq1's thumb/screen report arrives
        vm.submitSearch("狗")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val seq2 = vm.searchState.value.querySeq
        assertTrue(seq2 > seq1)

        // Late reports for stale seq1 must be rejected
        advanceMonotonicMs(50L)
        vm.reportFirstThumbVisible(seq1)
        vm.reportFirstScreenComplete(seq1)

        val rec1 = vm.getSearchTelemetrySnapshot().records.first { it.querySeq == seq1 }
        assertNull("Stale querySeq=$seq1 must NOT mutate firstThumbVisibleMs", rec1.firstThumbVisibleMs)
        assertNull("Stale querySeq=$seq1 must NOT mutate firstScreenCompleteMs", rec1.firstScreenCompleteMs)
    }

    // -------------------------------------------------------------------------
    // Probe 2: Cold double submitSearch & submitSearch after setEnableVisualConceptLexicon
    // -------------------------------------------------------------------------
    @Test
    fun probe_submitSearch_coldDoubleSubmit_and_afterSetEnableVisualConceptLexicon() {
        seedPhotos(indexedPhoto(1L, ocr = "大象", vec = floatArrayOf(1f, 0f, 0f, 0f)))

        // 2a: Cold ViewModel (inFlightLexiconEnabled == null) rapid double submitSearch
        val calls0 = embedder.encodeTextCalls.get()
        vm.submitSearch("大象")
        val firstSeq = vm.searchState.value.querySeq
        vm.submitSearch("大象")
        assertEquals(
            "Rapid double submitSearch on cold ViewModel must dedup without bumping querySeq",
            firstSeq,
            vm.searchState.value.querySeq
        )
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(0, vm.getSearchTelemetrySnapshot().cancelledCount)
        assertEquals(calls0 + 1, embedder.encodeTextCalls.get())

        // 2b: Clear, toggle lexicon, then rapid double submitSearch
        vm.clearSearch()
        vm.setEnableVisualConceptLexicon(false)
        val calls1 = embedder.encodeTextCalls.get()
        vm.submitSearch("大象")
        val seqAfterToggle = vm.searchState.value.querySeq
        vm.submitSearch("大象")
        assertEquals(
            "Rapid double submitSearch after setEnableVisualConceptLexicon must dedup",
            seqAfterToggle,
            vm.searchState.value.querySeq
        )
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(0, vm.getSearchTelemetrySnapshot().cancelledCount)
        assertEquals(calls1 + 1, embedder.encodeTextCalls.get())
    }

    // -------------------------------------------------------------------------
    // Probe 3: submitSearch with dismissedInferenceKeys across query change
    // -------------------------------------------------------------------------
    @Test
    fun probe_submitSearch_clearsDismissedInferenceKeysWhenQueryChanges() {
        seedPhotos(
            indexedPhoto(1L, ocr = "貓", city = "台北"),
            indexedPhoto(2L, ocr = "狗", city = "台北")
        )

        vm.submitSearch("台北 貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(vm.searchState.value.inferredChips.any { it.key == "auto_loc_台北" })

        vm.dismissInferenceChip("auto_loc_台北")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertFalse(vm.searchState.value.inferredChips.any { it.key == "auto_loc_台北" })

        // Now submit a DIFFERENT query directly via submitSearch
        vm.submitSearch("台北 狗")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(
            "Changing query via submitSearch must reset previous query's dismissedInferenceKeys",
            vm.searchState.value.filter.dismissedInferenceKeys.isEmpty()
        )
        assertTrue(vm.searchState.value.inferredChips.any { it.key == "auto_loc_台北" })
    }

    // -------------------------------------------------------------------------
    // Probe 4: submitSearch while activeHeaderTitle != null
    // -------------------------------------------------------------------------
    @Test
    fun probe_submitSearch_whileActiveHeaderTitleNonNull_clearsHeaderAndRunsNewSearch() {
        seedPhotos(
            indexedPhoto(1L, ocr = "貓"),
            indexedPhoto(2L, ocr = "狗")
        )

        val enterDelay = CompletableDeferred<Unit>()
        val releaseDelay = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            enterDelay.complete(Unit)
            releaseDelay.await()
            EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }

        vm.openSmartAlbumInSearch(
            com.picnick.app.data.local.SmartAlbumEntity(
                id = 1L,
                title = "找貓",
                queryText = "貓"
            )
        )
        awaitCondition { enterDelay.isCompleted }
        assertNotNull(vm.searchState.value.activeHeaderTitle)

        embedder.onEncodeText = null
        vm.submitSearch("狗")
        assertNull(vm.searchState.value.activeHeaderTitle)
        releaseDelay.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals("狗", vm.searchState.value.filter.query)
    }

    // -------------------------------------------------------------------------
    // Probe 5: Cold start reading AppPreferences.searchDebounceMs before updateQuery
    // -------------------------------------------------------------------------
    @Test
    fun probe_coldStartReadsPersistedSearchDebounceMsBeforeUpdateQuery() = runBlocking {
        seedPhotos(indexedPhoto(1L, ocr = "貓"))
        app.container.preferences.setSearchDebounceMs(220L)

        // 1. Cold ViewModel (before init DataStore collect finishes)
        val coldVm = PicnickViewModel(app).apply {
            elapsedMsProvider = { testDispatcher.scheduler.currentTime }
            nanoTimeProvider = { fakeClockNs.get() }
        }
        try {
            coldVm.updateQuery("貓")
            advanceMonotonicMs(220L)
            testDispatcher.scheduler.advanceTimeBy(220L)
            testDispatcher.scheduler.runCurrent()
            // After 220ms, debounce must have elapsed (no longer stuck in DEBOUNCING until 380ms)
            assertTrue(
                "Cold start updateQuery must honor persisted 220ms searchDebounceMs rather than 380ms default, was ${coldVm.searchState.value.phase}",
                coldVm.searchState.value.phase != SearchPhase.DEBOUNCING &&
                    coldVm.searchState.value.phase != SearchPhase.IDLE
            )
            awaitCondition { coldVm.searchState.value.phase == SearchPhase.COMPLETED }
            val rec = coldVm.getSearchTelemetrySnapshot().records.last()
            assertEquals(220L, rec.debounceMsConfig)
        } finally {
            coldVm.clearSearch()
            ReflectionHelpers.callInstanceMethod<Unit>(coldVm, "onCleared")
        }
    }

    // -------------------------------------------------------------------------
    // Probe 6: Switching debounce while DEBOUNCING
    // -------------------------------------------------------------------------
    @Test
    fun probe_switchingDebounceWhileDebouncing_completesCurrentAndAppliesToNext() = runBlocking {
        seedPhotos(
            indexedPhoto(1L, ocr = "貓"),
            indexedPhoto(2L, ocr = "狗")
        )
        assertEquals(380L, vm.indexingPrefs.value.searchDebounceMs)

        vm.updateQuery("貓")
        assertEquals(SearchPhase.DEBOUNCING, vm.searchState.value.phase)

        advanceMonotonicMs(100L)
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()

        vm.setSearchDebounceMs(220L)
        awaitCondition { vm.indexingPrefs.value.searchDebounceMs == 220L }

        // Original 380ms debounce completes after remaining 280ms
        advanceMonotonicMs(280L)
        testDispatcher.scheduler.advanceTimeBy(280L)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(380L, vm.getSearchTelemetrySnapshot().records.last().debounceMsConfig)

        // Next query uses 220ms
        vm.updateQuery("狗")
        advanceMonotonicMs(220L)
        testDispatcher.scheduler.advanceTimeBy(220L)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(220L, vm.getSearchTelemetrySnapshot().records.last().debounceMsConfig)
    }

    // -------------------------------------------------------------------------
    // Probe 7: Overlapping foreground searches + timeout expiry + Stage B/C yield + unloadTextModel non-skip + cleanup on failure
    // -------------------------------------------------------------------------
    @Test
    fun probe_foregroundSearchCoordinator_overlappingSeqs_and_timeoutExpiry() = runBlocking {
        val coordinator = app.container.foregroundSearchCoordinator

        val seq1Entered = CompletableDeferred<Unit>()
        val seq1Release = CompletableDeferred<Unit>()
        val seq2Entered = CompletableDeferred<Unit>()
        val seq2Release = CompletableDeferred<Unit>()
        var callCount = 0
        embedder.onEncodeText = { q ->
            callCount++
            if (q.contains("貓")) {
                seq1Entered.complete(Unit)
                seq1Release.await()
            } else {
                seq2Entered.complete(Unit)
                seq2Release.await()
            }
            EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }

        vm.submitSearch("貓")
        awaitCondition { seq1Entered.isCompleted && coordinator.isForegroundSearchActive.value }

        // Start seq2 while seq1 is cancelling
        vm.submitSearch("狗")
        awaitCondition { seq2Entered.isCompleted }
        seq1Release.complete(Unit)
        testDispatcher.scheduler.runCurrent()
        assertTrue("seq2 is still active so foreground flag must stay true", coordinator.isForegroundSearchActive.value)

        seq2Release.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertFalse(coordinator.isForegroundSearchActive.value)

        // Timeout expiry returns false without hanging
        coordinator.beginForegroundSearch(777L)
        val yielded = coordinator.yieldIfForegroundSearching(timeoutMs = 40L)
        assertFalse(yielded)
        coordinator.endForegroundSearch(777L)
    }

    @Test
    fun probe_photoIndexWorker_stageBAndStageCYield_and_unloadNotSkippedWhenIdle_and_cleanupOnError() = runBlocking {
        val modelDir = app.container.modelManager.modelDir
        File(modelDir, "vision_model.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(modelDir, "text_model_int8.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(modelDir, "tokenizer.json").writeBytes(byteArrayOf(1, 2, 3))

        val coordinator = app.container.foregroundSearchCoordinator
        val baseDao = app.container.photoDao
        val stageBUpdated = Collections.synchronizedList(mutableListOf<Long>())
        val stageCUpdated = Collections.synchronizedList(mutableListOf<Long>())
        val stageB1Done = CountDownLatch(1)
        val stageBAllDone = CountDownLatch(1)
        val stageC1Done = CountDownLatch(1)
        val stageCAllDone = CountDownLatch(1)
        val fakePending = AtomicBoolean(true)

        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun countNeedingEmbedding(targetVersion: Int): Int =
                if (fakePending.get()) 85 else baseDao.countNeedingEmbedding(targetVersion)

            override suspend fun updateEmbeddingBackfillGuarded(
                mediaId: Long,
                expectedDateModifiedSeconds: Long,
                embedding: ByteArray,
                embeddingVersion: Int,
                categoryKey: String?,
                categoryScore: Float,
                expectedContentVersion: Long,
                expectedMediaInstanceId: Long
            ): Int {
                val r = baseDao.updateEmbeddingBackfillGuarded(
                    mediaId, expectedDateModifiedSeconds, embedding, embeddingVersion,
                    categoryKey, categoryScore, expectedContentVersion, expectedMediaInstanceId
                )
                stageBUpdated.add(mediaId)
                if (stageBUpdated.size == 1) {
                    coordinator.beginForegroundSearch(901L)
                    stageB1Done.countDown()
                }
                if (stageBUpdated.size >= 2) stageBAllDone.countDown()
                return r
            }

            override suspend fun updateQualityAndFaceGuarded(
                mediaId: Long,
                expectedDateModifiedSeconds: Long,
                faceCount: Int,
                blurScore: Float,
                qualityScore: Float,
                expectedContentVersion: Long,
                expectedMediaInstanceId: Long
            ): Int {
                val r = baseDao.updateQualityAndFaceGuarded(
                    mediaId, expectedDateModifiedSeconds, faceCount, blurScore, qualityScore,
                    expectedContentVersion, expectedMediaInstanceId
                )
                stageCUpdated.add(mediaId)
                if (stageCUpdated.size == 1) {
                    coordinator.beginForegroundSearch(902L)
                    stageC1Done.countDown()
                }
                if (stageCUpdated.size >= 2) stageCAllDone.countDown()
                return r
            }
        }

        val customScanner = MediaStoreScanner(
            context = app,
            photoDao = wrappedDao,
            database = app.container.database,
            accessLevelProvider = { MediaAccessLevel.FULL }
        )
        ReflectionHelpers.setField(app.container, "photoDao", wrappedDao)
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", customScanner)

        // Stage B photos: OCR done (indexedAtMillis > 0), embeddingVersion = 0, quality already done
        provider.rows = listOf(FakeMediaRow(101L), FakeMediaRow(102L))
        baseDao.upsertReplace(
            listOf(
                indexedPhoto(101L, vec = null, embeddingVersion = 0, faceCount = 0),
                indexedPhoto(102L, vec = null, embeddingVersion = 0, faceCount = 0)
            )
        )
        app.container.preferences.setIndexingPaused(false)

        val workerB = createPhotoIndexWorker(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
        val deferredB = async(Dispatchers.Default) { workerB.doWork() }

        assertTrue(stageB1Done.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(1, stageBUpdated.size)
        val firstB = stageBUpdated.single()
        assertEquals("unloadTextModel must run when pending >= 80 and no foreground search", 1, embedder.unloadTextModelCalls.get())
        coordinator.endForegroundSearch(901L)
        assertTrue(stageBAllDone.await(5, TimeUnit.SECONDS))
        assertEquals(ListenableWorker.Result.success(), kotlinx.coroutines.withTimeout(5_000L) { deferredB.await() })
        assertEquals(setOf(101L, 102L), stageBUpdated.toSet())
        assertEquals(2, stageBUpdated.size)
        assertEquals(firstB, stageBUpdated.first())
        assertFalse(coordinator.isIndexingActive.value)

        // Stage C photos: OCR + embedding done, faceCount = -1
        fakePending.set(false)
        provider.rows = listOf(FakeMediaRow(101L), FakeMediaRow(102L), FakeMediaRow(201L), FakeMediaRow(202L))
        baseDao.upsertReplace(
            listOf(
                indexedPhoto(201L, faceCount = -1, blurScore = -1f, qualityScore = -1f),
                indexedPhoto(202L, faceCount = -1, blurScore = -1f, qualityScore = -1f)
            )
        )

        val workerC = createPhotoIndexWorker(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
        val deferredC = async(Dispatchers.Default) { workerC.doWork() }

        assertTrue(stageC1Done.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(1, stageCUpdated.size)
        coordinator.endForegroundSearch(902L)
        assertTrue(stageCAllDone.await(5, TimeUnit.SECONDS))
        assertEquals(ListenableWorker.Result.success(), kotlinx.coroutines.withTimeout(5_000L) { deferredC.await() })
        assertEquals(setOf(201L, 202L), stageCUpdated.toSet())
        assertEquals(2, stageCUpdated.size)
        assertFalse(coordinator.isIndexingActive.value)

        // Cleanup on exception inside PhotoIndexWorker.doWork()
        val throwingDao = object : PhotoDao by wrappedDao {
            override suspend fun countUnindexed(): Int = throw IllegalStateException("dao boom")
        }
        ReflectionHelpers.setField(app.container, "photoDao", throwingDao)
        val workerErr = createPhotoIndexWorker(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
        val errCaught = runCatching { workerErr.doWork() }.exceptionOrNull()
        assertNotNull(errCaught)
        assertFalse("isIndexingActive must reset via finally on exception", coordinator.isIndexingActive.value)
    }

    // -------------------------------------------------------------------------
    // Probe 8: Multi-prompt SearchSpanCollector accumulation & CacheHitLevel
    // -------------------------------------------------------------------------
    @Test
    fun probe_searchSpanCollector_multiPromptAccumulation_and_cacheHitLevel() {
        val collector = SearchSpanCollector()
        // Call 1: memory hit
        collector.addTextCacheLookupNs(2_000_000L)
        collector.recordMemoryCacheHit()
        // Call 2: disk hit
        collector.addTextCacheLookupNs(3_000_000L)
        collector.recordDiskCacheHit()
        assertEquals(5L, collector.textCacheLookupMs())
        assertEquals(CacheHitLevel.MIXED, collector.resolveCacheHitLevel())

        // Call 3: only memory hit -> MEMORY_LRU
        val memOnly = SearchSpanCollector().apply { recordMemoryCacheHit() }
        assertEquals(CacheHitLevel.MEMORY_LRU, memOnly.resolveCacheHitLevel())

        // Call 4: no hits -> NONE
        val none = SearchSpanCollector()
        assertEquals(CacheHitLevel.NONE, none.resolveCacheHitLevel())
    }

    // -------------------------------------------------------------------------
    // Probe 9: Composing -> clear / backspace / filter-capsule click
    // -------------------------------------------------------------------------
    @Test
    fun probe_composing_clearBackspaceAndFilterChipClick_doesNotRunInferenceOnComposingBuffer() {
        seedPhotos(indexedPhoto(1L, ocr = "貓", city = "台北"))

        // Case A: Composing -> backspace to empty -> clear -> 0 inferences
        val calls0 = embedder.encodeTextCalls.get()
        vm.updateQuery("ㄅ", isComposing = true)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        vm.updateQuery("", isComposing = false)
        testDispatcher.scheduler.advanceTimeBy(1_000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals(calls0, embedder.encodeTextCalls.get())

        // Case B: User has active filter 📍台北, starts composing "ㄅ", then taps × on 📍台北
        vm.setCityFilter("台北")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val callsBeforeFilterClear = embedder.encodeTextCalls.get()

        vm.updateQuery("ㄅ", isComposing = true)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        vm.setCityFilter(null)
        // Allow triggered search coroutine (if any) to run on Main + Default
        testDispatcher.scheduler.runCurrent()
        Thread.sleep(100)
        testDispatcher.scheduler.runCurrent()
        assertEquals(
            "Removing a filter chip while IME is still composing must NOT encode uncommitted composing buffer",
            callsBeforeFilterClear,
            embedder.encodeTextCalls.get()
        )
    }
}
