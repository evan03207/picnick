package com.picnick.app.domain

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaAccessLevel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GibberishAndConfidenceCalibrationTest {

    private lateinit var context: Context
    private lateinit var db: PicnickDatabase
    private lateinit var knowledgePackManager: KnowledgePackManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        knowledgePackManager = KnowledgePackManager(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    /**
     * 構造單位向量，使其與 query=[1, 0, 0, 0] 的內積精確等於 targetCosine。
     */
    private fun photoVecWithCosine(targetCosine: Float, sign: Float = 1f): ByteArray {
        val c = targetCosine.coerceIn(-0.99f, 0.99f)
        val orth = sqrt((1f - c * c).coerceAtLeast(0f)) * sign
        return EmbeddingCodec.encode(floatArrayOf(c, orth, 0f, 0f))
    }

    private fun buildEngine(): HybridSearchEngine {
        val fakeEmbedder = object : MultimodalEmbedder {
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
            override suspend fun encodeText(query: String): FloatArray = floatArrayOf(1f, 0f, 0f, 0f)
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray =
                encodeText(query)
            override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
        }
        return HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = fakeEmbedder,
            knowledgePackManager = knowledgePackManager,
            eventLabelDao = db.eventLabelDao(),
            currentAccessLevel = { MediaAccessLevel.FULL },
            isSearchResultCacheEnabled = { false }
        )
    }

    private suspend fun insertPhotos(scores: List<Float>) {
        val now = System.currentTimeMillis()
        val entities = scores.mapIndexed { idx, cos ->
            val id = (idx + 1).toLong()
            PhotoEntity(
                mediaId = id,
                contentUri = "content://media/external/images/media/$id",
                displayName = "IMG_$id.jpg",
                dateTakenMillis = now - id * 1_000L,
                dateModifiedSeconds = (now / 1000L) - id,
                width = 1000,
                height = 1000,
                isScreenshot = false,
                bucketName = "Camera",
                sourceType = PhotoSourceType.CAMERA.key,
                embedding = photoVecWithCosine(cos, if (idx % 2 == 0) 1f else -1f),
                embeddingVersion = 2,
                mediaInstanceId = id,
                contentVersion = 1L,
                isVisible = true
            )
        }
        db.photoDao().insertIgnore(entities)
    }

    @Test
    fun qa42_smallAlbumGibberishFlatNoiseReturnsZeroHitsAndZeroHighConfidence() = runBlocking {
        // 8 張照片對無意義亂碼呈現平坦低分雜訊（0.061..0.069，peakLift ≈ 0.004）
        insertPhotos(listOf(0.069f, 0.067f, 0.066f, 0.065f, 0.064f, 0.063f, 0.062f, 0.061f))
        val engine = buildEngine()

        for (gibberish in listOf("zqxvjjkq", "plmzzxq", "ninthquery")) {
            val resp = engine.search(SearchFilter(query = gibberish, scope = SearchScope.CONTENT))
            assertEquals("Gibberish '$gibberish' on 8-photo album should return 0 hits", 0, resp.items.size)
            assertTrue(
                "Gibberish '$gibberish' must never have 高度相符",
                resp.items.none { it.matchReason.contains("高度相符") }
            )
        }
    }

    @Test
    fun qa42_largeAlbum600GibberishFlatNoiseReturnsZeroHitsAndZeroHighConfidence() = runBlocking {
        // 600 張照片對無意義亂碼呈現平坦低分雜訊（0.055..0.072）
        val scores = List(600) { i -> 0.055f + (i % 18) * 0.001f }
        insertPhotos(scores)
        val engine = buildEngine()

        val resp = engine.search(SearchFilter(query = "zqxvjjkq", scope = SearchScope.CONTENT))
        assertEquals("Gibberish on 600-photo album should return 0 hits", 0, resp.items.size)
        assertTrue(resp.items.none { it.matchReason.contains("高度相符") })
    }

    @Test
    fun qa42_lowConfidenceOutlierNeverGetsHighConfidenceBadge() = runBlocking {
        // 即使有 1 張微弱雜訊略高於背景（0.095 vs 0.050），因未達絕對高信心門檻 0.115，絕不得標為「高度相符」
        insertPhotos(listOf(0.095f, 0.052f, 0.051f, 0.050f, 0.049f, 0.048f, 0.047f, 0.046f))
        val engine = buildEngine()

        val resp = engine.search(SearchFilter(query = "rare_weak_term", scope = SearchScope.CONTENT))
        assertTrue("Expected at most 1 weak hit, got ${resp.items.size}", resp.items.size <= 1)
        assertTrue(
            "Low-confidence hit (< 0.115) must never be tagged 高度相符",
            resp.items.none { it.matchReason.contains("高度相符") }
        )
    }

    @Test
    fun qa42_smallAlbumAllGenuineHighMatchesPreserveRecallAndHighBadge() = runBlocking {
        // 8 張全部都是真實拉麵照（0.155..0.19），不可因「大家分數都接近」而誤殺
        insertPhotos(listOf(0.19f, 0.185f, 0.18f, 0.175f, 0.17f, 0.165f, 0.16f, 0.155f))
        val engine = buildEngine()

        val resp = engine.search(SearchFilter(query = "ramen", scope = SearchScope.CONTENT))
        assertEquals("All 8 genuine high-confidence matches must be preserved", 8, resp.items.size)
        assertTrue(
            "Top genuine matches should still carry 高度相符",
            resp.items.any { it.matchReason.contains("高度相符") }
        )
    }

    @Test
    fun qa42_largeAlbum600GenuineMatchesPreservePrecisionAndRecall() = runBlocking {
        // 模擬 Picnick 600：20 張真實正命中（0.15..0.22）+ 580 張背景（0.04..0.07）
        val positives = List(20) { i -> 0.15f + i * 0.0035f }
        val negatives = List(580) { i -> 0.04f + (i % 30) * 0.001f }
        insertPhotos(positives + negatives)
        val engine = buildEngine()

        val resp = engine.search(SearchFilter(query = "ramen", scope = SearchScope.CONTENT))
        val hitIds = resp.items.map { it.photo.mediaId }.toSet()
        // 所有 20 張正例（ID 1..20）應全部召回且零誤召背景照
        assertEquals(20, resp.items.size)
        assertTrue((1L..20L).all { it in hitIds })
        assertTrue(resp.items.any { it.matchReason.contains("高度相符") })
    }
}
