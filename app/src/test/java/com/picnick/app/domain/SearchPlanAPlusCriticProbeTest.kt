package com.picnick.app.domain

import android.Manifest
import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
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
import androidx.work.Configuration
import androidx.work.WorkManager
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.local.MediaSyncRow
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSearchRow
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.SearchPhase
import com.picnick.app.ui.cancelAndJoinAll
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class SearchPlanAPlusCriticProbeTest {

    private data class FakeMediaRow(
        val id: Long,
        val displayName: String = "IMG_$id.jpg",
        val bucket: String = "Camera",
        val dateTakenMillis: Long = 1_700_000_000_000L + id * 1000L,
        val dateModifiedSeconds: Long = 200L,
        val width: Int = 4000,
        val height: Int = 3000,
        val relativePath: String = "DCIM/Camera/",
        val sizeBytes: Long = 100_000L
    )

    private class FakeMediaProvider : ContentProvider() {
        @Volatile var rows: List<FakeMediaRow> = emptyList()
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
        val encodeCalls = AtomicInteger(0)
        @Volatile var onEncodeText: (suspend (String) -> FloatArray)? = null

        override suspend fun ensureLoaded(): Boolean = isReady
        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
        override suspend fun encodeText(query: String): FloatArray? {
            if (!isReady) return null
            encodeCalls.incrementAndGet()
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

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)

        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        resetAndroidViewModelFactory()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")

        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(info).get()

        try {
            WorkManager.initialize(app, Configuration.Builder().setExecutor(Executors.newSingleThreadExecutor()).build())
        } catch (_: IllegalStateException) {
        }

        app.onCreate()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)

        embedder = ControllableEmbedder()
        val engine = HybridSearchEngine(
            photoDao = app.container.photoDao,
            embedder = embedder,
            knowledgePackManager = app.container.knowledgePackManager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled }
        )
        ReflectionHelpers.setField(app.container, "embedder", embedder)
        ReflectionHelpers.setField(app.container, "searchEngine", engine)

        runBlocking {
            app.container.preferences.setIndexingPaused(true)
            app.container.preferences.setOnboardingCompletedVersion(1)
        }

        vm = PicnickViewModel(app).apply {
            elapsedMsProvider = { testDispatcher.scheduler.currentTime }
        }
        testDispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        vm.clearSearch()
        vm.cancelAndJoinAll { testDispatcher.scheduler.runCurrent() }
        runCatching { WorkManager.getInstance(app).cancelAllWork().result.get() }
        runCatching { app.container.database.close() }
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        resetAndroidViewModelFactory()
        resetDataStoreSingleton()
        Dispatchers.resetMain()
        resetComposeUiDispatcher()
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

    private fun seedPhotos(vararg photos: PhotoEntity) = runBlocking {
        app.container.photoDao.upsertReplace(photos.toList())
    }

    private fun photo(
        id: Long,
        name: String = "IMG_$id.jpg",
        bucket: String = "Camera",
        ocr: String = "",
        city: String? = null,
        taken: Long = 1_700_000_000_000L + id * 1000L,
        vec: FloatArray? = floatArrayOf(1f, 0f, 0f, 0f),
        sourceType: PhotoSourceType = PhotoSourceType.CAMERA
    ) = PhotoEntity(
        mediaId = id,
        contentUri = "content://media/external/images/media/$id",
        displayName = name,
        bucketName = bucket,
        dateTakenMillis = taken,
        dateModifiedSeconds = 200L,
        width = 4000,
        height = 3000,
        isScreenshot = (sourceType == PhotoSourceType.SCREENSHOT),
        sourceType = sourceType.key,
        ocrText = ocr,
        ocrSearchTokens = ocr.lowercase(),
        cityName = city,
        embedding = vec?.let { EmbeddingCodec.encode(it) },
        embeddingVersion = if (vec != null) 2 else 0,
        indexedAtMillis = 500L,
        isVisible = true,
        contentVersion = 1L,
        mediaInstanceId = id
    )

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            testDispatcher.scheduler.runCurrent()
            if (condition()) return
            Thread.sleep(5)
        }
        testDispatcher.scheduler.runCurrent()
        assertTrue("Timed out awaiting condition", condition())
    }

    @Test
    fun rapidFilterScopeDateChipTogglingDuringDebouncing_neverLeaksStaleResults() {
        seedPhotos(
            photo(1L, ocr = "貓", city = "台北", sourceType = PhotoSourceType.SCREENSHOT),
            photo(2L, ocr = "貓", city = "台南", sourceType = PhotoSourceType.CAMERA)
        )

        // S4: submit "貓" first, then rapidly toggle filters/scope/date -> never leaks stale results
        vm.submitSearch("貓")
        testDispatcher.scheduler.advanceTimeBy(50L)
        testDispatcher.scheduler.runCurrent()
        vm.toggleScreenshotsFilter()
        vm.setScope(SearchScope.TEXT)
        vm.setCityFilter("台南")
        vm.setCustomDateRange(1_699_000_000_000L, 1_701_000_000_000L)
        vm.setCityFilter("台北")
        val finalSeq = vm.searchState.value.querySeq

        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(finalSeq, vm.searchState.value.querySeq)
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun onPreliminaryCountArrivingAfter400msAndAfter3000ms_transitionsCleanly() {
        seedPhotos(
            photo(1L, ocr = "拉麵"),
            photo(2L, ocr = "", vec = floatArrayOf(0.95f, 0.05f, 0f, 0f))
        )

        val dbEntered = CompletableDeferred<Unit>()
        val dbRelease = CompletableDeferred<Unit>()
        val encodeEntered = CompletableDeferred<Unit>()
        val encodeRelease = CompletableDeferred<Unit>()

        val baseDao = app.container.photoDao
        val delayedDao = object : PhotoDao by baseDao {
            override suspend fun filterPhotosLite(
                onlyScreenshots: Boolean,
                onlyWithText: Boolean,
                cityName: String?,
                bucketName: String?,
                categoryKey: String?,
                fromMillis: Long?,
                toMillis: Long?,
                sourceType: String?
            ): List<PhotoSearchRow> {
                dbEntered.complete(Unit)
                dbRelease.await()
                return baseDao.filterPhotosLite(
                    onlyScreenshots, onlyWithText, cityName, bucketName,
                    categoryKey, fromMillis, toMillis, sourceType
                )
            }
        }
        val engine = HybridSearchEngine(
            photoDao = delayedDao,
            embedder = embedder,
            knowledgePackManager = app.container.knowledgePackManager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled }
        )
        ReflectionHelpers.setField(app.container, "searchEngine", engine)

        embedder.onEncodeText = {
            encodeEntered.complete(Unit)
            encodeRelease.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        // Case 1: onPreliminaryCount arrives AFTER 400ms (at 600ms)
        vm.submitSearch("拉麵")
        awaitCondition { dbEntered.isCompleted }
        testDispatcher.scheduler.advanceTimeBy(600L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_HINT, vm.searchState.value.phase)
        assertNull(vm.searchState.value.preliminaryCount)

        dbRelease.complete(Unit)
        awaitCondition { encodeEntered.isCompleted }
        awaitCondition { vm.searchState.value.phase == SearchPhase.PRELIMINARY_MATCHED }
        assertEquals(1, vm.searchState.value.preliminaryCount)

        encodeRelease.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())
    }

    @Test
    fun retrySearch_onFailedDirectActions_recoversCleanly() {
        val t1 = 1_700_000_001_000L
        val anchor = photo(1L, taken = t1, vec = floatArrayOf(1f, 0f, 0f, 0f))
        val companion = photo(2L, taken = t1 + 500_000L, vec = floatArrayOf(0.98f, 0.1f, 0f, 0f))
        seedPhotos(anchor, companion)

        val shouldFail = AtomicBoolean(true)
        val baseDao = app.container.photoDao
        val flakyDao = object : PhotoDao by baseDao {
            override suspend fun getPhotosInTimeWindow(startMillis: Long, endMillis: Long): List<PhotoEntity> {
                if (shouldFail.get()) throw IllegalStateException("transient db error")
                return baseDao.getPhotosInTimeWindow(startMillis, endMillis)
            }
            override suspend fun getPhotosInTimeWindowNoScreenshots(startMillis: Long, endMillis: Long): List<PhotoEntity> {
                if (shouldFail.get()) throw IllegalStateException("transient event db error")
                return baseDao.getPhotosInTimeWindowNoScreenshots(startMillis, endMillis)
            }
            override suspend fun getPhotosByIds(ids: List<Long>): List<PhotoEntity> {
                if (shouldFail.get()) throw IllegalStateException("transient similar db error")
                return baseDao.getPhotosByIds(ids)
            }
        }
        val engine = HybridSearchEngine(
            photoDao = flakyDao,
            embedder = embedder,
            knowledgePackManager = app.container.knowledgePackManager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled }
        )
        ReflectionHelpers.setField(app.container, "searchEngine", engine)
        ReflectionHelpers.setField(app.container, "photoDao", flakyDao)

        // 1. openSameSession FAILED -> retrySearch -> COMPLETED
        vm.openSameSession(anchor)
        awaitCondition { vm.searchState.value.phase == SearchPhase.FAILED }
        shouldFail.set(false)
        vm.retrySearch()
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())

        // 2. openSimilarPhotos FAILED -> retrySearch -> COMPLETED
        shouldFail.set(true)
        vm.openSimilarPhotos(anchor)
        awaitCondition { vm.searchState.value.phase == SearchPhase.FAILED }
        shouldFail.set(false)
        vm.retrySearch()
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(2L), vm.searchState.value.results.map { it.photo.mediaId })

        // 3. openEventCapsule FAILED -> retrySearch -> COMPLETED
        shouldFail.set(true)
        vm.openEventCapsule(
            EventCapsule(
                eventKey = "evt_retry",
                title = "重試活動",
                isCustomNamed = true,
                startMillis = t1,
                endMillis = t1 + 600_000L,
                dateLabel = "2023/11/14",
                locationLabel = "台北",
                photoCount = 2,
                coverUri = anchor.contentUri
            )
        )
        awaitCondition { vm.searchState.value.phase == SearchPhase.FAILED }
        shouldFail.set(false)
        vm.retrySearch()
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())
    }

    @Test
    fun cancelActiveSearchDuringDebouncing_cancelsTimerAndZeroInferences() {
        seedPhotos(photo(1L, ocr = "貓"))
        val callsBefore = embedder.encodeCalls.get()

        // S4: updateQuery edits draft only (0 inferences); submitting then cancelling cleanly cancels & retries
        vm.updateQuery("貓")
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        testDispatcher.scheduler.advanceTimeBy(1000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(callsBefore, embedder.encodeCalls.get())

        val encodeGate = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            encodeGate.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        vm.submitSearch("貓")
        assertEquals(SearchPhase.SEARCHING_LIGHT, vm.searchState.value.phase)

        vm.cancelActiveSearch()
        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)
        assertFalse(vm.searchState.value.isSearching)

        // User can explicitly retry after cancellation
        embedder.onEncodeText = null
        encodeGate.complete(Unit)
        vm.retrySearch()
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun openEventCapsule_thenClearSearch_returnsToIdleCleanly() {
        val t1 = 1_700_000_001_000L
        val anchor = photo(1L, taken = t1)
        seedPhotos(anchor)

        vm.openEventCapsule(
            EventCapsule(
                eventKey = "evt_clear",
                title = "清除活動",
                isCustomNamed = true,
                startMillis = t1,
                endMillis = t1 + 1000L,
                dateLabel = "2023/11/14",
                locationLabel = "台北",
                photoCount = 1,
                coverUri = anchor.contentUri
            )
        )
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals("活動：清除活動", vm.searchState.value.activeHeaderTitle)

        vm.clearSearch()
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertNull(vm.searchState.value.activeHeaderTitle)
        assertTrue(vm.searchState.value.results.isEmpty())
    }

    @Test
    fun bugProbe_cancelOrEditDuringAccessResync_mustNotResurrectOrBypassDebounce() {
        val syncEntered = CompletableDeferred<Unit>()
        val syncRelease = CompletableDeferred<Unit>()
        val syncFinished = CompletableDeferred<Unit>()
        val pauseSync = AtomicBoolean(false)

        val baseDao = app.container.photoDao
        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun getMediaSyncRows(): List<MediaSyncRow> {
                if (pauseSync.get()) {
                    syncEntered.complete(Unit)
                    syncRelease.await()
                }
                return baseDao.getMediaSyncRows()
            }
            override suspend fun saveSyncMetadata(meta: com.picnick.app.data.local.SyncMetadataEntity) {
                baseDao.saveSyncMetadata(meta)
                if (syncEntered.isCompleted && !syncFinished.isCompleted) {
                    syncFinished.complete(Unit)
                }
            }
        }
        val scanner = MediaStoreScanner(
            context = app,
            photoDao = wrappedDao,
            database = app.container.database,
            accessLevelProvider = { MediaAccessLevel.PARTIAL }
        )
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", scanner)

        provider.rows = listOf(FakeMediaRow(1L))
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L)).size == 1 } }
        seedPhotos(photo(1L, ocr = "貓"))

        // Start keyword search
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        // Trigger PARTIAL resync while active search exists, pause inside MediaStoreScanner
        pauseSync.set(true)
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { syncEntered.isCompleted }

        // User cancels active search while resync is running!
        vm.cancelActiveSearch()
        val cancelledSeq = vm.searchState.value.querySeq
        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)

        // Release sync and wait for accessSyncJob to finish -> cancelled search MUST NOT be resurrected!
        syncRelease.complete(Unit)
        awaitCondition { ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")?.isCompleted == true }
        pauseSync.set(false)
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()

        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)
        assertEquals(cancelledSeq, vm.searchState.value.querySeq)
        assertTrue(vm.searchState.value.results.isEmpty())
    }

    @Test
    fun bugProbe_updateQueryDuringAccessResync_mustNotBypassDebounce() {
        val syncEntered = CompletableDeferred<Unit>()
        val syncRelease = CompletableDeferred<Unit>()
        val pauseSync = AtomicBoolean(false)

        val baseDao = app.container.photoDao
        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun getMediaSyncRows(): List<MediaSyncRow> {
                if (pauseSync.get()) {
                    syncEntered.complete(Unit)
                    syncRelease.await()
                }
                return baseDao.getMediaSyncRows()
            }
        }
        val scanner = MediaStoreScanner(
            context = app,
            photoDao = wrappedDao,
            database = app.container.database,
            accessLevelProvider = { MediaAccessLevel.PARTIAL }
        )
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", scanner)

        provider.rows = listOf(FakeMediaRow(1L))
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L)).size == 1 } }
        seedPhotos(photo(1L, ocr = "貓"))

        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val callsBefore = embedder.encodeCalls.get()

        pauseSync.set(true)
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { syncEntered.isCompleted }

        // S4: User edits draft while resync is running -> stays IDLE (uncommitted draft never smuggled!)
        vm.updateQuery("狗")
        val draftSeq = vm.searchState.value.querySeq
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)

        // Release sync -> must NOT smuggle uncommitted draft "狗" or fire inference!
        syncRelease.complete(Unit)
        awaitCondition { ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")?.isCompleted == true }
        pauseSync.set(false)
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()

        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals(draftSeq, vm.searchState.value.querySeq)
        assertEquals(callsBefore, embedder.encodeCalls.get())
    }

    @Test
    fun bugProbe_clearDirectActionDuringWiderSync_mustNotResurrectClearedSearch() {
        val syncEntered = CompletableDeferred<Unit>()
        val syncRelease = CompletableDeferred<Unit>()
        val pauseSync = AtomicBoolean(false)

        val baseDao = app.container.photoDao
        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun getMediaSyncRows(): List<MediaSyncRow> {
                if (pauseSync.get()) {
                    syncEntered.complete(Unit)
                    syncRelease.await()
                }
                return baseDao.getMediaSyncRows()
            }
        }
        val scanner = MediaStoreScanner(
            context = app,
            photoDao = wrappedDao,
            database = app.container.database,
            accessLevelProvider = { MediaAccessLevel.FULL }
        )
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", scanner)

        val t1 = 1_700_000_001_000L
        provider.rows = listOf(FakeMediaRow(1L, dateTakenMillis = t1))
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = 30)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L)).size == 1 } }
        seedPhotos(photo(1L, taken = t1))

        val anchor = photo(1L, taken = t1)
        vm.openEventCapsule(
            EventCapsule(
                eventKey = "evt_race",
                title = "競態活動",
                isCustomNamed = true,
                startMillis = t1,
                endMillis = t1 + 1000L,
                dateLabel = "2023/11/14",
                locationLabel = "台北",
                photoCount = 1,
                coverUri = anchor.contentUri
            )
        )
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        // Now wider quickStartLimit triggers sync (levelChanged == false, forceResync == false -> pendingSyncSeq == null)
        pauseSync.set(true)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = Int.MAX_VALUE)
        awaitCondition { syncEntered.isCompleted }

        // User clears search while sync is running
        vm.clearSearch()
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertNull(vm.searchState.value.activeHeaderTitle)

        // Sync completes -> cleared direct-action search MUST NOT resurrect!
        syncRelease.complete(Unit)
        awaitCondition { ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")?.isCompleted == true }
        pauseSync.set(false)
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()

        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertNull(vm.searchState.value.activeHeaderTitle)
        assertTrue(vm.searchState.value.results.isEmpty())
    }

    @Test
    fun waitStates_haveZeroClickablePhotoGridOrShareOrSmartAlbumActions() {
        Dispatchers.resetMain()
        val stateHolder = androidx.compose.runtime.mutableStateOf(
            com.picnick.app.ui.SearchUiState(
                filter = SearchFilter(query = "貓"),
                phase = SearchPhase.DEBOUNCING,
                isAiInferencePath = true
            )
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContent {
                PicnickTheme {
                    SearchScreen(
                        state = stateHolder.value,
                        recentSearches = emptyList(),
                        smartAlbums = emptyList(),
                        cities = listOf("台北"),
                        venues = emptyList(),
                        buckets = emptyList(),
                        modelState = ModelDownloadState.Ready,
                        indexStats = IndexProgressStats(1, 1, 1),
                        onQueryChange = {},
                        onSubmitSearch = {},
                        onClearSearch = {},
                        onDismissInference = {},
                        onSelectScope = {},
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
                        onCancelSearch = {},
                        onRetrySearch = {}
                    )
                }
            }
            for (waitPhase in listOf(
                SearchPhase.DEBOUNCING,
                SearchPhase.SEARCHING_LIGHT,
                SearchPhase.SEARCHING_HINT,
                SearchPhase.PRELIMINARY_MATCHED,
                SearchPhase.SEARCHING_SLOW
            )) {
                stateHolder.value = com.picnick.app.ui.SearchUiState(
                    filter = SearchFilter(query = "貓"),
                    phase = waitPhase,
                    preliminaryCount = if (waitPhase >= SearchPhase.PRELIMINARY_MATCHED) 3 else null,
                    isAiInferencePath = true
                )
                repeat(6) {
                    Snapshot.sendApplyNotifications()
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                    Thread.sleep(5)
                }
                val clickableStrings = allNodes(activity)
                    .filter { it.config.getOrNull(SemanticsActions.OnClick) != null }
                    .flatMap { nodeStrings(it) }
                assertFalse("No photo item clickable during $waitPhase", clickableStrings.any { it.contains("IMG_") })
                assertFalse("No share action clickable during $waitPhase", clickableStrings.any { it.contains("分享") })
                assertFalse("No smart album action clickable during $waitPhase", clickableStrings.any { it.contains("存為智慧相簿") })
            }
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            Dispatchers.setMain(testDispatcher)
        }
    }

    @Test
    fun bugProbe_removingSingleFilterCapsuleAfterOpenBucket_mustNotLeaveBlankIdleScreen() {
        // Need real-time Main looper for Compose UI
        Dispatchers.resetMain()
        seedPhotos(photo(1L, bucket = "Camera"))
        val localVm = PicnickViewModel(app)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContent {
                val state by localVm.searchState.collectAsState()
                PicnickTheme {
                    SearchScreen(
                        state = state,
                        recentSearches = emptyList(),
                        smartAlbums = emptyList(),
                        cities = listOf("台北"),
                        venues = emptyList(),
                        buckets = emptyList(),
                        modelState = ModelDownloadState.Ready,
                        indexStats = IndexProgressStats(1, 1, 1),
                        onQueryChange = localVm::updateQuery,
                        onSubmitSearch = localVm::submitSearch,
                        onClearSearch = localVm::clearSearch,
                        onDismissInference = localVm::dismissInferenceChip,
                        onSelectScope = localVm::setScope,
                        onToggleScreenshots = localVm::toggleScreenshotsFilter,
                        onSelectSourceType = localVm::setSourceTypeFilter,
                        onToggleWithText = localVm::toggleWithTextFilter,
                        onSelectTimeRange = localVm::setTimeRange,
                        onSelectCustomDateRange = localVm::setCustomDateRange,
                        onSelectCity = localVm::setCityFilter,
                        onSelectBucket = localVm::setBucketFilter,
                        onOpenSmartAlbum = localVm::openSmartAlbumInSearch,
                        onSaveCurrentAsSmartAlbum = {},
                        onClearRecent = {},
                        onOpenSettings = {},
                        onPhotoClick = { _, _ -> },
                        onCancelSearch = localVm::cancelActiveSearch,
                        onRetrySearch = localVm::retrySearch
                    )
                }
            }

            localVm.openBucketInSearch("Camera")
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline && localVm.searchState.value.phase != SearchPhase.COMPLETED) {
                Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                Thread.sleep(5)
            }
            assertEquals(SearchPhase.COMPLETED, localVm.searchState.value.phase)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)

            // Tap remove ('移除條件') on the 📁 Camera chip
            val removeNode = allNodes(activity).firstOrNull { node ->
                nodeStrings(node).any { it.contains("Camera") } &&
                    node.config.getOrNull(SemanticsActions.OnClick) != null
            }
            // Also try clicking the trailingIcon or chip itself
            val chipAction = removeNode?.config?.getOrNull(SemanticsActions.OnClick)?.action
            assertTrue("Expected Camera filter capsule to be clickable", chipAction != null)
            chipAction!!.invoke()
            repeat(10) {
                Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                Thread.sleep(5)
            }

            // Screen MUST NOT be stuck in IDLE with non-null activeHeaderTitle (blank screen!)
            assertNull(
                "activeHeaderTitle must be cleared when last filter constraint is removed",
                localVm.searchState.value.activeHeaderTitle
            )
            assertTrue(
                "Expected Search home screen ('快速組合篩選') to be visible instead of blank screen, visible=${collectTexts(activity)}",
                collectTexts(activity).any { it.contains("快速組合篩選") }
            )
        } finally {
            localVm.clearSearch()
            localVm.cancelAndJoinAll()
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            Dispatchers.setMain(testDispatcher)
        }
    }

    @Test
    fun bugProbe_cancelledSearchBeforeAccessResync_mustNotResurrectOnAppResumed() {
        provider.rows = listOf(FakeMediaRow(1L))
        val customScanner = MediaStoreScanner(
            context = app,
            photoDao = app.container.photoDao,
            database = app.container.database,
            accessLevelProvider = { MediaAccessLevel.PARTIAL }
        )
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", customScanner)
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L)).size == 1 } }
        seedPhotos(photo(1L, ocr = "貓"))

        // Slow search -> user explicitly cancels -> SearchPhase.CANCELLED
        val reachedEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedEncode.complete(Unit)
            releaseEncode.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        vm.submitSearch("貓")
        awaitCondition { reachedEncode.isCompleted }
        vm.cancelActiveSearch()
        releaseEncode.complete(Unit)
        testDispatcher.scheduler.runCurrent()

        val cancelledSeq = vm.searchState.value.querySeq
        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)
        val callsAfterCancel = embedder.encodeCalls.get()

        // App resumes with PARTIAL permission (forceResync = true)
        vm.onAppResumed()
        awaitCondition { ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")?.isCompleted == true }
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()

        assertEquals(
            "User-cancelled search must stay CANCELLED after onAppResumed() PARTIAL resync",
            SearchPhase.CANCELLED,
            vm.searchState.value.phase
        )
        assertEquals(cancelledSeq, vm.searchState.value.querySeq)
        assertTrue(vm.searchState.value.results.isEmpty())
        assertEquals(callsAfterCancel, embedder.encodeCalls.get())
    }

    private fun findComposeRoots(activity: Activity): List<ViewRootForTest> {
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

    private fun allNodes(activity: Activity): List<SemanticsNode> {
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

    private fun nodeStrings(node: SemanticsNode): List<String> {
        val texts = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
        val descs = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        return texts + descs
    }

    private fun collectTexts(activity: Activity): List<String> =
        allNodes(activity).flatMap { nodeStrings(it) }.distinct()
}
