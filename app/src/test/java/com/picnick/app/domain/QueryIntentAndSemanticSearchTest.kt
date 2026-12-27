package com.picnick.app.domain

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CityCount
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.SourceCount
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QueryIntentAndSemanticSearchTest {

    private lateinit var db: PicnickDatabase
    private var encodeTextCalls = 0
    private lateinit var fakeEmbedder: MultimodalEmbedder
    private lateinit var searchEngine: HybridSearchEngine

    @Before
    fun setUp() {
        encodeTextCalls = 0
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        fakeEmbedder = object : MultimodalEmbedder {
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
            override suspend fun encodeText(query: String): FloatArray {
                encodeTextCalls++
                return EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
            }
            override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
        }

        searchEngine = HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = fakeEmbedder,
            knowledgePackManager = KnowledgePackManager(context),
            eventLabelDao = db.eventLabelDao()
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun queryIntentDetector_detectsSourceLocationBucketAndTime() {
        val tags = QueryIntentDetector.detect(
            rawQuery = "2025 雲林 LINE 截圖",
            currentFilter = SearchFilter(),
            cityCounts = listOf(CityCount("雲林縣·斗六市", 120)),
            venues = listOf("花博爭豔館"),
            buckets = listOf(BucketCount("LINE", 80, "content://1")),
            sourceCounts = listOf(SourceCount(PhotoSourceType.SCREENSHOT.key, 350, "content://2"))
        )

        assertTrue(tags.any { it is SuggestedTag.Source && it.sourceType == PhotoSourceType.SCREENSHOT && it.count == 350 })
        assertTrue(tags.any { it is SuggestedTag.Location && it.placeName == "雲林縣" && it.count == 120 })
        assertTrue(tags.any { it is SuggestedTag.Bucket && it.bucketName == "LINE" && it.count == 80 })
        assertTrue(tags.any { it is SuggestedTag.TimeYear && it.year == 2025 })

        assertEquals("2025 雲林 LINE", QueryIntentDetector.stripMatchedTerm("2025 雲林 LINE 截圖", "截圖"))
    }

    @Test
    fun searchFastPath_screenshotSkipsTextEncoderCompletely() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(1L, sourceType = PhotoSourceType.CAMERA),
                samplePhoto(2L, sourceType = PhotoSourceType.SCREENSHOT, isScreenshot = true),
                samplePhoto(3L, sourceType = PhotoSourceType.DOWNLOADED)
            )
        )

        val response = searchEngine.search(SearchFilter(query = "截圖"))
        assertEquals(0, encodeTextCalls)
        assertEquals(listOf(2L), response.items.map { it.photo.mediaId })
        assertTrue(response.parsedQuery.chips.any { it.key == "auto_source_screenshot" })
    }

    @Test
    fun searchFastPath_pureLocationSkipsTextEncoderAndMatchesLocalizedCity() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(11L, cityName = "雲林縣·斗六市", countryName = "台灣"),
                samplePhoto(12L, cityName = "台北市·信義區", countryName = "台灣"),
                samplePhoto(13L, cityName = "Thành phố Hồ Chí Minh", countryName = "Việt Nam")
            )
        )

        val yunlin = searchEngine.search(SearchFilter(query = "雲林"))
        assertEquals(0, encodeTextCalls)
        assertEquals(listOf(11L), yunlin.items.map { it.photo.mediaId })

        val hcmc = searchEngine.search(SearchFilter(query = "胡志明市"))
        assertEquals(0, encodeTextCalls)
        assertEquals(listOf(13L), hcmc.items.map { it.photo.mediaId })
    }

    @Test
    fun semanticSearch_recallsBroadMatchesUsingRelaxedRatioAndMatrixCache() = runTest {
        // 最高分 0.16，次高分 0.11（舊版 relativeScoreRatio=0.80 會把 0.11 砍掉，新版 0.58 應完整保留）
        val vecStrong = EmbeddingCodec.encode(floatArrayOf(0.16f, 0.987f, 0f, 0f))
        val vecMedium = EmbeddingCodec.encode(floatArrayOf(0.11f, 0.994f, 0f, 0f))
        val vecWeak = EmbeddingCodec.encode(floatArrayOf(0.02f, 0.999f, 0f, 0f))

        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(101L, embedding = vecStrong, embeddingVersion = 2),
                samplePhoto(102L, embedding = vecMedium, embeddingVersion = 2),
                samplePhoto(103L, embedding = vecWeak, embeddingVersion = 2)
            )
        )

        val response = searchEngine.search(SearchFilter(query = "拉麵", scope = SearchScope.CONTENT))
        val ids = response.items.map { it.photo.mediaId }
        assertTrue(encodeTextCalls > 0)
        assertTrue(ids.contains(101L))
        assertTrue(ids.contains(102L))
        assertFalse(ids.contains(103L))
    }

    @Test
    fun compoundPlacePlusContent_splitsPlaceBoostAndEncodesOnlyContent() = runTest {
        val vecStrong = EmbeddingCodec.encode(floatArrayOf(0.18f, 0.983f, 0f, 0f))
        val vecOther = EmbeddingCodec.encode(floatArrayOf(0.12f, 0.992f, 0f, 0f))

        db.photoDao().insertIgnore(
            listOf(
                samplePhoto(201L, cityName = "雲林縣·斗六市", embedding = vecStrong, embeddingVersion = 2),
                samplePhoto(202L, cityName = "台北市·大安區", embedding = vecOther, embeddingVersion = 2)
            )
        )

        val response = searchEngine.search(SearchFilter(query = "雲林 美食"))
        assertEquals(201L, response.items.first().photo.mediaId)
        assertTrue(response.parsedQuery.chips.any { it.key == "auto_loc_雲林" })
    }

    private fun samplePhoto(
        mediaId: Long,
        sourceType: PhotoSourceType = PhotoSourceType.CAMERA,
        isScreenshot: Boolean = false,
        cityName: String? = null,
        countryName: String? = null,
        embedding: ByteArray? = null,
        embeddingVersion: Int = 0
    ): PhotoEntity {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.AUGUST, 15, 12, 0, 0) }
        return PhotoEntity(
            mediaId = mediaId,
            contentUri = "content://media/external/images/media/$mediaId",
            displayName = "IMG_$mediaId.jpg",
            bucketName = "Camera",
            dateTakenMillis = cal.timeInMillis + mediaId * 1000L,
            dateModifiedSeconds = cal.timeInMillis / 1000L,
            width = 4000,
            height = 3000,
            isScreenshot = isScreenshot,
            sourceType = sourceType.key,
            cityName = cityName,
            countryName = countryName,
            embedding = embedding,
            embeddingVersion = embeddingVersion
        )
    }
}
