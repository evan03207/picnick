package com.picnick.app.domain

import android.Manifest
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import coil.imageLoader
import coil.memory.MemoryCache
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Parameters
import coil.request.SuccessResult
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.EventLabelEntity
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.data.local.SyncMetadataEntity
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.ui.MediaStoreThumbFetcher
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.cancelAndJoinAll
import com.picnick.app.ui.screens.TimelineGroupCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class SixthAuditRegressionTest {

    private data class FakeMediaRow(
        val id: Long,
        val displayName: String,
        val bucket: String = "Camera",
        val dateTakenMillis: Long,
        val dateModifiedSeconds: Long,
        val width: Int = 4000,
        val height: Int = 3000,
        val relativePath: String = "DCIM/Camera/",
        val sizeBytes: Long = 100_000L
    )

    private class FakeMediaProvider : ContentProvider() {
        @Volatile var rows: List<FakeMediaRow> = emptyList()
        @Volatile var throwSecurityException: Boolean = false
        @Volatile var onFullProjectionQueryStart: (() -> Unit)? = null
        val deleteCalls = AtomicInteger(0)

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val isFullProjection = projection != null && projection.size > 1
            if (isFullProjection) {
                onFullProjectionQueryStart?.invoke()
            }
            if (throwSecurityException) throw SecurityException("Permission revoked")
            val snapshot = rows
            val cursor = MatrixCursor(COLUMNS)
            for (r in snapshot) {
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

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleteCalls.incrementAndGet()
            return 0
        }

        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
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

    @Implements(ContentResolver::class)
    class SlowThumbShadow : ShadowContentResolver() {
        companion object {
            var arrived = CountDownLatch(1)
            var release = CountDownLatch(1)
            fun reset() {
                arrived = CountDownLatch(1)
                release = CountDownLatch(1)
            }
        }

        @Implementation
        fun loadThumbnail(uri: Uri, size: Size, signal: CancellationSignal?): Bitmap {
            arrived.countDown()
            check(release.await(8, TimeUnit.SECONDS))
            return Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        }
    }

    private lateinit var baseContext: Context
    private lateinit var testContext: Context
    private lateinit var provider: FakeMediaProvider
    private lateinit var db: PicnickDatabase
    private lateinit var searchEngine: HybridSearchEngine
    private lateinit var scanner: MediaStoreScanner
    private val createdDbNames = mutableListOf<String>()

    @Volatile
    private var accessLevel: MediaAccessLevel = MediaAccessLevel.FULL

    private val fakeEmbedder = object : MultimodalEmbedder {
        override val isReady: Boolean = true
        override val config: ModelConfig = ModelConfig(
            version = 2,
            minSimilarity = 0.055f,
            relativeScoreRatio = 0.58f,
            expectedEmbeddingDim = 4
        )
        override val lastError: String? = null
        override suspend fun ensureLoaded(): Boolean = true
        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
        override suspend fun encodeText(query: String): FloatArray = EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray = encodeText(query)
        override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
    }

    private val dao get() = db.photoDao()

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(info).get()
        testContext = ContextWrapper(baseContext)
        accessLevel = MediaAccessLevel.FULL
        TimelineGroupCache.clear()
        SlowThumbShadow.reset()
        db = Room.inMemoryDatabaseBuilder(baseContext, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        connect()
    }

    @After
    fun tearDown() {
        db.close()
        for (name in createdDbNames) {
            baseContext.deleteDatabase(name)
        }
    }

    private fun connect(customDao: PhotoDao = dao) {
        searchEngine = HybridSearchEngine(customDao, fakeEmbedder, KnowledgePackManager(baseContext), db.eventLabelDao())
        scanner = MediaStoreScanner(
            context = testContext,
            photoDao = customDao,
            database = db,
            accessLevelProvider = { accessLevel },
            onVisibilityChanged = { ids ->
                searchEngine.invalidateEmbeddingCache()
                TimelineGroupCache.clear()
                MediaStoreThumbFetcher.evictIds(baseContext, ids)
            },
            onInMemoryInvalidate = {
                searchEngine.invalidateEmbeddingCache()
                TimelineGroupCache.clear()
            }
        )
    }

    private fun reopenDiskDb(name: String) {
        db.close()
        if (name !in createdDbNames) createdDbNames += name
        db = Room.databaseBuilder(baseContext, PicnickDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        connect()
    }

    private fun row(
        id: Long,
        name: String = "IMG_$id.jpg",
        taken: Long = 1_700_000_000_000L + id * 1000L,
        modified: Long = 200L,
        bucket: String = "Camera",
        width: Int = 4000,
        height: Int = 3000,
        relativePath: String = "DCIM/Camera/",
        sizeBytes: Long = 100_000L
    ) = FakeMediaRow(id, name, bucket, taken, modified, width, height, relativePath, sizeBytes)

    private suspend fun seedOneAndTwo() {
        dao.upsertReplace(
            listOf(
                PhotoEntity(
                    mediaId = 1L,
                    contentUri = "content://media/external/images/media/1",
                    displayName = "IMG_1.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = 1_700_000_001_000L,
                    dateModifiedSeconds = 200L,
                    width = 4000,
                    height = 3000,
                    isScreenshot = false,
                    fileSizeBytes = 100_000L,
                    isVisible = true,
                    contentVersion = 1L,
                    mediaInstanceId = 1L
                ),
                PhotoEntity(
                    mediaId = 2L,
                    contentUri = "content://media/external/images/media/2",
                    displayName = "IMG_2.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = 1_700_000_002_000L,
                    dateModifiedSeconds = 200L,
                    width = 4000,
                    height = 3000,
                    isScreenshot = false,
                    isFavorite = true,
                    manualCategoryKey = "food",
                    ocrText = "probeB",
                    ocrSearchTokens = "probeb",
                    cityName = "Taipei",
                    countryName = "Taiwan",
                    latitude = 25.033,
                    longitude = 121.5654,
                    embedding = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                    embeddingVersion = 2,
                    indexedAtMillis = 300L,
                    faceCount = 1,
                    blurScore = 0.8f,
                    qualityScore = 0.8f,
                    fileSizeBytes = 100_000L,
                    isVisible = true,
                    contentVersion = 1L,
                    mediaInstanceId = 2L
                )
            )
        )
        dao.saveSyncMetadata(SyncMetadataEntity(id = 1, lastConfirmedAccessLevel = MediaAccessLevel.FULL.name, nextInstanceId = 3L))
    }

    private suspend fun timelineIds(): List<Long> = dao.observeTimelinePhotos().first().map { it.mediaId }.sorted()

    private suspend fun searchTextIds(term: String): List<Long> =
        searchEngine.search(SearchFilter(query = term, scope = SearchScope.TEXT)).items.map { it.photo.mediaId }

    private suspend fun syncRows(level: MediaAccessLevel, vararg rows: FakeMediaRow) {
        accessLevel = level
        provider.rows = rows.toList()
        val result = scanner.syncMediaStoreWithResult()
        assertTrue("Expected Success but got $result", result is MediaSyncResult.Success)
    }

    // ==================== QA-33 ====================

    @Test
    fun q27PartialReselection() = runBlocking {
        val dbName = "q27-partial-reselect-${UUID.randomUUID()}.db"
        reopenDiskDb(dbName)
        seedOneAndTwo()
        syncRows(MediaAccessLevel.PARTIAL, row(1L), row(2L))
        assertEquals(listOf(1L, 2L), timelineIds())

        // User re-selects PARTIAL [1, 3] while app is closed; reopen disk Room + MediaStoreScanner
        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = listOf(row(1L), row(3L))
        reopenDiskDb(dbName)

        // Immediately upon startup BEFORE sync runs: 2 is NOT readable anywhere
        assertFalse(2L in timelineIds())
        assertTrue(searchTextIds("probeB").isEmpty())
        assertNull(dao.getPhoto(2L))
        assertEquals(listOf(1L), timelineIds())

        // After sync completes: [1, 3] visible
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        assertEquals(listOf(1L, 3L), timelineIds())

        // Restoring FULL [1, 2, 3] recovers 2's user marks & indexed data
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L), row(3L))
        val restored = dao.getPhoto(2L)!!
        assertTrue(restored.isFavorite)
        assertEquals("food", restored.manualCategoryKey)
        assertEquals("probeB", restored.ocrText)
    }

    @Test
    fun q27DuringPartialQuery() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.PARTIAL, row(1L), row(2L))

        val queryStarted = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)
        provider.onFullProjectionQueryStart = {
            queryStarted.countDown()
            check(releaseQuery.await(8, TimeUnit.SECONDS))
        }
        provider.rows = listOf(row(1L), row(3L))

        val job = async(Dispatchers.IO) { scanner.syncMediaStoreWithResult() }
        try {
            check(queryStarted.await(5, TimeUnit.SECONDS))
            // While PARTIAL query is in flight, unconfirmed 2 must not be readable across timeline/search/detail/thumbs
            assertTrue(timelineIds().isEmpty())
            assertTrue(searchTextIds("probeB").isEmpty())
            assertNull(dao.getPhoto(2L))
            val fetcher = MediaStoreThumbFetcher(
                context = baseContext,
                uri = Uri.parse("content://media/external/images/media/2"),
                mediaId = 2L,
                targetPx = 256,
                cacheDir = File(baseContext.cacheDir, "thumb_256_cache"),
                isMediaVisible = { dao.isPhotoVisible(it) },
                expectedMediaInstanceId = null,
                expectedContentVersion = null,
                getMediaStamp = { dao.getPhotoVisibilityStamp(it) }
            )
            assertNull(fetcher.fetch())
        } finally {
            provider.onFullProjectionQueryStart = null
            releaseQuery.countDown()
        }
        assertTrue(job.await() is MediaSyncResult.Success)
        assertEquals(listOf(1L, 3L), timelineIds())
    }

    @Test
    fun q27Cancelled() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        val reachedHook = CompletableDeferred<Unit>()
        val releaseHook = CompletableDeferred<Unit>()
        scanner.beforeCommitHook = {
            reachedHook.complete(Unit)
            releaseHook.await()
        }

        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = listOf(row(1L), row(3L))
        val job = async(Dispatchers.IO) { scanner.syncMediaStoreWithResult() }
        withTimeout(5000) { reachedHook.await() }
        job.cancel(CancellationException("cancelled"))
        releaseHook.complete(Unit)
        var threwCancel = false
        try {
            job.await()
        } catch (_: CancellationException) {
            threwCancel = true
        }
        scanner.beforeCommitHook = null
        assertTrue(threwCancel)

        // Cancelled PARTIAL sync must keep unconfirmed rows isolated and preserve favorite
        assertFalse(2L in timelineIds())
        assertTrue(searchTextIds("probeB").isEmpty())
        assertNull(dao.getPhoto(2L))
        assertTrue(dao.getPhotoAnyVisibility(2L)!!.isFavorite)

        // Retry completes cleanly with [1, 3]
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        assertEquals(listOf(1L, 3L), timelineIds())

        // Re-grant FULL recovers 2's favorite
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L), row(3L))
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
    }

    @Test
    fun q27Security() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        provider.throwSecurityException = true
        assertEquals(MediaSyncResult.PermissionDenied, scanner.syncMediaStoreWithResult())
        assertTrue(timelineIds().isEmpty())
        assertTrue(searchTextIds("probeB").isEmpty())
        assertNull(dao.getPhoto(2L))
        assertTrue(dao.getPhotoAnyVisibility(2L)!!.isFavorite)

        provider.throwSecurityException = false
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        assertEquals(listOf(1L, 2L), timelineIds())
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
    }

    @Test
    fun q27PartialReselectionBypassDebounceInViewModel() = runBlocking {
        val app = baseContext as PicnickApp
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        try {
            WorkManager.initialize(app, Configuration.Builder().setExecutor(Executors.newSingleThreadExecutor()).build())
        } catch (_: IllegalStateException) {
            // Already initialized in this JVM
        }
        app.onCreate()
        val container = app.container
        val sh = Shadows.shadowOf(app)
        sh.denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        sh.grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

        val vm = PicnickViewModel(app)
        try {
            provider.rows = listOf(row(1L), row(2L))
            vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = false)
            withTimeout(5000) {
                while (container.photoDao.observeTimelinePhotos().first().map { it.mediaId }.sorted() != listOf(1L, 2L)) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    kotlinx.coroutines.delay(10)
                }
            }

            // Immediately (well under 2.5s) reselect PARTIAL [1, 3] with forceResync = true
            provider.rows = listOf(row(1L), row(3L))
            vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
            withTimeout(5000) {
                while (container.photoDao.observeTimelinePhotos().first().map { it.mediaId }.sorted() != listOf(1L, 3L)) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    kotlinx.coroutines.delay(10)
                }
            }
            assertEquals(listOf(1L, 3L), container.photoDao.observeTimelinePhotos().first().map { it.mediaId }.sorted())
            assertNull(container.photoDao.getPhoto(2L))
        } finally {
            vm.cancelAndJoinAll()
            WorkManager.getInstance(app).cancelAllWork()
            container.database.close()
            ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        }
    }

    // ==================== QA-34 ====================

    @Test
    fun q27RevokedInsideTransaction() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        val underlying = dao
        val wrapped = object : PhotoDao by underlying {
            override suspend fun deleteByIds(ids: List<Long>) {
                underlying.deleteByIds(ids)
                // Revoke FULL -> NONE mid-transaction right after deleteByIds!
                accessLevel = MediaAccessLevel.NONE
            }
        }
        connect(wrapped)

        provider.rows = listOf(row(1L))
        val res = scanner.syncMediaStoreWithResult()
        assertEquals(MediaSyncResult.PermissionDenied, res)

        // WITHOUT running any second sync: zero readable rows everywhere, and favorite rolled back cleanly!
        assertTrue(timelineIds().isEmpty())
        assertTrue(searchTextIds("probeB").isEmpty())
        assertNull(dao.getPhoto(1L))
        assertNull(dao.getPhoto(2L))
        val fetcher = MediaStoreThumbFetcher(
            context = baseContext,
            uri = Uri.parse("content://media/external/images/media/2"),
            mediaId = 2L,
            targetPx = 256,
            cacheDir = File(baseContext.cacheDir, "thumb_256_cache"),
            isMediaVisible = { dao.isPhotoVisible(it) },
            expectedMediaInstanceId = null,
            expectedContentVersion = null,
            getMediaStamp = { dao.getPhotoVisibilityStamp(it) }
        )
        assertNull(fetcher.fetch())
        val preserved = dao.getPhotoAnyVisibility(2L)
        assertNotNull(preserved)
        assertTrue(preserved!!.isFavorite)
        assertEquals("food", preserved.manualCategoryKey)
    }

    @Test
    fun q27OldFailureNeverWipesNewSuccess() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        val oldInsideTx = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val underlying = dao
        val calls = AtomicInteger(0)
        val wrapped = object : PhotoDao by underlying {
            override suspend fun deleteByIds(ids: List<Long>) {
                underlying.deleteByIds(ids)
                if (calls.incrementAndGet() == 1) {
                    oldInsideTx.complete(Unit)
                    releaseOld.await()
                }
            }
        }
        connect(wrapped)

        // Job 1 (FULL [1]) deletes 2 inside transaction and pauses before final ensureStillCurrent
        provider.rows = listOf(row(1L))
        val oldJob = async { scanner.syncMediaStoreWithResult() }
        withTimeout(5000) { oldInsideTx.await() }

        // While Job 1 is paused inside commitMutex, Job 2 (FULL [1, 2]) registers newer syncGeneration and waits for commitMutex
        provider.rows = listOf(row(1L), row(2L))
        val newJob = async { scanner.syncMediaStoreWithResult() }
        // Give Job 2 a moment to increment syncGeneration before releasing Job 1; wait deterministically via hook or yield
        while (newJob.isActive) {
            kotlinx.coroutines.yield()
            // Once Job 2 has incremented syncGeneration, releasing oldJob triggers SyncSupersededException on oldJob
            releaseOld.complete(Unit)
            break
        }
        val oldRes = oldJob.await()
        val newRes = newJob.await()
        assertEquals(MediaSyncResult.Superseded, oldRes)
        assertTrue(newRes is MediaSyncResult.Success)
        assertEquals(listOf(1L, 2L), timelineIds())
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
    }

    // ==================== QA-28 ====================

    @Test
    fun q28AfterActualDelete() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        val deletedInTx = CompletableDeferred<Unit>()
        val allowFinishTx = CompletableDeferred<Unit>()
        val underlying = dao
        var intercepted = false
        val wrapped = object : PhotoDao by underlying {
            override suspend fun saveSyncMetadata(meta: SyncMetadataEntity) {
                underlying.saveSyncMetadata(meta)
                if (!intercepted) {
                    intercepted = true
                    deletedInTx.complete(Unit)
                    allowFinishTx.await()
                }
            }
        }
        connect(wrapped)

        provider.rows = listOf(row(1L))
        val staleJob = async { scanner.syncMediaStoreWithResult() }
        withTimeout(5000) { deletedInTx.await() }

        provider.rows = listOf(row(1L), row(2L))
        val newerStarted = CompletableDeferred<Unit>()
        val newerJob = async {
            newerStarted.complete(Unit)
            scanner.syncMediaStoreWithResult()
        }
        withTimeout(5000) { newerStarted.await() }
        // Allow staleJob to run final ensureStillCurrent after newerJob has started & incremented syncGeneration
        kotlinx.coroutines.delay(50)
        allowFinishTx.complete(Unit)

        assertEquals(MediaSyncResult.Superseded, staleJob.await())
        assertTrue(newerJob.await() is MediaSyncResult.Success)

        val restored = dao.getPhoto(2L)!!
        assertTrue(restored.isFavorite)
        assertEquals("food", restored.manualCategoryKey)
        assertEquals("probeB", restored.ocrText)
        assertNotNull(restored.embedding)
        assertEquals(1f, EmbeddingCodec.decode(restored.embedding!!)[0], 0.01f)
    }

    @Test
    fun q28Reverse() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        val txEntered = CompletableDeferred<Unit>()
        val releaseTx = CompletableDeferred<Unit>()
        val underlying = dao
        var once = false
        val wrapped = object : PhotoDao by underlying {
            override suspend fun saveSyncMetadata(meta: SyncMetadataEntity) {
                underlying.saveSyncMetadata(meta)
                if (!once) {
                    once = true
                    txEntered.complete(Unit)
                    releaseTx.await()
                }
            }
        }
        connect(wrapped)

        // Old FULL [1] paused inside tx after deleting 2; shrink to PARTIAL [1] and launch new sync
        provider.rows = listOf(row(1L))
        val oldFull = async { scanner.syncMediaStoreWithResult() }
        withTimeout(5000) { txEntered.await() }

        accessLevel = MediaAccessLevel.PARTIAL
        val partialSync = async { scanner.syncMediaStoreWithResult() }
        kotlinx.coroutines.delay(50)
        releaseTx.complete(Unit)

        assertEquals(MediaSyncResult.Superseded, oldFull.await())
        assertTrue(partialSync.await() is MediaSyncResult.Success)

        // 2 is hidden (NOT deleted) and keeps favorite
        assertEquals(listOf(1L), timelineIds())
        assertTrue(dao.getPhotoAnyVisibility(2L)!!.isFavorite)

        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        assertEquals(listOf(1L, 2L), timelineIds())
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
    }

    @Test
    fun q28Bulk() = runBlocking {
        val total = 3688
        val entities = (1L..total.toLong()).map { id ->
            val vec = EmbeddingCodec.encode(floatArrayOf((id % 7).toFloat(), 1f, 0f, 0f))
            PhotoEntity(
                mediaId = id,
                contentUri = "content://media/external/images/media/$id",
                displayName = "IMG_$id.jpg",
                bucketName = "Camera",
                dateTakenMillis = 1_700_000_000_000L + id * 1000L,
                dateModifiedSeconds = 200L,
                width = 4000,
                height = 3000,
                isScreenshot = false,
                isFavorite = (id % 13L == 0L),
                manualCategoryKey = if (id % 17L == 0L) "food" else null,
                ocrText = if (id % 19L == 0L) "ocr_$id" else "",
                ocrSearchTokens = if (id % 19L == 0L) "ocr_$id" else "",
                cityName = if (id % 23L == 0L) "Taipei" else null,
                embedding = vec,
                embeddingVersion = 2,
                indexedAtMillis = 500L + id,
                isVisible = true,
                contentVersion = 1L,
                mediaInstanceId = id
            )
        }
        entities.chunked(300).forEach { dao.insertIgnore(it) }
        dao.saveSyncMetadata(SyncMetadataEntity(id = 1, lastConfirmedAccessLevel = MediaAccessLevel.FULL.name, nextInstanceId = total + 1L))
        db.smartAlbumDao().upsert(SmartAlbumEntity(id = 99L, title = "BulkAlbum", queryText = "拉麵"))
        db.eventLabelDao().upsert(EventLabelEntity(eventKey = "ev_bulk", customTitle = "BulkEvent", startMillis = 1L, endMillis = 2L))

        val allRows = (1L..total.toLong()).map { row(it) }
        syncRows(MediaAccessLevel.PARTIAL, *allRows.take(10).toTypedArray())
        assertEquals(10, timelineIds().size)

        syncRows(MediaAccessLevel.FULL, *allRows.toTypedArray())
        assertEquals(total, timelineIds().size)

        // Per-ID verification of every single one of the 3,688 rows
        for (id in 1L..total.toLong()) {
            val actual = dao.getPhoto(id)!!
            assertEquals("fav mismatch at $id", id % 13L == 0L, actual.isFavorite)
            assertEquals("manualCategory mismatch at $id", if (id % 17L == 0L) "food" else null, actual.manualCategoryKey)
            assertEquals("ocr mismatch at $id", if (id % 19L == 0L) "ocr_$id" else "", actual.ocrText)
            assertEquals("city mismatch at $id", if (id % 23L == 0L) "Taipei" else null, actual.cityName)
            assertEquals("indexedAt mismatch at $id", 500L + id, actual.indexedAtMillis)
            assertEquals("embeddingVersion mismatch at $id", 2, actual.embeddingVersion)
            val decoded = EmbeddingCodec.decode(actual.embedding!!)
            val expectedNorm = EmbeddingCodec.normalize(floatArrayOf((id % 7).toFloat(), 1f, 0f, 0f))
            assertEquals("embedding[0] mismatch at $id", expectedNorm[0], decoded[0], 0.01f)
        }
        assertEquals("BulkAlbum", db.smartAlbumDao().getById(99L)?.title)
        assertEquals("BulkEvent", db.eventLabelDao().getByKey("ev_bulk")?.customTitle)
    }

    @Test
    fun q28EmptyFull() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        syncRows(MediaAccessLevel.FULL)
        assertTrue(timelineIds().isEmpty())
        assertTrue(dao.getMediaSyncRows().isEmpty())
        assertEquals(0, provider.deleteCalls.get())
    }

    // ==================== QA-35 ====================

    @Test
    fun q29EditedSearch() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        val reached = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val blockingEmbedder = object : MultimodalEmbedder by fakeEmbedder {
            override suspend fun encodeText(query: String): FloatArray {
                reached.complete(Unit)
                resume.await()
                return floatArrayOf(1f, 0f, 0f, 0f)
            }
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray = encodeText(query)
        }
        val localEngine = HybridSearchEngine(dao, blockingEmbedder, KnowledgePackManager(baseContext), db.eventLabelDao())

        val inFlight = async { localEngine.search(SearchFilter(query = "probeB", scope = SearchScope.ALL)) }
        try {
            withTimeout(5000) { reached.await() }
            // Same-second edit on visible ID 2 (size & width change)
            syncRows(MediaAccessLevel.FULL, row(1L), row(2L, modified = 200L, sizeBytes = 200_000L, width = 2000))
        } finally {
            resume.complete(Unit)
        }
        val resultIds = inFlight.await().items.map { it.photo.mediaId }
        assertFalse(2L in resultIds)

        // Indexing the edited photo makes new text searchable
        val edited = dao.getPhoto(2L)!!
        assertEquals(2L, edited.contentVersion)
        assertEquals(
            1,
            dao.updateIndexResultGuarded(
                mediaId = 2L,
                expectedDateModifiedSeconds = 200L,
                ocrText = "editedNewText",
                ocrSearchTokens = "editednewtext",
                ocrBoxesJson = "",
                categoryKey = null,
                categoryScore = 0f,
                embedding = null,
                embeddingVersion = 0,
                latitude = null,
                longitude = null,
                cityName = null,
                countryName = null,
                indexedAtMillis = 900L,
                expectedContentVersion = edited.contentVersion,
                expectedMediaInstanceId = edited.mediaInstanceId
            )
        )
        assertEquals(listOf(2L), searchTextIds("editedNewText"))
        assertTrue(searchTextIds("probeB").isEmpty())
    }

    @Test
    fun q29ReusedSearch() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        val reached = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val blockingEmbedder = object : MultimodalEmbedder by fakeEmbedder {
            override suspend fun encodeText(query: String): FloatArray {
                reached.complete(Unit)
                resume.await()
                return floatArrayOf(1f, 0f, 0f, 0f)
            }
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray = encodeText(query)
        }
        val localEngine = HybridSearchEngine(dao, blockingEmbedder, KnowledgePackManager(baseContext), db.eventLabelDao())

        val inFlight = async { localEngine.search(SearchFilter(query = "probeB", scope = SearchScope.ALL)) }
        try {
            withTimeout(5000) { reached.await() }
            // Hide 2 then reuse ID 2 with a different photo
            syncRows(MediaAccessLevel.PARTIAL, row(1L))
            syncRows(
                MediaAccessLevel.FULL,
                row(1L),
                row(
                    id = 2L,
                    name = "IMG_2.jpg",
                    taken = 1_800_000_000_000L,
                    modified = 200L,
                    bucket = "Other",
                    width = 500,
                    height = 500,
                    relativePath = "Pictures/Other/",
                    sizeBytes = 888_888L
                )
            )
        } finally {
            resume.complete(Unit)
        }
        val resultIds = inFlight.await().items.map { it.photo.mediaId }
        assertFalse(2L in resultIds)
    }

    @Test
    @Config(shadows = [SlowThumbShadow::class])
    fun q29EditedThumb() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        val initialStamp = dao.getPhotoVisibilityStamp(2L)!!
        val dir = File(baseContext.cacheDir, "thumb_256_cache").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }

        val staleFetcher = MediaStoreThumbFetcher(
            context = baseContext,
            uri = Uri.parse(dao.getPhoto(2L)!!.contentUri),
            mediaId = 2L,
            targetPx = 256,
            cacheDir = dir,
            isMediaVisible = { dao.isPhotoVisible(it) },
            expectedMediaInstanceId = initialStamp.mediaInstanceId,
            expectedContentVersion = initialStamp.contentVersion,
            getMediaStamp = { dao.getPhotoVisibilityStamp(it) }
        )

        val pending = async(Dispatchers.IO) { staleFetcher.fetch() }
        try {
            check(SlowThumbShadow.arrived.await(5, TimeUnit.SECONDS))
            // Same-second edit while loadThumbnail is waiting
            syncRows(MediaAccessLevel.FULL, row(1L), row(2L, modified = 200L, sizeBytes = 200_000L, width = 2000))
            MediaStoreThumbFetcher.evictIds(baseContext, setOf(2L))
        } finally {
            SlowThumbShadow.release.countDown()
        }
        assertNull(pending.await())
        assertFalse(
            File(dir, MediaStoreThumbFetcher.diskFileName(2L, initialStamp.mediaInstanceId, initialStamp.contentVersion, 256)).exists()
        )
        assertFalse(File(dir, "t_2_256.jpg").exists())

        // Fetching with the new stamp succeeds
        SlowThumbShadow.reset()
        SlowThumbShadow.release.countDown()
        val newStamp = dao.getPhotoVisibilityStamp(2L)!!
        assertEquals(2L, newStamp.contentVersion)
        val freshFetcher = MediaStoreThumbFetcher(
            context = baseContext,
            uri = Uri.parse(dao.getPhoto(2L)!!.contentUri),
            mediaId = 2L,
            targetPx = 256,
            cacheDir = dir,
            isMediaVisible = { dao.isPhotoVisible(it) },
            expectedMediaInstanceId = newStamp.mediaInstanceId,
            expectedContentVersion = newStamp.contentVersion,
            getMediaStamp = { dao.getPhotoVisibilityStamp(it) }
        )
        assertNotNull(freshFetcher.fetch())
        assertTrue(
            File(dir, MediaStoreThumbFetcher.diskFileName(2L, newStamp.mediaInstanceId, newStamp.contentVersion, 256)).exists()
        )
    }

    @Test
    @Config(shadows = [SlowThumbShadow::class])
    fun q29ReusedThumb() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        val initialStamp = dao.getPhotoVisibilityStamp(2L)!!
        val dir = File(baseContext.cacheDir, "thumb_256_cache").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }

        val staleFetcher = MediaStoreThumbFetcher(
            context = baseContext,
            uri = Uri.parse(dao.getPhoto(2L)!!.contentUri),
            mediaId = 2L,
            targetPx = 256,
            cacheDir = dir,
            isMediaVisible = { dao.isPhotoVisible(it) },
            expectedMediaInstanceId = initialStamp.mediaInstanceId,
            expectedContentVersion = initialStamp.contentVersion,
            getMediaStamp = { dao.getPhotoVisibilityStamp(it) }
        )

        val pending = async(Dispatchers.IO) { staleFetcher.fetch() }
        try {
            check(SlowThumbShadow.arrived.await(5, TimeUnit.SECONDS))
            syncRows(MediaAccessLevel.PARTIAL, row(1L))
            syncRows(
                MediaAccessLevel.FULL,
                row(1L),
                row(
                    id = 2L,
                    name = "IMG_2.jpg",
                    taken = 1_800_000_000_000L,
                    modified = 200L,
                    bucket = "Other",
                    width = 500,
                    height = 500,
                    relativePath = "Pictures/Other/",
                    sizeBytes = 888_888L
                )
            )
            MediaStoreThumbFetcher.evictIds(baseContext, setOf(2L))
        } finally {
            SlowThumbShadow.release.countDown()
        }
        assertNull(pending.await())
        assertFalse(
            File(dir, MediaStoreThumbFetcher.diskFileName(2L, initialStamp.mediaInstanceId, initialStamp.contentVersion, 256)).exists()
        )

        // New reused photo can fetch its own thumbnail cleanly
        SlowThumbShadow.reset()
        SlowThumbShadow.release.countDown()
        val newStamp = dao.getPhotoVisibilityStamp(2L)!!
        assertNotEquals(initialStamp.mediaInstanceId, newStamp.mediaInstanceId)
        val freshFetcher = MediaStoreThumbFetcher(
            context = baseContext,
            uri = Uri.parse(dao.getPhoto(2L)!!.contentUri),
            mediaId = 2L,
            targetPx = 256,
            cacheDir = dir,
            isMediaVisible = { dao.isPhotoVisible(it) },
            expectedMediaInstanceId = newStamp.mediaInstanceId,
            expectedContentVersion = newStamp.contentVersion,
            getMediaStamp = { dao.getPhotoVisibilityStamp(it) }
        )
        assertNotNull(freshFetcher.fetch())
        assertTrue(
            File(dir, MediaStoreThumbFetcher.diskFileName(2L, newStamp.mediaInstanceId, newStamp.contentVersion, 256)).exists()
        )
    }

    @Test
    fun q29CoilInterceptorRejectsStaleKey() {
        val app = baseContext as PicnickApp
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        app.onCreate()
        coil.Coil.setImageLoader(app.newImageLoader())
        val loader = app.imageLoader
        val cache = loader.memoryCache!!
        val sh = Shadows.shadowOf(app)
        sh.grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val c = app.container
        try {
            provider.rows = listOf(row(1L), row(2L))
            runBlocking { assertTrue(c.mediaStoreScanner.syncMediaStoreWithResult() is MediaSyncResult.Success) }
            val oldStamp = runBlocking { c.photoDao.getPhotoVisibilityStamp(2L)!! }
            val staleKeyStr = MediaStoreThumbFetcher.memoryKey(256, 2L, oldStamp.mediaInstanceId, oldStamp.contentVersion)
            val staleKey = MemoryCache.Key(staleKeyStr)
            cache[staleKey] = MemoryCache.Value(Bitmap.createBitmap(256, 256, Bitmap.Config.RGB_565))
            assertNotNull(cache[staleKey])

            // Same-second edit bumps contentVersion while ID 2 remains visible
            provider.rows = listOf(row(1L), row(2L, modified = 200L, sizeBytes = 200_000L, width = 2000))
            runBlocking {
                assertTrue(c.mediaStoreScanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
                assertTrue(c.photoDao.isPhotoVisible(2L))
            }

            val request = ImageRequest.Builder(app)
                .data("content://media/external/images/media/2")
                .size(256)
                .memoryCacheKey(staleKeyStr)
                .parameters(
                    Parameters.Builder()
                        .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, oldStamp.mediaInstanceId)
                        .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, oldStamp.contentVersion)
                        .build()
                )
                .crossfade(false)
                .build()
            val scope = CoroutineScope(Dispatchers.Main.immediate)
            val job = scope.async { loader.execute(request) }
            repeat(50) {
                if (!job.isCompleted) {
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.MILLISECONDS)
                    Thread.sleep(5)
                }
            }
            check(job.isCompleted)
            val result = runBlocking { job.await() }
            assertFalse(result is SuccessResult)
            assertTrue(result is ErrorResult)
            assertNull(cache[staleKey])
        } finally {
            c.database.close()
            ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        }
    }

    @Test
    fun q29CoilInterceptorNormalizesUnstampedRequestsAndRejectsRevoked() {
        val app = baseContext as PicnickApp
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        app.onCreate()
        coil.Coil.setImageLoader(app.newImageLoader())
        val loader = app.imageLoader
        val cache = loader.memoryCache!!
        val sh = Shadows.shadowOf(app)
        sh.grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val c = app.container
        try {
            provider.rows = listOf(row(1L), row(2L))
            runBlocking { assertTrue(c.mediaStoreScanner.syncMediaStoreWithResult() is MediaSyncResult.Success) }
            val stamp1 = runBlocking { c.photoDao.getPhotoVisibilityStamp(2L)!! }

            // Simulate AlbumsScreen unstamped ImageRequest with pre-cached normalized key from v1
            val unstampedReq = ImageRequest.Builder(app)
                .data("content://media/external/images/media/2")
                .size(256)
                .crossfade(false)
                .build()
            val expectedOldTag = "_i${stamp1.mediaInstanceId}_v${stamp1.contentVersion}"
            val oldNormalizedKey = MemoryCache.Key("media_2_${unstampedReq.sizeResolver}$expectedOldTag")
            cache[oldNormalizedKey] = MemoryCache.Value(Bitmap.createBitmap(256, 256, Bitmap.Config.RGB_565))

            // Same-second edit bumps contentVersion; unstamped request must NOT hit v1 memory cache key
            provider.rows = listOf(row(1L), row(2L, modified = 200L, sizeBytes = 200_000L, width = 2000))
            runBlocking { assertTrue(c.mediaStoreScanner.syncMediaStoreWithResult() is MediaSyncResult.Success) }
            assertNull(cache[oldNormalizedKey])

            // Revoke permission -> unstamped AlbumsScreen request must fail with ErrorResult
            sh.denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
            runBlocking { assertEquals(MediaSyncResult.PermissionDenied, c.mediaStoreScanner.syncMediaStoreWithResult()) }
            val scope = CoroutineScope(Dispatchers.Main.immediate)
            val job = scope.async { loader.execute(unstampedReq) }
            repeat(50) {
                if (!job.isCompleted) {
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.MILLISECONDS)
                    Thread.sleep(5)
                }
            }
            check(job.isCompleted)
            val res = runBlocking { job.await() }
            assertTrue("Revoked unstamped request must return ErrorResult, got $res", res is ErrorResult)
        } finally {
            c.database.close()
            ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        }
    }

    // ==================== QA-36 ====================

    @Test
    fun q30SameSecondIdentity() = runBlocking {
        seedOneAndTwo()
        val oldInstanceId = dao.getPhoto(2L)!!.mediaInstanceId
        syncRows(MediaAccessLevel.PARTIAL, row(1L))

        // Different photo reusing ID 2 with SAME displayName and SAME dateModifiedSeconds (200L)
        syncRows(
            MediaAccessLevel.FULL,
            row(1L),
            row(
                id = 2L,
                name = "IMG_2.jpg",
                taken = 1_800_000_000_000L,
                modified = 200L,
                bucket = "Other",
                width = 500,
                height = 500,
                relativePath = "Pictures/Other/",
                sizeBytes = 888_888L
            )
        )
        val replaced = dao.getPhoto(2L)!!
        assertFalse(replaced.isFavorite)
        assertNull(replaced.manualCategoryKey)
        assertEquals("", replaced.ocrText)
        assertNull(replaced.cityName)
        assertNull(replaced.embedding)
        assertTrue(replaced.mediaInstanceId > oldInstanceId)

        // Control: normal in-place edit (takenDiff <= 60s) & re-grant preserve marks and mediaInstanceId
        dao.setFavorite(2L, true)
        dao.setManualCategory(2L, "travel")
        val samePhotoInstanceId = dao.getPhoto(2L)!!.mediaInstanceId
        syncRows(
            MediaAccessLevel.FULL,
            row(1L),
            row(
                id = 2L,
                name = "IMG_2.jpg",
                taken = 1_800_000_000_000L,
                modified = 250L,
                bucket = "Other",
                width = 400,
                height = 400,
                relativePath = "Pictures/Other/",
                sizeBytes = 777_777L
            )
        )
        val edited = dao.getPhoto(2L)!!
        assertTrue(edited.isFavorite)
        assertEquals("travel", edited.manualCategoryKey)
        assertEquals(samePhotoInstanceId, edited.mediaInstanceId)
    }

    // ==================== QA-37 ====================

    @Test
    fun q30RenameMove() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        syncRows(
            MediaAccessLevel.FULL,
            row(1L),
            row(
                id = 2L,
                name = "new.jpg",
                bucket = "Moved",
                relativePath = "DCIM/Moved/"
            )
        )
        val updated = dao.getPhoto(2L)!!
        assertEquals("new.jpg", updated.displayName)
        assertEquals("Moved", updated.bucketName)
        assertTrue(updated.isFavorite)
        assertEquals("food", updated.manualCategoryKey)
        assertEquals("probeB", updated.ocrText)
        assertNotNull(updated.embedding)
        assertEquals(2, updated.embeddingVersion)
        assertEquals(1L, updated.contentVersion)

        // Search and album bucket counts reflect the new name & bucket
        assertEquals(listOf(2L), searchEngine.search(SearchFilter(query = "new.jpg", scope = SearchScope.ALL)).items.map { it.photo.mediaId })
        assertEquals(listOf(2L), searchEngine.search(SearchFilter(bucketName = "Moved")).items.map { it.photo.mediaId })
        assertTrue(searchEngine.search(SearchFilter(bucketName = "Camera")).items.none { it.photo.mediaId == 2L })
        val bucketCounts = dao.observeBucketCounts().first().associate { it.bucketName to it.count }
        assertEquals(1, bucketCounts["Moved"])
        assertEquals(1, bucketCounts["Camera"])
    }

    // ==================== QA-38 ====================

    @Test
    fun q31RollbackAndRetry() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        // Timestamp rollback 200 -> 150 immediately clears old analysis
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L, modified = 150L))
        assertTrue(searchTextIds("probeB").isEmpty())
        val rolled = dao.getPhoto(2L)!!
        assertEquals(2L, rolled.contentVersion)
        assertEquals("", rolled.ocrText)

        // 3 consecutive failures
        repeat(3) {
            assertEquals(1, dao.incrementIndexErrorGuarded(2L, 150L, expectedContentVersion = 2L, expectedMediaInstanceId = rolled.mediaInstanceId))
        }
        assertEquals(1, dao.countFailedIndex())
        // Stale error callback (contentVersion = 1) affects 0 rows
        assertEquals(0, dao.incrementIndexErrorGuarded(2L, 150L, expectedContentVersion = 1L, expectedMediaInstanceId = rolled.mediaInstanceId))

        // Retry once succeeds
        dao.resetFailedIndex()
        val ok = dao.updateIndexResultGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 150L,
            ocrText = "retried_ok",
            ocrSearchTokens = "retried_ok",
            ocrBoxesJson = "",
            categoryKey = "document",
            categoryScore = 0.8f,
            embedding = null,
            embeddingVersion = 0,
            latitude = null,
            longitude = null,
            cityName = null,
            countryName = null,
            indexedAtMillis = 900L,
            expectedContentVersion = 2L,
            expectedMediaInstanceId = rolled.mediaInstanceId
        )
        assertEquals(1, ok)
        assertEquals(listOf(2L), searchTextIds("retried_ok"))
        assertTrue(searchTextIds("probeB").isEmpty())
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
        assertEquals("food", dao.getPhoto(2L)!!.manualCategoryKey)
    }

    @Test
    fun q31DeleteReinsert() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        val oldInstanceId = dao.getPhoto(2L)!!.mediaInstanceId

        // Actual deletion on FULL scan
        syncRows(MediaAccessLevel.FULL, row(1L))
        assertNull(dao.getPhotoAnyVisibility(2L))

        // Reinsert new photo with SAME mediaId=2, SAME dateModifiedSeconds=200L -> contentVersion resets to 1L, but mediaInstanceId is strictly new
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L, modified = 200L))
        val fresh = dao.getPhoto(2L)!!
        assertEquals(1L, fresh.contentVersion)
        assertTrue(fresh.mediaInstanceId > oldInstanceId)

        // Late stale OCR success & error callbacks from old instance affect 0 rows
        val staleWrite = dao.updateIndexResultGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 200L,
            ocrText = "stale",
            ocrSearchTokens = "stale",
            ocrBoxesJson = "",
            categoryKey = "pet",
            categoryScore = 0.9f,
            embedding = null,
            embeddingVersion = 0,
            latitude = null,
            longitude = null,
            cityName = "OldCity",
            countryName = "OldCountry",
            indexedAtMillis = 500L,
            expectedContentVersion = 1L,
            expectedMediaInstanceId = oldInstanceId
        )
        val staleError = dao.incrementIndexErrorGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 200L,
            expectedContentVersion = 1L,
            expectedMediaInstanceId = oldInstanceId
        )
        assertEquals(0, staleWrite)
        assertEquals(0, staleError)
        assertTrue(searchTextIds("stale").isEmpty())
        assertEquals(0, dao.getPhoto(2L)!!.indexErrorCount)
        assertEquals(0L, dao.getPhoto(2L)!!.indexedAtMillis)

        // New worker with new mediaInstanceId updates 1 row
        val newWrite = dao.updateIndexResultGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 200L,
            ocrText = "fresh_ocr",
            ocrSearchTokens = "fresh_ocr",
            ocrBoxesJson = "",
            categoryKey = "food",
            categoryScore = 0.9f,
            embedding = null,
            embeddingVersion = 0,
            latitude = null,
            longitude = null,
            cityName = null,
            countryName = null,
            indexedAtMillis = 999L,
            expectedContentVersion = 1L,
            expectedMediaInstanceId = fresh.mediaInstanceId
        )
        assertEquals(1, newWrite)
        assertEquals(listOf(2L), searchTextIds("fresh_ocr"))
    }

    @Test
    fun q32RemovedAndHidden() = runBlocking {
        seedOneAndTwo()
        val inst = dao.getPhoto(2L)!!.mediaInstanceId

        // Valid update writes 1 row
        assertEquals(
            1,
            dao.updatePlaceGuarded(
                mediaId = 2L,
                expectedDateModifiedSeconds = 200L,
                expectedContentVersion = 1L,
                expectedLatitude = 25.033,
                expectedLongitude = 121.5654,
                cityName = "台北市",
                countryName = "台灣",
                expectedMediaInstanceId = inst
            )
        )

        // Hidden photo update affects 0 rows
        dao.setVisibilityByIds(listOf(2L), false)
        assertEquals(
            0,
            dao.updatePlaceGuarded(
                mediaId = 2L,
                expectedDateModifiedSeconds = 200L,
                expectedContentVersion = 1L,
                expectedLatitude = 25.033,
                expectedLongitude = 121.5654,
                cityName = "GhostCity",
                countryName = "GhostCountry",
                expectedMediaInstanceId = inst
            )
        )

        // Re-show and remove GPS (resetForReindex bumps contentVersion and clears lat/lon)
        dao.setVisibilityByIds(listOf(2L), true)
        dao.resetForReindex(2L, 200L)
        assertEquals(
            0,
            dao.updatePlaceGuarded(
                mediaId = 2L,
                expectedDateModifiedSeconds = 200L,
                expectedContentVersion = 1L,
                expectedLatitude = 25.033,
                expectedLongitude = 121.5654,
                cityName = "GhostCity",
                countryName = "GhostCountry",
                expectedMediaInstanceId = inst
            )
        )
        assertNull(dao.getPhoto(2L)!!.cityName)
    }

    @Test
    fun q32ReinsertSameGps() = runBlocking {
        seedOneAndTwo()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        val oldInstanceId = dao.getPhoto(2L)!!.mediaInstanceId

        // Delete 2 then reinsert new photo with SAME mediaId=2, SAME modified=200L, SAME GPS (25.033, 121.5654)
        syncRows(MediaAccessLevel.FULL, row(1L))
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L, modified = 200L))
        val fresh = dao.getPhoto(2L)!!
        assertTrue(fresh.mediaInstanceId > oldInstanceId)

        assertEquals(
            1,
            dao.updateIndexResultGuarded(
                mediaId = 2L,
                expectedDateModifiedSeconds = 200L,
                ocrText = "",
                ocrSearchTokens = "",
                ocrBoxesJson = "",
                categoryKey = null,
                categoryScore = 0f,
                embedding = null,
                embeddingVersion = 0,
                latitude = 25.033,
                longitude = 121.5654,
                cityName = "Fresh",
                countryName = "Taiwan",
                indexedAtMillis = 800L,
                expectedContentVersion = 1L,
                expectedMediaInstanceId = fresh.mediaInstanceId
            )
        )

        // Late geo callback from deleted oldInstanceId (same mediaId, same modified, same contentVersion=1, same GPS) affects 0 rows!
        val staleGeoRows = dao.updatePlaceGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 200L,
            expectedContentVersion = 1L,
            expectedLatitude = 25.033,
            expectedLongitude = 121.5654,
            cityName = "StaleCity",
            countryName = "StaleCountry",
            expectedMediaInstanceId = oldInstanceId
        )
        assertEquals(0, staleGeoRows)
        assertEquals("Fresh", dao.getPhoto(2L)!!.cityName)

        // Valid geo callback for new instance updates 1 row
        val freshGeoRows = dao.updatePlaceGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 200L,
            expectedContentVersion = 1L,
            expectedLatitude = 25.033,
            expectedLongitude = 121.5654,
            cityName = "台北",
            countryName = "台灣",
            expectedMediaInstanceId = fresh.mediaInstanceId
        )
        assertEquals(1, freshGeoRows)
        assertEquals("台北", dao.getPhoto(2L)!!.cityName)
    }
}
