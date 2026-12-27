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
import com.picnick.app.domain.HybridSearchEngine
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
    val modelManager = ModelManager(appContext)
    val embedder: MultimodalEmbedder = OnnxMultimodalEmbedder(modelManager)
    val knowledgePackManager = KnowledgePackManager(
        context = appContext,
        onSnapshotUpdated = { embedder.clearTextCache() }
    )
    @Volatile
    var visualConceptLexiconEnabled: Boolean = true
    val ocrEngine = OcrEngine()
    val faceQualityAnalyzer = FaceQualityAnalyzer()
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
                runCatching {
                    val memCache = coil.Coil.imageLoader(appContext).memoryCache
                    if (memCache != null) {
                        val keysToRemove = memCache.keys.filter { key ->
                            hiddenOrModifiedIds.any { id -> key.key.endsWith("_$id") }
                        }
                        keysToRemove.forEach { memCache.remove(it) }
                    }
                }
            } else {
                runCatching { coil.Coil.imageLoader(appContext).memoryCache?.clear() }
            }
        }
    )

    init {
        searchEngine = HybridSearchEngine(
            photoDao = photoDao,
            embedder = embedder,
            knowledgePackManager = knowledgePackManager,
            eventLabelDao = eventLabelDao,
            isVisualConceptLexiconEnabled = { visualConceptLexiconEnabled }
        )
    }
}

class PicnickApp : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(
                    VisibilityGuardInterceptor(this@PicnickApp) { mediaId ->
                        container.photoDao.isPhotoVisible(mediaId)
                    }
                )
                add(
                    MediaStoreThumbFetcher.Factory(this@PicnickApp) { mediaId ->
                        container.photoDao.isPhotoVisible(mediaId)
                    }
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
