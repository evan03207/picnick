package com.picnick.app.domain

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.AbstractCursor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.EventLabelEntity
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.ui.MediaStoreThumbFetcher
import com.picnick.app.ui.screens.GroupingGranularity
import com.picnick.app.ui.screens.TimelineGroupCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase1DataSafetyRegressionTest {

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
        @Volatile var onQueryStart: (() -> Unit)? = null
        val deleteCalls = AtomicInteger(0)

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? {
            onQueryStart?.invoke()
            if (throwSecurityException) throw SecurityException("Permission revoked")
            if (returnNullCursor) return null
            val snapshot = rows
            val failAt = failAtRowIndex
            if (failAt != null) {
                return FailingCursor(snapshot, failAt)
            }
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
            override fun getString(column: Int): String {
                val r = data[position]
                return when (column) {
                    1 -> r.displayName
                    2 -> r.bucket
                    9 -> "image/jpeg"
                    10 -> r.relativePath
                    else -> ""
                }
            }
            override fun getShort(column: Int): Short = 0
            override fun getInt(column: Int): Int {
                val r = data[position]
                return when (column) {
                    6 -> r.width
                    7 -> r.height
                    8 -> 0
                    else -> 0
                }
            }
            override fun getLong(column: Int): Long {
                val r = data[position]
                return when (column) {
                    0 -> r.id
                    3 -> r.dateTakenMillis
                    4 -> r.dateTakenMillis / 1000L
                    5 -> r.dateModifiedSeconds
                    11 -> r.sizeBytes
                    else -> 0L
                }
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

    private lateinit var baseContext: Context
    private lateinit var testContext: Context
    private lateinit var provider: FakeMediaProvider
    private lateinit var db: PicnickDatabase
    private lateinit var searchEngine: HybridSearchEngine

    @Volatile
    private var accessLevel: MediaAccessLevel = MediaAccessLevel.FULL
    private val evictedIds = mutableSetOf<Long>()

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

    private lateinit var scanner: MediaStoreScanner

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(info).get()
        testContext = ContextWrapper(baseContext)
        accessLevel = MediaAccessLevel.FULL
        evictedIds.clear()
        TimelineGroupCache.clear()

        db = Room.inMemoryDatabaseBuilder(baseContext, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        searchEngine = HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = fakeEmbedder,
            knowledgePackManager = KnowledgePackManager(baseContext),
            eventLabelDao = db.eventLabelDao()
        )

        scanner = MediaStoreScanner(
            context = testContext,
            photoDao = db.photoDao(),
            database = db,
            accessLevelProvider = { accessLevel },
            onVisibilityChanged = { ids ->
                searchEngine.invalidateEmbeddingCache()
                TimelineGroupCache.clear()
                evictedIds.addAll(ids)
            }
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(id: Long, name: String = "IMG_$id.jpg", taken: Long = 1_700_000_000_000L + id * 1000L, modified: Long = 200L) =
        FakeMediaRow(id = id, displayName = name, dateTakenMillis = taken, dateModifiedSeconds = modified)

    private suspend fun seedIndexedPhoto(
        id: Long,
        favorite: Boolean = false,
        manualCategory: String? = null,
        ocr: String = "",
        city: String? = null,
        embeddingVec: FloatArray? = null,
        embeddingVersion: Int = 0,
        indexedAt: Long = 0L,
        faceCount: Int = -1,
        modified: Long = 200L
    ) {
        db.photoDao().upsertReplace(
            listOf(
                PhotoEntity(
                    mediaId = id,
                    contentUri = "content://media/external/images/media/$id",
                    displayName = "IMG_$id.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = 1_700_000_000_000L + id * 1000L,
                    dateModifiedSeconds = modified,
                    width = 4000,
                    height = 3000,
                    isScreenshot = false,
                    isFavorite = favorite,
                    manualCategoryKey = manualCategory,
                    ocrText = ocr,
                    ocrSearchTokens = ocr.lowercase(),
                    cityName = city,
                    embedding = embeddingVec?.let { EmbeddingCodec.encode(it) },
                    embeddingVersion = embeddingVersion,
                    indexedAtMillis = indexedAt,
                    faceCount = faceCount,
                    blurScore = if (indexedAt > 0L) 0.8f else -1f,
                    qualityScore = if (indexedAt > 0L) 0.8f else 0f,
                    isVisible = true
                )
            )
        )
    }

    @Test
    fun a1_partialAuthorizationHidesAndFullRestorePreservesAllSevenFields() = runTest {
        seedIndexedPhoto(1L)
        seedIndexedPhoto(
            id = 2L,
            favorite = true,
            manualCategory = "food",
            ocr = "secret123",
            city = "Taipei",
            embeddingVec = floatArrayOf(1f, 0f, 0f, 0f),
            embeddingVersion = 2,
            indexedAt = 300L,
            faceCount = 1
        )

        // Shrink to PARTIAL [A]
        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = listOf(row(1L))
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)

        assertEquals(listOf(1L), db.photoDao().observeTimelinePhotos().first().map { it.mediaId })
        assertNull(db.photoDao().getPhoto(2L))
        assertEquals(emptyList<Long>(), searchEngine.search(SearchFilter(query = "secret123", scope = SearchScope.TEXT)).items.map { it.photo.mediaId })
        assertEquals(0, provider.deleteCalls.get())

        // Restore FULL [A, B]
        accessLevel = MediaAccessLevel.FULL
        provider.rows = listOf(row(1L), row(2L))
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)

        val restored = db.photoDao().getPhoto(2L)
        assertNotNull(restored)
        assertTrue(restored!!.isFavorite)
        assertEquals("food", restored.manualCategoryKey)
        assertEquals("secret123", restored.ocrText)
        assertEquals("Taipei", restored.cityName)
        assertEquals(2, restored.embeddingVersion)
        assertEquals(300L, restored.indexedAtMillis)
        assertEquals(1, restored.faceCount)
    }

    @Test
    fun a2_partialSwitchEmptyCompleteRevokeAndRestore() = runTest {
        seedIndexedPhoto(1L, favorite = true)
        seedIndexedPhoto(2L, favorite = true, manualCategory = "travel")

        // Partial [A]
        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = listOf(row(1L))
        scanner.syncMediaStoreWithResult()
        assertEquals(listOf(1L), db.photoDao().observeTimelinePhotos().first().map { it.mediaId })

        // Switch partial selection to [B]
        provider.rows = listOf(row(2L))
        scanner.syncMediaStoreWithResult()
        assertEquals(listOf(2L), db.photoDao().observeTimelinePhotos().first().map { it.mediaId })

        // Empty partial
        provider.rows = emptyList()
        scanner.syncMediaStoreWithResult()
        assertTrue(db.photoDao().observeTimelinePhotos().first().isEmpty())

        // Complete revoke
        accessLevel = MediaAccessLevel.NONE
        assertEquals(MediaSyncResult.PermissionDenied, scanner.syncMediaStoreWithResult())
        assertTrue(db.photoDao().observeTimelinePhotos().first().isEmpty())

        // Re-authorize FULL
        accessLevel = MediaAccessLevel.FULL
        provider.rows = listOf(row(1L), row(2L))
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        assertEquals(true, db.photoDao().getPhoto(1L)?.isFavorite)
        assertEquals(true, db.photoDao().getPhoto(2L)?.isFavorite)
        assertEquals("travel", db.photoDao().getPhoto(2L)?.manualCategoryKey)
    }

    @Test
    fun a3_bulk3688ShrinkTo10AndRestorePreservesPerIdMarksAndMetadataTables() = runTest {
        val total = 3688
        val entities = (1L..total.toLong()).map { id ->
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
                isFavorite = (id % 50L == 0L),
                manualCategoryKey = if (id % 100L == 0L) "food" else null,
                indexedAtMillis = 500L,
                isVisible = true
            )
        }
        entities.chunked(300).forEach { db.photoDao().insertIgnore(it) }
        db.smartAlbumDao().upsert(SmartAlbumEntity(id = 7L, title = "我的智慧相簿", queryText = "美食"))
        db.eventLabelDao().upsert(EventLabelEntity(eventKey = "ev_keep", customTitle = "保留活動", startMillis = 1L, endMillis = 2L))

        val allRows = (1L..total.toLong()).map { row(it) }
        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = allRows.take(10)
        scanner.syncMediaStoreWithResult()
        assertEquals(10, db.photoDao().observeTimelinePhotos().first().size)

        accessLevel = MediaAccessLevel.FULL
        provider.rows = allRows
        scanner.syncMediaStoreWithResult()
        assertEquals(total, db.photoDao().observeTimelinePhotos().first().size)

        val sampleFav = db.photoDao().getPhoto(3650L)
        val sampleCat = db.photoDao().getPhoto(3600L)
        assertTrue(sampleFav!!.isFavorite)
        assertEquals("food", sampleCat!!.manualCategoryKey)
        assertEquals("我的智慧相簿", db.smartAlbumDao().getById(7L)?.title)
        assertEquals("保留活動", db.eventLabelDao().getByKey("ev_keep")?.customTitle)
    }

    @Test
    fun a4_nullCursorSecurityExceptionMidCursorFailureAndCancelDoNotDelete() = runTest {
        seedIndexedPhoto(1L, favorite = true)
        seedIndexedPhoto(2L, favorite = true)
        provider.rows = listOf(row(1L), row(2L))

        // Null cursor (QA-27 fail-closed: hide unconfirmed rows, never delete marks)
        provider.returnNullCursor = true
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Failed)
        assertTrue(db.photoDao().observeTimelinePhotos().first().isEmpty())
        assertTrue(db.photoDao().getPhotoAnyVisibility(2L)!!.isFavorite)
        provider.returnNullCursor = false

        // Mid-cursor failure (QA-27 fail-closed: hide unconfirmed rows, never delete marks)
        provider.failAtRowIndex = 1
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Failed)
        assertTrue(db.photoDao().observeTimelinePhotos().first().isEmpty())
        assertTrue(db.photoDao().getPhotoAnyVisibility(2L)!!.isFavorite)
        provider.failAtRowIndex = null

        // SecurityException hides safely without deleting marks
        provider.throwSecurityException = true
        assertEquals(MediaSyncResult.PermissionDenied, scanner.syncMediaStoreWithResult())
        assertTrue(db.photoDao().observeTimelinePhotos().first().isEmpty())
        provider.throwSecurityException = false

        // Recovery restores everything intact
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        assertEquals(2, db.photoDao().observeTimelinePhotos().first().size)
        assertTrue(db.photoDao().getPhoto(2L)!!.isFavorite)

        // Coroutine cancellation propagates without committing
        val cancelHookStarted = CompletableDeferred<Unit>()
        val cancelRelease = CompletableDeferred<Unit>()
        scanner.beforeCommitHook = {
            cancelHookStarted.complete(Unit)
            cancelRelease.await()
        }
        provider.rows = listOf(row(1L))
        val job = async { scanner.syncMediaStoreWithResult() }
        cancelHookStarted.await()
        job.cancel(CancellationException("cancelled"))
        cancelRelease.complete(Unit)
        var cancelled = false
        try {
            job.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        scanner.beforeCommitHook = null
        assertTrue(cancelled)
        assertEquals(2, db.photoDao().observeTimelinePhotos().first().size)
    }

    @Test
    fun a5_fullScanDeletionTrueEmptyAndIdReuseIsolation() = runTest {
        seedIndexedPhoto(1L, favorite = true)
        seedIndexedPhoto(2L, favorite = true, manualCategory = "pet", ocr = "old_photo")

        // Real deletion under FULL scan
        accessLevel = MediaAccessLevel.FULL
        provider.rows = listOf(row(1L))
        scanner.syncMediaStoreWithResult()
        assertEquals(listOf(1L), db.photoDao().observeTimelinePhotos().first().map { it.mediaId })
        assertNull(db.photoDao().getPhotoAnyVisibility(2L))
        assertEquals(0, provider.deleteCalls.get())

        // Different photo reusing old ID 1 must NOT inherit old favorite/manualCategory
        provider.rows = listOf(
            row(id = 1L, name = "NEW_BRAND_PHOTO.jpg", taken = 1_800_000_000_000L, modified = 999L)
        )
        scanner.syncMediaStoreWithResult()
        val replaced = db.photoDao().getPhoto(1L)
        assertNotNull(replaced)
        assertFalse(replaced!!.isFavorite)
        assertNull(replaced.manualCategoryKey)
        assertEquals("NEW_BRAND_PHOTO.jpg", replaced.displayName)
    }

    @Test
    fun b1_staleScanCannotOverwriteNewerScan() = runTest {
        seedIndexedPhoto(1L)
        seedIndexedPhoto(2L, favorite = true)

        val staleReachedCommit = CompletableDeferred<Unit>()
        val releaseStale = CompletableDeferred<Unit>()
        var callCount = 0
        scanner.beforeCommitHook = {
            val n = synchronized(this) { ++callCount }
            if (n == 1) {
                staleReachedCommit.complete(Unit)
                releaseStale.await()
            }
        }

        // Launch stale [A]
        provider.rows = listOf(row(1L))
        val staleJob = async { scanner.syncMediaStoreWithResult() }
        staleReachedCommit.await()

        // Launch newer [A, B] which commits first
        provider.rows = listOf(row(1L), row(2L))
        val freshRes = scanner.syncMediaStoreWithResult()
        assertTrue(freshRes is MediaSyncResult.Success)

        // Release stale [A]
        releaseStale.complete(Unit)
        assertEquals(MediaSyncResult.Superseded, staleJob.await())
        scanner.beforeCommitHook = null

        assertEquals(setOf(1L, 2L), db.photoDao().observeTimelinePhotos().first().map { it.mediaId }.toSet())
        assertTrue(db.photoDao().getPhoto(2L)!!.isFavorite)
    }

    @Test
    fun b2_revokedDiskThumbnailCannotBeReadEvenAfterStaleFullScan() = runTest {
        seedIndexedPhoto(1L)
        seedIndexedPhoto(2L, favorite = true)

        // Pre-warm disk thumbnail for B (mediaId=2)
        val cacheDir = File(baseContext.cacheDir, "thumb_256_cache").apply { mkdirs() }
        val thumbFile = File(cacheDir, "t_2_256.jpg")
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        FileOutputStream(thumbFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        bmp.recycle()
        assertTrue(thumbFile.exists())

        val staleReached = CompletableDeferred<Unit>()
        val releaseStale = CompletableDeferred<Unit>()
        var count = 0
        scanner.beforeCommitHook = {
            val n = synchronized(this) { ++count }
            if (n == 1) {
                staleReached.complete(Unit)
                releaseStale.await()
            }
        }

        // Stale FULL [A, B]
        accessLevel = MediaAccessLevel.FULL
        provider.rows = listOf(row(1L), row(2L))
        val staleJob = async { scanner.syncMediaStoreWithResult() }
        staleReached.await()

        // Revoke to PARTIAL [A]
        accessLevel = MediaAccessLevel.PARTIAL
        provider.rows = listOf(row(1L))
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)

        // Release stale FULL
        releaseStale.complete(Unit)
        assertEquals(MediaSyncResult.Superseded, staleJob.await())
        scanner.beforeCommitHook = null

        // Verify B is hidden everywhere and disk thumb fetcher rejects it
        assertEquals(listOf(1L), db.photoDao().observeTimelinePhotos().first().map { it.mediaId })
        assertNull(db.photoDao().getPhoto(2L))

        val fetcher = MediaStoreThumbFetcher(
            context = baseContext,
            uri = Uri.parse("content://media/external/images/media/2"),
            mediaId = 2L,
            targetPx = 256,
            cacheDir = cacheDir,
            isMediaVisible = { id -> db.photoDao().isPhotoVisible(id) }
        )
        assertNull(fetcher.fetch())
        assertFalse(thumbFile.exists())
    }

    @Test
    fun b3_equalCountSwapInvalidatesTimelineKeyAndSearchEmbeddingMatrix() = runTest {
        val vec = floatArrayOf(1f, 0f, 0f, 0f)
        seedIndexedPhoto(1L, embeddingVec = vec, embeddingVersion = 2, indexedAt = 100L)
        seedIndexedPhoto(2L, embeddingVec = vec, embeddingVersion = 2, indexedAt = 100L)

        val rowsAB = db.photoDao().observeTimelinePhotos().first()
        val keyAB = TimelineGroupCache.key(rowsAB, GroupingGranularity.MONTH)

        val firstSearch = searchEngine.search(SearchFilter(query = "拉麵", scope = SearchScope.CONTENT))
        assertEquals(setOf(1L, 2L), firstSearch.items.map { it.photo.mediaId }.toSet())

        // Swap B(2) -> C(3) keeping count=2, same version, same vector
        db.photoDao().deleteByIds(listOf(2L))
        seedIndexedPhoto(3L, embeddingVec = vec, embeddingVersion = 2, indexedAt = 100L)

        val rowsAC = db.photoDao().observeTimelinePhotos().first()
        val keyAC = TimelineGroupCache.key(rowsAC, GroupingGranularity.MONTH)
        assertNotEquals(keyAB, keyAC)

        val secondSearch = searchEngine.search(SearchFilter(query = "拉麵", scope = SearchScope.CONTENT))
        assertEquals(setOf(1L, 3L), secondSearch.items.map { it.photo.mediaId }.toSet())

        // Late index write for removed/hidden B updates 0 rows
        val updated = db.photoDao().updateIndexResultGuarded(
            mediaId = 2L,
            expectedDateModifiedSeconds = 200L,
            ocrText = "ghost",
            ocrSearchTokens = "ghost",
            ocrBoxesJson = "",
            categoryKey = null,
            categoryScore = 0f,
            embedding = null,
            embeddingVersion = 0,
            latitude = null,
            longitude = null,
            cityName = null,
            countryName = null,
            indexedAtMillis = 999L
        )
        assertEquals(0, updated)
    }

    @Test
    fun c1_c2_overwriteImmediatelyClearsDerivedDataAndPreservesUserMarks() = runTest {
        seedIndexedPhoto(
            id = 10L,
            favorite = true,
            manualCategory = "food",
            ocr = "secret123",
            city = "Taipei",
            embeddingVec = floatArrayOf(1f, 0f, 0f, 0f),
            embeddingVersion = 2,
            indexedAt = 300L,
            faceCount = 1,
            modified = 200L
        )

        // C1: Detect external overwrite (dateModifiedSeconds 200 -> 250)
        provider.rows = listOf(row(10L, modified = 250L))
        scanner.syncMediaStoreWithResult()

        assertEquals(emptyList<Long>(), searchEngine.search(SearchFilter(query = "secret123", scope = SearchScope.TEXT)).items.map { it.photo.mediaId })
        assertEquals(emptyList<Long>(), searchEngine.search(SearchFilter(query = "secret123", scope = SearchScope.ALL)).items.map { it.photo.mediaId })

        val afterReset = db.photoDao().getPhoto(10L)!!
        assertEquals("", afterReset.ocrText)
        assertNull(afterReset.cityName)
        assertNull(afterReset.embedding)
        assertEquals(0, afterReset.embeddingVersion)
        assertEquals(0L, afterReset.indexedAtMillis)
        assertEquals(-1, afterReset.faceCount)
        assertTrue(afterReset.isFavorite)
        assertEquals("food", afterReset.manualCategoryKey)

        // C2: 3 consecutive failures keep old data absent; retry succeeds with new OCR
        repeat(3) {
            assertEquals(1, db.photoDao().incrementIndexErrorGuarded(10L, 250L, expectedContentVersion = 2L))
        }
        assertEquals(1, db.photoDao().countFailedIndex())
        assertEquals("", db.photoDao().getPhoto(10L)!!.ocrText)

        db.photoDao().resetFailedIndex()
        val ok = db.photoDao().updateIndexResultGuarded(
            mediaId = 10L,
            expectedDateModifiedSeconds = 250L,
            ocrText = "fresh_text_999",
            ocrSearchTokens = "fresh_text_999",
            ocrBoxesJson = "",
            categoryKey = "document",
            categoryScore = 0.8f,
            embedding = EmbeddingCodec.encode(floatArrayOf(0f, 1f, 0f, 0f)),
            embeddingVersion = 2,
            latitude = null,
            longitude = null,
            cityName = null,
            countryName = null,
            indexedAtMillis = 900L,
            faceCount = 0,
            blurScore = 0.9f,
            qualityScore = 0.9f,
            expectedContentVersion = 2L
        )
        assertEquals(1, ok)
        assertEquals(listOf(10L), searchEngine.search(SearchFilter(query = "fresh_text_999", scope = SearchScope.TEXT)).items.map { it.photo.mediaId })
        assertEquals(emptyList<Long>(), searchEngine.search(SearchFilter(query = "secret123", scope = SearchScope.TEXT)).items.map { it.photo.mediaId })
        assertTrue(db.photoDao().getPhoto(10L)!!.isFavorite)
        assertEquals("food", db.photoDao().getPhoto(10L)!!.manualCategoryKey)
    }

    @Test
    fun c3_staleIndexWriteAndErrorCallbackDoNotCorruptNewerVersion() = runTest {
        seedIndexedPhoto(id = 20L, favorite = true, modified = 500L)

        // Newer version (500) already completed
        val v2Write = db.photoDao().updateIndexResultGuarded(
            mediaId = 20L,
            expectedDateModifiedSeconds = 500L,
            ocrText = "version2_ocr",
            ocrSearchTokens = "version2_ocr",
            ocrBoxesJson = "",
            categoryKey = "travel",
            categoryScore = 0.9f,
            embedding = null,
            embeddingVersion = 0,
            latitude = null,
            longitude = null,
            cityName = "Tainan",
            countryName = "Taiwan",
            indexedAtMillis = 1000L
        )
        assertEquals(1, v2Write)

        // Stale version (400) arrives late with success & error callbacks
        val staleWrite = db.photoDao().updateIndexResultGuarded(
            mediaId = 20L,
            expectedDateModifiedSeconds = 400L,
            ocrText = "stale_v1_ocr",
            ocrSearchTokens = "stale_v1_ocr",
            ocrBoxesJson = "",
            categoryKey = "pet",
            categoryScore = 0.5f,
            embedding = null,
            embeddingVersion = 0,
            latitude = null,
            longitude = null,
            cityName = "OldCity",
            countryName = "OldCountry",
            indexedAtMillis = 500L
        )
        val staleError = db.photoDao().incrementIndexErrorGuarded(20L, 400L)

        assertEquals(0, staleWrite)
        assertEquals(0, staleError)

        val finalRow = db.photoDao().getPhoto(20L)!!
        assertEquals("version2_ocr", finalRow.ocrText)
        assertEquals("Tainan", finalRow.cityName)
        assertEquals(0, finalRow.indexErrorCount)
        assertEquals(1000L, finalRow.indexedAtMillis)
    }
}
