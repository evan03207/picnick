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
    val knowledgePackManager = KnowledgePackManager(appContext)
    val embedder: MultimodalEmbedder = OnnxMultimodalEmbedder(modelManager)
    val ocrEngine = OcrEngine()
    val faceQualityAnalyzer = FaceQualityAnalyzer()
    val mediaStoreScanner = MediaStoreScanner(appContext, photoDao, database)
    val searchEngine = HybridSearchEngine(photoDao, embedder, knowledgePackManager, eventLabelDao)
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
                add(MediaStoreThumbFetcher.Factory(this@PicnickApp))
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
