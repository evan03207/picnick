package com.picnick.app.domain

import android.Manifest
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ConceptTextCache
import com.picnick.app.ai.ModelManager
import com.picnick.app.ai.OnnxMultimodalEmbedder
import com.picnick.app.ai.smallModelSpecs
import com.picnick.app.ai.useSpecs
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.knowledge.VisualConceptEntry
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.cancelAndJoinAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class ConceptTextCacheTest {

    private lateinit var app: PicnickApp
    private lateinit var context: Context
    private lateinit var modelDir: File
    private lateinit var packDir: File
    private var modelSpecs = ModelManager.DEFAULT_SPECS
    private val viewModels = mutableListOf<PicnickViewModel>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        context = app
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        resetAndroidViewModelFactory()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")

        packDir = File(app.filesDir, "knowledge_packs").apply { deleteRecursively() }
        modelDir = File(app.filesDir, "models/siglip2_v2").apply {
            deleteRecursively()
            mkdirs()
        }

        app.onCreate()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        runBlocking {
            app.container.preferences.setIndexingPaused(true)
            app.container.preferences.setOnboardingCompletedVersion(1)
        }
    }

    @After
    fun tearDown() {
        viewModels.forEach { it.cancelAndJoinAll() }
        runCatching { app.container.database.close() }
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        resetAndroidViewModelFactory()
        resetDataStoreSingleton()
        packDir.deleteRecursively()
        modelDir.deleteRecursively()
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

    private fun writeModelConfig(
        version: Int = 2,
        maxTextTokens: Int = 64,
        convertTraditionalToSimplified: Boolean = false,
        expectedEmbeddingDim: Int = 4
    ) {
        File(modelDir, "model_config.json").writeText(
            """
            {
              "version": $version,
              "maxTextTokens": $maxTextTokens,
              "convertTraditionalToSimplified": $convertTraditionalToSimplified,
              "expectedEmbeddingDim": $expectedEmbeddingDim
            }
            """.trimIndent()
        )
    }

    private fun stampModelFiles(tokenizerPayload: ByteArray = "tok_v1_payload".toByteArray()) {
        modelDir.mkdirs()
        File(modelDir, ModelManager.VISION_MODEL_FILE).writeBytes(byteArrayOf(1, 2, 3))
        File(modelDir, ModelManager.TEXT_MODEL_FILE).writeBytes(byteArrayOf(4, 5, 6))
        File(modelDir, ModelManager.TOKENIZER_FILE).writeBytes(tokenizerPayload)
        modelSpecs = smallModelSpecs(vision = 3, text = 3, tokenizer = tokenizerPayload.size)
        app.container.modelManager.useSpecs(modelSpecs)
    }

    private fun normalizedVector(dim: Int, seed: Int): FloatArray {
        val raw = FloatArray(dim) { i -> ((seed + i) % 17 + 1).toFloat() }
        return EmbeddingCodec.normalize(raw)
    }

    private fun countCompletableDeferredWaiters(deferred: CompletableDeferred<*>): Int {
        val jobSupportClass = Class.forName("kotlinx.coroutines.JobSupport")
        val stateField = jobSupportClass.getDeclaredField("_state\$volatile").apply { isAccessible = true }
        val state = stateField.get(deferred) ?: return 0
        val jobNodeClass = Class.forName("kotlinx.coroutines.JobNode")
        if (jobNodeClass.isInstance(state)) return 1
        val nodeListClass = Class.forName("kotlinx.coroutines.NodeList")
        if (!nodeListClass.isInstance(state)) return 0
        val llNodeClass = Class.forName("kotlinx.coroutines.internal.LockFreeLinkedListNode")
        val getNextNode = llNodeClass.getMethod("getNextNode")
        var count = 0
        var cur = getNextNode.invoke(state)
        var guard = 0
        while (cur != null && cur !== state && guard++ < 256) {
            if (jobNodeClass.isInstance(cur)) count++
            cur = getNextNode.invoke(cur)
        }
        return count
    }

    private fun awaitSingleFlightWaiters(
        embedder: OnnxMultimodalEmbedder,
        expectedWaiters: Int,
        timeoutMs: Long = 5_000L
    ) {
        val inFlightLock = ReflectionHelpers.getField<Any>(embedder, "inFlightLock")
        val inFlightMap = ReflectionHelpers.getField<Map<String, CompletableDeferred<FloatArray?>>>(
            embedder,
            "inFlightTextRequests"
        )
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val flight = synchronized(inFlightLock) { inFlightMap.values.firstOrNull() }
            if (flight != null && countCompletableDeferredWaiters(flight) >= expectedWaiters) {
                return
            }
            Thread.sleep(2)
        }
        val finalFlight = synchronized(inFlightLock) { inFlightMap.values.firstOrNull() }
        val actual = finalFlight?.let { countCompletableDeferredWaiters(it) } ?: -1
        throw AssertionError("Timed out awaiting $expectedWaiters single-flight waiters (actual=$actual)")
    }

    // =========================================================================
    // 1. Fixed Whitelist Deterministic Ordering, Cap (<= 100), & ~300 KiB Bound
    // =========================================================================

    @Test
    fun fixedWhitelist_isDeterministic_cappedAt100_and_binaryFileSizeIsBounded() {
        val manager = KnowledgePackManager(context)
        val snapshot = manager.snapshot.value

        val wl1 = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = true)
        val wl2 = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = true)
        assertEquals(wl1, wl2)
        assertTrue(wl1.isNotEmpty())
        assertTrue("Expected <= 100 whitelist entries, got ${wl1.size}", wl1.size <= VisualConceptResolver.MAX_WHITELIST_PROMPTS)

        // All (lexiconNamespace, finalPromptNormalized) pairs must be distinct
        val keys = wl1.map { it.lexiconNamespace to it.finalPromptNormalized }
        assertEquals(keys.size, keys.toSet().size)

        // Built-in canonical prompts appear first in exact order
        val expectedFirstCanonical = listOf(
            "人物", "美食", "cosplay", "風景", "貓", "狗", "夜景", "旅遊", "腳踏車"
        ).map { VisualConceptResolver.resolve(it, snapshot, lexiconEnabled = true).prompt.trim().lowercase() }
        assertEquals(expectedFirstCanonical, wl1.take(9).map { it.finalPromptNormalized })

        // Lexicon disabled uses v2_lex0 namespace and respects <= 100 cap
        val wlOff = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = false)
        assertTrue(wlOff.isNotEmpty())
        assertTrue(wlOff.size <= 100)
        assertTrue(wlOff.all { it.lexiconNamespace == "v2_lex0" })

        // Pad snapshot with extra non-ambiguous entries so buildWhitelist hits full 100 capacity
        val extraConcepts = (1..120).map { idx ->
            VisualConceptEntry(
                id = "extra_$idx",
                zhAliases = listOf("測試物體$idx"),
                enCanonical = "test object $idx",
                promptMode = "en",
                ambiguous = false
            )
        }
        val full100 = VisualConceptResolver.buildWhitelist(
            snapshot.copy(visualConcepts = snapshot.visualConcepts + extraConcepts),
            lexiconEnabled = true
        )
        assertEquals(100, full100.size)

        // Populate 100 x 768-dim Float32 normalized vectors into ConceptTextCache
        val cacheFile = File(modelDir, ModelManager.CONCEPT_TEXT_CACHE_FILE)
        val cache = ConceptTextCache(cacheFile)
        val header = ConceptTextCache.CacheHeaderKey(
            modelVersion = 2,
            tokenizerStamp = "100_1000_64_false",
            promptVersion = VisualConceptResolver.PROMPT_VERSION,
            expectedDim = 768
        )
        val whitelistSet = full100.map { it.lexiconNamespace to it.finalPromptNormalized }.toSet()
        val batch = full100.mapIndexed { idx, entry ->
            Triple(entry.lexiconNamespace, entry.finalPromptNormalized, normalizedVector(768, idx + 1))
        }
        val added = cache.putBatchAndPersist(
            header = header,
            batch = batch,
            whitelistKeys = whitelistSet,
            expectedGen = cache.currentGen()
        )
        assertEquals(100, added)
        assertEquals(100, cache.entryCount())

        // Attempting to add a 101st distinct entry via an expanded key set remains bounded at 100
        val extraKey = "v2_lex1" to "a photo of overflow item"
        assertTrue(
            cache.putAndPersistIfWhitelisted(
                header = header,
                lexiconNamespace = extraKey.first,
                promptNormalized = extraKey.second,
                vector = normalizedVector(768, 999),
                whitelistKeys = whitelistSet + extraKey,
                expectedGen = cache.currentGen()
            )
        )
        assertEquals(100, cache.entryCount())

        // 100 x 768 Float32 (~307 KiB + small headers/strings) must be ~300-330 KiB, well under 2 MiB
        val sizeBytes = cache.fileSizeBytes()
        assertTrue("Expected ~300-340 KiB binary cache, got $sizeBytes bytes", sizeBytes in 300_000L..340_000L)
    }

    // =========================================================================
    // 2. Zero Private Query Persistence
    // =========================================================================

    @Test
    fun privateQueries_areCachedInRamLruOnly_andNeverPersistedToDisk() = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()
        val manager = KnowledgePackManager(context)
        val snapshot = manager.snapshot.value
        val whitelist = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = true)
        val modelManager = ModelManager(context, modelSpecs)
        val inferenceCount = AtomicInteger(0)

        val embedder = OnnxMultimodalEmbedder(
            modelManager = modelManager,
            whitelistProvider = { whitelist }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = { q ->
                val idx = inferenceCount.incrementAndGet()
                normalizedVector(4, idx + q.length)
            }
        }

        val privateQueries = listOf("我的秘密收據123", "張三病歷", "台北101私人行程")
        for (raw in privateQueries) {
            val resolved = VisualConceptResolver.resolve(raw, snapshot, lexiconEnabled = true)
            val v1 = embedder.encodeText(resolved.prompt, resolved.cacheNamespace)
            assertNotNull(v1)
            // Also test raw private query string directly
            val vRaw = embedder.encodeText(raw, resolved.cacheNamespace)
            assertNotNull(vRaw)
            // Immediate repeat hits RAM LRU without extra inference
            val beforeRepeat = inferenceCount.get()
            val vRepeat = embedder.encodeText(resolved.prompt, resolved.cacheNamespace)
            assertArrayEquals(v1, vRepeat, 1e-6f)
            assertEquals(beforeRepeat, inferenceCount.get())
        }

        // Before any whitelist term is encoded, persistent cache file should not even exist
        val cacheFile = modelManager.conceptTextCacheFile
        assertFalse("Private queries must not create concept_text_cache_v1.bin", cacheFile.exists())

        // Now encode 1 whitelist term ("貓") -> persists ONLY that whitelist entry
        val catResolved = VisualConceptResolver.resolve("貓", snapshot, lexiconEnabled = true)
        val catVec = embedder.encodeText(catResolved.prompt, catResolved.cacheNamespace)
        assertNotNull(catVec)
        assertTrue(cacheFile.exists())

        // Inspect raw bytes of concept_text_cache_v1.bin for ANY private substring
        val rawText = cacheFile.readBytes().toString(Charsets.UTF_8)
        val forbidden = listOf("秘密", "收據", "張三", "病歷", "台北101", "私人行程")
        for (term in forbidden) {
            assertFalse("Raw cache file must NEVER contain private term '$term'", rawText.contains(term))
        }

        // Verify a fresh ConceptTextCache from disk contains ONLY the whitelist entry, none of the private queries
        val freshCache = ConceptTextCache(cacheFile)
        val tok = modelManager.tokenizerFile
        val header = ConceptTextCache.CacheHeaderKey(
            modelVersion = 2,
            tokenizerStamp = "${tok.length()}_${tok.lastModified()}_64_false",
            promptVersion = VisualConceptResolver.PROMPT_VERSION,
            expectedDim = 4
        )
        assertTrue(freshCache.loadIntoMemoryIfValid(header))
        assertEquals(1, freshCache.entryCount())
        assertNotNull(freshCache.get(header, catResolved.cacheNamespace, catResolved.prompt.trim().lowercase()))
        for (raw in privateQueries) {
            val resolved = VisualConceptResolver.resolve(raw, snapshot, lexiconEnabled = true)
            assertNull(freshCache.get(header, resolved.cacheNamespace, resolved.prompt.trim().lowercase()))
            assertNull(freshCache.get(header, resolved.cacheNamespace, raw.trim().lowercase()))
        }
    }

    // =========================================================================
    // 3. Zero Text Model Load on Hit (Restart & unloadTextModel) + Config Refresh
    // =========================================================================

    @Test
    fun coldRestartAndUnloadTextModel_diskHitSkipsEnsureTextLoaded_and_refreshesModelConfigFirst() = runBlocking {
        // Custom version=7 and dim=8 in model_config.json (different from ModelConfig defaults version=2, dim=768)
        writeModelConfig(version = 7, maxTextTokens = 64, convertTraditionalToSimplified = false, expectedEmbeddingDim = 8)
        stampModelFiles()

        val manager = KnowledgePackManager(context)
        val snapshot = manager.snapshot.value
        val whitelist = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = true)
        val modelManager1 = ModelManager(context, modelSpecs)
        val expectedCatVec = normalizedVector(8, 42)

        val warmEmbedder = OnnxMultimodalEmbedder(
            modelManager = modelManager1,
            whitelistProvider = { whitelist }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = { expectedCatVec }
        }

        val catResolved = VisualConceptResolver.resolve("貓", snapshot, lexiconEnabled = true)
        val encoded = warmEmbedder.encodeText(catResolved.prompt, catResolved.cacheNamespace)
        assertArrayEquals(expectedCatVec, encoded, 1e-6f)
        assertTrue(modelManager1.conceptTextCacheFile.exists())

        // unloadTextModel() clears RAM LRU while preserving concept_text_cache_v1.bin on disk
        warmEmbedder.unloadTextModel()
        assertTrue("unloadTextModel must preserve persistent concept cache", modelManager1.conceptTextCacheFile.exists())

        // Simulate cold restart with fresh ModelManager + OnnxMultimodalEmbedder (without calling ensureTextLoaded)
        val ensureAttempts = AtomicInteger(0)
        val inferenceCalls = AtomicInteger(0)
        val modelManager2 = ModelManager(context, modelSpecs)
        val coldEmbedder = OnnxMultimodalEmbedder(
            modelManager = modelManager2,
            whitelistProvider = { whitelist }
        ).apply {
            onEnsureTextLoadedAttempt = { ensureAttempts.incrementAndGet() }
            ensureTextLoadedOverride = { error("ensureTextLoaded must NEVER be called on disk cache hit") }
            textInferenceOverride = {
                inferenceCalls.incrementAndGet()
                error("ONNX inference must NEVER run on disk cache hit")
            }
        }

        // Seed Room photo with version=7 and matching 8-dim vector
        app.container.photoDao.upsertReplace(
            listOf(
                PhotoEntity(
                    mediaId = 101L,
                    contentUri = "content://media/external/images/media/101",
                    displayName = "cat.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = 1_700_000_000_000L,
                    dateModifiedSeconds = 200L,
                    width = 1000,
                    height = 1000,
                    isScreenshot = false,
                    sourceType = PhotoSourceType.CAMERA.key,
                    embedding = EmbeddingCodec.encode(expectedCatVec),
                    embeddingVersion = 7,
                    indexedAtMillis = 500L,
                    isVisible = true,
                    contentVersion = 1L,
                    mediaInstanceId = 101L
                )
            )
        )

        val engine = HybridSearchEngine(
            photoDao = app.container.photoDao,
            embedder = coldEmbedder,
            knowledgePackManager = manager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { true }
        )

        // First cold search -> must refresh model_config.json (version=7, dim=8) BEFORE lookup, hit disk cache with 0 ensureTextLoaded calls!
        val collector1 = SearchSpanCollector()
        val res1 = withContext(SearchTelemetryContext(collector1)) {
            engine.search(SearchFilter(query = "貓", scope = SearchScope.CONTENT))
        }
        assertEquals(7, coldEmbedder.config.version)
        assertEquals(8, coldEmbedder.config.expectedEmbeddingDim)
        assertEquals(listOf(101L), res1.items.map { it.photo.mediaId })
        assertEquals(0, ensureAttempts.get())
        assertEquals(0, inferenceCalls.get())
        assertEquals(0, collector1.textInferenceCount)
        assertEquals(0, collector1.modelReloadCount)
        assertEquals(CacheHitLevel.DISK_CACHE, collector1.resolveCacheHitLevel())

        // Repeat search -> hits RAM LRU with 0 ensureTextLoaded calls
        val collector2 = SearchSpanCollector()
        val res2 = withContext(SearchTelemetryContext(collector2)) {
            engine.search(SearchFilter(query = "貓", scope = SearchScope.CONTENT))
        }
        assertEquals(listOf(101L), res2.items.map { it.photo.mediaId })
        assertEquals(0, ensureAttempts.get())
        assertEquals(0, inferenceCalls.get())
        assertEquals(CacheHitLevel.MEMORY_LRU, collector2.resolveCacheHitLevel())
    }

    // =========================================================================
    // 4. Single-Flight Concurrency Dedup & Leader Cancel / Error Safety
    // =========================================================================

    @Test
    fun singleFlightConcurrencyDedup_8ConcurrentMissesRunOnce_and_leaderCancelOrErrorDoesNotHangFollowers() = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()
        val manager = KnowledgePackManager(context)
        val whitelist = VisualConceptResolver.buildWhitelist(manager.snapshot.value, lexiconEnabled = true)
        val modelManager = ModelManager(context, modelSpecs)

        val inferenceCalls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val expectedVec = normalizedVector(4, 19)

        val embedder = OnnxMultimodalEmbedder(
            modelManager = modelManager,
            whitelistProvider = { whitelist }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = {
                inferenceCalls.incrementAndGet()
                entered.complete(Unit)
                release.await()
                expectedVec
            }
        }

        // Part A: 8 concurrent cache misses share 1 ONNX inference
        val cat = VisualConceptResolver.resolve("貓", manager.snapshot.value, lexiconEnabled = true)
        val results = coroutineScope {
            val jobs = (1..8).map {
                async(Dispatchers.Default) {
                    embedder.encodeText(cat.prompt, cat.cacheNamespace)
                }
            }
            withTimeout(5_000L) { entered.await() }
            awaitSingleFlightWaiters(embedder, expectedWaiters = 7)
            assertEquals(1, inferenceCalls.get())
            release.complete(Unit)
            withTimeout(5_000L) { jobs.awaitAll() }
        }
        assertEquals(1, inferenceCalls.get())
        results.forEach { vec ->
            assertNotNull(vec)
            assertArrayEquals(expectedVec, vec, 1e-6f)
        }

        // Part B: Leader failure completes followers cleanly with null (no deadlock/hang) and allows subsequent retry
        val enteredErr = CompletableDeferred<Unit>()
        val releaseErr = CompletableDeferred<Unit>()
        val shouldFail = AtomicBoolean(true)
        embedder.textInferenceOverride = {
            inferenceCalls.incrementAndGet()
            if (shouldFail.get()) {
                enteredErr.complete(Unit)
                releaseErr.await()
                throw IllegalStateException("simulated inference failure")
            }
            normalizedVector(4, 23)
        }
        val dog = VisualConceptResolver.resolve("狗", manager.snapshot.value, lexiconEnabled = true)
        val errResults = coroutineScope {
            val jobs = (1..4).map {
                async(Dispatchers.Default) {
                    embedder.encodeText(dog.prompt, dog.cacheNamespace)
                }
            }
            withTimeout(5_000L) { enteredErr.await() }
            awaitSingleFlightWaiters(embedder, expectedWaiters = 3)
            releaseErr.complete(Unit)
            withTimeout(5_000L) { jobs.awaitAll() }
        }
        assertEquals(2, inferenceCalls.get())
        assertTrue(errResults.all { it == null })

        // Retry succeeds cleanly
        shouldFail.set(false)
        assertNotNull(embedder.encodeText(dog.prompt, dog.cacheNamespace))
        val callsBeforePartC = inferenceCalls.get()

        // Part C: Leader cancellation does not hang followers
        val enteredCancel = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()
        embedder.textInferenceOverride = {
            inferenceCalls.incrementAndGet()
            enteredCancel.complete(Unit)
            releaseCancel.await()
            normalizedVector(4, 31)
        }
        val food = VisualConceptResolver.resolve("美食", manager.snapshot.value, lexiconEnabled = true)
        coroutineScope {
            val leader = async(Dispatchers.Default) {
                embedder.encodeText(food.prompt, food.cacheNamespace)
            }
            withTimeout(5_000L) { enteredCancel.await() }
            val follower1 = async(Dispatchers.Default) {
                embedder.encodeText(food.prompt, food.cacheNamespace)
            }
            val follower2 = async(Dispatchers.Default) {
                embedder.encodeText(food.prompt, food.cacheNamespace)
            }
            // Wait deterministically until both followers are suspended on the leader's single-flight Deferred
            awaitSingleFlightWaiters(embedder, expectedWaiters = 2)
            // Cancel leader while inference is suspended and both followers are awaiting
            leader.cancel()
            withTimeout(5_000L) { leader.join() }
            val f1 = withTimeout(5_000L) { follower1.await() }
            val f2 = withTimeout(5_000L) { follower2.await() }
            assertNull(f1)
            assertNull(f2)
            assertEquals(callsBeforePartC + 1, inferenceCalls.get())
            releaseCancel.complete(Unit)
        }
        // Subsequent fresh call succeeds and is not blocked by stale inFlightTextRequests entry
        embedder.textInferenceOverride = { normalizedVector(4, 31) }
        assertNotNull(embedder.encodeText(food.prompt, food.cacheNamespace))
    }

    // =========================================================================
    // 5. Version & Lexicon Invalidation + deleteModels Lifecycle Fencing
    // =========================================================================

    @Test
    fun versionAndLexiconInvalidation_missesOldEntriesWithoutReindexingPhotos() = runBlocking {
        writeModelConfig(version = 2, maxTextTokens = 64, convertTraditionalToSimplified = false, expectedEmbeddingDim = 4)
        stampModelFiles("tok_v1".toByteArray())

        val manager = KnowledgePackManager(context)
        val modelManager = ModelManager(context, modelSpecs)
        val whitelist = VisualConceptResolver.buildWhitelist(manager.snapshot.value, lexiconEnabled = true)
        val cache = ConceptTextCache(modelManager.conceptTextCacheFile)
        val tok = modelManager.tokenizerFile
        val baseHeader = ConceptTextCache.CacheHeaderKey(
            modelVersion = 2,
            tokenizerStamp = "${tok.length()}_${tok.lastModified()}_64_false",
            promptVersion = VisualConceptResolver.PROMPT_VERSION,
            expectedDim = 4
        )
        val vec = normalizedVector(4, 11)
        val elephantOn = VisualConceptResolver.resolve("大象", manager.snapshot.value, lexiconEnabled = true)
        assertTrue(
            cache.putAndPersistIfWhitelisted(
                header = baseHeader,
                lexiconNamespace = elephantOn.cacheNamespace,
                promptNormalized = elephantOn.prompt.trim().lowercase(),
                vector = vec,
                whitelistKeys = whitelist.map { it.lexiconNamespace to it.finalPromptNormalized }.toSet(),
                expectedGen = cache.currentGen()
            )
        )
        assertNotNull(cache.get(baseHeader, elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase()))

        // 1. modelVersion change misses
        assertNull(cache.get(baseHeader.copy(modelVersion = 3), elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase()))
        // 2. tokenizerStamp change (file length/mtime or maxTextTokens/convertT2S) misses
        assertNull(cache.get(baseHeader.copy(tokenizerStamp = "999_2000_64_false"), elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase()))
        assertNull(cache.get(baseHeader.copy(tokenizerStamp = "${tok.length()}_${tok.lastModified()}_128_false"), elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase()))
        assertNull(cache.get(baseHeader.copy(tokenizerStamp = "${tok.length()}_${tok.lastModified()}_64_true"), elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase()))
        // 3. promptVersion change misses
        assertNull(cache.get(baseHeader.copy(promptVersion = VisualConceptResolver.PROMPT_VERSION + 1), elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase()))
        // 4. expectedDim change misses
        assertNull(cache.get(baseHeader.copy(expectedDim = 8), elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase()))

        // 5. Lexicon toggle & KnowledgePackManager version bump invalidate namespace without touching indexed photos
        app.container.photoDao.upsertReplace(
            listOf(
                PhotoEntity(
                    mediaId = 55L,
                    contentUri = "content://media/55",
                    displayName = "elephant.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = 1_700_000_000_000L,
                    dateModifiedSeconds = 200L,
                    width = 1000,
                    height = 1000,
                    isScreenshot = false,
                    embedding = EmbeddingCodec.encode(vec),
                    embeddingVersion = 2,
                    indexedAtMillis = 123456L,
                    isVisible = true
                )
            )
        )

        val inferenceCalls = AtomicInteger(0)
        val embedder = OnnxMultimodalEmbedder(
            modelManager = modelManager,
            whitelistProvider = {
                VisualConceptResolver.buildWhitelist(manager.snapshot.value, app.container.visualConceptLexiconEnabled)
            }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = {
                inferenceCalls.incrementAndGet()
                normalizedVector(4, 15)
            }
        }

        // Write valid cache under baseHeader via fresh encodeText -> hit (0 inference)
        val cache2 = ConceptTextCache(modelManager.conceptTextCacheFile)
        assertTrue(cache2.putAndPersistIfWhitelisted(baseHeader, elephantOn.cacheNamespace, elephantOn.prompt.trim().lowercase(), vec, whitelist.map { it.lexiconNamespace to it.finalPromptNormalized }.toSet(), cache2.currentGen()))

        // Toggle lexicon OFF -> resolved prompt/namespace becomes v2_lex0 -> misses v2_lex1 cache and computes fresh
        val elephantOff = VisualConceptResolver.resolve("大象", manager.snapshot.value, lexiconEnabled = false)
        assertEquals("v2_lex0", elephantOff.cacheNamespace)
        embedder.notifyWhitelistEnvironmentChanged()
        assertNotNull(embedder.encodeText(elephantOff.prompt, elephantOff.cacheNamespace))
        assertEquals(1, inferenceCalls.get())

        // Update knowledge pack to v2 -> namespace becomes v2_lex2 -> misses v2_lex1/v2_lex0
        packDir.mkdirs()
        File(packDir, "visual_concepts_zh_en.json").writeText(
            """
            {
              "type": "visual_concepts",
              "packId": "visual_concepts_zh_en",
              "version": 2,
              "items": [
                { "id": "elephant", "zhAliases": ["大象"], "enCanonical": "an elephant", "promptMode": "en", "ambiguous": false }
              ]
            }
            """.trimIndent()
        )
        manager.reloadFromDisk()
        embedder.notifyWhitelistEnvironmentChanged()
        val elephantV2 = VisualConceptResolver.resolve("大象", manager.snapshot.value, lexiconEnabled = true)
        assertEquals("v2_lex2", elephantV2.cacheNamespace)
        assertNotNull(embedder.encodeText(elephantV2.prompt, elephantV2.cacheNamespace))
        assertEquals(2, inferenceCalls.get())

        // Photo indexing state untouched (no album re-index triggered)
        val photoAfter = app.container.photoDao.getPhoto(55L)!!
        assertEquals(123456L, photoAfter.indexedAtMillis)
        assertEquals(2, photoAfter.embeddingVersion)
        assertEquals(0, app.container.photoDao.countUnindexed())
    }

    @Test
    fun deleteModels_cancelsPrewarm_deletesCacheFile_and_fencesLatePrewarmWriteBack() = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()

        val realEmbedder = app.container.embedder as OnnxMultimodalEmbedder
        val enteredPrewarm = CompletableDeferred<Unit>()
        val releasePrewarm = CompletableDeferred<Unit>()
        realEmbedder.ensureTextLoadedOverride = { true }
        realEmbedder.textInferenceOverride = {
            enteredPrewarm.complete(Unit)
            releasePrewarm.await()
            normalizedVector(4, 7)
        }

        // Launch prewarm in background and wait until it is inside textInferenceOverride
        val whitelist = VisualConceptResolver.buildWhitelist(app.container.knowledgePackManager.snapshot.value, true).take(15)
        val prewarmJob = launch(Dispatchers.IO) {
            realEmbedder.prewarmWhitelist(whitelist)
        }
        withTimeout(5_000L) { enteredPrewarm.await() }

        // Execute deleteModels semantics (cancel prewarm, clearPersistentConceptCache, unloadAllModels, deleteModels)
        prewarmJob.cancel()
        realEmbedder.clearPersistentConceptCache()
        releasePrewarm.complete(Unit)
        runCatching { prewarmJob.join() }
        realEmbedder.unloadAllModels()
        app.container.modelManager.deleteModels()

        // Verify cache & model files deleted and never resurrected by late background write-back
        assertFalse(app.container.modelManager.conceptTextCacheFile.exists())
        assertFalse(app.container.modelManager.visionModelFile.exists())
        assertFalse(app.container.modelManager.textModelFile.exists())
        assertFalse(app.container.modelManager.tokenizerFile.exists())
    }

    // =========================================================================
    // 6. Corrupt / Truncated / NaN / Zero-Norm Handling & Low-Resource Prewarm
    // =========================================================================

    @Test
    fun corruptTruncatedNanAndZeroNormCaches_areDiscardedSafely() {
        val cacheFile = File(modelDir, ModelManager.CONCEPT_TEXT_CACHE_FILE)
        val header = ConceptTextCache.CacheHeaderKey(
            modelVersion = 2,
            tokenizerStamp = "100_1000_64_false",
            promptVersion = VisualConceptResolver.PROMPT_VERSION,
            expectedDim = 4
        )
        val wl = setOf("v2_lex1" to "一張貓的照片, cute cat")

        // Reject NaN, Infinity, and zero-norm vectors on write
        val writer = ConceptTextCache(cacheFile)
        assertFalse(writer.putAndPersistIfWhitelisted(header, "v2_lex1", "一張貓的照片, cute cat", floatArrayOf(Float.NaN, 0f, 1f, 0f), wl, writer.currentGen()))
        assertFalse(writer.putAndPersistIfWhitelisted(header, "v2_lex1", "一張貓的照片, cute cat", floatArrayOf(Float.POSITIVE_INFINITY, 0f, 1f, 0f), wl, writer.currentGen()))
        assertFalse(writer.putAndPersistIfWhitelisted(header, "v2_lex1", "一張貓的照片, cute cat", floatArrayOf(0f, 0f, 0f, 0f), wl, writer.currentGen()))
        assertFalse(cacheFile.exists())

        // Helper to seed valid cache file
        fun writeValidFile() {
            val c = ConceptTextCache(cacheFile)
            assertTrue(c.putAndPersistIfWhitelisted(header, "v2_lex1", "一張貓的照片, cute cat", normalizedVector(4, 5), wl, c.currentGen()))
            assertTrue(cacheFile.exists())
        }

        // 1. Corrupt magic
        writeValidFile()
        RandomAccessFile(cacheFile, "rw").use { raf ->
            raf.seek(0)
            raf.writeInt(0x12345678)
        }
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse("Corrupt magic cache file must be deleted", cacheFile.exists())

        // 2. Corrupt CRC32 (flip last byte)
        writeValidFile()
        RandomAccessFile(cacheFile, "rw").use { raf ->
            raf.seek(raf.length() - 1)
            val b = raf.readByte().toInt()
            raf.seek(raf.length() - 1)
            raf.writeByte(b xor 0xFF)
        }
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse("Corrupt CRC cache file must be deleted", cacheFile.exists())

        // 3. Truncated file
        writeValidFile()
        RandomAccessFile(cacheFile, "rw").use { raf ->
            raf.setLength(raf.length() / 2)
        }
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse("Truncated cache file must be deleted", cacheFile.exists())

        // 4. Crafted valid-CRC payload containing a NaN vector (or zero-norm) must be rejected & deleted
        fun writeCraftedVectorFile(vec: FloatArray) {
            val payloadStream = ByteArrayOutputStream()
            DataOutputStream(payloadStream).use { pdos ->
                pdos.writeInt(header.modelVersion)
                pdos.writeUTF(header.tokenizerStamp)
                pdos.writeInt(header.promptVersion)
                pdos.writeInt(header.expectedDim)
                pdos.writeInt(1)
                pdos.writeUTF("v2_lex1")
                pdos.writeUTF("一張貓的照片, cute cat")
                pdos.writeInt(vec.size)
                vec.forEach { pdos.writeFloat(it) }
            }
            val payload = payloadStream.toByteArray()
            val crc = CRC32().apply { update(payload) }.value
            DataOutputStream(cacheFile.outputStream()).use { dos ->
                dos.writeInt(ConceptTextCache.MAGIC)
                dos.writeInt(ConceptTextCache.FORMAT_VERSION)
                dos.writeInt(payload.size)
                dos.write(payload)
                dos.writeLong(crc)
            }
        }

        writeCraftedVectorFile(floatArrayOf(Float.NaN, 1f, 0f, 0f))
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse("NaN payload cache file must be deleted", cacheFile.exists())

        writeCraftedVectorFile(floatArrayOf(0f, 0f, 0f, 0f))
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse("Zero-norm payload cache file must be deleted", cacheFile.exists())

        // Recovers cleanly after discard
        writeValidFile()
        assertNotNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
    }

    @Test
    fun prewarmWhitelist_pausesOnForegroundSearchOrResourceConstraint_and_resumesWithoutRecomputing() = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()

        val manager = KnowledgePackManager(context)
        val modelManager = ModelManager(context, modelSpecs)
        val entries = VisualConceptResolver.buildWhitelist(manager.snapshot.value, lexiconEnabled = true).take(15)
        val inferenceCalls = AtomicInteger(0)
        val pauseFlag = AtomicBoolean(false)
        val constrainedFlag = AtomicBoolean(false)

        val embedder = OnnxMultimodalEmbedder(
            modelManager = modelManager,
            whitelistProvider = { entries }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = { q ->
                val count = inferenceCalls.incrementAndGet()
                // Pause right after the 10th entry (end of batch 1, PREWARM_BATCH_SIZE = 10)
                if (count == 10) {
                    pauseFlag.set(true)
                }
                normalizedVector(4, count + q.length)
            }
        }

        // 1. Resource constrained (low storage / low battery / power-save / thermal) skips prewarm
        constrainedFlag.set(true)
        val skippedWarmed = embedder.prewarmWhitelist(
            entries = entries,
            shouldPause = { pauseFlag.get() },
            isResourceConstrained = { constrainedFlag.get() }
        )
        assertEquals(0, skippedWarmed)
        assertEquals(0, inferenceCalls.get())
        constrainedFlag.set(false)

        // 2. Active foreground search triggers pause after batch 1 (10 entries warmed & persisted)
        val partialWarmed = embedder.prewarmWhitelist(
            entries = entries,
            shouldPause = { pauseFlag.get() },
            isResourceConstrained = { constrainedFlag.get() }
        )
        assertEquals(10, partialWarmed)
        assertEquals(10, inferenceCalls.get())

        // 3. Resume once foreground search finishes: warms only remaining 5 entries without recomputing batch 1
        pauseFlag.set(false)
        val resumedWarmed = embedder.prewarmWhitelist(
            entries = entries,
            shouldPause = { pauseFlag.get() },
            isResourceConstrained = { constrainedFlag.get() }
        )
        assertEquals(5, resumedWarmed)
        assertEquals(15, inferenceCalls.get())
    }

    @Test
    fun viewModel_prewarmRespectsResourceConstraint_and_deleteModelsFencesBackgroundPrewarm(): Unit = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()

        val realEmbedder = app.container.embedder as OnnxMultimodalEmbedder
        val enteredPrewarm = CompletableDeferred<Unit>()
        val releasePrewarm = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        realEmbedder.ensureTextLoadedOverride = { true }
        realEmbedder.textInferenceOverride = {
            calls.incrementAndGet()
            enteredPrewarm.complete(Unit)
            releasePrewarm.await()
            normalizedVector(4, 33)
        }

        // Start ViewModel: deferred prewarm triggers once preferences emit on Main looper
        val vm = PicnickViewModel(app).also { viewModels += it }
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val enterDeadline = System.nanoTime() + 5_000_000_000L
        while (!enteredPrewarm.isCompleted && System.nanoTime() < enterDeadline) {
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue("Expected ViewModel prewarm to enter inference", enteredPrewarm.isCompleted)

        // Invoke ViewModel.deleteModels() while prewarm is suspended inside inference
        vm.deleteModels()
        releasePrewarm.complete(Unit)

        val deleteDeadline = System.nanoTime() + 5_000_000_000L
        while ((app.container.modelManager.visionModelFile.exists() ||
                app.container.modelManager.conceptTextCacheFile.exists()) &&
            System.nanoTime() < deleteDeadline
        ) {
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertFalse(app.container.modelManager.visionModelFile.exists())
        assertFalse(app.container.modelManager.conceptTextCacheFile.exists())
        assertTrue(calls.get() >= 1)

        // Second ViewModel with resource constraint enabled skips prewarm completely
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()
        val callsBeforeConstrained = calls.get()
        realEmbedder.textInferenceOverride = {
            calls.incrementAndGet()
            normalizedVector(4, 34)
        }
        val vm2 = PicnickViewModel(app).apply {
            prewarmResourceConstrainedProvider = { true }
        }.also { viewModels += it }
        val waitConstrainedDeadline = System.nanoTime() + 300_000_000L
        while (System.nanoTime() < waitConstrainedDeadline) {
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue(vm2.prefsReady.value)
        assertEquals(callsBeforeConstrained, calls.get())
    }

    @Test
    fun qa41_sameProcessTokenizerReplacementInvalidatesRamAndDiskCacheWithoutRestart(): Unit = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles(tokenizerPayload = "tok_v1_payload".toByteArray())

        val mm = ModelManager(context, modelSpecs)
        val inferenceCalls = AtomicInteger(0)
        val v1 = normalizedVector(4, 101)
        val v2 = normalizedVector(4, 202)
        val embedder = OnnxMultimodalEmbedder(
            modelManager = mm,
            whitelistProvider = {
                listOf(
                    WhitelistPromptEntry(
                        lexiconNamespace = "builtin",
                        rawPrompt = "拉麵",
                        finalPromptNormalized = "拉麵"
                    )
                )
            }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = {
                val n = inferenceCalls.incrementAndGet()
                if (n == 1) v1 else v2
            }
        }

        // First call: cold inference -> warms RAM & disk cache
        val first = embedder.encodeText("拉麵", "builtin")
        assertNotNull(first)
        assertArrayEquals(v1, first!!, 1e-5f)
        assertEquals(1, inferenceCalls.get())

        // Second call before replacement: hits RAM cache (0 extra inference)
        val ramHit = embedder.encodeText("拉麵", "builtin")
        assertArrayEquals(v1, ramHit!!, 1e-5f)
        assertEquals(1, inferenceCalls.get())

        // Same-process tokenizer.json replacement (NO unloadTextModel / NO clearTextCache / NO restart)
        val tokFile = mm.tokenizerFile
        val oldMtime = tokFile.lastModified()
        tokFile.writeBytes("tok_v2_replaced_payload_longer".toByteArray())
        tokFile.setLastModified(oldMtime + 5_000L)

        // Third call: must NOT return stale v1 from RAM cache; must recompute and return v2
        val afterReplace = embedder.encodeText("拉麵", "builtin")
        assertNotNull(afterReplace)
        assertArrayEquals(v2, afterReplace!!, 1e-5f)
        assertEquals(2, inferenceCalls.get())

        // Fourth call under new tokenizer: hits RAM cache with v2 (no 3rd inference)
        val ramHitNew = embedder.encodeText("拉麵", "builtin")
        assertArrayEquals(v2, ramHitNew!!, 1e-5f)
        assertEquals(2, inferenceCalls.get())
    }

    @Test
    fun qa41_inFlightInferenceDoesNotWriteStaleVectorWhenTokenizerReplacedMidFlight(): Unit = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles(tokenizerPayload = "tok_v1_payload".toByteArray())

        val mm = ModelManager(context, modelSpecs)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val inferenceCalls = AtomicInteger(0)
        val v1 = normalizedVector(4, 303)
        val v2 = normalizedVector(4, 404)
        val embedder = OnnxMultimodalEmbedder(
            modelManager = mm,
            whitelistProvider = {
                listOf(
                    WhitelistPromptEntry(
                        lexiconNamespace = "builtin",
                        rawPrompt = "拉麵",
                        finalPromptNormalized = "拉麵"
                    )
                )
            }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = {
                val n = inferenceCalls.incrementAndGet()
                if (n == 1) {
                    entered.complete(Unit)
                    release.await()
                    v1
                } else {
                    v2
                }
            }
        }

        val job1 = async(Dispatchers.Default) { embedder.encodeText("拉麵", "builtin") }
        withTimeout(3_000L) { entered.await() }

        // Replace tokenizer while inference #1 is still in flight
        val tokFile = mm.tokenizerFile
        val oldMtime = tokFile.lastModified()
        tokFile.writeBytes("tok_v2_midflight_payload_changed".toByteArray())
        tokFile.setLastModified(oldMtime + 7_000L)

        release.complete(Unit)
        assertArrayEquals(v1, job1.await()!!, 1e-5f)

        // Next call must recompute v2 rather than reading stale v1 from RAM or disk
        val fresh = embedder.encodeText("拉麵", "builtin")
        assertNotNull(fresh)
        assertArrayEquals(v2, fresh!!, 1e-5f)
        assertEquals(2, inferenceCalls.get())
    }
}
