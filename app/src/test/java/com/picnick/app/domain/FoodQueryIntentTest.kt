package com.picnick.app.domain

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.ai.ConceptTextCache
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.local.PicnickDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 搜尋食物時找照片內容，不被同名的節日別名攔截；已下載的舊知識包也相同。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FoodQueryIntentTest {

    private class RecordingEmbedder : MultimodalEmbedder {
        val prompts = mutableListOf<String>()
        override val isReady = true
        override val config = ModelConfig(expectedEmbeddingDim = 4)
        override val lastError: String? = null
        override suspend fun ensureLoaded(): Boolean = true
        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
        override suspend fun encodeText(query: String): FloatArray? {
            prompts += query
            return floatArrayOf(1f, 0f, 0f, 0f)
        }
        override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
    }

    private lateinit var context: Context
    private lateinit var db: PicnickDatabase
    private lateinit var packDir: File
    private lateinit var cacheFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        packDir = File(context.filesDir, "knowledge_packs").apply { deleteRecursively() }
        cacheFile = File(context.cacheDir, "food_concept_cache.bin").apply { delete() }
        db = Room.inMemoryDatabaseBuilder(context, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        packDir.deleteRecursively()
        cacheFile.delete()
    }

    /** 本次修正前發布的內容；下載後會以相同 ID 蓋過內建資料。 */
    private fun installOldPacks() {
        packDir.mkdirs()
        File(packDir, "holidays_tw.json").writeText(
            """
            {
              "packId": "holidays_tw", "type": "holidays", "region": "TW", "version": 1,
              "items": [{
                "id": "mid_autumn", "name": "中秋節", "aliases": ["中秋", "烤肉", "賞月", "Mid-Autumn"],
                "occurrences": [
                  { "year": 2024, "startDate": "2024-09-17", "endDate": "2024-09-17" },
                  { "year": 2025, "startDate": "2025-10-04", "endDate": "2025-10-06" }
                ]
              }]
            }
            """.trimIndent()
        )
        File(packDir, "visual_concepts_zh_en.json").writeText(
            """
            {
              "type": "visual_concepts", "packId": "visual_concepts_zh_en", "version": 1,
              "items": [{ "id": "sushi", "zhAliases": ["壽司", "生魚片"], "enCanonical": "sushi" }]
            }
            """.trimIndent()
        )
    }

    /** 對內建資料與已下載的舊包各檢查一次。 */
    private fun forSeedAndOldPacks(verify: (String, KnowledgeSnapshot) -> Unit) {
        verify("seed", KnowledgePackManager(context).snapshot.value)
        installOldPacks()
        val old = KnowledgePackManager(context).snapshot.value
        assertTrue("The old pack is in effect", "烤肉" in old.holidays.single { it.id == "mid_autumn" }.aliases)
        assertTrue("生魚片" in old.visualConcepts.single { it.id == "sushi" }.zhAliases)
        verify("old packs", old)
    }

    private fun promptOf(query: String, snapshot: KnowledgeSnapshot, lexicon: Boolean = true) =
        VisualConceptResolver.resolve(query, snapshot, lexicon).prompt

    private fun ParsedQuery.isMidAutumn() =
        dateRanges.isNotEmpty() && dateRanges.all { it.key.startsWith("holiday_mid_autumn_") }

    @Test
    fun grillingIsContent_whileMidAutumnTermsRemainAHoliday() = forSeedAndOldPacks { source, snapshot ->
        for (query in listOf("烤肉", "燒烤", "2025 烤肉")) {
            val parsed = OfflineQueryParser.parse(query, snapshot)
            assertFalse("$source: $query", parsed.hasInferences)
            assertEquals(query, parsed.residualQuery)
        }
        for (query in listOf("中秋節", "中秋", "賞月", "Mid-Autumn")) {
            val parsed = OfflineQueryParser.parse(query, snapshot)
            assertTrue("$source: $query", parsed.isMidAutumn())
            assertEquals("", parsed.residualQuery)
        }
    }

    @Test
    fun midAutumnWithFood_keepsBothTheDatesAndTheFood() = forSeedAndOldPacks { source, snapshot ->
        val expected = mapOf(
            "中秋烤肉" to "烤肉", "中秋節烤肉" to "烤肉", "烤肉 中秋" to "烤肉", "賞月烤肉" to "烤肉", "中秋燒烤" to "燒烤"
        )
        for ((query, food) in expected) {
            val parsed = OfflineQueryParser.parse(query, snapshot)
            assertTrue("$source: $query", parsed.isMidAutumn())
            assertEquals("$source: $query", food, parsed.residualQuery)
        }
    }

    @Test
    fun otherHolidayAliasesAreUnchanged() {
        val snapshot = KnowledgePackManager(context).snapshot.value
        val expected = mapOf("粽子" to "dragon_boat", "元旦" to "new_year_eve", "除夕" to "lunar_new_year", "掃墓" to "qingming")
        for ((query, holiday) in expected) {
            val parsed = OfflineQueryParser.parse(query, snapshot)
            assertTrue(query, parsed.dateRanges.isNotEmpty())
            assertTrue(query, parsed.dateRanges.all { it.key.startsWith("holiday_${holiday}_") })
        }
    }

    @Test
    fun rawFishAndSushiUseDifferentPrompts() = forSeedAndOldPacks { source, snapshot ->
        assertEquals(source, "a photo of sushi", promptOf("壽司", snapshot))
        assertEquals(source, "a photo of sushi", promptOf("sushi", snapshot))
        assertEquals(source, "a photo of sashimi", promptOf("生魚片", snapshot))
        assertEquals(source, "a photo of sashimi", promptOf("sashimi", snapshot))
        assertEquals(source, "a photo of barbecue grilled meat", promptOf("烤肉", snapshot))
        assertEquals(source, "a photo of barbecue grilled meat", promptOf("燒烤", snapshot))
        assertEquals("一張生魚片的照片", promptOf("生魚片", snapshot, lexicon = false))
    }

    @Test
    fun vectorSavedForSushiBeforeTheFix_isNotUsedForRawFish() {
        val snapshot = KnowledgePackManager(context).snapshot.value
        val header = ConceptTextCache.CacheHeaderKey(2, "tokenizer", VisualConceptResolver.PROMPT_VERSION, 4)
        val sushi = VisualConceptResolver.resolve("壽司", snapshot, lexiconEnabled = true)
        val rawFish = VisualConceptResolver.resolve("生魚片", snapshot, lexiconEnabled = true)
        val cache = ConceptTextCache(cacheFile)
        assertTrue(
            cache.putAndPersistIfWhitelisted(
                header = header,
                lexiconNamespace = "v2_lex1",
                promptNormalized = "a photo of sushi",
                vector = floatArrayOf(1f, 0f, 0f, 0f),
                whitelistKeys = setOf("v2_lex1" to "a photo of sushi"),
                expectedGen = cache.currentGen()
            )
        )

        val reopened = ConceptTextCache(cacheFile)
        assertNotNull(reopened.get(header, sushi.cacheNamespace, sushi.prompt))
        assertNull(reopened.get(header, rawFish.cacheNamespace, rawFish.prompt))
    }

    @Test
    fun engineSearchesFoodByContent_andHonoursTheChosenEventScope() = runTest {
        installOldPacks()
        val embedder = RecordingEmbedder()
        val engine = HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = embedder,
            knowledgePackManager = KnowledgePackManager(context),
            eventLabelDao = db.eventLabelDao()
        )
        val foodPrompt = listOf("a photo of barbecue grilled meat")

        assertTrue(engine.willAttemptSemanticInference(SearchFilter(query = "烤肉")))
        assertFalse(engine.search(SearchFilter(query = "烤肉")).parsedQuery.hasInferences)
        assertEquals(foodPrompt, embedder.prompts)

        embedder.prompts.clear()
        assertTrue(engine.search(SearchFilter(query = "中秋烤肉")).parsedQuery.isMidAutumn())
        assertEquals(foodPrompt, embedder.prompts)

        embedder.prompts.clear()
        assertFalse(engine.willAttemptSemanticInference(SearchFilter(query = "中秋節")))
        assertTrue(engine.search(SearchFilter(query = "中秋節")).parsedQuery.isMidAutumn())
        val chosen = engine.search(SearchFilter(query = "烤肉", scope = SearchScope.EVENT_PLACE))
        assertTrue("The chosen scope still means the holiday", chosen.parsedQuery.isMidAutumn())
        assertTrue(embedder.prompts.isEmpty())
    }
}
