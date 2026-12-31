package com.picnick.app.ui

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.domain.HybridSearchEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class PicnickViewModelResumeSyncTest {

    private data class FakeMediaRow(
        val id: Long,
        val displayName: String = "IMG_$id.jpg",
        val bucket: String = "Camera",
        val dateTakenMillis: Long = 1_700_000_001_000L,
        val dateModifiedSeconds: Long = 200L,
        val width: Int = 1000,
        val height: Int = 1000,
        val relativePath: String = "DCIM/Camera/",
        val sizeBytes: Long = 100_000L
    )

    private class ControllableMediaProvider : ContentProvider() {
        @Volatile var rows: List<FakeMediaRow> = emptyList()
        @Volatile var returnNullCursor: Boolean = false
        @Volatile var throwOnQuery: Throwable? = null

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? {
            throwOnQuery?.let { throw it }
            if (returnNullCursor) return null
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
        @Volatile var onEncodeText: (suspend (String) -> FloatArray)? = null

        override suspend fun ensureLoaded(): Boolean = true
        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
        override suspend fun encodeText(query: String): FloatArray? {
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
    private lateinit var provider: ControllableMediaProvider
    private lateinit var embedder: ControllableEmbedder
    private lateinit var vm: PicnickViewModel
    private val wallClockMs = AtomicLong(100_000L)
    @Volatile private var currentAccessLevel: MediaAccessLevel = MediaAccessLevel.FULL

    @Before
    fun setUp() {
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        wallClockMs.set(100_000L)
        currentAccessLevel = MediaAccessLevel.FULL

        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        resetAndroidViewModelFactory()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")

        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(ControllableMediaProvider::class.java).create(info).get()

        try {
            WorkManager.initialize(app, Configuration.Builder().setExecutor(Executors.newSingleThreadExecutor()).build())
        } catch (_: IllegalStateException) {
            // Already initialized
        }

        app.onCreate()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)

        embedder = ControllableEmbedder()
        val scanner = MediaStoreScanner(
            context = app,
            photoDao = app.container.photoDao,
            database = app.container.database,
            accessLevelProvider = { currentAccessLevel },
            onVisibilityChanged = { app.container.searchEngine.invalidateEmbeddingCache() },
            onInMemoryInvalidate = { app.container.searchEngine.invalidateEmbeddingCache() }
        )
        val engine = HybridSearchEngine(
            photoDao = app.container.photoDao,
            embedder = embedder,
            knowledgePackManager = app.container.knowledgePackManager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled },
            currentAccessLevel = { currentAccessLevel }
        )
        ReflectionHelpers.setField(app.container, "embedder", embedder)
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", scanner)
        ReflectionHelpers.setField(app.container, "searchEngine", engine)

        runBlocking {
            app.container.preferences.setIndexingPaused(true)
            app.container.preferences.setOnboardingCompletedVersion(1)
        }

        vm = PicnickViewModel(app).apply {
            elapsedMsProvider = { testDispatcher.scheduler.currentTime }
            syncClockMsProvider = { wallClockMs.get() }
        }
        testDispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        vm.clearSearch()
        ReflectionHelpers.callInstanceMethod<Unit>(vm, "onCleared")
        runCatching { WorkManager.getInstance(app).cancelAllWork().result.get() }
        runCatching { app.container.database.close() }
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        resetAndroidViewModelFactory()
        resetDataStoreSingleton()
        Dispatchers.resetMain()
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

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            testDispatcher.scheduler.runCurrent()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(5)
        }
        testDispatcher.scheduler.runCurrent()
        assertTrue("Timed out awaiting condition", condition())
    }

    private fun indexedPhoto(
        id: Long,
        name: String = "IMG_$id.jpg",
        bucket: String = "Camera",
        ocr: String = "貓",
        vec: FloatArray? = floatArrayOf(1f, 0f, 0f, 0f),
        indexedAtMillis: Long = 500L
    ) = PhotoEntity(
        mediaId = id,
        contentUri = "content://media/external/images/media/$id",
        displayName = name,
        bucketName = bucket,
        dateTakenMillis = 1_700_000_001_000L,
        dateModifiedSeconds = 200L,
        width = 1000,
        height = 1000,
        isScreenshot = false,
        sourceType = PhotoSourceType.CAMERA.key,
        fileSizeBytes = 100_000L,
        ocrText = ocr,
        ocrSearchTokens = ocr.lowercase(),
        embedding = vec?.let { EmbeddingCodec.encode(it) },
        embeddingVersion = if (vec != null) 2 else 0,
        indexedAtMillis = indexedAtMillis,
        isVisible = true,
        contentVersion = 1L,
        mediaInstanceId = id
    )

    private fun establishInitialFullSync() {
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = Int.MAX_VALUE)
        awaitCondition {
            val job = ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")
            job == null || !job.isActive
        }
    }

    private fun awaitAccessSyncIdle() {
        awaitCondition {
            val job = ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")
            job == null || !job.isActive
        }
    }

    @Test
    fun resumeWithUnchangedMediaStore_doesNotRerunCompletedSearch() {
        provider.rows = listOf(FakeMediaRow(1L))
        runBlocking { app.container.photoDao.upsertReplace(listOf(indexedPhoto(1L, ocr = "貓"))) }
        establishInitialFullSync()

        val enteredEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            enteredEncode.complete(Unit)
            releaseEncode.await()
            EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }

        // User submits "貓" -> enters encodeText -> presses Home -> completes while stopped
        vm.submitSearch("貓")
        awaitCondition { enteredEncode.isCompleted }
        val seq1 = vm.searchState.value.querySeq
        releaseEncode.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(1, vm.searchState.value.results.size)
        val callsAfterComplete = embedder.encodeTextCalls.get()

        // Return to app after >2.5s with identical 1-row MediaStore -> must NOT rerun seq2
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitAccessSyncIdle()

        assertEquals(seq1, vm.searchState.value.querySeq)
        assertEquals(SearchPhase.COMPLETED, vm.searchState.value.phase)
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
        assertEquals(callsAfterComplete, embedder.encodeTextCalls.get())
    }

    @Test
    fun resumeWithUnchangedMediaStore_doesNotInterruptInFlightSearch() {
        provider.rows = listOf(FakeMediaRow(1L))
        runBlocking { app.container.photoDao.upsertReplace(listOf(indexedPhoto(1L, ocr = "貓"))) }
        establishInitialFullSync()

        val enteredEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            enteredEncode.complete(Unit)
            releaseEncode.await()
            EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }

        vm.submitSearch("貓")
        awaitCondition { enteredEncode.isCompleted }
        val seq1 = vm.searchState.value.querySeq
        val cancelledBefore = vm.getSearchTelemetrySnapshot().cancelledCount

        // Resume sync finishes cleanly with no changes while seq1 is still in encodeText
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitAccessSyncIdle()

        assertEquals(seq1, vm.searchState.value.querySeq)
        assertTrue(vm.searchState.value.isSearching)
        assertEquals(cancelledBefore, vm.getSearchTelemetrySnapshot().cancelledCount)
        assertEquals(1, embedder.encodeTextCalls.get())

        releaseEncode.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(seq1, vm.searchState.value.querySeq)
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun resumeWithSameCountRealMediaChanges_rerunsSearch() {
        provider.rows = listOf(FakeMediaRow(1L, displayName = "IMG_1.jpg", bucket = "Camera"))
        runBlocking { app.container.photoDao.upsertReplace(listOf(indexedPhoto(1L, name = "IMG_1.jpg", ocr = "貓"))) }
        establishInitialFullSync()

        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val seq1 = vm.searchState.value.querySeq

        // Case A: Rename displayName on same single photo (count remains 1!) -> must rerun
        provider.rows = listOf(FakeMediaRow(1L, displayName = "CAT_RENAMED.jpg", bucket = "Camera"))
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.querySeq > seq1 && vm.searchState.value.phase == SearchPhase.COMPLETED }
        val seq2 = vm.searchState.value.querySeq
        assertEquals("CAT_RENAMED.jpg", vm.searchState.value.results.single().photo.displayName)

        // Case B: Swap photo 1 for photo 2 (count still 1!) -> must rerun and drop removed photo 1
        provider.rows = listOf(FakeMediaRow(2L, displayName = "IMG_2.jpg", bucket = "Camera"))
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.querySeq > seq2 && vm.searchState.value.phase == SearchPhase.COMPLETED }
        val seq3 = vm.searchState.value.querySeq
        assertTrue(vm.searchState.value.results.none { it.photo.mediaId == 1L })

        // Case C: Modify dateModifiedSeconds on photo 2 (count still 1!) -> must rerun
        provider.rows = listOf(FakeMediaRow(2L, displayName = "IMG_2.jpg", bucket = "Camera", dateModifiedSeconds = 999L))
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.querySeq > seq3 && vm.searchState.value.phase == SearchPhase.COMPLETED }
    }

    @Test
    fun resumeWithNewIndexingInfo_rerunsSearchEvenWhenMediaStoreIsUnchanged() {
        provider.rows = listOf(FakeMediaRow(1L))
        runBlocking {
            app.container.photoDao.upsertReplace(
                listOf(indexedPhoto(1L, ocr = "", vec = null, indexedAtMillis = 0L))
            )
        }
        establishInitialFullSync()

        // Initial search before indexing finishes finds 0 photos
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(vm.searchState.value.results.isEmpty())
        val seq1 = vm.searchState.value.querySeq

        // Background indexer finishes OCR + embedding for photo 1; MediaStore row is completely unchanged
        runBlocking {
            app.container.photoDao.updateIndexResultGuarded(
                mediaId = 1L,
                expectedDateModifiedSeconds = 200L,
                ocrText = "貓咪咖啡廳",
                ocrSearchTokens = "貓咪咖啡廳",
                ocrBoxesJson = "",
                categoryKey = "pet",
                categoryScore = 0.9f,
                embedding = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                embeddingVersion = 2,
                latitude = null,
                longitude = null,
                cityName = null,
                countryName = null,
                indexedAtMillis = 1_000L,
                faceCount = 0,
                blurScore = 0.5f,
                qualityScore = 0.8f,
                expectedContentVersion = 1L,
                expectedMediaInstanceId = 1L
            )
        }

        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.querySeq > seq1 && vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun resumeWithEmbeddingBackfillOnly_rerunsSearchEvenWhenMediaStoreAndOcrUnchanged() {
        provider.rows = listOf(FakeMediaRow(1L))
        runBlocking {
            app.container.photoDao.upsertReplace(
                listOf(indexedPhoto(1L, ocr = "", vec = null, indexedAtMillis = 500L))
            )
        }
        establishInitialFullSync()

        // Already OCR-indexed (indexedAtMillis = 500) with no embedding yet -> 0 semantic matches
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(vm.searchState.value.results.isEmpty())
        val seq1 = vm.searchState.value.querySeq

        // Stage B backfill adds embedding without changing indexedAtMillis, OCR, category, or MediaStore
        runBlocking {
            app.container.photoDao.updateEmbeddingBackfillGuarded(
                mediaId = 1L,
                expectedDateModifiedSeconds = 200L,
                embedding = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                embeddingVersion = 2,
                categoryKey = null,
                categoryScore = 0f,
                expectedContentVersion = 1L,
                expectedMediaInstanceId = 1L
            )
        }

        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.querySeq > seq1 && vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun resumeRespectsForceResync_permissionChanges_syncFailure_cancelAndNewInput() {
        provider.rows = listOf(FakeMediaRow(1L))
        runBlocking { app.container.photoDao.upsertReplace(listOf(indexedPhoto(1L, ocr = "貓"))) }
        establishInitialFullSync()

        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val seq1 = vm.searchState.value.querySeq

        // 1. forceResync = true always reruns even without MediaStore changes
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = true)
        awaitCondition { vm.searchState.value.querySeq > seq1 && vm.searchState.value.phase == SearchPhase.COMPLETED }
        val seqAfterForce = vm.searchState.value.querySeq

        // 2. Sync failure transitions active search to FAILED
        provider.returnNullCursor = true
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.phase == SearchPhase.FAILED }
        awaitAccessSyncIdle()
        provider.returnNullCursor = false

        // Recovery sync after FAILED reruns and restores COMPLETED
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED && vm.searchState.value.querySeq > seqAfterForce }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })

        // 3. Partial permission revocation hides photo and reruns
        currentAccessLevel = MediaAccessLevel.PARTIAL
        provider.rows = emptyList()
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, quickStartLimit = 30, forceResync = true)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED && vm.searchState.value.results.isEmpty() }

        // Restore FULL with photo 1
        currentAccessLevel = MediaAccessLevel.FULL
        provider.rows = listOf(FakeMediaRow(1L))
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED && vm.searchState.value.results.size == 1 }

        // 4. User CANCELLED takes priority: resume sync must NOT resurrect search
        val holdCancel = CompletableDeferred<Unit>()
        val enteredCancel = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            enteredCancel.complete(Unit)
            holdCancel.await()
            EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }
        vm.submitSearch("新關鍵詞")
        awaitCondition { enteredCancel.isCompleted }
        vm.cancelActiveSearch()
        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)
        holdCancel.complete(Unit)
        embedder.onEncodeText = null

        provider.rows = listOf(FakeMediaRow(1L, displayName = "CHANGED_AFTER_CANCEL.jpg"))
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitAccessSyncIdle()
        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)

        // 5. New user input during sync takes priority over stale resync
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val syncEntered = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        app.container.mediaStoreScanner.beforeCommitHook = {
            syncEntered.complete(Unit)
            releaseSync.await()
        }
        provider.rows = listOf(FakeMediaRow(1L, displayName = "CHANGED_DURING_SYNC.jpg"))
        wallClockMs.addAndGet(5_000L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30, forceResync = false)
        awaitCondition { syncEntered.isCompleted }

        // User edits draft while sync is in progress
        vm.updateQuery("狗")
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals("狗", vm.searchState.value.draftQuery)

        app.container.mediaStoreScanner.beforeCommitHook = null
        releaseSync.complete(Unit)
        awaitAccessSyncIdle()
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals("狗", vm.searchState.value.draftQuery)
    }
}
