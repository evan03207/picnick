package com.picnick.app.domain

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.SmartAlbumEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchEngineSyntaxTest {

    private lateinit var db: PicnickDatabase
    private lateinit var searchEngine: HybridSearchEngine

    private val fakeEmbedder = object : MultimodalEmbedder {
        override val isReady: Boolean = false
        override val config: ModelConfig = ModelConfig()
        override val lastError: String? = null
        override suspend fun ensureLoaded(): Boolean = false
        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
        override suspend fun encodeText(query: String): FloatArray? = null
        override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val knowledgePackManager = KnowledgePackManager(context)
        searchEngine = HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = fakeEmbedder,
            knowledgePackManager = knowledgePackManager,
            eventLabelDao = db.eventLabelDao()
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun flexibleDateParsing_supportsOneMonthToNineYearsInLocalTimezone() = runTest {
        val photos = listOf(
            samplePhoto(1L, dateTakenMillis = localMillis(2017, 12, 31, 23, 59, 59, 999)),
            samplePhoto(2L, dateTakenMillis = localMillis(2018, 1, 1, 0, 0, 0, 0)),
            samplePhoto(3L, dateTakenMillis = localMillis(2026, 7, 31, 23, 59, 59, 999)),
            samplePhoto(4L, dateTakenMillis = localMillis(2026, 8, 1, 0, 0, 0, 0)),
            samplePhoto(5L, dateTakenMillis = localMillis(2026, 8, 31, 23, 59, 59, 999)),
            samplePhoto(6L, dateTakenMillis = localMillis(2026, 9, 1, 0, 0, 0, 0)),
            samplePhoto(7L, dateTakenMillis = localMillis(2026, 12, 31, 23, 59, 59, 999)),
            samplePhoto(8L, dateTakenMillis = localMillis(2027, 1, 1, 0, 0, 0, 0))
        )
        db.photoDao().insertIgnore(photos)

        // Minimum 1-month window in local timezone
        val oneMonth = searchEngine.search(SearchFilter(query = "時間:2026-08~2026-08"))
        assertEquals(setOf(4L, 5L), oneMonth.items.map { it.photo.mediaId }.toSet())

        // Maximum 9-year window (2018-01 .. 2026-12) in local timezone
        val nineYears = searchEngine.search(SearchFilter(query = "時間:2018-01~2026-12"))
        assertEquals(setOf(2L, 3L, 4L, 5L, 6L, 7L), nineYears.items.map { it.photo.mediaId }.toSet())
    }

    @Test
    fun typePrefixParsing_filtersCameraDownloadedAndScreenshot() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(10L, sourceType = PhotoSourceType.CAMERA, bucketName = "Camera"),
                samplePhoto(20L, sourceType = PhotoSourceType.DOWNLOADED, bucketName = "LINE"),
                samplePhoto(30L, sourceType = PhotoSourceType.SCREENSHOT, bucketName = "Screenshots", isScreenshot = true)
            )
        )

        assertEquals(listOf(10L), searchEngine.search(SearchFilter(query = "類型:相機")).items.map { it.photo.mediaId })
        assertEquals(listOf(10L), searchEngine.search(SearchFilter(query = "類型:實拍")).items.map { it.photo.mediaId })
        assertEquals(listOf(20L), searchEngine.search(SearchFilter(query = "類型:下載")).items.map { it.photo.mediaId })
        assertEquals(listOf(20L), searchEngine.search(SearchFilter(query = "類型:存圖")).items.map { it.photo.mediaId })
        assertEquals(listOf(30L), searchEngine.search(SearchFilter(query = "類型:截圖")).items.map { it.photo.mediaId })
    }

    @Test
    fun sourceTypeTakesPrecedenceOverOnlyScreenshots_andSyntaxOverridesFilter() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(1L, sourceType = PhotoSourceType.CAMERA),
                samplePhoto(2L, sourceType = PhotoSourceType.DOWNLOADED),
                samplePhoto(3L, sourceType = PhotoSourceType.SCREENSHOT, isScreenshot = true)
            )
        )

        // Filter.sourceType beats legacy Filter.onlyScreenshots
        val cameraFilterWins = searchEngine.search(
            SearchFilter(sourceType = PhotoSourceType.CAMERA, onlyScreenshots = true)
        )
        assertEquals(listOf(1L), cameraFilterWins.items.map { it.photo.mediaId })

        val downloadedFilterWins = searchEngine.search(
            SearchFilter(sourceType = PhotoSourceType.DOWNLOADED, onlyScreenshots = true)
        )
        assertEquals(listOf(2L), downloadedFilterWins.items.map { it.photo.mediaId })

        // Legacy onlyScreenshots still works when sourceType is null
        val legacyOnlyScreenshots = searchEngine.search(
            SearchFilter(sourceType = null, onlyScreenshots = true)
        )
        assertEquals(listOf(3L), legacyOnlyScreenshots.items.map { it.photo.mediaId })

        // Discord syntax prefix overrides SearchFilter.sourceType
        val syntaxOverridesFilter = searchEngine.search(
            SearchFilter(query = "類型:下載", sourceType = PhotoSourceType.CAMERA, onlyScreenshots = true)
        )
        assertEquals(listOf(2L), syntaxOverridesFilter.items.map { it.photo.mediaId })
    }

    @Test
    fun evaluateSmartAlbum_usesSourceFilterWithLegacyOnlyScreenshotsFallback() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(1L, sourceType = PhotoSourceType.CAMERA),
                samplePhoto(2L, sourceType = PhotoSourceType.DOWNLOADED),
                samplePhoto(3L, sourceType = PhotoSourceType.SCREENSHOT, isScreenshot = true)
            )
        )

        val cameraAlbum = SmartAlbumEntity(
            title = "相機實拍",
            queryText = "",
            onlyScreenshots = true, // sourceFilter should override legacy flag
            sourceFilter = PhotoSourceType.CAMERA.key
        )
        assertEquals(listOf(1L), searchEngine.evaluateSmartAlbum(cameraAlbum).items.map { it.photo.mediaId })

        val downloadedAlbum = SmartAlbumEntity(
            title = "下載圖片",
            queryText = "",
            sourceFilter = PhotoSourceType.DOWNLOADED.key
        )
        assertEquals(listOf(2L), searchEngine.evaluateSmartAlbum(downloadedAlbum).items.map { it.photo.mediaId })

        val legacyScreenshotAlbum = SmartAlbumEntity(
            title = "舊版截圖",
            queryText = "",
            onlyScreenshots = true,
            sourceFilter = null
        )
        assertEquals(listOf(3L), searchEngine.evaluateSmartAlbum(legacyScreenshotAlbum).items.map { it.photo.mediaId })
    }

    @Test
    fun cityFilter_matchesLegacyVietnamesePlaceNamesForChineseQueries() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(101L, cityName = "Thành phố Hồ Chí Minh", countryName = "Việt Nam"),
                samplePhoto(102L, cityName = "Đà Nẵng", countryName = "Việt Nam"),
                samplePhoto(103L, cityName = "台北市", countryName = "台灣")
            )
        )

        val hcmcByPrefix = searchEngine.search(SearchFilter(query = "地點:胡志明市"))
        assertEquals(listOf(101L), hcmcByPrefix.items.map { it.photo.mediaId })

        val daNangByPrefix = searchEngine.search(SearchFilter(query = "地點:峴港"))
        assertEquals(listOf(102L), daNangByPrefix.items.map { it.photo.mediaId })

        val hcmcByEventPlaceScope = searchEngine.search(
            SearchFilter(query = "胡志明市", scope = SearchScope.EVENT_PLACE)
        )
        assertEquals(listOf(101L), hcmcByEventPlaceScope.items.map { it.photo.mediaId })
    }

    @Test
    fun cityFilter_matchesCompoundVietnameseDistrictAndRespectsNumberedDistrictBoundary() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(201L, cityName = "Thành phố Hồ Chí Minh·Quận Bình Thạnh", countryName = "Việt Nam"),
                samplePhoto(202L, cityName = "Thành phố Hồ Chí Minh·Quận 1", countryName = "Việt Nam"),
                samplePhoto(203L, cityName = "Thành phố Hồ Chí Minh·Quận 10", countryName = "Việt Nam")
            )
        )

        val binhThanhResults = searchEngine.search(SearchFilter(query = "地點:胡志明市·平盛郡"))
        assertEquals(listOf(201L), binhThanhResults.items.map { it.photo.mediaId })

        val district1Results = searchEngine.search(SearchFilter(query = "地點:第1郡"))
        assertEquals(listOf(202L), district1Results.items.map { it.photo.mediaId })
    }

    private fun localMillis(
        year: Int,
        month1Based: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        ms: Int
    ): Long = Calendar.getInstance().apply {
        set(Calendar.YEAR, year)
        set(Calendar.MONTH, month1Based - 1)
        set(Calendar.DAY_OF_MONTH, day)
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, second)
        set(Calendar.MILLISECOND, ms)
    }.timeInMillis

    private fun samplePhoto(
        mediaId: Long,
        sourceType: PhotoSourceType = PhotoSourceType.CAMERA,
        bucketName: String = "Camera",
        isScreenshot: Boolean = false,
        dateTakenMillis: Long = 1_700_000_000_000L + mediaId * 1000L,
        cityName: String? = null,
        countryName: String? = null
    ) = PhotoEntity(
        mediaId = mediaId,
        contentUri = "content://media/external/images/media/$mediaId",
        displayName = "IMG_$mediaId.jpg",
        bucketName = bucketName,
        dateTakenMillis = dateTakenMillis,
        dateModifiedSeconds = dateTakenMillis / 1000L,
        width = 4000,
        height = 3000,
        isScreenshot = isScreenshot,
        cityName = cityName,
        countryName = countryName,
        sourceType = sourceType.key
    )
}
