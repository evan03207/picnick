package com.picnick.app.domain

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.EventLabelEntity
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.VisibleIndexFingerprint
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.SearchPhase
import com.picnick.app.ui.cancelAndJoinAll
import com.picnick.app.ui.displayedHighlightTerms
import com.picnick.app.ui.hasContentToClear
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class SearchPlanAPlusTest {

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
            // Already initialized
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
        ocr: String = "",
        city: String? = null,
        taken: Long = 1_700_000_000_000L + id * 1000L,
        vec: FloatArray? = floatArrayOf(1f, 0f, 0f, 0f),
        sourceType: PhotoSourceType = PhotoSourceType.CAMERA
    ) = PhotoEntity(
        mediaId = id,
        contentUri = "content://media/external/images/media/$id",
        displayName = name,
        bucketName = "Camera",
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
    fun fastCompletionUnder150ms_rendersDirectlyWithoutHintOrSlowFlash() {
        seedPhotos(photo(1L, ocr = "拉麵"))
        val observedPhases = mutableListOf<SearchPhase>()
        val collector = kotlinx.coroutines.CoroutineScope(testDispatcher).launch {
            vm.searchState.collect { observedPhases += it.phase }
        }

        val reachedEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedEncode.complete(Unit)
            releaseEncode.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        vm.submitSearch("拉麵")
        awaitCondition { reachedEncode.isCompleted }

        // Advance to 149ms (< 150ms): must remain silent SEARCHING_LIGHT
        testDispatcher.scheduler.advanceTimeBy(149L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_LIGHT, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())

        // Complete before 150ms
        releaseEncode.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        assertFalse(SearchPhase.SEARCHING_HINT in observedPhases)
        assertFalse(SearchPhase.PRELIMINARY_MATCHED in observedPhases)
        assertFalse(SearchPhase.SEARCHING_SLOW in observedPhases)
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
        collector.cancel()
    }

    @Test
    fun timeBoundaries_150msHint_399msHidesCount_400msPreliminary_1500to2999Stable_3000msSlow() {
        seedPhotos(photo(1L, ocr = "拉麵"), photo(2L, vec = floatArrayOf(0.9f, 0.1f, 0f, 0f)))

        val reachedEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedEncode.complete(Unit)
            releaseEncode.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        vm.submitSearch("拉麵")
        awaitCondition { reachedEncode.isCompleted }

        // Preliminary count callback has already fired from OCR match, but at 150ms..399ms phase MUST stay SEARCHING_HINT
        testDispatcher.scheduler.advanceTimeBy(150L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_HINT, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.isAiInferencePath)

        testDispatcher.scheduler.advanceTimeBy(249L) // total = 399ms
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_HINT, vm.searchState.value.phase)

        // At 400ms, verified preliminaryCount (1) activates PRELIMINARY_MATCHED
        testDispatcher.scheduler.advanceTimeBy(1L) // total = 400ms
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.PRELIMINARY_MATCHED, vm.searchState.value.phase)
        assertEquals(1, vm.searchState.value.preliminaryCount)

        // 1500ms..2999ms remains stable without flicker
        testDispatcher.scheduler.advanceTimeBy(1100L) // total = 1500ms
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.PRELIMINARY_MATCHED, vm.searchState.value.phase)

        testDispatcher.scheduler.advanceTimeBy(1499L) // total = 2999ms
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.PRELIMINARY_MATCHED, vm.searchState.value.phase)

        // At 3000ms, transitions to SEARCHING_SLOW while keeping preliminaryCount
        testDispatcher.scheduler.advanceTimeBy(1L) // total = 3000ms
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_SLOW, vm.searchState.value.phase)
        assertEquals(1, vm.searchState.value.preliminaryCount)

        releaseEncode.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())
    }

    @Test
    fun pureSemanticZeroPreliminaryHit_neverShowsZeroCountOrPreliminaryMatched() {
        seedPhotos(photo(1L, ocr = "", vec = floatArrayOf(1f, 0f, 0f, 0f)))

        val reachedEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedEncode.complete(Unit)
            releaseEncode.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        vm.submitSearch("貓")
        awaitCondition { reachedEncode.isCompleted }

        testDispatcher.scheduler.advanceTimeBy(450L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_HINT, vm.searchState.value.phase)
        assertNull(vm.searchState.value.preliminaryCount)

        releaseEncode.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun multiSourceDeduplication_samePhotoMatchingOcrEventAndLocation_countedOnce() = runBlocking {
        val targetTaken = 1_700_050_000_000L
        seedPhotos(
            photo(id = 10L, ocr = "聚餐發票", city = "台北", taken = targetTaken),
            photo(id = 11L, ocr = "聚餐發票", city = "台北", taken = targetTaken).copy(isVisible = false)
        )
        app.container.eventLabelDao.upsert(
            EventLabelEntity(
                eventKey = "evt_dinner",
                customTitle = "聚餐發票",
                startMillis = targetTaken - 10_000L,
                endMillis = targetTaken + 10_000L
            )
        )

        val preliminaryCounts = mutableListOf<Int>()
        val response = app.container.searchEngine.search(
            SearchFilter(query = "聚餐發票", scope = SearchScope.ALL),
            onPreliminaryCount = { preliminaryCounts += it }
        )
        assertEquals(listOf(1), preliminaryCounts)
        assertEquals(listOf(10L), response.items.map { it.photo.mediaId })
    }

    private fun engineWith(
        dao: PhotoDao,
        accessLevel: () -> MediaAccessLevel = { MediaAccessLevel.FULL }
    ) = HybridSearchEngine(
        photoDao = dao,
        embedder = embedder,
        knowledgePackManager = app.container.knowledgePackManager,
        eventLabelDao = app.container.eventLabelDao,
        isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled },
        currentAccessLevel = accessLevel
    )

    @Test
    fun pureSemantic_reportsVerifiedCountPerExistingBatch_excludingStaleRows() = runBlocking<Unit> {
        // 510 matches among 2040 photos, so matches span two 500-row verification batches
        val matchVec = floatArrayOf(1f, 0f, 0f, 0f)
        val otherVec = floatArrayOf(0f, 1f, 0f, 0f)
        seedPhotos(*(1L..2040L).map { photo(it, vec = if (it <= 510L) matchVec else otherVec) }.toTypedArray())

        val batchSizes = mutableListOf<Int>()
        val baseDao = app.container.photoDao
        val dao = object : PhotoDao by baseDao {
            override suspend fun getVisibleStamps(ids: List<Long>): List<PhotoVisibilityStamp> {
                batchSizes += ids.size
                // The newest three matches are edited, replaced and hidden before verification
                return baseDao.getVisibleStamps(ids).mapNotNull { stamp ->
                    when (stamp.mediaId) {
                        510L -> stamp.copy(contentVersion = stamp.contentVersion + 1)
                        509L -> stamp.copy(mediaInstanceId = stamp.mediaInstanceId + 10_000L)
                        508L -> null
                        else -> stamp
                    }
                }
            }
        }

        val counts = mutableListOf<Int>()
        val response = engineWith(dao).search(SearchFilter(query = "貓"), onPreliminaryCount = { counts += it })

        assertEquals(listOf(497, 507), counts)
        assertEquals("Reporting must not add verification queries", listOf(500, 10), batchSizes)
        assertEquals((507L downTo 1L).toList(), response.items.map { it.photo.mediaId })
    }

    @Test
    fun pureSemantic_singleBatchReportsBeforeL2Finalization_andCacheHitDoesNotReport() = runBlocking<Unit> {
        seedPhotos(photo(1L))
        val events = mutableListOf<String>()
        val baseDao = app.container.photoDao
        val dao = object : PhotoDao by baseDao {
            override suspend fun getVisibleStamps(ids: List<Long>): List<PhotoVisibilityStamp> {
                events += "verify"
                return baseDao.getVisibleStamps(ids)
            }
            override suspend fun getVisibleIndexFingerprint(): VisibleIndexFingerprint {
                events += "fingerprint"
                return baseDao.getVisibleIndexFingerprint()
            }
        }
        val engine = engineWith(dao)
        val filter = SearchFilter(query = "貓")

        engine.search(filter, onPreliminaryCount = { events += "count:$it" })
        assertEquals(listOf("fingerprint", "verify", "count:1", "fingerprint"), events)

        events.clear()
        val cached = engine.search(filter, onPreliminaryCount = { events += "count:$it" })
        assertEquals(listOf("fingerprint", "fingerprint"), events)
        assertEquals(listOf(1L), cached.items.map { it.photo.mediaId })
    }

    @Test
    fun existingPreliminaryCount_isOnlyReplacedByLargerVerifiedCount() = runBlocking<Unit> {
        seedPhotos(photo(1L, ocr = "拉麵"), photo(2L, vec = floatArrayOf(0.9f, 0.1f, 0f, 0f)))
        val counts = mutableListOf<Int>()
        val response = engineWith(app.container.photoDao)
            .search(SearchFilter(query = "拉麵"), onPreliminaryCount = { counts += it })
        assertEquals(listOf(1, 2), counts)
        assertEquals(setOf(1L, 2L), response.items.map { it.photo.mediaId }.toSet())
    }

    @Test
    fun pureSemantic_reportsNothingWhenAllRowsStaleOrAccessLostDuringVerification() = runBlocking<Unit> {
        seedPhotos(photo(1L), photo(2L))
        val baseDao = app.container.photoDao
        val counts = mutableListOf<Int>()

        // Every match became stale before verification
        val staleDao = object : PhotoDao by baseDao {
            override suspend fun getVisibleStamps(ids: List<Long>): List<PhotoVisibilityStamp> =
                baseDao.getVisibleStamps(ids).map { it.copy(contentVersion = it.contentVersion + 1) }
        }
        val stale = engineWith(staleDao).search(SearchFilter(query = "貓"), onPreliminaryCount = { counts += it })
        assertTrue(stale.items.isEmpty())
        assertTrue(counts.isEmpty())

        // Access is lost while the batch is being verified
        var access = MediaAccessLevel.FULL
        val revokingDao = object : PhotoDao by baseDao {
            override suspend fun getVisibleStamps(ids: List<Long>): List<PhotoVisibilityStamp> {
                val stamps = baseDao.getVisibleStamps(ids)
                access = MediaAccessLevel.NONE
                return stamps
            }
        }
        engineWith(revokingDao, accessLevel = { access })
            .search(SearchFilter(query = "貓"), onPreliminaryCount = { counts += it })
        assertEquals(MediaAccessLevel.NONE, access)
        assertTrue(counts.isEmpty())
    }

    @Test
    fun pureSemantic_viewModelShowsVerifiedCountWhileL2FinalizationIsPending() {
        seedPhotos(photo(1L))
        val fingerprintCalls = AtomicInteger(0)
        val finalizeRelease = CompletableDeferred<Unit>()
        val baseDao = app.container.photoDao
        val dao = object : PhotoDao by baseDao {
            override suspend fun getVisibleIndexFingerprint(): VisibleIndexFingerprint {
                // First call builds the cache key; the second is the L2 finalization check
                if (fingerprintCalls.incrementAndGet() == 2) finalizeRelease.await()
                return baseDao.getVisibleIndexFingerprint()
            }
        }
        ReflectionHelpers.setField(app.container, "searchEngine", engineWith(dao))

        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.preliminaryCount == 1 }
        testDispatcher.scheduler.advanceTimeBy(400L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.PRELIMINARY_MATCHED, vm.searchState.value.phase)

        finalizeRelease.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun searchStages_followWorkActuallyPerformed_andCacheHitReportsNone() = runBlocking<Unit> {
        seedPhotos(photo(1L, ocr = "車票"))
        val events = mutableListOf<String>()
        embedder.onEncodeText = {
            events += "encode"
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        val baseDao = app.container.photoDao
        val dao = object : PhotoDao by baseDao {
            override suspend fun getVisibleStamps(ids: List<Long>): List<PhotoVisibilityStamp> {
                events += "verify"
                return baseDao.getVisibleStamps(ids)
            }
        }
        val engine = engineWith(dao)
        suspend fun eventsFor(filter: SearchFilter): List<String> {
            events.clear()
            engine.search(filter, onStage = { events += it.name })
            return events.toList()
        }

        val semantic = SearchFilter(query = "貓")
        assertEquals(
            listOf(
                "PREPARING", "MATCHING_TEXT_AND_PLACE", "UNDERSTANDING_QUERY", "encode",
                "COMPARING_PHOTOS", "VERIFYING", "verify"
            ),
            eventsFor(semantic)
        )
        assertTrue("A cache hit skips every stage", eventsFor(semantic).isEmpty())

        assertEquals(
            listOf("PREPARING", "UNDERSTANDING_QUERY", "encode", "COMPARING_PHOTOS", "VERIFYING", "verify"),
            eventsFor(SearchFilter(query = "貓", scope = SearchScope.CONTENT))
        )
        assertEquals(
            listOf("PREPARING", "MATCHING_TEXT_AND_PLACE", "VERIFYING", "verify"),
            eventsFor(SearchFilter(query = "車票", scope = SearchScope.TEXT))
        )
    }

    @Test
    fun searchStage_isPublishedForCurrentSearchOnly_withoutChangingPhaseTiming() {
        seedPhotos(photo(1L))
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reached.complete(Unit)
            release.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        vm.submitSearch("貓")
        awaitCondition { reached.isCompleted }
        assertEquals(SearchStage.UNDERSTANDING_QUERY, vm.searchState.value.searchStage)
        assertEquals(SearchPhase.SEARCHING_LIGHT, vm.searchState.value.phase)

        // Editing the draft drops the stage, and the cancelled search cannot publish later ones
        vm.updateQuery("貓咪")
        assertNull(vm.searchState.value.searchStage)
        release.complete(Unit)
        testDispatcher.scheduler.runCurrent()
        assertNull(vm.searchState.value.searchStage)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)

        vm.submitSearch("貓咪")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertNull(vm.searchState.value.searchStage)
    }

    @Test
    fun nonAiPaths_textScope_modelNotReady_purePlace_and_screenshotFastPath_disableAiWording() {
        seedPhotos(
            photo(1L, ocr = "車票", city = "台北", sourceType = PhotoSourceType.CAMERA),
            photo(2L, ocr = "", sourceType = PhotoSourceType.SCREENSHOT)
        )

        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reached.complete(Unit)
            release.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        // 1. SearchScope.TEXT
        vm.setScope(SearchScope.TEXT)
        vm.submitSearch("車票")
        assertFalse(vm.searchState.value.isAiInferencePath)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        // 2. Model NotDownloaded (isReady = false)
        vm.setScope(SearchScope.ALL)
        embedder.isReady = false
        vm.submitSearch("貓")
        assertFalse(vm.searchState.value.isAiInferencePath)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        embedder.isReady = true

        // 3. Screenshot fast-path
        vm.submitSearch("截圖")
        assertFalse(vm.searchState.value.isAiInferencePath)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        // 4. Pure place fast-path (after known places learned from previous search)
        release.complete(Unit)
        vm.submitSearch("台北")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        vm.submitSearch("台北")
        assertFalse(vm.searchState.value.isAiInferencePath)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
    }

    @Test
    fun emptyResult_vs_failedAndRetry_vs_cancelledAtSlowNeverBackfills() {
        seedPhotos(photo(1L, ocr = "貓咪"))

        // Empty COMPLETED
        vm.setScope(SearchScope.TEXT)
        vm.submitSearch("不存在的文字xyz")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(vm.searchState.value.results.isEmpty())
        assertNull(vm.searchState.value.errorMessage)

        // FAILED + Retry
        vm.setScope(SearchScope.CONTENT)
        var shouldFail = true
        embedder.onEncodeText = {
            if (shouldFail) throw IllegalStateException("ONNX failure")
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.FAILED }
        assertNotNull(vm.searchState.value.errorMessage)
        assertTrue(vm.searchState.value.results.isEmpty())

        shouldFail = false
        vm.retrySearch()
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })

        // Cancel at >= 3000ms must never backfill old results or wipe a newer querySeq
        val reachedSlow = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedSlow.complete(Unit)
            releaseSlow.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        vm.submitSearch("風景")
        awaitCondition { reachedSlow.isCompleted }
        testDispatcher.scheduler.advanceTimeBy(3000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_SLOW, vm.searchState.value.phase)

        vm.cancelActiveSearch()
        val cancelledSeq = vm.searchState.value.querySeq
        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())

        // Releasing cancelled embedder call does not backfill
        releaseSlow.complete(Unit)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)
        assertEquals(cancelledSeq, vm.searchState.value.querySeq)
        assertTrue(vm.searchState.value.results.isEmpty())
    }

    @Test
    fun catDogClear_invalidatesOldGridImmediatelyDuringDebounceAndReturnsIdle() {
        seedPhotos(
            photo(1L, ocr = "貓", vec = floatArrayOf(1f, 0f, 0f, 0f)),
            photo(2L, ocr = "狗", vec = floatArrayOf(0f, 1f, 0f, 0f))
        )

        // 1. "貓" completes
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
        val callsBeforeDog = embedder.encodeCalls.get()

        // 2. S4: Type "狗" edits draft only -> old results immediately wiped, stays IDLE with 0 inferences
        vm.updateQuery("狗")
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals("狗", vm.searchState.value.draftQuery)
        assertTrue(vm.searchState.value.results.isEmpty())
        assertTrue(vm.searchState.value.inferredChips.isEmpty())
        assertTrue(vm.searchState.value.highlightTerms.isEmpty())
        assertNull(vm.searchState.value.preliminaryCount)

        // Advance 500ms -> still IDLE, no model inference triggered until explicit submit
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(callsBeforeDog, embedder.encodeCalls.get())
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)

        // 3. Clear input -> immediately IDLE, 0 extra inferences
        vm.updateQuery("")
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())
        assertEquals(callsBeforeDog, embedder.encodeCalls.get())
    }

    private fun retainedIds(): List<Long>? =
        vm.searchState.value.retained?.results?.map { it.photo.mediaId }

    private fun awaitAccessSync() = awaitCondition {
        ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")?.isCompleted == true
    }

    @Test
    fun draftEdit_keepsLastCompletedResultsSeparateFromDraft_untilSubmitOrClear() {
        seedPhotos(
            photo(1L, ocr = "貓", vec = floatArrayOf(1f, 0f, 0f, 0f)),
            photo(2L, ocr = "狗", vec = floatArrayOf(0f, 1f, 0f, 0f))
        )
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val completed = vm.searchState.value
        val callsBefore = embedder.encodeCalls.get()

        vm.updateQuery("狗")
        val retained = vm.searchState.value.retained
        assertNotNull(retained)
        assertEquals("貓", retained!!.filter.query)
        assertEquals(completed.querySeq, retained.querySeq)
        assertEquals(completed.highlightTerms, retained.highlightTerms)
        assertEquals(listOf(1L), retainedIds())
        // The live filter (used for saving albums and refining) never takes over the old query or the draft
        assertEquals("", vm.searchState.value.filter.query)
        assertTrue(vm.searchState.value.results.isEmpty())

        // Further keystrokes, including emptying the field, keep the same snapshot without searching
        vm.updateQuery("狗狗")
        vm.updateQuery("")
        testDispatcher.scheduler.advanceTimeBy(1_000L)
        testDispatcher.scheduler.runCurrent()
        assertTrue(retained === vm.searchState.value.retained)
        assertEquals(callsBefore, embedder.encodeCalls.get())

        // Submitting drops the old results at once
        vm.submitSearch("狗")
        assertEquals(SearchPhase.SEARCHING_LIGHT, vm.searchState.value.phase)
        assertNull(vm.searchState.value.retained)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(2L in vm.searchState.value.results.map { it.photo.mediaId })

        // The explicit clear empties everything
        vm.updateQuery("狗狗")
        assertNotNull(vm.searchState.value.retained)
        vm.clearSearch()
        assertNull(vm.searchState.value.retained)
        assertEquals("", vm.searchState.value.draftQuery)
    }

    @Test
    fun draftEditDuringSearch_neitherRetainsNorBackfillsTheUnfinishedRequest() {
        seedPhotos(photo(1L, ocr = "貓"))
        vm.submitSearch("貓")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reached.complete(Unit)
            release.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        vm.submitSearch("風景")
        awaitCondition { reached.isCompleted }
        vm.updateQuery("風")
        assertNull(vm.searchState.value.retained)

        release.complete(Unit)
        testDispatcher.scheduler.runCurrent()
        Thread.sleep(50)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())
        assertNull(vm.searchState.value.retained)
    }

    @Test
    fun retainedResults_dropDeletedPhotos_andDisappearWhenAccessIsRevoked() {
        provider.rows = listOf(FakeMediaRow(1L), FakeMediaRow(2L), FakeMediaRow(3L))
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        seedPhotos(photo(1L, ocr = "發票"), photo(2L, ocr = "發票"), photo(3L, ocr = "發票"))
        vm.submitSearch("發票")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }

        // Deleting from the completed grid also keeps the photo out of a later snapshot
        var deletedCallbacks = 0
        vm.removeDeletedPhotoFromIndex(3L) { deletedCallbacks++ }
        awaitCondition { deletedCallbacks == 1 }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())
        vm.updateQuery("發票 餐廳")
        assertEquals(setOf(1L, 2L), retainedIds()?.toSet())

        // Photo 2 is deleted by another app and picked up by the next sync
        provider.rows = listOf(FakeMediaRow(1L))
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = Int.MAX_VALUE)
        awaitCondition { retainedIds() == listOf(1L) }

        // Revocation hides the rest before the sync has a chance to run
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        vm.onAccessLevelObserved(MediaAccessLevel.NONE)
        assertNull(vm.searchState.value.retained)
        awaitAccessSync()
        assertNull(vm.searchState.value.retained)
        assertTrue(vm.searchState.value.results.isEmpty())
    }

    @Test
    fun rewrittenContentWithSameInstance_dropsOldHitFromResultsAndRetained() {
        provider.rows = listOf(FakeMediaRow(1L), FakeMediaRow(2L))
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        seedPhotos(photo(1L, ocr = "發票"), photo(2L, ocr = "發票"))
        vm.submitSearch("發票")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())

        provider.rows = listOf(FakeMediaRow(1L, dateModifiedSeconds = 201L), FakeMediaRow(2L))
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = Int.MAX_VALUE)
        awaitCondition { vm.searchState.value.results.map { it.photo.mediaId } == listOf(2L) }
        val rewritten = runBlocking { app.container.photoDao.getPhoto(1L) }!!
        assertEquals("Same instance, only the content changed", 1L, rewritten.mediaInstanceId)
        assertEquals(2L, rewritten.contentVersion)
        awaitAccessSync()

        vm.updateQuery("發票 餐廳")
        assertEquals(listOf(2L), retainedIds())
        provider.rows = listOf(
            FakeMediaRow(1L, dateModifiedSeconds = 201L),
            FakeMediaRow(2L, dateModifiedSeconds = 202L)
        )
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, quickStartLimit = Int.MAX_VALUE)
        awaitCondition { vm.searchState.value.retained == null }
    }

    @Test
    fun emptiedDraft_canStillBeClearedWithBack_andKeepsSubmittedHighlights() {
        seedPhotos(photo(1L, ocr = "發票"))
        assertFalse(vm.searchState.value.hasContentToClear())
        vm.submitSearch("發票")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        val submittedTerms = vm.searchState.value.highlightTerms
        assertTrue(submittedTerms.isNotEmpty())
        assertEquals(submittedTerms, vm.searchState.value.displayedHighlightTerms())

        vm.updateQuery("發")
        vm.updateQuery("")
        assertTrue(vm.searchState.value.hasContentToClear())
        assertEquals(submittedTerms, vm.searchState.value.displayedHighlightTerms())

        vm.clearSearch()
        assertFalse(vm.searchState.value.hasContentToClear())
        assertTrue(vm.searchState.value.displayedHighlightTerms().isEmpty())
    }

    @Test
    fun retainedResults_disappearImmediatelyOnPartialReselection() {
        val scanner = MediaStoreScanner(
            context = app,
            photoDao = app.container.photoDao,
            database = app.container.database,
            accessLevelProvider = { MediaAccessLevel.PARTIAL }
        )
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", scanner)
        provider.rows = listOf(FakeMediaRow(1L), FakeMediaRow(2L))
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitAccessSync()
        seedPhotos(photo(1L, ocr = "發票"), photo(2L, ocr = "發票"))
        vm.submitSearch("發票")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        vm.updateQuery("發票 餐廳")
        assertEquals(setOf(1L, 2L), retainedIds()?.toSet())

        provider.rows = listOf(FakeMediaRow(1L))
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        assertNull(vm.searchState.value.retained)
        awaitAccessSync()
        assertNull(vm.searchState.value.retained)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertEquals("發票 餐廳", vm.searchState.value.draftQuery)
    }

    @Test
    fun scopeSwitch_and_staleBackgroundCompletionNeverOverwriteNewerQuerySeq() {
        seedPhotos(photo(1L, ocr = "發票", vec = floatArrayOf(1f, 0f, 0f, 0f)))

        val reachedOld = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedOld.complete(Unit)
            releaseOld.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        // Start slow semantic search #1
        vm.submitSearch("不同詞")
        val seq1 = vm.searchState.value.querySeq
        awaitCondition { reachedOld.isCompleted }

        // Switch scope to TEXT -> cancels #1, clears results immediately, finishes #2
        vm.setScope(SearchScope.TEXT)
        val seq2 = vm.searchState.value.querySeq
        assertTrue(seq2 > seq1)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertTrue(vm.searchState.value.results.isEmpty())

        // Release old #1 job: must NEVER overwrite #2's state
        releaseOld.complete(Unit)
        testDispatcher.scheduler.runCurrent()
        assertEquals(seq2, vm.searchState.value.querySeq)
        assertEquals(SearchPhase.COMPLETED, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())
    }

    @Test
    fun permissionRevokeMidSearch_and_sameIdEditMidSearch_dropStaleResults() = runBlocking<Unit> {
        seedPhotos(
            photo(1L, ocr = "keep"),
            photo(2L, ocr = "probeB")
        )

        var access = MediaAccessLevel.FULL
        provider.rows = listOf(FakeMediaRow(1L), FakeMediaRow(2L))
        val scanner = MediaStoreScanner(
            context = app,
            photoDao = app.container.photoDao,
            database = app.container.database,
            accessLevelProvider = { access },
            onVisibilityChanged = {
                app.container.searchEngine.invalidateEmbeddingCache()
            }
        )
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)

        // 1. Permission shrink mid-search hides photo 2 before search completes
        val reachedRevoke = CompletableDeferred<Unit>()
        val releaseRevoke = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedRevoke.complete(Unit)
            releaseRevoke.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        val midRevokeTask = async {
            app.container.searchEngine.search(SearchFilter(query = "probeB", scope = SearchScope.ALL))
        }
        reachedRevoke.await()
        access = MediaAccessLevel.PARTIAL
        provider.rows = listOf(FakeMediaRow(1L))
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        releaseRevoke.complete(Unit)
        val afterRevoke = midRevokeTask.await()
        assertFalse(2L in afterRevoke.items.map { it.photo.mediaId })

        // 2. Restore FULL, then same-second edit mid-search bumps contentVersion and rejects stale hit
        access = MediaAccessLevel.FULL
        provider.rows = listOf(FakeMediaRow(1L), FakeMediaRow(2L))
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)

        val reachedEdit = CompletableDeferred<Unit>()
        val releaseEdit = CompletableDeferred<Unit>()
        embedder.onEncodeText = {
            reachedEdit.complete(Unit)
            releaseEdit.await()
            floatArrayOf(1f, 0f, 0f, 0f)
        }
        val midEditTask = async {
            app.container.searchEngine.search(SearchFilter(query = "probeB", scope = SearchScope.ALL))
        }
        reachedEdit.await()
        provider.rows = listOf(FakeMediaRow(1L), FakeMediaRow(2L, dateModifiedSeconds = 200L, sizeBytes = 200_000L, width = 2000))
        assertTrue(scanner.syncMediaStoreWithResult() is MediaSyncResult.Success)
        releaseEdit.complete(Unit)
        val afterEdit = midEditTask.await()
        assertFalse(2L in afterEdit.items.map { it.photo.mediaId })
    }

    @Test
    fun directActionSearches_sameSession_similar_and_eventCapsule_publishCompletedPhase() {
        val anchor = photo(1L, taken = 1_700_000_000_000L, vec = floatArrayOf(1f, 0f, 0f, 0f))
        val companion = photo(2L, taken = 1_700_000_500_000L, vec = floatArrayOf(0.98f, 0.1f, 0f, 0f))
        seedPhotos(anchor, companion)

        vm.openSameSession(anchor)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())

        vm.openSimilarPhotos(anchor)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(2L), vm.searchState.value.results.map { it.photo.mediaId })

        vm.openEventCapsule(
            EventCapsule(
                eventKey = "evt_test",
                title = "測試活動",
                isCustomNamed = true,
                startMillis = 1_700_000_000_000L,
                endMillis = 1_700_001_000_000L,
                dateLabel = "2023/11/14",
                locationLabel = "台北",
                photoCount = 2,
                coverUri = anchor.contentUri
            )
        )
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())
    }

    @Test
    fun overlappingQueryCancellation_doesNotClobberSecondQueryStageTimer() {
        seedPhotos(photo(1L, ocr = "測試", vec = floatArrayOf(1f, 0f, 0f, 0f)))

        val isFirstQuery = java.util.concurrent.atomic.AtomicBoolean(true)
        val q1Entered = CompletableDeferred<Unit>()
        val q1Release = CompletableDeferred<Unit>()
        val q2Entered = CompletableDeferred<Unit>()
        val q2Release = CompletableDeferred<Unit>()

        embedder.onEncodeText = {
            if (isFirstQuery.get()) {
                q1Entered.complete(Unit)
                q1Release.await()
            } else {
                q2Entered.complete(Unit)
                q2Release.await()
            }
            floatArrayOf(1f, 0f, 0f, 0f)
        }

        // Launch Query 1 and suspend inside semantic encoding
        vm.submitSearch("第一句")
        awaitCondition { q1Entered.isCompleted }

        // Immediately replace with Query 2 (cancelling Query 1 while suspended)
        isFirstQuery.set(false)
        vm.submitSearch("測試")
        awaitCondition { q2Entered.isCompleted }
        val q2Seq = vm.searchState.value.querySeq

        // Query 1's CancellationException cleanup must NOT clobber Query 2's stageTimerJob
        testDispatcher.scheduler.advanceTimeBy(150L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(q2Seq, vm.searchState.value.querySeq)
        assertEquals(SearchPhase.SEARCHING_HINT, vm.searchState.value.phase)

        testDispatcher.scheduler.advanceTimeBy(250L) // total = 400ms
        testDispatcher.scheduler.runCurrent()
        assertEquals(q2Seq, vm.searchState.value.querySeq)
        assertEquals(SearchPhase.PRELIMINARY_MATCHED, vm.searchState.value.phase)
        assertEquals(1, vm.searchState.value.preliminaryCount)

        testDispatcher.scheduler.advanceTimeBy(2600L) // total = 3000ms
        testDispatcher.scheduler.runCurrent()
        assertEquals(q2Seq, vm.searchState.value.querySeq)
        assertEquals(SearchPhase.SEARCHING_SLOW, vm.searchState.value.phase)

        q2Release.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(q2Seq, vm.searchState.value.querySeq)
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
    }

    @Test
    fun accessLossNone_clearsImmediatelyBeforeSyncFinishes_and_partialReselectionRerunsDirectAction() {
        var currentAccess = MediaAccessLevel.FULL
        val pauseHideAll = java.util.concurrent.atomic.AtomicBoolean(false)
        val hideAllEntered = CompletableDeferred<Unit>()
        val hideAllRelease = CompletableDeferred<Unit>()

        val baseDao = app.container.photoDao
        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun hideAllPhotos() {
                if (pauseHideAll.get()) {
                    hideAllEntered.complete(Unit)
                    hideAllRelease.await()
                }
                baseDao.hideAllPhotos()
            }
        }
        val customScanner = MediaStoreScanner(
            context = app,
            photoDao = wrappedDao,
            database = app.container.database,
            accessLevelProvider = { currentAccess },
            onVisibilityChanged = { ids ->
                if (ids.isNotEmpty()) {
                    com.picnick.app.ui.MediaStoreThumbFetcher.evictIds(app, ids)
                }
                app.container.searchEngine.invalidateEmbeddingCache()
            },
            onInMemoryInvalidate = {
                app.container.searchEngine.invalidateEmbeddingCache()
            }
        )
        ReflectionHelpers.setField(app.container, "mediaStoreScanner", customScanner)

        val t1 = 1_700_000_001_000L
        val t2 = 1_700_000_002_000L
        val t3 = 1_700_000_003_000L
        provider.rows = listOf(
            FakeMediaRow(1L, dateTakenMillis = t1),
            FakeMediaRow(2L, dateTakenMillis = t2),
            FakeMediaRow(3L, dateTakenMillis = t3)
        )
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, forceResync = true)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L, 2L, 3L)).size == 3 } }
        seedPhotos(
            photo(1L, ocr = "發票", taken = t1, vec = floatArrayOf(1f, 0f, 0f, 0f)),
            photo(2L, ocr = "發票", taken = t2, vec = floatArrayOf(0.96f, 0.08f, 0f, 0f)),
            photo(3L, ocr = "發票", taken = t3, vec = floatArrayOf(0.95f, 0.1f, 0f, 0f))
        )

        // Part A: Active search is cleared IMMEDIATELY on MediaAccessLevel.NONE before sync completes
        vm.submitSearch("發票")
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(3, vm.searchState.value.results.size)

        pauseHideAll.set(true)
        currentAccess = MediaAccessLevel.NONE
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        vm.onAccessLevelObserved(MediaAccessLevel.NONE)

        // Immediately (even before syncMediaStoreWithResult commits hideAllPhotos) search is cleared
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())
        assertNull(vm.searchState.value.activeHeaderTitle)
        assertFalse(vm.searchState.value.isSearching)

        awaitCondition { hideAllEntered.isCompleted }
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        hideAllRelease.complete(Unit)
        pauseHideAll.set(false)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L, 2L, 3L)).isEmpty() } }

        // Part B: PARTIAL -> PARTIAL reselection re-runs direct-action searches (EventCapsule, SameSession, Similar)
        currentAccess = MediaAccessLevel.PARTIAL
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        provider.rows = listOf(
            FakeMediaRow(1L, dateTakenMillis = t1),
            FakeMediaRow(2L, dateTakenMillis = t2),
            FakeMediaRow(3L, dateTakenMillis = t3)
        )
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L, 2L, 3L)).size == 3 } }
        seedPhotos(
            photo(1L, ocr = "發票", taken = t1, vec = floatArrayOf(1f, 0f, 0f, 0f)),
            photo(2L, ocr = "發票", taken = t2, vec = floatArrayOf(0.96f, 0.08f, 0f, 0f)),
            photo(3L, ocr = "發票", taken = t3, vec = floatArrayOf(0.95f, 0.1f, 0f, 0f))
        )

        val anchor = photo(1L, ocr = "發票", taken = t1, vec = floatArrayOf(1f, 0f, 0f, 0f))

        // B1: openSimilarPhotos (relies on savedRetryAction + activeHeaderTitle, hasActiveConstraints == false)
        vm.openSimilarPhotos(anchor)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(2L, 3L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())

        provider.rows = listOf(FakeMediaRow(1L, dateTakenMillis = t1), FakeMediaRow(3L, dateTakenMillis = t3))
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition {
            vm.searchState.value.phase == SearchPhase.COMPLETED &&
                vm.searchState.value.results.map { it.photo.mediaId } == listOf(3L)
        }
        assertFalse(2L in vm.searchState.value.results.map { it.photo.mediaId })

        // Restore [1, 2, 3] and test B2: openSameSession
        provider.rows = listOf(
            FakeMediaRow(1L, dateTakenMillis = t1),
            FakeMediaRow(2L, dateTakenMillis = t2),
            FakeMediaRow(3L, dateTakenMillis = t3)
        )
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L, 2L, 3L)).size == 3 } }
        seedPhotos(
            photo(1L, ocr = "發票", taken = t1, vec = floatArrayOf(1f, 0f, 0f, 0f)),
            photo(2L, ocr = "發票", taken = t2, vec = floatArrayOf(0.96f, 0.08f, 0f, 0f)),
            photo(3L, ocr = "發票", taken = t3, vec = floatArrayOf(0.95f, 0.1f, 0f, 0f))
        )
        vm.openSameSession(anchor)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L, 3L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())

        provider.rows = listOf(FakeMediaRow(1L, dateTakenMillis = t1), FakeMediaRow(3L, dateTakenMillis = t3))
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition {
            vm.searchState.value.phase == SearchPhase.COMPLETED &&
                vm.searchState.value.results.map { it.photo.mediaId }.toSet() == setOf(1L, 3L)
        }

        // Restore [1, 2, 3] and test B3: openEventCapsule
        provider.rows = listOf(
            FakeMediaRow(1L, dateTakenMillis = t1),
            FakeMediaRow(2L, dateTakenMillis = t2),
            FakeMediaRow(3L, dateTakenMillis = t3)
        )
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition { runBlocking { app.container.photoDao.getVisibleStamps(listOf(1L, 2L, 3L)).size == 3 } }
        seedPhotos(
            photo(1L, ocr = "發票", taken = t1, vec = floatArrayOf(1f, 0f, 0f, 0f)),
            photo(2L, ocr = "發票", taken = t2, vec = floatArrayOf(0.96f, 0.08f, 0f, 0f)),
            photo(3L, ocr = "發票", taken = t3, vec = floatArrayOf(0.95f, 0.1f, 0f, 0f))
        )
        vm.openEventCapsule(
            EventCapsule(
                eventKey = "evt_partial",
                title = "部分授權活動",
                isCustomNamed = true,
                startMillis = t1,
                endMillis = t3,
                dateLabel = "2023/11/14",
                locationLabel = "台北",
                photoCount = 3,
                coverUri = anchor.contentUri
            )
        )
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(setOf(1L, 2L, 3L), vm.searchState.value.results.map { it.photo.mediaId }.toSet())

        provider.rows = listOf(FakeMediaRow(1L, dateTakenMillis = t1), FakeMediaRow(3L, dateTakenMillis = t3))
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitCondition {
            vm.searchState.value.phase == SearchPhase.COMPLETED &&
                vm.searchState.value.results.map { it.photo.mediaId }.toSet() == setOf(1L, 3L)
        }
    }

    @Test
    fun coldStartDbOnlyCityQuery_switchesToNonAiPathViaOnSearchPathResolved() {
        val verifyEntered = CompletableDeferred<Unit>()
        val verifyRelease = CompletableDeferred<Unit>()
        val baseDao = app.container.photoDao
        val wrappedDao = object : PhotoDao by baseDao {
            override suspend fun getVisibleStamps(ids: List<Long>): List<PhotoVisibilityStamp> {
                verifyEntered.complete(Unit)
                verifyRelease.await()
                return baseDao.getVisibleStamps(ids)
            }
        }
        // Fresh HybridSearchEngine -> lastKnownPlaces is empty (cold start)
        val freshEngine = HybridSearchEngine(
            photoDao = wrappedDao,
            embedder = embedder,
            knowledgePackManager = app.container.knowledgePackManager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled }
        )
        ReflectionHelpers.setField(app.container, "searchEngine", freshEngine)

        seedPhotos(
            photo(1L, ocr = "", city = "東京", vec = floatArrayOf(1f, 0f, 0f, 0f)),
            photo(2L, ocr = "", city = "台北", vec = floatArrayOf(1f, 0f, 0f, 0f))
        )

        vm.submitSearch("東京")
        awaitCondition { verifyEntered.isCompleted }

        // Advance >= 150ms while paused after onSearchPathResolved(false)
        testDispatcher.scheduler.advanceTimeBy(160L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(SearchPhase.SEARCHING_HINT, vm.searchState.value.phase)
        assertFalse(vm.searchState.value.isAiInferencePath)
        assertEquals(0, embedder.encodeCalls.get())

        verifyRelease.complete(Unit)
        awaitCondition { vm.searchState.value.phase == SearchPhase.COMPLETED }
        assertEquals(listOf(1L), vm.searchState.value.results.map { it.photo.mediaId })
        assertEquals(0, embedder.encodeCalls.get())
    }
}
