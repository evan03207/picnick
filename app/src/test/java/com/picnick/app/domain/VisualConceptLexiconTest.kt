package com.picnick.app.domain

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.HolidayEntry
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.knowledge.PublicEventEntry
import com.picnick.app.data.knowledge.VenueEntry
import com.picnick.app.data.knowledge.VisualConceptEntry
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VisualConceptLexiconTest {

    private lateinit var context: Context
    private lateinit var db: PicnickDatabase
    private lateinit var packDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        packDir = File(context.filesDir, "knowledge_packs")
        packDir.deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        packDir.deleteRecursively()
    }

    @Test
    fun seedPackLoadsAndRewritesTargetConcreteNounsWithRollback() {
        val manager = KnowledgePackManager(context)
        val snapshot = manager.snapshot.value

        assertTrue("Expected >= 60 seed visual concepts, got ${snapshot.visualConcepts.size}", snapshot.visualConcepts.size >= 60)
        assertEquals(1, snapshot.visualConceptsVersion)

        val elephantOn = VisualConceptResolver.resolve("大象", snapshot, lexiconEnabled = true)
        assertTrue(elephantOn.usedLexicon)
        assertEquals("a photo of an elephant", elephantOn.prompt)
        assertEquals("v2_lex1", elephantOn.cacheNamespace)

        val trainOn = VisualConceptResolver.resolve("火車", snapshot, lexiconEnabled = true)
        assertTrue(trainOn.usedLexicon)
        assertEquals("a photo of a train", trainOn.prompt)

        val donutOn = VisualConceptResolver.resolve("甜甜圈", snapshot, lexiconEnabled = true)
        assertTrue(donutOn.usedLexicon)
        assertEquals("a photo of a donut", donutOn.prompt)

        // 關閉詞表開關時應立即回退至中文原提示詞並切換快取命名空間
        val elephantOff = VisualConceptResolver.resolve("大象", snapshot, lexiconEnabled = false)
        assertFalse(elephantOff.usedLexicon)
        assertEquals("一張大象的照片", elephantOff.prompt)
        assertEquals("v2_lex0", elephantOff.cacheNamespace)

        val trainOff = VisualConceptResolver.resolve("火車", snapshot, lexiconEnabled = false)
        assertFalse(trainOff.usedLexicon)
        assertEquals("一張火車的照片", trainOff.prompt)
    }

    @Test
    fun provenChineseAndBilingualPromptsArePreserved() {
        val snapshot = KnowledgePackManager(context).snapshot.value

        assertEquals("一張貓的照片, cute cat", VisualConceptResolver.resolve("貓", snapshot, true).prompt)
        assertEquals("一張狗的照片, cute dog", VisualConceptResolver.resolve("狗", snapshot, true).prompt)
        assertEquals("一張人物的照片, people, person, portrait", VisualConceptResolver.resolve("人物", snapshot, true).prompt)
        assertEquals("一張美食的照片, delicious food, meal, dining", VisualConceptResolver.resolve("美食", snapshot, true).prompt)
        assertEquals("一張腳踏車的照片", VisualConceptResolver.resolve("腳踏車", snapshot, true).prompt)
        assertFalse(VisualConceptResolver.resolve("腳踏車", snapshot, true).usedLexicon)
    }

    @Test
    fun compoundsNegationsAndEntityCollisionsAreNotRewritten() {
        val base = KnowledgePackManager(context).snapshot.value
        val snapshot = base.copy(
            venues = base.venues + VenueEntry("v_test", "大象", emptyList(), "台北市", 25.0, 121.5),
            events = base.events + PublicEventEntry("e_test", "甜甜圈", aliases = listOf("甜點祭")),
            holidays = base.holidays + HolidayEntry("h_test", "火車", emptyList(), emptyList()),
            visualConcepts = base.visualConcepts + VisualConceptEntry("ambig", listOf("蘋果派"), "apple pie", ambiguous = true)
        )

        // 複合詞不可部分替換
        val station = VisualConceptResolver.resolve("火車站", base, lexiconEnabled = true)
        assertFalse(station.usedLexicon)
        assertEquals("一張火車站的照片", station.prompt)

        val taipeiNYE = VisualConceptResolver.resolve("台北跨年", base, lexiconEnabled = true)
        assertFalse(taipeiNYE.usedLexicon)
        assertEquals("一張台北跨年的照片", taipeiNYE.prompt)

        // 否定詞防護
        assertFalse(VisualConceptResolver.resolve("不是貓", base, lexiconEnabled = true).usedLexicon)
        assertEquals("一張不是貓的照片", VisualConceptResolver.resolve("不是貓", base, lexiconEnabled = true).prompt)
        assertFalse(VisualConceptResolver.resolve("不要大象", base, lexiconEnabled = true).usedLexicon)
        assertEquals("一張不要大象的照片", VisualConceptResolver.resolve("不要大象", base, lexiconEnabled = true).prompt)
        assertFalse(VisualConceptResolver.resolve("not elephant", base, lexiconEnabled = true).usedLexicon)

        // 場館／活動／節日同名碰撞防護 + 歧義項排除
        assertFalse(VisualConceptResolver.resolve("大象", snapshot, lexiconEnabled = true).usedLexicon)
        assertFalse(VisualConceptResolver.resolve("甜甜圈", snapshot, lexiconEnabled = true).usedLexicon)
        assertFalse(VisualConceptResolver.resolve("火車", snapshot, lexiconEnabled = true).usedLexicon)
        assertFalse(VisualConceptResolver.resolve("蘋果派", snapshot, lexiconEnabled = true).usedLexicon)
    }

    @Test
    fun corruptedDownloadedPackIsIgnoredAndVersionBumpInvalidatesCacheNamespace() {
        var callbackCount = 0
        val manager = KnowledgePackManager(context, onSnapshotUpdated = { callbackCount++ })
        val seedCount = manager.snapshot.value.visualConcepts.size
        assertTrue(seedCount >= 60)

        // 寫入損壞 JSON，不應覆蓋或清空內建種子包
        packDir.mkdirs()
        File(packDir, "visual_concepts_corrupt.json").writeText("{broken json!!!")
        manager.reloadFromDisk()
        assertEquals(seedCount, manager.snapshot.value.visualConcepts.size)
        assertEquals(1, manager.snapshot.value.visualConceptsVersion)
        assertEquals(1, callbackCount)

        // 寫入合法新版 v2 詞表，應提升版本號並切換快取命名空間
        File(packDir, "visual_concepts_zh_en.json").writeText(
            """
            {
              "type": "visual_concepts",
              "packId": "visual_concepts_zh_en",
              "version": 2,
              "items": [
                { "id": "bubble_tea", "zhAliases": ["珍珠奶茶", "珍奶"], "enCanonical": "bubble milk tea", "promptMode": "en", "ambiguous": false }
              ]
            }
            """.trimIndent()
        )
        manager.reloadFromDisk()
        val updated = manager.snapshot.value
        assertEquals(2, updated.visualConceptsVersion)
        assertEquals(2, callbackCount)

        val nsV1 = VisualConceptResolver.cacheNamespace(updated.copy(visualConceptsVersion = 1), true)
        val nsV2 = VisualConceptResolver.cacheNamespace(updated, true)
        val nsOff = VisualConceptResolver.cacheNamespace(updated, false)
        assertNotEquals(nsV1, nsV2)
        assertNotEquals(nsV2, nsOff)

        val boba = VisualConceptResolver.resolve("珍奶", updated, lexiconEnabled = true)
        assertTrue(boba.usedLexicon)
        assertEquals("a photo of bubble milk tea", boba.prompt)
        assertEquals("v2_lex2", boba.cacheNamespace)
    }

    @Test
    fun hybridSearchEngineUsesLexiconNamespaceAndLeavesOcrFiltersUntouched() = runTest {
        val manager = KnowledgePackManager(context)
        val recordedCalls = mutableListOf<Pair<String, String>>()
        var lexiconFlag = true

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
            override suspend fun encodeText(query: String): FloatArray =
                EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray {
                recordedCalls += query to cacheNamespace
                return EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
            }
            override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
        }

        val engine = HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = embedder,
            knowledgePackManager = manager,
            eventLabelDao = db.eventLabelDao(),
            isVisualConceptLexiconEnabled = { lexiconFlag }
        )

        db.photoDao().insertIgnore(
            listOf(
                PhotoEntity(
                    mediaId = 1L,
                    contentUri = "content://media/1",
                    displayName = "ticket.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = 1_700_000_000_000L,
                    dateModifiedSeconds = 1_700_000_000L,
                    width = 1000,
                    height = 1000,
                    isScreenshot = false,
                    ocrText = "台北 火車 站務員",
                    cityName = "台北市·中正區",
                    sourceType = PhotoSourceType.CAMERA.key,
                    embedding = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                    embeddingVersion = 2
                ),
                PhotoEntity(
                    mediaId = 2L,
                    contentUri = "content://media/2",
                    displayName = "shot.png",
                    bucketName = "Screenshots",
                    dateTakenMillis = 1_700_000_001_000L,
                    dateModifiedSeconds = 1_700_000_001L,
                    width = 1000,
                    height = 2000,
                    isScreenshot = true,
                    sourceType = PhotoSourceType.SCREENSHOT.key
                )
            )
        )

        // 1. 截圖快速路徑完全不呼叫 encodeText
        val shotRes = engine.search(SearchFilter(query = "截圖"))
        assertEquals(listOf(2L), shotRes.items.map { it.photo.mediaId })
        assertTrue(recordedCalls.isEmpty())

        // 2. 僅文字（OCR）路徑完全不呼叫 encodeText，且維持原文精準比對
        val ocrRes = engine.search(SearchFilter(query = "火車", scope = SearchScope.TEXT))
        assertEquals(listOf(1L), ocrRes.items.map { it.photo.mediaId })
        assertTrue(recordedCalls.isEmpty())

        // 3. 僅內容路徑開啟詞表 -> 使用英文概念提示詞與 v2_lex1
        engine.search(SearchFilter(query = "火車", scope = SearchScope.CONTENT))
        assertEquals(listOf("a photo of a train" to "v2_lex1"), recordedCalls)

        // 4. 關閉詞表開關 -> 回退中文提示詞與 v2_lex0
        recordedCalls.clear()
        lexiconFlag = false
        engine.search(SearchFilter(query = "火車", scope = SearchScope.CONTENT))
        assertEquals(listOf("一張火車的照片" to "v2_lex0"), recordedCalls)
    }
}
