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
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.cancelAndJoinAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import java.lang.reflect.Modifier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class ConceptTextCacheProbeTest {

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

    @Test
    fun whitelistNormalization_builtInAndSeedCoverage_evictionAcrossNamespaces_and_partialPrivateQueryExclusion(): Unit = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()
        val manager = KnowledgePackManager(context)
        val snapshot = manager.snapshot.value
        val whitelistOn = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = true)
        val whitelistOff = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = false)

        // All 9 built-in canonical + key seed concepts (including 大象, 火車, 甜甜圈) are covered in the 100-entry cap
        assertEquals(100, whitelistOn.size)
        val promptsOn = whitelistOn.map { it.finalPromptNormalized }.toSet()
        assertTrue(promptsOn.contains("a photo of an elephant"))
        assertTrue(promptsOn.contains("a photo of a train"))
        assertTrue(promptsOn.contains("a photo of a donut"))
        assertTrue(promptsOn.contains("一張貓的照片, cute cat"))
        assertTrue(promptsOn.contains("一張cat的照片, cute cat"))

        val modelManager = ModelManager(context, modelSpecs)
        val inferenceCount = AtomicInteger(0)
        val embedder = OnnxMultimodalEmbedder(
            modelManager = modelManager,
            whitelistProvider = {
                VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = true) + whitelistOff
            }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = { q ->
                normalizedVector(4, inferenceCount.incrementAndGet() + q.hashCode())
            }
        }

        // Case & whitespace normalization: "  Cat  " hits the same normalized key as "cat"
        val catLower = VisualConceptResolver.resolve("cat", snapshot, true)
        val catMixedWs = VisualConceptResolver.resolve("  Cat  ", snapshot, true)
        val vCat1 = embedder.encodeText(catLower.prompt, catLower.cacheNamespace)
        val beforeMixed = inferenceCount.get()
        val vCat2 = embedder.encodeText(catMixedWs.prompt, catMixedWs.cacheNamespace)
        assertArrayEquals(vCat1, vCat2, 1e-6f)
        assertEquals(beforeMixed, inferenceCount.get())

        // Whitespace-padded "  大象  " resolves to "a photo of an elephant" and hits cache
        val elephantWs = VisualConceptResolver.resolve("  大象  ", snapshot, true)
        assertEquals("a photo of an elephant", elephantWs.prompt)
        val vEle1 = embedder.encodeText(elephantWs.prompt, elephantWs.cacheNamespace)
        val beforeEle2 = inferenceCount.get()
        val vEle2 = embedder.encodeText("  A Photo Of An Elephant ", elephantWs.cacheNamespace)
        assertArrayEquals(vEle1, vEle2, 1e-6f)
        assertEquals(beforeEle2, inferenceCount.get())

        // Private query partially containing a whitelist word is NEVER persisted to disk
        val partialPrivate = "大象的秘密照片123"
        val partialResolved = VisualConceptResolver.resolve(partialPrivate, snapshot, true)
        assertFalse(partialResolved.usedLexicon)
        assertEquals("一張大象的秘密照片123的照片", partialResolved.prompt)
        assertNotNull(embedder.encodeText(partialResolved.prompt, partialResolved.cacheNamespace))
        assertFalse(
            modelManager.conceptTextCacheFile.readBytes().toString(Charsets.UTF_8).contains("秘密照片123")
        )

        // Eviction behavior when both v2_lex1 (100 entries) and v2_lex0 (47 entries) are inserted under MAX_ENTRIES = 100
        val cache = ConceptTextCache(modelManager.conceptTextCacheFile)
        val tok = modelManager.tokenizerFile
        val header = ConceptTextCache.CacheHeaderKey(
            modelVersion = 2,
            tokenizerStamp = "${tok.length()}_${tok.lastModified()}_64_false",
            promptVersion = VisualConceptResolver.PROMPT_VERSION,
            expectedDim = 4
        )
        val combinedWhitelist = (whitelistOn + whitelistOff).map { it.lexiconNamespace to it.finalPromptNormalized }.toSet()
        val batchOn = whitelistOn.mapIndexed { i, e -> Triple(e.lexiconNamespace, e.finalPromptNormalized, normalizedVector(4, i + 1)) }
        val batchOff = whitelistOff.mapIndexed { i, e -> Triple(e.lexiconNamespace, e.finalPromptNormalized, normalizedVector(4, 500 + i)) }

        cache.putBatchAndPersist(header, batchOn, combinedWhitelist, cache.currentGen())
        assertEquals(100, cache.entryCount())
        cache.putBatchAndPersist(header, batchOff, combinedWhitelist, cache.currentGen())
        assertEquals(100, cache.entryCount())

        // Reload from disk and verify exact bounded count <= 100 and all v2_lex0 entries survived
        val reloaded = ConceptTextCache(modelManager.conceptTextCacheFile)
        assertTrue(reloaded.loadIntoMemoryIfValid(header))
        assertEquals(100, reloaded.entryCount())
        for (e in whitelistOff) {
            assertNotNull("Expected ${e.finalPromptNormalized} in v2_lex0 to survive eviction", reloaded.get(header, e.lexiconNamespace, e.finalPromptNormalized))
        }
    }

    @Test
    fun hybridSearchEngine_zeroModelLoadAndWillAttemptSemanticInference_whenSessionsNullAndLexiconDisabledAtInit(): Unit = runBlocking {
        writeModelConfig(version = 5, expectedEmbeddingDim = 6)
        stampModelFiles()

        // Persist enableVisualConceptLexicon = false BEFORE PicnickViewModel creation
        app.container.preferences.setEnableVisualConceptLexicon(false)

        val manager = app.container.knowledgePackManager
        val snapshot = manager.snapshot.value
        val whitelistOff = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = false)

        // Pre-populate concept_text_cache_v1.bin for v2_lex0 ("貓" -> "一張貓的照片, cute cat")
        val vec = normalizedVector(6, 77)
        val warmEmbedder = OnnxMultimodalEmbedder(
            modelManager = app.container.modelManager,
            whitelistProvider = { whitelistOff }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = { vec }
        }
        val catOff = VisualConceptResolver.resolve("貓", snapshot, lexiconEnabled = false)
        assertEquals("v2_lex0", catOff.cacheNamespace)
        assertNotNull(warmEmbedder.encodeText(catOff.prompt, catOff.cacheNamespace))
        warmEmbedder.unloadTextModel()

        // Verify ViewModel.init loads enableVisualConceptLexicon = false before prewarm,
        // warming ONLY v2_lex0 entries (never v2_lex1 like "a photo of an elephant")
        val realEmbedder = app.container.embedder as OnnxMultimodalEmbedder
        val prewarmedPrompts = mutableListOf<String>()
        realEmbedder.ensureTextLoadedOverride = { true }
        realEmbedder.textInferenceOverride = { q ->
            synchronized(prewarmedPrompts) { prewarmedPrompts.add(q) }
            normalizedVector(6, 88)
        }

        val vm = PicnickViewModel(app).also { viewModels += it }
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!vm.prefsReady.value && System.nanoTime() < deadline) {
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue(vm.prefsReady.value)
        assertFalse(app.container.visualConceptLexiconEnabled)
        kotlinx.coroutines.delay(150)
        synchronized(prewarmedPrompts) {
            assertFalse("Must NOT prewarm v2_lex1 prompts when lexicon=false at init", prewarmedPrompts.contains("a photo of an elephant"))
        }

        // Seed matching visible photo in Room with embeddingVersion = 5
        app.container.photoDao.upsertReplace(
            listOf(
                PhotoEntity(
                    mediaId = 202L,
                    contentUri = "content://media/external/images/media/202",
                    displayName = "cat.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = 1_700_000_100_000L,
                    dateModifiedSeconds = 300L,
                    width = 800,
                    height = 600,
                    isScreenshot = false,
                    sourceType = PhotoSourceType.CAMERA.key,
                    embedding = EmbeddingCodec.encode(vec),
                    embeddingVersion = 5,
                    indexedAtMillis = 900L,
                    isVisible = true,
                    contentVersion = 1L,
                    mediaInstanceId = 202L
                )
            )
        )

        // Fresh cold embedder with textSession == null and visionSession == null
        val coldEnsureAttempts = AtomicInteger(0)
        val coldEmbedder = OnnxMultimodalEmbedder(
            modelManager = ModelManager(context, modelSpecs),
            whitelistProvider = { whitelistOff }
        ).apply {
            onEnsureTextLoadedAttempt = { coldEnsureAttempts.incrementAndGet() }
            ensureTextLoadedOverride = { error("ensureTextLoaded must not be called") }
            textInferenceOverride = { error("textInference must not be called") }
        }
        val engine = HybridSearchEngine(
            photoDao = app.container.photoDao,
            embedder = coldEmbedder,
            knowledgePackManager = manager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled }
        )

        val filter = SearchFilter(query = "貓", scope = SearchScope.CONTENT)
        assertTrue(engine.willAttemptSemanticInference(filter))

        val collector = SearchSpanCollector()
        val response = withContext(SearchTelemetryContext(collector)) {
            engine.search(filter)
        }
        assertEquals(listOf(202L), response.items.map { it.photo.mediaId })
        assertEquals(0, coldEnsureAttempts.get())
        assertEquals(0, collector.textInferenceCount)
        assertEquals(CacheHitLevel.DISK_CACHE, collector.resolveCacheHitLevel())
    }

    @Test
    fun singleFlight_leaderCancelWhileWaitingAndMidFlightEnvChangeOrClear_fenceStaleWrites(): Unit = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()
        val manager = KnowledgePackManager(context)
        val snapshot = manager.snapshot.value
        val whitelist = VisualConceptResolver.buildWhitelist(snapshot, lexiconEnabled = true)
        val modelManager = ModelManager(context, modelSpecs)
        val embedder = OnnxMultimodalEmbedder(
            modelManager = modelManager,
            whitelistProvider = { whitelist }
        ).apply {
            ensureTextLoadedOverride = { true }
        }

        // 1. Leader cancelled BEFORE inference finishes while follower is waiting (follower does not hang)
        val entered1 = CompletableDeferred<Unit>()
        val release1 = CompletableDeferred<Unit>()
        embedder.textInferenceOverride = {
            entered1.complete(Unit)
            release1.await()
            normalizedVector(4, 10)
        }
        val cat = VisualConceptResolver.resolve("貓", snapshot, true)
        coroutineScope {
            val leader = async(Dispatchers.Default) { embedder.encodeText(cat.prompt, cat.cacheNamespace) }
            withTimeout(5_000L) { entered1.await() }
            val follower = async(Dispatchers.Default) { embedder.encodeText(cat.prompt, cat.cacheNamespace) }
            // Wait a tiny bit so follower suspends on flight.await(), then cancel leader BEFORE releasing
            kotlinx.coroutines.delay(30)
            leader.cancel()
            val followerResult = withTimeout(3_000L) { follower.await() }
            assertNull(followerResult)
            release1.complete(Unit)
        }

        // 2. notifyWhitelistEnvironmentChanged() mid-flight during single-flight encodeText prevents persisting to disk/RAM
        val entered2 = CompletableDeferred<Unit>()
        val release2 = CompletableDeferred<Unit>()
        embedder.textInferenceOverride = {
            entered2.complete(Unit)
            release2.await()
            normalizedVector(4, 20)
        }
        val dog = VisualConceptResolver.resolve("狗", snapshot, true)
        coroutineScope {
            val leader = async(Dispatchers.Default) { embedder.encodeText(dog.prompt, dog.cacheNamespace) }
            withTimeout(5_000L) { entered2.await() }
            embedder.notifyWhitelistEnvironmentChanged()
            release2.complete(Unit)
            assertNotNull(withTimeout(5_000L) { leader.await() })
        }
        assertFalse("Mid-flight notifyWhitelistEnvironmentChanged must prevent persisting stale entry", modelManager.conceptTextCacheFile.exists())

        // 3. PicnickViewModel.clearConceptTextCache() cancels active prewarm and clears persistent cache
        val entered3 = CompletableDeferred<Unit>()
        val release3 = CompletableDeferred<Unit>()
        val realEmbedder = app.container.embedder as OnnxMultimodalEmbedder
        realEmbedder.ensureTextLoadedOverride = { true }
        realEmbedder.textInferenceOverride = {
            entered3.complete(Unit)
            release3.await()
            normalizedVector(4, 30)
        }
        val vm = PicnickViewModel(app).also { viewModels += it }
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val d = System.nanoTime() + 5_000_000_000L
        while (!entered3.isCompleted && System.nanoTime() < d) {
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue(entered3.isCompleted)
        vm.clearConceptTextCache()
        release3.complete(Unit)
        kotlinx.coroutines.delay(50)
        assertFalse(app.container.modelManager.conceptTextCacheFile.exists())
    }

    @Test
    fun deleteModels_whileEncodeTextAndPrewarmAreActivelyRunning_fencesDiskCacheAndLeavesNoCacheFile(): Unit = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()

        val realEmbedder = app.container.embedder as OnnxMultimodalEmbedder
        val enteredEncode = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        val enteredPrewarm = CompletableDeferred<Unit>()
        val releasePrewarm = CompletableDeferred<Unit>()

        realEmbedder.ensureTextLoadedOverride = { true }
        realEmbedder.textInferenceOverride = { q ->
            if (q.contains("cat")) {
                enteredEncode.complete(Unit)
                releaseEncode.await()
            } else {
                enteredPrewarm.complete(Unit)
                releasePrewarm.await()
            }
            normalizedVector(4, 99)
        }

        val vm = PicnickViewModel(app).also { viewModels += it }
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!enteredPrewarm.isCompleted && System.nanoTime() < deadline) {
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue(enteredPrewarm.isCompleted)

        // Start active encodeText in parallel with prewarm
        val searchJob = async(Dispatchers.Default) {
            realEmbedder.encodeText("一張貓的照片, cute cat", "v2_lex1")
        }
        withTimeout(5_000L) { enteredEncode.await() }

        // Trigger deleteModels while BOTH prewarm and encodeText are mid-flight
        vm.deleteModels()
        releasePrewarm.complete(Unit)
        releaseEncode.complete(Unit)
        withTimeout(5_000L) { searchJob.await() }

        val deleteDeadline = System.nanoTime() + 5_000_000_000L
        while ((app.container.modelManager.visionModelFile.exists() ||
                app.container.modelManager.conceptTextCacheFile.exists()) &&
            System.nanoTime() < deleteDeadline
        ) {
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertFalse(app.container.modelManager.visionModelFile.exists())
        assertFalse(app.container.modelManager.textModelFile.exists())
        assertFalse(app.container.modelManager.tokenizerFile.exists())
        assertFalse(app.container.modelManager.conceptTextCacheFile.exists())
    }

    @Test
    fun startupCleanup_preservesValidCache_and_binaryValidationRejectsNegativeExcessiveOversizedAndDimMismatch() {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()
        val tok = File(modelDir, ModelManager.TOKENIZER_FILE)
        val header = ConceptTextCache.CacheHeaderKey(
            modelVersion = 2,
            tokenizerStamp = "${tok.length()}_${tok.lastModified()}_64_false",
            promptVersion = VisualConceptResolver.PROMPT_VERSION,
            expectedDim = 4
        )
        val cacheFile = File(modelDir, ModelManager.CONCEPT_TEXT_CACHE_FILE)
        val staleOnnx = File(modelDir, "vision_model_int8.onnx").apply { writeBytes(byteArrayOf(9, 9)) }
        val staleTmp = File(modelDir, "stale.tmp").apply { writeBytes(byteArrayOf(8, 8)) }

        val wl = setOf("v2_lex1" to "一張貓的照片, cute cat")
        val cache = ConceptTextCache(cacheFile)
        assertTrue(cache.putAndPersistIfWhitelisted(header, "v2_lex1", "一張貓的照片, cute cat", normalizedVector(4, 1), wl, cache.currentGen()))
        assertTrue(cacheFile.exists())

        // ModelManager startup cleanup preserves concept_text_cache_v1.bin while removing stale files
        val mm = ModelManager(context, modelSpecs)
        assertTrue(mm.conceptTextCacheFile.exists())
        assertFalse(staleOnnx.exists())
        assertFalse(staleTmp.exists())

        fun writeCraftedPayload(count: Int, includeOneEntry: Boolean = false) {
            val payloadStream = ByteArrayOutputStream()
            DataOutputStream(payloadStream).use { pdos ->
                pdos.writeInt(header.modelVersion)
                pdos.writeUTF(header.tokenizerStamp)
                pdos.writeInt(header.promptVersion)
                pdos.writeInt(header.expectedDim)
                pdos.writeInt(count)
                if (includeOneEntry) {
                    pdos.writeUTF("v2_lex1")
                    pdos.writeUTF("一張貓的照片, cute cat")
                    pdos.writeInt(4)
                    normalizedVector(4, 1).forEach { pdos.writeFloat(it) }
                }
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

        // Negative entryCount (-1) with valid CRC32
        writeCraftedPayload(count = -1)
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse(cacheFile.exists())

        // Excessive entryCount (101) with valid CRC32
        writeCraftedPayload(count = 101, includeOneEntry = true)
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse(cacheFile.exists())

        // Oversized file (> 2 MiB)
        cacheFile.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            repeat(35) { out.write(buf) } // > 2.2 MiB
        }
        assertNull(ConceptTextCache(cacheFile).get(header, "v2_lex1", "一張貓的照片, cute cat"))
        assertFalse(cacheFile.exists())

        // Mismatched expectedDim after model_config.json edit
        assertTrue(cache.putAndPersistIfWhitelisted(header, "v2_lex1", "一張貓的照片, cute cat", normalizedVector(4, 2), wl, cache.currentGen()))
        writeModelConfig(version = 2, expectedEmbeddingDim = 8)
        val mmEdited = ModelManager(context, modelSpecs)
        val embedder = OnnxMultimodalEmbedder(
            modelManager = mmEdited,
            whitelistProvider = { VisualConceptResolver.buildBuiltInWhitelist() }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = { normalizedVector(8, 3) }
        }
        val recomputed = runBlocking { embedder.encodeText("一張貓的照片, cute cat", "v2_lex1") }
        assertNotNull(recomputed)
        assertEquals(8, recomputed!!.size)
    }

    @Test
    fun prewarmWhitelist_stopsWhenLifecycleGenBumps_and_resumesWhenLifecycleGenUnchanged(): Unit = runBlocking {
        writeModelConfig(version = 2, expectedEmbeddingDim = 4)
        stampModelFiles()
        val manager = KnowledgePackManager(context)
        val entries = VisualConceptResolver.buildWhitelist(manager.snapshot.value, lexiconEnabled = true).take(25)
        val modelManager = ModelManager(context, modelSpecs)
        val calls = AtomicInteger(0)

        lateinit var embedder: OnnxMultimodalEmbedder
        embedder = OnnxMultimodalEmbedder(
            modelManager = modelManager,
            whitelistProvider = { entries }
        ).apply {
            ensureTextLoadedOverride = { true }
            textInferenceOverride = { q ->
                val c = calls.incrementAndGet()
                if (c == 12) {
                    // Bump lifecycleGen mid-batch
                    embedder.notifyWhitelistEnvironmentChanged()
                }
                normalizedVector(4, c + q.length)
            }
        }

        // Batch 1 (10 entries) persisted, then batch 2 bumps lifecycleGen at 12 -> batch 2 NOT persisted
        val warmedBeforeBump = embedder.prewarmWhitelist(entries)
        assertEquals(10, warmedBeforeBump)

        // Resume with lifecycleGen unchanged -> skips already persisted 10 entries, warms remaining 15
        embedder.textInferenceOverride = { q ->
            val c = calls.incrementAndGet()
            normalizedVector(4, c + q.length)
        }
        val resumed = embedder.prewarmWhitelist(entries)
        assertEquals(15, resumed)
    }
}
