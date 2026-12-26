package com.picnick.app

import android.app.Application
import android.content.Context
import com.picnick.app.ai.ModelManager
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.ai.OcrEngine
import com.picnick.app.ai.OnnxMultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.domain.HybridSearchEngine

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val database: PicnickDatabase = PicnickDatabase.getInstance(appContext)
    val photoDao = database.photoDao()
    val smartAlbumDao = database.smartAlbumDao()
    val recentSearchDao = database.recentSearchDao()

    val preferences = AppPreferences(appContext)
    val modelManager = ModelManager(appContext)
    val knowledgePackManager = KnowledgePackManager(appContext)
    val embedder: MultimodalEmbedder = OnnxMultimodalEmbedder(modelManager)
    val ocrEngine = OcrEngine()
    val mediaStoreScanner = MediaStoreScanner(appContext, photoDao)
    val searchEngine = HybridSearchEngine(photoDao, embedder, knowledgePackManager)
}

class PicnickApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
