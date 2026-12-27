package com.picnick.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.geo.OfflineGeoResolver
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.knowledge.KnowledgeSyncState
import com.picnick.app.data.knowledge.KnowledgeSyncWorker
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CategoryCount
import com.picnick.app.data.local.CityCount
import com.picnick.app.data.local.EventLabelEntity
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.RecentSearchEntity
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.data.local.SourceCount
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.domain.EventCapsule
import com.picnick.app.domain.EventClusterEngine
import com.picnick.app.domain.InferredChip
import com.picnick.app.domain.SearchFilter
import com.picnick.app.domain.SearchResultItem
import com.picnick.app.domain.SearchScope
import com.picnick.app.domain.TimeRangeFilter
import com.picnick.app.indexing.IndexCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface PlaceResolveState {
    data object Idle : PlaceResolveState
    data class Running(val done: Int, val total: Int) : PlaceResolveState
    data class Done(val updated: Int, val total: Int) : PlaceResolveState
}

data class SearchUiState(
    val filter: SearchFilter = SearchFilter(),
    val results: List<SearchResultItem> = emptyList(),
    val inferredChips: List<InferredChip> = emptyList(),
    val highlightTerms: List<String> = emptyList(),
    val isSearching: Boolean = false,
    val activeHeaderTitle: String? = null
)

class PicnickViewModel(application: Application) : AndroidViewModel(application) {
    private val container = (application as PicnickApp).container
    private val appContext = application.applicationContext

    val timelinePhotos: StateFlow<List<TimelinePhotoRow>> = container.photoDao.observeTimelinePhotos()
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val indexStats: StateFlow<IndexProgressStats> = container.photoDao.observeIndexStats()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), IndexProgressStats(0, 0))

    val categories: StateFlow<List<CategoryCount>> = container.photoDao.observeCategoryCounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val buckets: StateFlow<List<BucketCount>> = container.photoDao.observeBucketCounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val sourceCounts: StateFlow<List<SourceCount>> = container.photoDao.observeSourceCounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val cityCounts: StateFlow<List<CityCount>> = container.photoDao.observeCityCounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val cities: StateFlow<List<String>> = container.photoDao.observeCities()
        .map { rawCities ->
            rawCities
                .map { PlaceNameLocalizer.toChineseLabel(it).ifBlank { it } }
                .filter { it.isNotBlank() }
                .distinct()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val smartAlbums: StateFlow<List<SmartAlbumEntity>> = container.smartAlbumDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recentSearches: StateFlow<List<RecentSearchEntity>> = container.recentSearchDao.observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _indexingPrefs = MutableStateFlow(IndexingPreferences())
    val indexingPrefs: StateFlow<IndexingPreferences> = _indexingPrefs.asStateFlow()

    private val _prefsReady = MutableStateFlow(false)
    val prefsReady: StateFlow<Boolean> = _prefsReady.asStateFlow()

    private val _replayingOnboarding = MutableStateFlow(false)
    val replayingOnboarding: StateFlow<Boolean> = _replayingOnboarding.asStateFlow()

    val modelDownloadState: StateFlow<ModelDownloadState> = container.modelManager.state

    val knowledgeSyncState: StateFlow<KnowledgeSyncState> = container.knowledgePackManager.syncState

    val knowledgeSnapshot: StateFlow<KnowledgeSnapshot> = container.knowledgePackManager.snapshot

    val eventCapsules: StateFlow<List<EventCapsule>> = combine(
        container.photoDao.observePhotosForEvents(),
        container.eventLabelDao.observeAll(),
        container.knowledgePackManager.snapshot
    ) { rows, labels, knowledge ->
        EventClusterEngine.buildCapsules(rows, labels, knowledge)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val modelApproxSizeMb: Int get() = container.modelManager.totalApproxSizeMb()

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _pendingTimelineJumpId = MutableStateFlow<Long?>(null)
    val pendingTimelineJumpId: StateFlow<Long?> = _pendingTimelineJumpId.asStateFlow()

    private val _placeResolveState = MutableStateFlow<PlaceResolveState>(PlaceResolveState.Idle)
    val placeResolveState: StateFlow<PlaceResolveState> = _placeResolveState.asStateFlow()

    private val _failedIndexCount = MutableStateFlow(0)
    val failedIndexCount: StateFlow<Int> = _failedIndexCount.asStateFlow()

    private val _embedderError = MutableStateFlow<String?>(null)
    val embedderError: StateFlow<String?> = _embedderError.asStateFlow()

    private var searchJob: Job? = null
    private var placeResolveJob: Job? = null
    private var accessSyncJob: Job? = null
    private var lastObservedAccessLevel: MediaAccessLevel? = null
    private var lastSyncStartedAtMillis: Long = 0L
    private var lastQuickStartLimitEnqueued: Int = 0
    private var lastLexiconEnabled: Boolean? = null

    init {
        viewModelScope.launch {
            container.preferences.preferences.collect { prefs ->
                val prevLexicon = lastLexiconEnabled
                container.visualConceptLexiconEnabled = prefs.enableVisualConceptLexicon
                lastLexiconEnabled = prefs.enableVisualConceptLexicon
                if (prevLexicon != null && prevLexicon != prefs.enableVisualConceptLexicon) {
                    container.embedder.clearTextCache()
                }
                _indexingPrefs.value = prefs
                _prefsReady.value = true
            }
        }
        prewarmSearchEngine()
    }

    private fun prewarmSearchEngine() {
        viewModelScope.launch(Dispatchers.IO) {
            if (container.modelManager.isTextReady()) {
                container.embedder.prewarmForSearch()
                container.searchEngine.prewarmEmbeddingCache()
            }
        }
    }

    fun onPermissionGranted() {
        onAccessLevelObserved(
            level = com.picnick.app.data.media.MediaStoreScanner.resolveMediaAccessLevel(appContext),
            quickStartLimit = Int.MAX_VALUE
        )
    }

    fun onPermissionRevoked() {
        onAccessLevelObserved(MediaAccessLevel.NONE)
    }

    /**
     * 統一處理權限變化與回前景事件，避免旋轉、重組或 LaunchedEffect + ON_RESUME 連續觸發重複掃描與排程。
     */
    fun onAccessLevelObserved(
        level: MediaAccessLevel,
        quickStartLimit: Int = 30,
        forceResync: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        val prevLevel = lastObservedAccessLevel
        if (level == MediaAccessLevel.NONE) {
            lastObservedAccessLevel = MediaAccessLevel.NONE
            lastQuickStartLimitEnqueued = 0
            // 全新安裝尚未授權且索引為空時，不觸發背景掃描或取消工作
            val shouldCleanup = prevLevel != null && prevLevel != MediaAccessLevel.NONE ||
                indexStats.value.totalCount > 0 ||
                prevLevel == null
            if (!shouldCleanup) return
            if (accessSyncJob?.isActive == true && prevLevel == MediaAccessLevel.NONE) return
            accessSyncJob?.cancel()
            accessSyncJob = viewModelScope.launch {
                val hasRows = container.photoDao.observeIndexStats().first().totalCount > 0
                if (prevLevel != null && prevLevel != MediaAccessLevel.NONE || hasRows) {
                    IndexCoordinator.cancelAll(appContext)
                    container.mediaStoreScanner.syncMediaStoreWithResult()
                    clearSearch()
                }
            }
            return
        }

        val levelChanged = prevLevel != level
        val needsWiderEnqueue = quickStartLimit > lastQuickStartLimitEnqueued
        val recentlySynced = !forceResync && !levelChanged && !needsWiderEnqueue &&
            (now - lastSyncStartedAtMillis) < 2_500L
        if (recentlySynced || (!forceResync && accessSyncJob?.isActive == true && !levelChanged)) {
            return
        }

        lastObservedAccessLevel = level
        lastSyncStartedAtMillis = now
        accessSyncJob?.cancel()
        if ((forceResync || levelChanged) && _searchState.value.filter.hasActiveConstraints) {
            _searchState.update {
                it.copy(
                    results = emptyList(),
                    inferredChips = emptyList(),
                    highlightTerms = emptyList(),
                    isSearching = true
                )
            }
        }
        accessSyncJob = viewModelScope.launch {
            val syncResult = container.mediaStoreScanner.syncMediaStoreWithResult()
            if (syncResult is MediaSyncResult.Success && _searchState.value.filter.hasActiveConstraints) {
                triggerSearch(debounceMs = 0L)
            } else if (syncResult !is MediaSyncResult.Success && _searchState.value.filter.hasActiveConstraints) {
                _searchState.update {
                    it.copy(
                        results = emptyList(),
                        inferredChips = emptyList(),
                        highlightTerms = emptyList(),
                        isSearching = false
                    )
                }
            }
            val prefs = container.preferences.preferences.first()
            if (prefs.autoUpdateKnowledgePacks && (levelChanged || prevLevel == null)) {
                KnowledgeSyncWorker.scheduleWeekly(appContext, wifiOnly = true)
            }
            if (!prefs.isIndexingPaused && syncResult is MediaSyncResult.Success) {
                val effectiveLimit = if (levelChanged || needsWiderEnqueue) quickStartLimit else 30
                if (effectiveLimit > lastQuickStartLimitEnqueued || (levelChanged && lastQuickStartLimitEnqueued == 0)) {
                    lastQuickStartLimitEnqueued = maxOf(lastQuickStartLimitEnqueued, effectiveLimit)
                    IndexCoordinator.enqueueQuickStart(appContext, limit = effectiveLimit)
                }
            }
        }
    }

    fun markOnboardingSessionStarted() {
        viewModelScope.launch {
            container.preferences.setOnboardingInProgress(true)
        }
    }

    fun markExistingUserUpgradedIfNeeded(
        accessLevel: MediaAccessLevel,
        inActiveSession: Boolean = false
    ) {
        if (!_prefsReady.value) return
        val prefs = indexingPrefs.value
        if (com.picnick.app.ui.screens.OnboardingPolicy.shouldSilentlyUpgradeExistingUser(
                prefs = prefs,
                accessLevel = accessLevel,
                inActiveSession = inActiveSession
            )
        ) {
            viewModelScope.launch {
                container.preferences.setOnboardingCompletedVersion(AppPreferences.CURRENT_ONBOARDING_VERSION)
            }
        }
    }

    fun completeOnboarding(version: Int = AppPreferences.CURRENT_ONBOARDING_VERSION) {
        val wasReplay = _replayingOnboarding.value
        _replayingOnboarding.value = false
        if (!wasReplay) {
            viewModelScope.launch {
                container.preferences.setOnboardingInProgress(false)
                container.preferences.setOnboardingCompletedVersion(version)
            }
        }
    }

    fun startOnboardingReplay() {
        _replayingOnboarding.value = true
    }

    fun finishOnboardingReplay() {
        _replayingOnboarding.value = false
    }

    fun setEnableVisualConceptLexicon(enabled: Boolean) {
        container.visualConceptLexiconEnabled = enabled
        lastLexiconEnabled = enabled
        container.embedder.clearTextCache()
        viewModelScope.launch {
            container.preferences.setEnableVisualConceptLexicon(enabled)
        }
        if (_searchState.value.filter.hasActiveConstraints) {
            triggerSearch(debounceMs = 0L)
        }
    }

    fun updateQuery(query: String) {
        _searchState.update {
            it.copy(
                filter = it.filter.copy(query = query, dismissedInferenceKeys = emptySet()),
                activeHeaderTitle = null
            )
        }
        triggerSearch(debounceMs = 380L)
    }

    fun dismissInferenceChip(key: String) {
        _searchState.update {
            it.copy(
                filter = it.filter.copy(
                    dismissedInferenceKeys = it.filter.dismissedInferenceKeys + key
                )
            )
        }
        triggerSearch(debounceMs = 0L)
    }

    fun submitSearch(query: String) {
        val trimmed = query.trim()
        _searchState.update { it.copy(filter = it.filter.copy(query = trimmed), activeHeaderTitle = null) }
        if (trimmed.isNotBlank()) {
            viewModelScope.launch {
                container.recentSearchDao.upsert(RecentSearchEntity(query = trimmed))
            }
        }
        triggerSearch(debounceMs = 0L)
    }

    fun toggleScreenshotsFilter() {
        _searchState.update {
            val nextOnlyScreenshots = !it.filter.onlyScreenshots
            it.copy(
                filter = it.filter.copy(
                    onlyScreenshots = nextOnlyScreenshots,
                    sourceType = if (nextOnlyScreenshots) {
                        PhotoSourceType.SCREENSHOT
                    } else if (it.filter.sourceType == PhotoSourceType.SCREENSHOT) {
                        null
                    } else {
                        it.filter.sourceType
                    }
                )
            )
        }
        triggerSearch(0L)
    }

    fun setSourceTypeFilter(sourceType: PhotoSourceType?) {
        _searchState.update {
            it.copy(
                filter = it.filter.copy(
                    sourceType = sourceType,
                    onlyScreenshots = (sourceType == PhotoSourceType.SCREENSHOT)
                )
            )
        }
        triggerSearch(0L)
    }

    fun toggleWithTextFilter() {
        _searchState.update {
            it.copy(filter = it.filter.copy(onlyWithText = !it.filter.onlyWithText))
        }
        triggerSearch(0L)
    }

    fun setScope(scope: SearchScope) {
        _searchState.update { it.copy(filter = it.filter.copy(scope = scope)) }
        triggerSearch(0L)
    }

    fun setTimeRange(range: TimeRangeFilter) {
        _searchState.update {
            it.copy(
                filter = it.filter.copy(
                    timeRange = range,
                    customStartMillis = if (range == TimeRangeFilter.CUSTOM) it.filter.customStartMillis else null,
                    customEndMillis = if (range == TimeRangeFilter.CUSTOM) it.filter.customEndMillis else null
                )
            )
        }
        triggerSearch(0L)
    }

    fun setCustomDateRange(startMillis: Long?, endMillis: Long?) {
        _searchState.update {
            it.copy(
                filter = it.filter.copy(
                    timeRange = TimeRangeFilter.CUSTOM,
                    customStartMillis = startMillis,
                    customEndMillis = endMillis
                )
            )
        }
        triggerSearch(0L)
    }

    fun setBucketFilter(bucket: String?) {
        _searchState.update { it.copy(filter = it.filter.copy(bucketName = bucket)) }
        triggerSearch(0L)
    }

    fun appendPrefixToken(prefix: String) {
        val current = _searchState.value.filter.query
        val sep = if (current.isBlank() || current.endsWith(' ')) "" else " "
        _searchState.update {
            it.copy(filter = it.filter.copy(query = "$current$sep$prefix"))
        }
    }

    fun setCityFilter(city: String?) {
        _searchState.update { it.copy(filter = it.filter.copy(cityName = city)) }
        triggerSearch(0L)
    }

    fun openCategoryInSearch(categoryKey: String, title: String) {
        _searchState.value = SearchUiState(
            filter = SearchFilter(categoryKey = categoryKey),
            activeHeaderTitle = "主題：$title"
        )
        triggerSearch(0L)
    }

    fun openBucketInSearch(bucketName: String) {
        _searchState.value = SearchUiState(
            filter = SearchFilter(bucketName = bucketName),
            activeHeaderTitle = "資料夾：$bucketName"
        )
        triggerSearch(0L)
    }

    fun openSourceTypeInSearch(sourceType: PhotoSourceType) {
        _searchState.value = SearchUiState(
            filter = SearchFilter(
                sourceType = sourceType,
                onlyScreenshots = (sourceType == PhotoSourceType.SCREENSHOT)
            ),
            activeHeaderTitle = "來源：${sourceType.label}"
        )
        triggerSearch(0L)
    }

    fun openSmartAlbumInSearch(album: SmartAlbumEntity) {
        val scope = runCatching { SearchScope.valueOf(album.scopeName) }.getOrDefault(SearchScope.ALL)
        val sourceType = PhotoSourceType.fromKey(album.sourceFilter)
            ?: if (album.onlyScreenshots) PhotoSourceType.SCREENSHOT else null
        _searchState.value = SearchUiState(
            filter = SearchFilter(
                query = album.queryText,
                scope = scope,
                onlyScreenshots = (sourceType == PhotoSourceType.SCREENSHOT),
                sourceType = sourceType,
                onlyWithText = album.onlyWithText,
                cityName = album.cityFilter,
                bucketName = album.bucketFilter,
                minSimilarity = if (container.embedder.config.version >= 2 && album.minSimilarity >= 0.095f) container.embedder.config.minSimilarity else album.minSimilarity
            ),
            activeHeaderTitle = "智慧相簿：${album.title}"
        )
        triggerSearch(0L)
    }

    fun openSameSession(photo: PhotoEntity) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _searchState.value = SearchUiState(
                filter = SearchFilter(query = ""),
                isSearching = true,
                activeHeaderTitle = "同場拍攝（±4 小時）"
            )
            val items = container.searchEngine.findSameSessionPhotos(photo, windowHours = 4L)
            _searchState.update { it.copy(results = items, isSearching = false) }
        }
    }

    fun openSimilarPhotos(photo: PhotoEntity) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _searchState.value = SearchUiState(
                filter = SearchFilter(query = ""),
                isSearching = true,
                activeHeaderTitle = "與這張相似的畫面"
            )
            val items = container.searchEngine.findSimilarByEmbedding(photo)
            _searchState.update { it.copy(results = items, isSearching = false) }
        }
    }

    fun openEventCapsule(capsule: EventCapsule) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _searchState.value = SearchUiState(
                filter = SearchFilter(query = ""),
                isSearching = true,
                activeHeaderTitle = "活動：${capsule.title}"
            )
            val photos = container.photoDao.getPhotosInTimeWindowNoScreenshots(capsule.startMillis, capsule.endMillis)
            val items = photos.map {
                SearchResultItem(photo = it, score = 1f, matchReason = capsule.locationLabel ?: "")
            }
            _searchState.update { it.copy(results = items, isSearching = false) }
        }
    }

    fun renameEventCapsule(capsule: EventCapsule, newTitle: String) {
        val trimmed = newTitle.trim()
        viewModelScope.launch {
            if (trimmed.isBlank()) {
                container.eventLabelDao.deleteByKey(capsule.eventKey)
            } else {
                container.eventLabelDao.upsert(
                    EventLabelEntity(
                        eventKey = capsule.eventKey,
                        customTitle = trimmed,
                        startMillis = capsule.startMillis,
                        endMillis = capsule.endMillis
                    )
                )
            }
        }
    }

    fun reResolveAllPlaces() {
        if (_placeResolveState.value is PlaceResolveState.Running) return
        placeResolveJob?.cancel()
        placeResolveJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                OfflineGeoResolver.clearCache()
                val photos = container.photoDao.getPhotosWithGpsLite()
                val total = photos.size
                if (total == 0) {
                    _placeResolveState.value = PlaceResolveState.Done(updated = 0, total = 0)
                    return@launch
                }
                _placeResolveState.value = PlaceResolveState.Running(done = 0, total = total)
                var updated = 0
                photos.forEachIndexed { idx, p ->
                    val place = OfflineGeoResolver.resolvePrecise(
                        context = appContext,
                        lat = p.latitude,
                        lon = p.longitude,
                        forceRefresh = false,
                        allowOfflineFallback = false
                    )
                    if (place != null && (place.cityName != p.cityName || place.countryName != p.countryName)) {
                        val rows = container.photoDao.updatePlaceGuarded(
                            mediaId = p.mediaId,
                            expectedDateModifiedSeconds = p.dateModifiedSeconds,
                            expectedContentVersion = p.contentVersion,
                            expectedLatitude = p.latitude,
                            expectedLongitude = p.longitude,
                            cityName = place.cityName,
                            countryName = place.countryName,
                            expectedMediaInstanceId = p.mediaInstanceId
                        )
                        if (rows > 0) updated++
                    }
                    val done = idx + 1
                    if (done % 5 == 0 || done == total) {
                        _placeResolveState.value = PlaceResolveState.Running(done = done, total = total)
                    }
                }
                _placeResolveState.value = PlaceResolveState.Done(updated = updated, total = total)
            } catch (e: CancellationException) {
                _placeResolveState.value = PlaceResolveState.Idle
                throw e
            }
        }
    }

    fun cancelReResolvePlaces() {
        placeResolveJob?.cancel()
        placeResolveJob = null
        _placeResolveState.value = PlaceResolveState.Idle
    }

    fun refreshSettingsDiagnostics() {
        viewModelScope.launch {
            _failedIndexCount.value = container.photoDao.countFailedIndex()
            _embedderError.value = container.embedder.lastError
        }
    }

    fun retryFailedIndex() {
        viewModelScope.launch {
            container.photoDao.resetFailedIndex()
            _failedIndexCount.value = 0
            container.preferences.setIndexingPaused(false)
            IndexCoordinator.enqueueQuickStart(appContext, limit = Int.MAX_VALUE, replaceExisting = true)
        }
    }

    fun requestJumpToTimeline(mediaId: Long) {
        _pendingTimelineJumpId.value = mediaId
    }

    fun consumeTimelineJump() {
        _pendingTimelineJumpId.value = null
    }

    fun clearSearch() {
        searchJob?.cancel()
        _searchState.value = SearchUiState()
    }

    fun saveSmartAlbum(
        id: Long = 0L,
        title: String,
        queryText: String,
        onlyScreenshots: Boolean,
        onlyWithText: Boolean,
        cityFilter: String?,
        scopeName: String = SearchScope.ALL.name,
        bucketFilter: String? = null,
        sourceFilter: String? = null
    ) {
        if (title.isBlank()) return
        val normalizedSource = PhotoSourceType.fromKey(sourceFilter)?.key
        val effectiveOnlyScreenshots = (normalizedSource == PhotoSourceType.SCREENSHOT.key) ||
            (normalizedSource == null && onlyScreenshots)
        viewModelScope.launch {
            container.smartAlbumDao.upsert(
                SmartAlbumEntity(
                    id = id,
                    title = title.trim(),
                    queryText = queryText.trim(),
                    onlyScreenshots = effectiveOnlyScreenshots,
                    onlyWithText = onlyWithText,
                    cityFilter = cityFilter,
                    scopeName = scopeName,
                    bucketFilter = bucketFilter,
                    sourceFilter = normalizedSource
                )
            )
        }
    }

    fun deleteSmartAlbum(id: Long) {
        viewModelScope.launch { container.smartAlbumDao.deleteById(id) }
    }

    fun clearRecentSearches() {
        viewModelScope.launch { container.recentSearchDao.clearAll() }
    }

    fun observePhoto(mediaId: Long) = container.photoDao.observePhoto(mediaId)

    fun toggleFavorite(photo: PhotoEntity) {
        viewModelScope.launch {
            container.photoDao.setFavorite(photo.mediaId, !photo.isFavorite)
        }
    }

    fun onAppResumed() {
        val nowLevel = com.picnick.app.data.media.MediaStoreScanner.resolveMediaAccessLevel(appContext)
        onAccessLevelObserved(
            level = nowLevel,
            quickStartLimit = 30,
            forceResync = (nowLevel == MediaAccessLevel.PARTIAL)
        )
    }

    fun removeDeletedPhotoFromIndex(mediaId: Long, onDone: () -> Unit) {
        viewModelScope.launch {
            container.photoDao.deleteById(mediaId)
            onDone()
        }
    }

    fun togglePauseIndexing() {
        viewModelScope.launch {
            val current = indexingPrefs.value
            val nextPaused = !current.isIndexingPaused
            container.preferences.setIndexingPaused(nextPaused)
            if (nextPaused) {
                IndexCoordinator.cancelAll(appContext)
            } else {
                IndexCoordinator.enqueueBackgroundRemaining(
                    appContext,
                    requireChargingIdle = current.backgroundOnlyWhenChargingAndIdle
                )
            }
        }
    }

    fun setBackgroundChargingIdleOnly(enabled: Boolean) {
        viewModelScope.launch {
            container.preferences.setBackgroundChargingIdleOnly(enabled)
            if (!indexingPrefs.value.isIndexingPaused) {
                IndexCoordinator.enqueueBackgroundRemaining(appContext, requireChargingIdle = enabled)
            }
        }
    }

    fun triggerQuickIndexNow() {
        viewModelScope.launch {
            container.preferences.setIndexingPaused(false)
            IndexCoordinator.enqueueQuickStart(appContext, limit = Int.MAX_VALUE, replaceExisting = true)
        }
    }

    fun downloadModels() {
        viewModelScope.launch {
            _embedderError.value = null
            val result = container.modelManager.downloadAllModels()
            if (result.isSuccess) {
                val loaded = container.embedder.ensureLoaded()
                _embedderError.value = container.embedder.lastError
                if (loaded) {
                    container.photoDao.resetFailedIndex()
                    _failedIndexCount.value = 0
                    prewarmSearchEngine()
                    if (!indexingPrefs.value.isIndexingPaused) {
                        IndexCoordinator.enqueueQuickStart(appContext, limit = Int.MAX_VALUE, replaceExisting = true)
                    }
                }
            }
        }
    }

    fun deleteModels() {
        container.modelManager.deleteModels()
        _embedderError.value = null
    }

    fun setAutoUpdateKnowledgePacks(enabled: Boolean) {
        viewModelScope.launch {
            container.preferences.setAutoUpdateKnowledgePacks(enabled)
            if (enabled) {
                KnowledgeSyncWorker.scheduleWeekly(appContext, wifiOnly = true)
            } else {
                KnowledgeSyncWorker.cancel(appContext)
            }
        }
    }

    fun checkKnowledgePackUpdateNow() {
        viewModelScope.launch {
            container.knowledgePackManager.checkAndUpdate()
        }
    }

    private fun triggerSearch(debounceMs: Long) {
        searchJob?.cancel()
        val filter = _searchState.value.filter
        if (!filter.hasActiveConstraints) {
            _searchState.update {
                it.copy(
                    results = emptyList(),
                    inferredChips = emptyList(),
                    highlightTerms = emptyList(),
                    isSearching = false
                )
            }
            return
        }
        searchJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            _searchState.update { it.copy(isSearching = true) }
            val response = container.searchEngine.search(filter)
            _searchState.update {
                it.copy(
                    results = response.items,
                    inferredChips = response.parsedQuery.chips,
                    highlightTerms = response.highlightTerms,
                    isSearching = false
                )
            }
        }
    }
}
