package com.picnick.app

import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.picnick.app.ai.FaceQualityAnalyzer
import com.picnick.app.ai.ModelManager
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.ai.OcrEngine
import com.picnick.app.ai.OnnxMultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.domain.ForegroundSearchCoordinator
import com.picnick.app.domain.HybridSearchEngine
import com.picnick.app.domain.SearchTelemetryTracker
import com.picnick.app.domain.VisualConceptResolver
import com.picnick.app.indexing.AppVisibility
import com.picnick.app.indexing.IndexResumeSignal
import com.picnick.app.ui.MediaStoreThumbFetcher
import com.picnick.app.ui.VisibilityGuardInterceptor
import com.picnick.app.ui.screens.TimelineGroupCache

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val database: PicnickDatabase = PicnickDatabase.getInstance(appContext)
    val photoDao = database.photoDao()
    val smartAlbumDao = database.smartAlbumDao()
    val recentSearchDao = database.recentSearchDao()
    val eventLabelDao = database.eventLabelDao()
    val clutterDismissalDao = database.clutterDismissalDao()

    val preferences = AppPreferences(appContext)
    val foregroundSearchCoordinator = ForegroundSearchCoordinator()
    val searchTelemetry = SearchTelemetryTracker()
    val modelManager = ModelManager(appContext)
    @Volatile
    var visualConceptLexiconEnabled: Boolean = true
    @Volatile
    var searchResultCacheEnabled: Boolean = true
    lateinit var knowledgePackManager: KnowledgePackManager
        private set
    val embedder: MultimodalEmbedder = OnnxMultimodalEmbedder(
        modelManager = modelManager,
        whitelistProvider = {
            VisualConceptResolver.buildWhitelist(
                snapshot = knowledgePackManager.snapshot.value,
                lexiconEnabled = visualConceptLexiconEnabled
            )
        }
    )
    init {
        knowledgePackManager = KnowledgePackManager(
            context = appContext,
            onSnapshotUpdated = {
                embedder.notifyWhitelistEnvironmentChanged()
                if (::searchEngine.isInitialized) {
                    searchEngine.clearResultCache()
                }
            }
        )
    }
    val ocrEngine = OcrEngine()
    val faceQualityAnalyzer = FaceQualityAnalyzer()
    @Volatile
    private var scannerReady = false
    lateinit var searchEngine: HybridSearchEngine
        private set
    val mediaStoreScanner = MediaStoreScanner(
        context = appContext,
        photoDao = photoDao,
        database = database,
        onVisibilityChanged = { hiddenOrModifiedIds ->
            if (::searchEngine.isInitialized) {
                searchEngine.invalidateEmbeddingCache()
            }
            TimelineGroupCache.clear()
            if (hiddenOrModifiedIds.isNotEmpty()) {
                MediaStoreThumbFetcher.evictIds(appContext, hiddenOrModifiedIds)
                if (scannerReady) {
                    runCatching {
                        val memCache = coil.Coil.imageLoader(appContext).memoryCache
                        if (memCache != null) {
                            val keysToRemove = memCache.keys.filter { key ->
                                val k = key.key
                                hiddenOrModifiedIds.any { id ->
                                    k.contains("_${id}_") || k.endsWith("_$id")
                                }
                            }
                            keysToRemove.forEach { memCache.remove(it) }
                        }
                    }
                }
            } else if (scannerReady) {
                runCatching { coil.Coil.imageLoader(appContext).memoryCache?.clear() }
            }
        },
        onInMemoryInvalidate = {
            if (::searchEngine.isInitialized) {
                searchEngine.invalidateEmbeddingCache()
            }
            TimelineGroupCache.clear()
        }
    )

    init {
        scannerReady = true
        searchEngine = HybridSearchEngine(
            photoDao = photoDao,
            embedder = embedder,
            knowledgePackManager = knowledgePackManager,
            eventLabelDao = eventLabelDao,
            isVisualConceptLexiconEnabled = { visualConceptLexiconEnabled },
            isSearchResultCacheEnabled = { searchResultCacheEnabled },
            currentAccessLevel = { MediaStoreScanner.resolveMediaAccessLevel(appContext) }
        )
    }
}

class PicnickApp : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    /** 供自動索引判斷使用者是否已離開 App。 */
    internal val visibility = AppVisibility { IndexResumeSignal.onAppVisible(this) }

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        registerActivityLifecycleCallbacks(visibility)
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(
                    VisibilityGuardInterceptor(
                        context = this@PicnickApp,
                        isMediaVisible = { mediaId -> container.photoDao.isPhotoVisible(mediaId) },
                        getMediaStamp = { mediaId -> container.photoDao.getPhotoVisibilityStamp(mediaId) }
                    )
                )
                add(
                    MediaStoreThumbFetcher.Factory(
                        context = this@PicnickApp,
                        isMediaVisible = { mediaId -> container.photoDao.isPhotoVisible(mediaId) },
                        getMediaStamp = { mediaId -> container.photoDao.getPhotoVisibilityStamp(mediaId) }
                    )
                )
            }
            .allowRgb565(true)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.18)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(48L * 1024 * 1024)
                    .build()
            }
            .crossfade(false)
            .build()
    }
}
