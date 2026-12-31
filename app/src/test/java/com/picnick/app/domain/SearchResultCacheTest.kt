package com.picnick.app.domain

import android.content.Context
import android.graphics.Bitmap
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
import com.picnick.app.data.media.MediaAccessLevel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchResultCacheTest {

    private lateinit var context: Context
    private lateinit var db: PicnickDatabase
    private val encodeCalls = AtomicInteger(0)
    @Volatile
    private var l2Enabled = true
    @Volatile
    private var lexiconEnabled = true
    @Volatile
    private var accessLevel = MediaAccessLevel.FULL
    private lateinit var engine: HybridSearchEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        encodeCalls.set(0)
        l2Enabled = true
        lexiconEnabled = true
        accessLevel = MediaAccessLevel.FULL

        val embedder = object : MultimodalEmbedder {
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
                encodeCalls.incrementAndGet()
                return EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
            }
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray =
                encodeText(query)
            override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
        }

        engine = HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = embedder,
            knowledgePackManager = KnowledgePackManager(context),
            eventLabelDao = db.eventLabelDao(),
            isVisualConceptLexiconEnabled = { lexiconEnabled },
            searchResultCache = SearchResultCache(maxEntries = 16, maxTotalItems = 1000, maxItemsPerEntry = 50),
            isSearchResultCacheEnabled = { l2Enabled },
            currentAccessLevel = { accessLevel }
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun photo(
        id: Long,
        ocr: String = "",
        vec: FloatArray = floatArrayOf(1f, 0f, 0f, 0f),
        dateMillis: Long = 1_700_000_000_000L + id * 1000L,
        instanceId: Long = id,
        version: Long = 1L,
        favorite: Boolean = false
    ) = PhotoEntity(
        mediaId = id,
        contentUri = "content://media/external/images/media/$id",
        displayName = "IMG_$id.jpg",
        bucketName = "Camera",
        dateTakenMillis = dateMillis,
        dateModifiedSeconds = dateMillis / 1000L,
        width = 1000,
        height = 1000,
        isScreenshot = false,
        isFavorite = favorite,
        ocrText = ocr,
        sourceType = PhotoSourceType.CAMERA.key,
        embedding = EmbeddingCodec.encode(EmbeddingCodec.normalize(vec)),
        embeddingVersion = 2,
        mediaInstanceId = instanceId,
        contentVersion = version
    )

    @Test
    fun l2HitMatchesUncachedExactlyWithZeroInferenceAndZeroVectorScan() = runTest {
        db.photoDao().insertIgnore(
            listOf(
                photo(1L, ocr = "台北 美食 菜單", vec = floatArrayOf(0.95f, 0.05f, 0f, 0f)),
                photo(2L, ocr = "", vec = floatArrayOf(0.80f, 0.20f, 0f, 0f))
            )
        )

        val filter = SearchFilter(query = "美食", scope = SearchScope.ALL)

        // 1. 首次查詢（未命中 L2）
        val first = engine.search(filter)
        assertEquals(1, encodeCalls.get())
        assertEquals(1L, engine.vectorScanCount.get())
        assertEquals(0L, engine.resultCacheStats().hits)
        assertEquals(1L, engine.resultCacheStats().misses)

        // 2. 重複查詢（命中 L2：0 次額外文字推論、0 次全庫向量掃描）
        val collector = SearchSpanCollector()
        val second = withContext(SearchTelemetryContext(collector)) {
            engine.search(filter)
        }
        assertEquals(1, encodeCalls.get())
        assertEquals(1L, engine.vectorScanCount.get())
        assertEquals(1L, engine.resultCacheStats().hits)
        assertEquals(CacheHitLevel.L2_RESULT, collector.resolveCacheHitLevel())

        // 結果逐筆一致（ID、順序、分數、命中原因、片段、高亮詞）
        assertEquals(first.items.map { it.photo.mediaId }, second.items.map { it.photo.mediaId })
        assertEquals(first.items.map { it.score }, second.items.map { it.score })
        assertEquals(first.items.map { it.matchReason }, second.items.map { it.matchReason })
        assertEquals(first.items.map { it.matchedSnippet }, second.items.map { it.matchedSnippet })
        assertEquals(first.highlightTerms, second.highlightTerms)

        // 3. 關閉 L2 開關時繞過快取並正常重算
        l2Enabled = false
        val uncached = engine.search(filter)
        assertEquals(2, encodeCalls.get())
        assertEquals(2L, engine.vectorScanCount.get())
        assertEquals(first.items.map { it.photo.mediaId }, uncached.items.map { it.photo.mediaId })
    }

    @Test
    fun l2InvalidatesOnDataMutationZeroHitToPositiveFavoriteEventLexiconDateAndRevocation() = runTest {
        // 原本 0 命中 -> 新增正例必須立刻失效並查出新照片
        val emptyFirst = engine.search(SearchFilter(query = "火車", scope = SearchScope.TEXT))
        assertTrue(emptyFirst.items.isEmpty())

        db.photoDao().insertIgnore(listOf(photo(10L, ocr = "台鐵 火車 車票")))
        val afterInsert = engine.search(SearchFilter(query = "火車", scope = SearchScope.TEXT))
        assertEquals(listOf(10L), afterInsert.items.map { it.photo.mediaId })

        // 收藏變更推進資料庫指紋 -> 失效
        val hitsBeforeFav = engine.resultCacheStats().hits
        db.photoDao().setFavorite(10L, true)
        val afterFav = engine.search(SearchFilter(query = "火車", scope = SearchScope.TEXT))
        assertEquals(hitsBeforeFav, engine.resultCacheStats().hits)
        assertTrue(afterFav.items.first().photo.isFavorite)

        // 事件標籤更新 -> 失效
        val missesBeforeEvent = engine.resultCacheStats().misses
        db.eventLabelDao().upsert(EventLabelEntity("ev1", "火車之旅", 1_699_999_000_000L, 1_700_001_000_000L))
        engine.search(SearchFilter(query = "火車", scope = SearchScope.ALL))
        assertTrue(engine.resultCacheStats().misses > missesBeforeEvent)

        // 相對日期跨日與時區變更 -> 失效重算
        engine.nowMillisProvider = { 1_700_000_000_000L }
        engine.timeZoneIdProvider = { "Asia/Taipei" }
        val relFilter = SearchFilter(query = "火車", scope = SearchScope.TEXT, timeRange = TimeRangeFilter.LAST_7_DAYS)
        engine.search(relFilter)
        val hitsAfterFirstRel = engine.resultCacheStats().hits
        engine.search(relFilter)
        assertEquals(hitsAfterFirstRel + 1, engine.resultCacheStats().hits)

        // 跨日 -> miss
        engine.nowMillisProvider = { 1_700_000_000_000L + 24L * 60L * 60L * 1000L }
        val missesBeforeDay = engine.resultCacheStats().misses
        engine.search(relFilter)
        assertEquals(missesBeforeDay + 1, engine.resultCacheStats().misses)

        // 切換時區 -> miss
        engine.timeZoneIdProvider = { "UTC" }
        val missesBeforeTz = engine.resultCacheStats().misses
        engine.search(relFilter)
        assertEquals(missesBeforeTz + 1, engine.resultCacheStats().misses)

        // 詞表切換 -> 隔離不同快取鍵
        val cFilter = SearchFilter(query = "火車", scope = SearchScope.CONTENT)
        engine.search(cFilter)
        val callsBeforeToggle = encodeCalls.get()
        lexiconEnabled = false
        engine.search(cFilter)
        assertEquals(callsBeforeToggle + 1, encodeCalls.get())

        // 撤權（NONE）不讀也不寫 L2，清除快取後歸零
        accessLevel = MediaAccessLevel.NONE
        val hitsBeforeRevoke = engine.resultCacheStats().hits
        engine.search(SearchFilter(query = "火車", scope = SearchScope.TEXT))
        assertEquals(hitsBeforeRevoke, engine.resultCacheStats().hits)
        engine.clearResultCache()
        assertEquals(0, engine.resultCacheStats().currentEntries)
    }

    @Test
    fun l2SkipsOversizedResultsWithoutTruncating() = runTest {
        val many = (1L..60L).map { id -> photo(id, ocr = "ticket batch") }
        db.photoDao().insertIgnore(many)

        engine.fingerprintQueryCount.set(0L)
        engine.l2CachedHitAllocations.set(0L)

        val res = engine.search(SearchFilter(query = "ticket", scope = SearchScope.TEXT))
        assertEquals(60, res.items.size)
        assertEquals(1L, engine.resultCacheStats().oversizedSkips)
        assertEquals(0, engine.resultCacheStats().currentEntries)
        // 超限結果只執行 1 次搜尋前指紋查詢（0 次搜尋後二次全庫掃描），且 0 次 CachedSearchHit 配置
        assertEquals(1L, engine.fingerprintQueryCount.get())
        assertEquals(0L, engine.l2CachedHitAllocations.get())

        // 權限與可見性核對不退化：隱藏 1 張後立即反映為 59 張
        db.photoDao().setVisibilityByIds(listOf(60L), false)
        val afterHide = engine.search(SearchFilter(query = "ticket", scope = SearchScope.TEXT))
        assertEquals(59, afterHide.items.size)
        assertEquals(2L, engine.resultCacheStats().oversizedSkips)
        assertEquals(2L, engine.fingerprintQueryCount.get())
        assertEquals(0L, engine.l2CachedHitAllocations.get())
    }
}
