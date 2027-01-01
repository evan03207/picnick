package com.picnick.app.domain

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.AbstractCursor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import coil.imageLoader
import coil.memory.MemoryCache
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.MediaSyncRow
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.SyncMetadataEntity
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.ui.MediaStoreThumbFetcher
import com.picnick.app.ui.screens.PhotoDetailScreen
import com.picnick.app.ui.screens.TimelineGroupCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class Phase1Round2RegressionTest {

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
        @Volatile var returnNullCursor: Boolean = false
        @Volatile var throwSecurityException: Boolean = false
        @Volatile var failAtRowIndex: Int? = null
        val deleteCalls = AtomicInteger(0)

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? {
            if (throwSecurityException) throw SecurityException("Permission revoked")
            if (returnNullCursor) return null
            val snapshot = rows
            val failAt = failAtRowIndex
            if (failAt != null) return FailingCursor(snapshot, failAt)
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

        private class FailingCursor(
            private val data: List<FakeMediaRow>,
            private val failAt: Int
        ) : AbstractCursor() {
            override fun getCount(): Int = data.size
            override fun getColumnNames(): Array<String> = COLUMNS
            override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                if (newPosition == failAt) throw IllegalStateException("Mid-cursor read failure")
                return true
            }
            override fun getString(column: Int): String = when (column) {
                1 -> data[position].displayName
                2 -> data[position].bucket
                9 -> "image/jpeg"
                10 -> data[position].relativePath
                else -> ""
            }
            override fun getShort(column: Int): Short = 0
            override fun getInt(column: Int): Int = when (column) {
                6 -> data[position].width
                7 -> data[position].height
                else -> 0
            }
            override fun getLong(column: Int): Long = when (column) {
                0 -> data[position].id
                3 -> data[position].dateTakenMillis
                4 -> data[position].dateTakenMillis / 1000L
                5 -> data[position].dateModifiedSeconds
                11 -> data[position].sizeBytes
                else -> 0L
            }
            override fun getFloat(column: Int): Float = 0f
            override fun getDouble(column: Int): Double = 0.0
            override fun isNull(column: Int): Boolean = false
        }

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
    }

    private fun connect() {
        searchEngine = HybridSearchEngine(dao, fakeEmbedder, KnowledgePackManager(baseContext), db.eventLabelDao())
        scanner = MediaStoreScanner(
            context = testContext,
            photoDao = dao,
            database = db,
            accessLevelProvider = { accessLevel },
            onVisibilityChanged = {
                searchEngine.invalidateEmbeddingCache()
                TimelineGroupCache.clear()
            }
        )
    }

    private fun diskDb(name: String) =
        Room.databaseBuilder(baseContext, PicnickDatabase::class.java, name).allowMainThreadQueries().build()

    private fun reopen(name: String) {
        db.close()
        db = diskDb(name)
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

    private suspend fun seedB() {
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
                    contentVersion = 1L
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
                    cityName = "OldTown",
                    countryName = "OldCountry",
                    latitude = 25.0,
                    longitude = 121.0,
                    embedding = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                    embeddingVersion = 2,
                    indexedAtMillis = 300L,
                    faceCount = 1,
                    blurScore = 0.8f,
                    qualityScore = 0.8f,
                    fileSizeBytes = 100_000L,
                    isVisible = true,
                    contentVersion = 1L
                )
            )
        )
    }

    private suspend fun ids() = dao.observeTimelinePhotos().first().map { it.mediaId }.sorted()

    private suspend fun hits(term: String) =
        searchEngine.search(SearchFilter(query = term, scope = SearchScope.TEXT)).items.map { it.photo.mediaId }

    private suspend fun syncRows(level: MediaAccessLevel, vararg rows: FakeMediaRow) {
        accessLevel = level
        provider.rows = rows.toList()
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
    }

    @Test
    fun a2StartupBeforeSync() = runBlocking {
        val name = "start-" + UUID.randomUUID() + ".db"
        reopen(name)
        seedB()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        // Shrink permission offline before reopening DB + scanner
        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = listOf(row(1L))
        reopen(name)

        // Immediately after startup BEFORE sync completes, B must NOT be visible
        assertFalse(2L in ids())
        assertTrue(hits("probeB").isEmpty())

        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        assertEquals(listOf(1L), ids())

        // Restoring FULL brings B back with user marks preserved
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        val restored = dao.getPhoto(2L)!!
        assertTrue(restored.isFavorite)
        assertEquals("food", restored.manualCategoryKey)
    }

    @Test
    fun a2Reopen() = runBlocking {
        val name = "audit-" + UUID.randomUUID() + ".db"
        reopen(name)
        seedB()
        syncRows(MediaAccessLevel.PARTIAL, row(1L))
        reopen(name)
        assertEquals(listOf(1L), ids())
        assertTrue(hits("probeB").isEmpty())

        syncRows(MediaAccessLevel.PARTIAL, row(2L))
        assertEquals(listOf(2L), ids())

        accessLevel = MediaAccessLevel.NONE
        assertEquals(MediaSyncResult.PermissionDenied, scanner.syncMediaStoreWithResult())
        reopen(name)
        assertTrue(ids().isEmpty())

        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        assertEquals("food", dao.getPhoto(2L)!!.manualCategoryKey)
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
    }

    @Test
    fun a4NullOnShrink() = runBlocking {
        verifyFailedShrink(midCursor = false)
    }

    @Test
    fun a4CursorOnShrink() = runBlocking {
        verifyFailedShrink(midCursor = true)
    }

    private suspend fun verifyFailedShrink(midCursor: Boolean) {
        seedB()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))

        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = listOf(row(1L), row(3L))
        if (midCursor) provider.failAtRowIndex = 1 else provider.returnNullCursor = true

        val result = scanner.syncMediaStoreWithResult()
        assertTrue(result is MediaSyncResult.Failed)
        // Fail-closed: B must NOT leak, C must NOT be partially inserted, B's marks stay preserved
        assertFalse(2L in ids())
        assertTrue(hits("probeB").isEmpty())
        assertTrue(dao.getPhotoAnyVisibility(2L)!!.isFavorite)
        assertNull(dao.getPhotoAnyVisibility(3L))

        provider.failAtRowIndex = null
        provider.returnNullCursor = false
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        assertEquals(listOf(1L, 3L), ids())
    }

    @Test
    fun a5ReuseSameName() = runBlocking {
        seedB()
        syncRows(MediaAccessLevel.PARTIAL, row(1L))
        syncRows(
            MediaAccessLevel.FULL,
            row(1L),
            row(
                id = 2L,
                name = "IMG_2.jpg",
                taken = 1_800_000_000_000L,
                modified = 400L,
                bucket = "Other",
                width = 500,
                height = 500,
                relativePath = "Pictures/Other/",
                sizeBytes = 888_888L
            )
        )
        val x = dao.getPhoto(2L)!!
        assertFalse(x.isFavorite)
        assertNull(x.manualCategoryKey)
        assertEquals("", x.ocrText)
    }

    @Test
    fun b1ChangedAccessDuringQuery() = runBlocking {
        seedB()
        provider.rows = listOf(row(1L), row(2L))
        scanner.beforeCommitHook = {
            accessLevel = MediaAccessLevel.PARTIAL
            provider.rows = listOf(row(1L))
        }
        assertEquals(MediaSyncResult.Superseded, scanner.syncMediaStoreWithResult())
        assertFalse(2L in ids())
        assertTrue(dao.getPhotoAnyVisibility(2L)!!.isFavorite)
    }

    @Test
    fun b1AfterGuard() = runBlocking {
        seedB()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val newer = CompletableDeferred<Unit>()
        val underlying = dao
        val wrapped = object : PhotoDao by underlying {
            override suspend fun getMediaSyncRows(): List<MediaSyncRow> {
                if (entered.complete(Unit)) resume.await()
                return underlying.getMediaSyncRows()
            }
        }
        val s = MediaStoreScanner(testContext, wrapped, db, { accessLevel })
        provider.rows = listOf(row(1L))
        val staleJob = async { s.syncMediaStoreWithResult() }
        withTimeout(5000) { entered.await() }

        provider.rows = listOf(row(1L), row(2L))
        s.beforeCommitHook = { newer.complete(Unit) }
        val freshJob = async { s.syncMediaStoreWithResult() }
        try {
            withTimeout(5000) { newer.await() }
        } finally {
            resume.complete(Unit)
        }
        val oldRes = staleJob.await()
        val freshRes = freshJob.await()
        assertEquals(MediaSyncResult.Superseded, oldRes)
        assertTrue(freshRes is MediaSyncResult.Success)
        assertEquals(listOf(1L, 2L), ids())
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
    }

    @Test
    fun b2CoilHot() {
        val app = baseContext as PicnickApp
        // Reset global singleton so Robolectric's per-test ShadowSQLiteConnection table has a live DB pointer
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        app.onCreate()
        coil.Coil.setImageLoader(app.newImageLoader())
        val loader = app.imageLoader
        val key = MemoryCache.Key("thumb_256_2")
        val cache = loader.memoryCache!!
        val sh = Shadows.shadowOf(app)
        sh.grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        provider.rows = listOf(row(1L), row(2L))
        val c = app.container
        runBlocking { assertTrue(c.mediaStoreScanner.syncMediaStoreWithResult() is MediaSyncResult.Success) }

        cache[key] = MemoryCache.Value(Bitmap.createBitmap(256, 256, Bitmap.Config.RGB_565))
        assertNotNull(cache[key])

        sh.denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        sh.grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        provider.rows = listOf(row(1L))
        runBlocking {
            assertTrue(c.mediaStoreScanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
            assertFalse(c.photoDao.isPhotoVisible(2L))
        }

        val request = ImageRequest.Builder(app)
            .data("content://media/external/images/media/2")
            .size(256)
            .memoryCacheKey("thumb_256_2")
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
        c.database.close()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
    }

    @Test
    fun b2DetailClose() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            val photo = runBlocking {
                seedB()
                dao.getPhoto(2L)
            }
            val flow = MutableStateFlow(photo)
            var closed = 0
            activity.setContent {
                PhotoDetailScreen(
                    photoIds = listOf(2L),
                    initialPhotoId = 2L,
                    loadPhoto = { flow },
                    onBack = { closed++ },
                    onToggleFavorite = {},
                    onDeletedConfirmed = {}
                )
            }
            val loop = Shadows.shadowOf(Looper.getMainLooper())
            loop.idleFor(700, TimeUnit.MILLISECONDS)
            assertEquals(0, closed)
            runBlocking {
                syncRows(MediaAccessLevel.PARTIAL, row(1L))
                flow.value = dao.getPhoto(2L)
            }
            loop.idleFor(700, TimeUnit.MILLISECONDS)
            assertEquals(1, closed)
        } finally {
            runCatching { controller.pause().stop().destroy() }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    @Config(shadows = [SlowThumbShadow::class])
    fun b3LateThumb() = runBlocking {
        seedB()
        val dir = File(baseContext.cacheDir, "thumb_256_cache").apply { mkdirs() }
        val fetcher = MediaStoreThumbFetcher(
            baseContext,
            Uri.parse(dao.getPhoto(2L)!!.contentUri),
            2L,
            256,
            dir
        ) { dao.isPhotoVisible(it) }
        val pending = async(Dispatchers.IO) { fetcher.fetch() }
        try {
            check(SlowThumbShadow.arrived.await(5, TimeUnit.SECONDS))
            syncRows(MediaAccessLevel.PARTIAL, row(1L), row(3L))
            MediaStoreThumbFetcher.evictIds(baseContext, setOf(2L))
            assertFalse(dao.isPhotoVisible(2L))
        } finally {
            SlowThumbShadow.release.countDown()
        }
        val result = pending.await()
        assertNull(result)
        assertFalse(File(dir, "t_2_256.jpg").exists())
    }

    @Test
    fun b3SearchInFlight() = runBlocking {
        seedB()
        val reached = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val blockingEmbedder = object : MultimodalEmbedder by fakeEmbedder {
            override suspend fun encodeText(query: String): FloatArray {
                reached.complete(Unit)
                resume.await()
                return floatArrayOf(1f, 0f, 0f, 0f)
            }
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray =
                encodeText(query)
        }
        searchEngine = HybridSearchEngine(dao, blockingEmbedder, KnowledgePackManager(baseContext), db.eventLabelDao())
        val job = async { searchEngine.search(SearchFilter(query = "probeB", scope = SearchScope.ALL)) }
        try {
            withTimeout(5000) { reached.await() }
            syncRows(MediaAccessLevel.PARTIAL, row(1L), row(3L))
        } finally {
            resume.complete(Unit)
        }
        val resultIds = job.await().items.map { it.photo.mediaId }
        assertFalse(2L in resultIds)
    }

    @Test
    fun c1SameSecondAndTimestampRollback() = runBlocking {
        seedB()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        // Same modified second (200L), size & width changed
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L, sizeBytes = 200_000L, width = 2000))
        assertTrue(hits("probeB").isEmpty())
        assertEquals(2L, dao.getPhoto(2L)!!.contentVersion)
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
        assertEquals("food", dao.getPhoto(2L)!!.manualCategoryKey)

        // Write fresh v2, then test timestamp rollback (200 -> 150)
        assertEquals(
            1,
            dao.updateIndexResultGuarded(
                2L, 200L, "v2word", "v2word", "", "doc", 0.9f, null, 0, null, null, null, null, 500L,
                expectedContentVersion = 2L
            )
        )
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L, modified = 150L, sizeBytes = 200_000L, width = 2000))
        assertTrue(hits("v2word").isEmpty())
        assertEquals(3L, dao.getPhoto(2L)!!.contentVersion)
        assertTrue(dao.getPhoto(2L)!!.isFavorite)
    }

    /** 同一修改秒、相同大小與尺寸，只有拍攝時間不同的替換。 */
    @Test
    fun c1SameSecondSameSizeReplacement_dropsOldDerivedDataOnce_andKeepsUserMarks() = runBlocking {
        seedB()
        syncRows(MediaAccessLevel.PARTIAL, row(1L), row(2L))
        assertEquals(listOf(2L), hits("probeB"))

        val replacement = row(2L, taken = 1_700_000_007_000L)
        syncRows(MediaAccessLevel.PARTIAL, row(1L), replacement)
        val replaced = dao.getPhoto(2L)!!
        assertEquals("", replaced.ocrText)
        assertNull(replaced.embedding)
        assertNull(replaced.cityName)
        assertEquals(0L, replaced.indexedAtMillis)
        assertEquals(2L, replaced.contentVersion)
        assertEquals(1_700_000_007_000L, replaced.dateTakenMillis)
        assertTrue(hits("probeB").isEmpty())
        assertTrue(replaced.isFavorite)
        assertEquals("food", replaced.manualCategoryKey)
        assertEquals("Other photos are untouched", 1L, dao.getPhoto(1L)!!.contentVersion)

        // 舊身分的縮圖請求不可再取得圖片
        val staleThumb = MediaStoreThumbFetcher(
            context = baseContext,
            uri = Uri.parse(replaced.contentUri),
            mediaId = 2L,
            targetPx = 256,
            cacheDir = File(baseContext.cacheDir, "thumb_256_cache"),
            isMediaVisible = { dao.isPhotoVisible(it) },
            expectedMediaInstanceId = replaced.mediaInstanceId,
            expectedContentVersion = 1L,
            getMediaStamp = { dao.getPhotoVisibilityStamp(it) }
        )
        assertNull(staleThumb.fetch())

        // 沒有再次替換就不再重設
        syncRows(MediaAccessLevel.PARTIAL, row(1L), replacement)
        assertEquals(2L, dao.getPhoto(2L)!!.contentVersion)
    }

    @Test
    fun c1TakenTimePrecisionOrTimeZoneShift_isNotAReplacement() = runBlocking {
        seedB()
        for (taken in listOf(1_700_000_002_345L, 1_700_000_002_000L + 3_600_000L)) {
            syncRows(MediaAccessLevel.FULL, row(1L), row(2L, taken = taken))
            assertEquals("$taken", 1L, dao.getPhoto(2L)!!.contentVersion)
            assertEquals(listOf(2L), hits("probeB"))
        }
    }

    @Test
    fun c1FailureWhileApplyingReplacement_rollsBackCompletely_andRetrySucceeds() = runBlocking {
        seedB()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        val underlying = dao
        val failing = object : PhotoDao by underlying {
            override suspend fun saveSyncMetadata(meta: SyncMetadataEntity) {
                throw IllegalStateException("disk full")
            }
        }
        provider.rows = listOf(row(1L), row(2L, taken = 1_700_000_007_000L))
        val failure = runCatching {
            MediaStoreScanner(testContext, failing, db, { accessLevel }).syncMediaStoreWithResult()
        }.exceptionOrNull()
        assertEquals("disk full", failure?.message)

        val kept = dao.getPhoto(2L)!!
        assertEquals("probeB", kept.ocrText)
        assertNotNull(kept.embedding)
        assertEquals(1L, kept.contentVersion)
        assertEquals(1_700_000_002_000L, kept.dateTakenMillis)
        assertTrue(kept.isFavorite)

        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        val replaced = dao.getPhoto(2L)!!
        assertEquals("", replaced.ocrText)
        assertEquals(2L, replaced.contentVersion)
        assertTrue(replaced.isFavorite)
        assertEquals(0, provider.deleteCalls.get())
    }

    @Test
    fun c3SameSecondLateWrite() = runBlocking {
        seedB()
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L))
        // Content changed within same second 200L -> contentVersion bumped 1 -> 2
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L, sizeBytes = 200_000L, width = 2000))

        // New worker (v2) writes first
        val newWrite = dao.updateIndexResultGuarded(
            2L, 200L, "current", "current", "box", "cat", 0.5f, byteArrayOf(1, 2), 2, 1.0, 1.0, "City", "Country", 500L,
            1, 0.4f, 0.5f, expectedContentVersion = 2L
        )
        assertEquals(1, newWrite)

        // Stale worker (v1, same modified second 200L!) arrives late
        val staleWrite = dao.updateIndexResultGuarded(
            2L, 200L, "oldword", "oldword", "box", "cat", 0.5f, byteArrayOf(1, 2), 2, 1.0, 1.0, "Old", "Old", 400L,
            1, 0.4f, 0.5f, expectedContentVersion = 1L
        )
        val staleError = dao.incrementIndexErrorGuarded(2L, 200L, expectedContentVersion = 1L)
        assertEquals(0, staleWrite)
        assertEquals(0, staleError)
        assertEquals("current", dao.getPhoto(2L)!!.ocrText)
        assertTrue(hits("oldword").isEmpty())
    }

    @Test
    fun c3LateGeo() = runBlocking {
        seedB()
        // Old worker snapshot (v1, mod=200, lat=25.0, lon=121.0)
        syncRows(MediaAccessLevel.FULL, row(1L), row(2L, modified = 250L))
        dao.updateIndexResultGuarded(
            2L, 250L, "current", "current", "box", "cat", 0.5f, null, 0, 24.0, 120.5, "City", "Country", 500L,
            expectedContentVersion = 2L
        )

        // Stale geo write-back must affect 0 rows
        val staleRows = dao.updatePlaceGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 200L,
            expectedContentVersion = 1L,
            expectedLatitude = 25.0,
            expectedLongitude = 121.0,
            cityName = "priorCity",
            countryName = "priorCountry"
        )
        assertEquals(0, staleRows)
        assertEquals("City", dao.getPhoto(2L)!!.cityName)

        // Changed coordinate must also affect 0 rows
        val wrongCoordRows = dao.updatePlaceGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 250L,
            expectedContentVersion = 2L,
            expectedLatitude = 99.0,
            expectedLongitude = 99.0,
            cityName = "Wrong",
            countryName = "Wrong"
        )
        assertEquals(0, wrongCoordRows)

        // Exact matching current version & coords succeeds once
        val validRows = dao.updatePlaceGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 250L,
            expectedContentVersion = 2L,
            expectedLatitude = 24.0,
            expectedLongitude = 120.5,
            cityName = "Taichung",
            countryName = "Taiwan"
        )
        assertEquals(1, validRows)
        assertEquals("Taichung", dao.getPhoto(2L)!!.cityName)
    }

    @Test
    fun olderBranchLogic() {
        val old = Build.VERSION.SDK_INT
        val sh = Shadows.shadowOf(baseContext as Application)
        try {
            for (v in listOf(32, 33)) {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", v)
                val permission = if (v == 32) Manifest.permission.READ_EXTERNAL_STORAGE else Manifest.permission.READ_MEDIA_IMAGES
                sh.grantPermissions(permission)
                assertEquals(MediaAccessLevel.FULL, MediaStoreScanner.resolveMediaAccessLevel(baseContext))
                sh.denyPermissions(permission)
                assertEquals(MediaAccessLevel.NONE, MediaStoreScanner.resolveMediaAccessLevel(baseContext))
            }
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", old)
        }
    }
}
