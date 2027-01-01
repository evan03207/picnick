package com.picnick.app.ui

import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.geo.OfflineGeoResolver
import com.picnick.app.data.geo.OfflinePlace
import com.picnick.app.data.geo.PhotoIdentity
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.geo.PlaceResolutionStore
import com.picnick.app.data.geo.RecentPlaceFailures
import com.picnick.app.data.geo.getVisibleValidGpsIdentities
import com.picnick.app.data.geo.hasValidGps
import com.picnick.app.data.geo.identity
import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.knowledge.KnowledgeSyncState
import com.picnick.app.data.knowledge.KnowledgeSyncWorker
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CategoryCount
import com.picnick.app.data.local.CityCount
import com.picnick.app.data.local.EmbeddingFingerprint
import com.picnick.app.data.local.EventLabelEntity
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoGpsRow
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.RecentSearchEntity
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.data.local.SourceCount
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.data.local.VisibleIndexFingerprint
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.data.media.SourceAppAlbumSummary
import com.picnick.app.data.media.SourceAppClassifier
import com.picnick.app.data.media.SourceAppSelection
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.domain.EventCapsule
import com.picnick.app.domain.EventClusterEngine
import com.picnick.app.domain.InferredChip
import com.picnick.app.domain.SearchFilter
import com.picnick.app.domain.SearchResultItem
import com.picnick.app.domain.SearchScope
import com.picnick.app.domain.SearchSpanCollector
import com.picnick.app.domain.SearchStage
import com.picnick.app.domain.SearchTelemetryContext
import com.picnick.app.domain.SearchTelemetrySnapshot
import com.picnick.app.domain.SearchTimingRecord
import com.picnick.app.domain.TimeRangeFilter
import com.picnick.app.domain.VisualConceptResolver
import com.picnick.app.indexing.IndexCoordinator
import com.picnick.app.ui.screens.PlacePrecisionHintPrefs
import com.picnick.app.ui.screens.shouldShowPrecisePlaceHint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

sealed interface PlaceResolveState {
    data object Idle : PlaceResolveState
    data class Running(val done: Int, val total: Int) : PlaceResolveState
    data class Done(val updated: Int, val total: Int) : PlaceResolveState
}

enum class SearchPhase {
    IDLE,
    DEBOUNCING,
    SEARCHING_LIGHT,
    SEARCHING_HINT,
    PRELIMINARY_MATCHED,
    SEARCHING_SLOW,
    COMPLETED,
    CANCELLED,
    FAILED
}

data class SearchUiState(
    val filter: SearchFilter = SearchFilter(),
    val draftQuery: String = filter.query,
    val results: List<SearchResultItem> = emptyList(),
    val inferredChips: List<InferredChip> = emptyList(),
    val highlightTerms: List<String> = emptyList(),
    val isSearching: Boolean = false,
    val activeHeaderTitle: String? = null,
    val querySeq: Long = 0L,
    val phase: SearchPhase = SearchPhase.IDLE,
    val preliminaryCount: Int? = null,
    val isAiInferencePath: Boolean = false,
    val elapsedMs: Long = 0L,
    val errorMessage: String? = null,
    /** 引擎目前實際執行到的階段；尚未回報時為 null。 */
    val searchStage: SearchStage? = null,
    /** 編輯草稿期間仍顯示的上次完成結果；與草稿、目前條件及相簿儲存完全分離。 */
    val retained: SearchResultSnapshot? = null
)

/** 一次已完成搜尋的結果及其送出時的條件。 */
data class SearchResultSnapshot(
    val filter: SearchFilter,
    val activeHeaderTitle: String?,
    val results: List<SearchResultItem>,
    val highlightTerms: List<String>,
    val querySeq: Long
)

internal fun SearchUiState.toResultSnapshot() = SearchResultSnapshot(
    filter = filter,
    activeHeaderTitle = activeHeaderTitle,
    results = results,
    highlightTerms = highlightTerms,
    querySeq = querySeq
)

/** 搜尋分頁按返回鍵時是否還有內容可清；草稿已清空但仍保留上次結果時也算。 */
internal fun SearchUiState.hasContentToClear(): Boolean =
    filter.hasActiveConstraints || draftQuery.isNotEmpty() || retained != null

/** 目前畫面上那批結果的高亮詞；保留結果期間沿用當次送出的詞。 */
internal fun SearchUiState.displayedHighlightTerms(): List<String> =
    retained?.highlightTerms ?: highlightTerms

/** 只保留已完成且非空的結果；進行中、取消或失敗的搜尋不留下任何畫面。 */
private fun SearchUiState.snapshotForDraftEdit(): SearchResultSnapshot? = when (phase) {
    SearchPhase.COMPLETED -> if (results.isNotEmpty()) toResultSnapshot() else null
    SearchPhase.IDLE -> retained
    else -> null
}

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

    val screenshotSourceAppSummary: StateFlow<SourceAppAlbumSummary> = container.photoDao
        .observeVisiblePhotosBySourceType(PhotoSourceType.SCREENSHOT.key)
        .map { rows -> SourceAppClassifier.buildSummary(PhotoSourceType.SCREENSHOT, rows) }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            SourceAppAlbumSummary(PhotoSourceType.SCREENSHOT)
        )

    val downloadedSourceAppSummary: StateFlow<SourceAppAlbumSummary> = container.photoDao
        .observeVisiblePhotosBySourceType(PhotoSourceType.DOWNLOADED.key)
        .map { rows -> SourceAppClassifier.buildSummary(PhotoSourceType.DOWNLOADED, rows) }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            SourceAppAlbumSummary(PhotoSourceType.DOWNLOADED)
        )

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

    private val _placeHint = MutableStateFlow<PlaceHintState>(PlaceHintState.Hidden)
    val placeHint: StateFlow<PlaceHintState> = _placeHint.asStateFlow()

    /** 使用者按過「稍後」或「不再提醒」，設定頁據此提供重新開啟。 */
    private val _placeReminderSuppressed = MutableStateFlow(false)
    val placeReminderSuppressed: StateFlow<Boolean> = _placeReminderSuppressed.asStateFlow()

    private val placeResolution = PlaceResolutionStore(appContext, container.photoDao)

    private val _failedIndexCount = MutableStateFlow(0)
    val failedIndexCount: StateFlow<Int> = _failedIndexCount.asStateFlow()

    private val _embedderError = MutableStateFlow<String?>(null)
    val embedderError: StateFlow<String?> = _embedderError.asStateFlow()

    val searchTelemetry: StateFlow<SearchTelemetrySnapshot> = container.searchTelemetry.snapshotFlow

    internal var elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() }
    internal var nanoTimeProvider: () -> Long = { SystemClock.elapsedRealtimeNanos() }
    internal var syncClockMsProvider: () -> Long = { System.currentTimeMillis() }
    internal var prewarmResourceConstrainedProvider: (() -> Boolean)? = null

    private data class SearchDataSnapshot(
        val visibleIndex: VisibleIndexFingerprint,
        val embedding: EmbeddingFingerprint,
        val placeUpdateCount: Long
    )

    private val placeUpdateCounter = AtomicLong(0L)
    private val searchDataSnapshotLock = Any()
    private val searchDataSnapshotBySeq = object : LinkedHashMap<Long, SearchDataSnapshot>(32, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, SearchDataSnapshot>?): Boolean = size > 32
    }

    private var searchJob: Job? = null
    private var stageTimerJob: Job? = null
    private var placeResolveJob: Job? = null
    private val placeResolveLock = Any()
    private var placeResolveGeneration: Long = 0L

    /** 從使用者同意到批次收尾為止；以下三項皆由 placeResolveLock 保護。 */
    private var placeBatchInFlight = false
    private var placeHintGeneration: Long = 0L
    private var placeHintJob: Job? = null
    private var accessSyncJob: Job? = null
    private var conceptPrewarmJob: Job? = null
    private var currentQuerySeq: Long = 0L
    private var lastRetryAction: (() -> Unit)? = null
    private var lastObservedAccessLevel: MediaAccessLevel? = null
    private var lastSyncStartedAtMillis: Long = 0L
    private var lastQuickStartLimitEnqueued: Int = 0
    private var lastLexiconEnabled: Boolean? = null
    private var explicitDebounceOverrideMs: Long? = null
    private var isImeComposing: Boolean = false
    @Volatile
    private var inFlightLexiconEnabled: Boolean? = null
    private val formalStartNsLock = Any()
    private val formalStartNsBySeq = object : LinkedHashMap<Long, Long>(32, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean = size > 32
    }

    init {
        viewModelScope.launch {
            container.preferences.preferences.collect { prefs ->
                val prevLexicon = lastLexiconEnabled
                container.visualConceptLexiconEnabled = prefs.enableVisualConceptLexicon
                container.searchResultCacheEnabled = prefs.enableSearchResultCache
                lastLexiconEnabled = prefs.enableVisualConceptLexicon
                if (prevLexicon != null && prevLexicon != prefs.enableVisualConceptLexicon) {
                    container.embedder.notifyWhitelistEnvironmentChanged()
                    container.searchEngine.clearResultCache()
                }
                _indexingPrefs.value = prefs
                _prefsReady.value = true
                if (prevLexicon == null) {
                    prewarmSearchEngine()
                }
            }
        }
    }

    private fun prewarmSearchEngine() {
        conceptPrewarmJob?.cancel()
        conceptPrewarmJob = viewModelScope.launch(Dispatchers.IO) {
            if (container.modelManager.isTextReady()) {
                container.embedder.prewarmConceptCacheFromDisk()
                container.searchEngine.prewarmEmbeddingCache()
                val entries = VisualConceptResolver.buildWhitelist(
                    snapshot = container.knowledgePackManager.snapshot.value,
                    lexiconEnabled = container.visualConceptLexiconEnabled
                )
                container.embedder.prewarmWhitelist(
                    entries = entries,
                    shouldPause = { container.foregroundSearchCoordinator.isForegroundSearchActive.value },
                    isResourceConstrained = { isPrewarmResourceConstrained() }
                )
            }
        }
    }

    private fun isPrewarmResourceConstrained(): Boolean {
        prewarmResourceConstrainedProvider?.let { return it() }
        val modelDir = container.modelManager.modelDir
        if (modelDir.exists()) {
            val freeBytes = runCatching { modelDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
            if (freeBytes < MIN_PREWARM_FREE_BYTES) return true
        }

        val powerManager = runCatching {
            appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.getOrNull()
        if (powerManager?.isPowerSaveMode == true) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            val thermal = runCatching { powerManager.currentThermalStatus }
                .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
            if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) return true
        }

        val batteryIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (batteryIntent != null) {
            val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (!isCharging && level >= 0 && scale > 0) {
                val pct = (level * 100) / scale
                if (pct < 20) return true
            }
        }
        return false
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
        val now = syncClockMsProvider()
        val prevLevel = lastObservedAccessLevel
        // 撤權、授權層級變動或 PARTIAL 重新改選時，須在任何早退之前停止送出座標，並收起先前保留的結果
        if (level == MediaAccessLevel.NONE || level != prevLevel ||
            (level == MediaAccessLevel.PARTIAL && forceResync)
        ) {
            stopPlaceBatch()
            hidePlaceHint()
            _searchState.update { it.copy(retained = null) }
        }
        if (level == MediaAccessLevel.NONE) {
            lastObservedAccessLevel = MediaAccessLevel.NONE
            lastQuickStartLimitEnqueued = 0
            container.searchEngine.clearResultCache()
            val hasActiveSearch = _searchState.value.filter.hasActiveConstraints ||
                _searchState.value.activeHeaderTitle != null ||
                _searchState.value.results.isNotEmpty() ||
                _searchState.value.isSearching ||
                _searchState.value.phase != SearchPhase.IDLE ||
                lastRetryAction != null
            if (hasActiveSearch) {
                clearSearch()
            }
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
        val initialPhase = _searchState.value.phase
        val isSearchResyncable = initialPhase != SearchPhase.CANCELLED &&
            initialPhase != SearchPhase.IDLE
        val savedRetryAction = if (isSearchResyncable) lastRetryAction else null
        val hadActiveSearch = isSearchResyncable && (
            _searchState.value.filter.hasActiveConstraints ||
                _searchState.value.activeHeaderTitle != null ||
                savedRetryAction != null
            )
        val syncObservedSeq = currentQuerySeq
        var pendingSyncSeq: Long? = null
        if ((forceResync || levelChanged) && hadActiveSearch) {
            val seq = ++currentQuerySeq
            pendingSyncSeq = seq
            searchJob?.cancel()
            searchJob = null
            stageTimerJob?.cancel()
            stageTimerJob = null
            _searchState.update {
                it.copy(
                    querySeq = seq,
                    phase = SearchPhase.SEARCHING_LIGHT,
                    results = emptyList(),
                    inferredChips = emptyList(),
                    highlightTerms = emptyList(),
                    preliminaryCount = null,
                    elapsedMs = 0L,
                    errorMessage = null,
                    isSearching = true,
                    searchStage = null
                )
            }
        }
        val expectedSeq = pendingSyncSeq ?: syncObservedSeq
        accessSyncJob = viewModelScope.launch {
            // 必須在同步加入新照片之前記下升級前的舊集合
            placeResolution.ensureInitialized()
            val syncResult = container.mediaStoreScanner.syncMediaStoreWithResult()
            val curState = _searchState.value
            val stillHasActiveSearch = curState.filter.hasActiveConstraints ||
                curState.activeHeaderTitle != null ||
                lastRetryAction != null
            val notSupersededByUser = currentQuerySeq == expectedSeq &&
                curState.phase != SearchPhase.CANCELLED &&
                curState.phase != SearchPhase.IDLE
            if (syncResult is MediaSyncResult.Success && hadActiveSearch && notSupersededByUser && stillHasActiveSearch) {
                val shouldRerun = if (forceResync || levelChanged || syncResult.hasChanges || curState.phase == SearchPhase.FAILED) {
                    true
                } else {
                    val baselineSnapshot = synchronized(searchDataSnapshotLock) {
                        searchDataSnapshotBySeq[expectedSeq]
                    }
                    if (baselineSnapshot == null) {
                        !curState.isSearching
                    } else {
                        captureSearchDataSnapshot() != baselineSnapshot
                    }
                }
                if (shouldRerun) {
                    val latestState = _searchState.value
                    val stillNotSuperseded = currentQuerySeq == expectedSeq &&
                        latestState.phase != SearchPhase.CANCELLED &&
                        latestState.phase != SearchPhase.IDLE
                    val stillActive = latestState.filter.hasActiveConstraints ||
                        latestState.activeHeaderTitle != null ||
                        lastRetryAction != null
                    if (stillNotSuperseded && stillActive) {
                        if (latestState.filter.hasActiveConstraints) {
                            triggerSearch(debounceMs = 0L)
                        } else if (savedRetryAction != null) {
                            savedRetryAction.invoke()
                        }
                    }
                }
            } else if (syncResult !is MediaSyncResult.Success && hadActiveSearch && notSupersededByUser && stillHasActiveSearch) {
                searchJob?.cancel()
                searchJob = null
                stageTimerJob?.cancel()
                stageTimerJob = null
                _searchState.update {
                    it.copy(
                        results = emptyList(),
                        inferredChips = emptyList(),
                        highlightTerms = emptyList(),
                        preliminaryCount = null,
                        phase = SearchPhase.FAILED,
                        isSearching = false,
                        searchStage = null,
                        errorMessage = "權限或相片同步未完成，請重試"
                    )
                }
            }
            if (syncResult is MediaSyncResult.Success) {
                pruneDisplayedResults()
                refreshPlaceHint()
            }
            val prefs = container.preferences.preferences.first()
            if (prefs.autoUpdateKnowledgePacks && (levelChanged || prevLevel == null)) {
                KnowledgeSyncWorker.scheduleWeekly(appContext, wifiOnly = true)
            }
            if (!prefs.isIndexingPaused && syncResult is MediaSyncResult.Success) {
                // 先接續鎖屏時讓出的索引，它的剩餘張數可能多於以下的即時索引
                IndexCoordinator.resumeDeferred(appContext, container.preferences)
                val effectiveLimit = if (levelChanged || needsWiderEnqueue) quickStartLimit else 30
                // F-064：部分授權改選另一批時層級與上限都不變，新照片仍須排入索引，否則只看得到、搜尋不到；
                // 沒有待索引照片時不重排，已在執行的工作由 KEEP 保留
                if (effectiveLimit > lastQuickStartLimitEnqueued ||
                    (levelChanged && lastQuickStartLimitEnqueued == 0) ||
                    (level == MediaAccessLevel.PARTIAL && forceResync && container.photoDao.countUnindexed() > 0)
                ) {
                    lastQuickStartLimitEnqueued = maxOf(lastQuickStartLimitEnqueued, effectiveLimit)
                    IndexCoordinator.enqueueQuickStart(appContext, limit = lastQuickStartLimitEnqueued)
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
        container.embedder.notifyWhitelistEnvironmentChanged()
        container.searchEngine.clearResultCache()
        viewModelScope.launch {
            container.preferences.setEnableVisualConceptLexicon(enabled)
        }
        prewarmSearchEngine()
        if (_searchState.value.filter.hasActiveConstraints) {
            triggerSearch(debounceMs = 0L)
        }
    }

    fun setEnableSearchResultCache(enabled: Boolean) {
        container.searchResultCacheEnabled = enabled
        if (!enabled) {
            container.searchEngine.clearResultCache()
        }
        viewModelScope.launch {
            container.preferences.setEnableSearchResultCache(enabled)
        }
    }

    fun clearSearchResultCache() {
        container.searchEngine.clearResultCache()
    }

    fun getSearchTelemetrySnapshot(): SearchTelemetrySnapshot = container.searchTelemetry.snapshot()

    fun setSearchDebounceMs(ms: Long) {
        val clamped = ms.coerceIn(0L, 2_000L)
        explicitDebounceOverrideMs = clamped
        viewModelScope.launch {
            container.preferences.setSearchDebounceMs(clamped)
        }
    }

    fun reportFirstThumbVisible(querySeq: Long) {
        if (querySeq != currentQuerySeq) return
        val startNs = synchronized(formalStartNsLock) { formalStartNsBySeq[querySeq] } ?: return
        val elapsedMs = ((nanoTimeProvider() - startNs) / 1_000_000L).coerceAtLeast(0L)
        container.searchTelemetry.recordFirstThumbVisible(querySeq, elapsedMs)
    }

    fun reportFirstScreenComplete(querySeq: Long) {
        if (querySeq != currentQuerySeq) return
        val startNs = synchronized(formalStartNsLock) { formalStartNsBySeq[querySeq] } ?: return
        val elapsedMs = ((nanoTimeProvider() - startNs) / 1_000_000L).coerceAtLeast(0L)
        container.searchTelemetry.recordFirstScreenComplete(querySeq, elapsedMs)
    }

    private fun currentDebounceMs(): Long = explicitDebounceOverrideMs ?: _indexingPrefs.value.searchDebounceMs

    private fun normalizeFilterForDedup(filter: SearchFilter): SearchFilter =
        filter.copy(query = filter.query.trim())

    /**
     * S4 / QA-40：僅編輯搜尋草稿，不觸發自動搜尋、文字推論、L1/L2 快取讀寫或歷史紀錄寫入。
     * 草稿文字實際變動時立即取消在途請求並清空舊結果／舊張數；上次已完成的結果另存於 [SearchUiState.retained] 供唯讀顯示；
     * 純游標移動或送出後 IME 對相同文字回傳組字狀態變化（文字未變）不得清空剛送出的搜尋結果。
     */
    fun updateQuery(query: String, isComposing: Boolean = false) {
        val cur = _searchState.value
        val textChanged = query != cur.draftQuery
        if (!textChanged) {
            return
        }
        isImeComposing = isComposing
        invalidateActiveSearchForDraftEdit(query)
    }

    private fun invalidateActiveSearchForDraftEdit(newDraft: String) {
        val prevPhase = _searchState.value.phase
        if (searchJob?.isActive == true && prevPhase != SearchPhase.IDLE && prevPhase != SearchPhase.CANCELLED) {
            container.searchTelemetry.recordCancelled()
        }
        val seq = ++currentQuerySeq
        searchJob?.cancel()
        searchJob = null
        stageTimerJob?.cancel()
        stageTimerJob = null
        lastRetryAction = null
        inFlightLexiconEnabled = null
        _searchState.update {
            it.copy(
                draftQuery = newDraft,
                filter = it.filter.copy(query = "", dismissedInferenceKeys = emptySet()),
                activeHeaderTitle = null,
                querySeq = seq,
                phase = SearchPhase.IDLE,
                results = emptyList(),
                inferredChips = emptyList(),
                highlightTerms = emptyList(),
                preliminaryCount = null,
                isAiInferencePath = false,
                elapsedMs = 0L,
                errorMessage = null,
                isSearching = false,
                searchStage = null,
                retained = it.snapshotForDraftEdit()
            )
        }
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
        isImeComposing = false
        val trimmed = query.trim()
        val cur = _searchState.value
        val queryChanged = trimmed != cur.filter.query.trim()
        val nextDismissed = if (queryChanged) emptySet() else cur.filter.dismissedInferenceKeys
        val candidateFilter = cur.filter.copy(
            query = trimmed,
            dismissedInferenceKeys = nextDismissed
        )
        if (!candidateFilter.hasActiveConstraints) {
            // 空白且無其他條件：不查詢、不寫歷史，回到乾淨初始狀態
            val seq = ++currentQuerySeq
            searchJob?.cancel()
            searchJob = null
            stageTimerJob?.cancel()
            stageTimerJob = null
            lastRetryAction = null
            inFlightLexiconEnabled = null
            _searchState.update {
                it.copy(
                    draftQuery = "",
                    filter = candidateFilter,
                    activeHeaderTitle = null,
                    querySeq = seq,
                    phase = SearchPhase.IDLE,
                    results = emptyList(),
                    inferredChips = emptyList(),
                    highlightTerms = emptyList(),
                    preliminaryCount = null,
                    isAiInferencePath = false,
                    elapsedMs = 0L,
                    errorMessage = null,
                    isSearching = false,
                    searchStage = null,
                    retained = null
                )
            }
            return
        }
        val isFormalInFlight = cur.phase == SearchPhase.SEARCHING_LIGHT ||
            cur.phase == SearchPhase.SEARCHING_HINT ||
            cur.phase == SearchPhase.PRELIMINARY_MATCHED ||
            cur.phase == SearchPhase.SEARCHING_SLOW
        if (isFormalInFlight &&
            searchJob?.isActive == true &&
            cur.activeHeaderTitle == null &&
            normalizeFilterForDedup(cur.filter) == normalizeFilterForDedup(candidateFilter) &&
            inFlightLexiconEnabled == container.visualConceptLexiconEnabled
        ) {
            return
        }
        _searchState.update {
            it.copy(
                draftQuery = trimmed,
                filter = candidateFilter,
                activeHeaderTitle = null
            )
        }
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
                activeHeaderTitle = null,
                filter = it.filter.copy(
                    onlyScreenshots = nextOnlyScreenshots,
                    sourceType = if (nextOnlyScreenshots) {
                        PhotoSourceType.SCREENSHOT
                    } else if (it.filter.sourceType == PhotoSourceType.SCREENSHOT) {
                        null
                    } else {
                        it.filter.sourceType
                    },
                    sourceApp = null
                )
            )
        }
        triggerSearch(0L)
    }

    fun setSourceTypeFilter(sourceType: PhotoSourceType?) {
        _searchState.update {
            it.copy(
                activeHeaderTitle = null,
                filter = it.filter.copy(
                    sourceType = sourceType,
                    sourceApp = null,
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
        val current = _searchState.value.draftQuery
        val sep = if (current.isBlank() || current.endsWith(' ')) "" else " "
        val nextDraft = "$current$sep$prefix"
        invalidateActiveSearchForDraftEdit(nextDraft)
    }

    fun setCityFilter(city: String?) {
        _searchState.update { it.copy(filter = it.filter.copy(cityName = city)) }
        triggerSearch(0L)
    }

    fun openCategoryInSearch(categoryKey: String, title: String) {
        isImeComposing = false
        _searchState.value = SearchUiState(
            filter = SearchFilter(categoryKey = categoryKey),
            activeHeaderTitle = "主題：$title"
        )
        triggerSearch(0L)
    }

    fun openBucketInSearch(bucketName: String) {
        isImeComposing = false
        _searchState.value = SearchUiState(
            filter = SearchFilter(bucketName = bucketName),
            activeHeaderTitle = "資料夾：$bucketName"
        )
        triggerSearch(0L)
    }

    fun openSourceTypeInSearch(sourceType: PhotoSourceType) {
        isImeComposing = false
        _searchState.value = SearchUiState(
            filter = SearchFilter(
                sourceType = sourceType,
                onlyScreenshots = (sourceType == PhotoSourceType.SCREENSHOT)
            ),
            activeHeaderTitle = "來源：${sourceType.label}"
        )
        triggerSearch(0L)
    }

    fun openSourceAppInSearch(sourceType: PhotoSourceType, selection: SourceAppSelection) {
        isImeComposing = false
        val (sourceAppFilter, labelSuffix) = when (selection) {
            SourceAppSelection.All -> null to "全部"
            is SourceAppSelection.App -> selection.appName to selection.appName
            SourceAppSelection.Unknown -> SourceAppClassifier.UNKNOWN_APP_FILTER to SourceAppClassifier.UNKNOWN_LABEL
        }
        _searchState.value = SearchUiState(
            filter = SearchFilter(
                sourceType = sourceType,
                sourceApp = sourceAppFilter,
                onlyScreenshots = (sourceType == PhotoSourceType.SCREENSHOT)
            ),
            activeHeaderTitle = "來源：${sourceType.label} · $labelSuffix"
        )
        triggerSearch(0L)
    }

    fun openSmartAlbumInSearch(album: SmartAlbumEntity) {
        isImeComposing = false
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
            draftQuery = album.queryText,
            activeHeaderTitle = "智慧相簿：${album.title}"
        )
        triggerSearch(0L)
    }

    fun openSameSession(photo: PhotoEntity) {
        val retry = { openSameSession(photo) }
        runDirectActionSearch(
            headerTitle = "同場拍攝（±4 小時）",
            retryAction = retry
        ) {
            container.searchEngine.findSameSessionPhotos(photo, windowHours = 4L)
        }
    }

    fun openSimilarPhotos(photo: PhotoEntity) {
        val retry = { openSimilarPhotos(photo) }
        runDirectActionSearch(
            headerTitle = "與這張相似的畫面",
            retryAction = retry
        ) {
            container.searchEngine.findSimilarByEmbedding(photo)
        }
    }

    fun openEventCapsule(capsule: EventCapsule) {
        val retry = { openEventCapsule(capsule) }
        runDirectActionSearch(
            headerTitle = "活動：${capsule.title}",
            retryAction = retry
        ) {
            val photos = container.photoDao.getPhotosInTimeWindowNoScreenshots(capsule.startMillis, capsule.endMillis)
            photos.map {
                SearchResultItem(photo = it, score = 1f, matchReason = capsule.locationLabel ?: "")
            }
        }
    }

    private fun runDirectActionSearch(
        headerTitle: String,
        retryAction: () -> Unit,
        block: suspend () -> List<SearchResultItem>
    ) {
        isImeComposing = false
        val prevPhase = _searchState.value.phase
        if (searchJob?.isActive == true &&
            (prevPhase == SearchPhase.SEARCHING_LIGHT ||
                prevPhase == SearchPhase.SEARCHING_HINT ||
                prevPhase == SearchPhase.PRELIMINARY_MATCHED ||
                prevPhase == SearchPhase.SEARCHING_SLOW)
        ) {
            container.searchTelemetry.recordCancelled()
        }
        val seq = ++currentQuerySeq
        searchJob?.cancel()
        searchJob = null
        stageTimerJob?.cancel()
        stageTimerJob = null
        lastRetryAction = retryAction

        _searchState.value = SearchUiState(
            filter = SearchFilter(query = ""),
            activeHeaderTitle = headerTitle,
            querySeq = seq,
            phase = SearchPhase.SEARCHING_LIGHT,
            isAiInferencePath = false,
            isSearching = true
        )

        searchJob = viewModelScope.launch {
            val formalStartMs = elapsedMsProvider()
            val formalStartNs = nanoTimeProvider()
            synchronized(formalStartNsLock) {
                formalStartNsBySeq[seq] = formalStartNs
            }
            val spanCollector = SearchSpanCollector()
            val indexingActiveAtStart = container.foregroundSearchCoordinator.isIndexingActive.value
            val configuredDebounce = currentDebounceMs()
            var firstFeedbackNs: Long? = null
            container.foregroundSearchCoordinator.beginForegroundSearch(seq)
            try {
                val localTimer = launch {
                    delay(150L)
                    if (currentQuerySeq != seq) return@launch
                    val elapsed150 = (elapsedMsProvider() - formalStartMs).coerceAtLeast(150L)
                    _searchState.update { state ->
                        if (state.querySeq != seq || state.phase != SearchPhase.SEARCHING_LIGHT) return@update state
                        if (firstFeedbackNs == null) firstFeedbackNs = nanoTimeProvider()
                        state.copy(phase = SearchPhase.SEARCHING_HINT, elapsedMs = elapsed150)
                    }
                    delay(2850L)
                    if (currentQuerySeq != seq) return@launch
                    val elapsed3000 = (elapsedMsProvider() - formalStartMs).coerceAtLeast(3000L)
                    _searchState.update { state ->
                        if (state.querySeq != seq || state.phase != SearchPhase.SEARCHING_HINT) return@update state
                        if (firstFeedbackNs == null) firstFeedbackNs = nanoTimeProvider()
                        state.copy(phase = SearchPhase.SEARCHING_SLOW, elapsedMs = elapsed3000)
                    }
                }
                stageTimerJob = localTimer
                try {
                    recordSearchDataSnapshot(seq)
                    val items = withContext(SearchTelemetryContext(spanCollector)) { block() }
                    localTimer.cancel()
                    if (stageTimerJob === localTimer) stageTimerJob = null
                    if (currentQuerySeq != seq) {
                        container.searchTelemetry.recordStaleBlocked()
                        return@launch
                    }
                    val totalElapsed = (elapsedMsProvider() - formalStartMs).coerceAtLeast(0L)
                    val publishStartNs = nanoTimeProvider()
                    _searchState.update { state ->
                        if (state.querySeq != seq) return@update state
                        state.copy(
                            results = items,
                            phase = SearchPhase.COMPLETED,
                            isSearching = false,
                            elapsedMs = totalElapsed,
                            errorMessage = null
                        )
                    }
                    val publishEndNs = nanoTimeProvider()
                    val feedbackNs = firstFeedbackNs ?: publishEndNs
                    container.searchTelemetry.recordCompleted(
                        SearchTimingRecord(
                            querySeq = seq,
                            debounceWaitMs = 0L,
                            firstFeedbackMs = ((feedbackNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            dbAndNonSemanticMs = spanCollector.dbAndNonSemanticMs(),
                            modelLockWaitMs = spanCollector.modelLockWaitMs(),
                            modelLoadMs = spanCollector.modelLoadMs(),
                            tokenizeMs = spanCollector.tokenizeMs(),
                            textCacheLookupMs = spanCollector.textCacheLookupMs(),
                            textInferenceMs = spanCollector.textInferenceMs(),
                            vectorScanAndRankMs = spanCollector.vectorScanAndRankMs(),
                            finalVerificationMs = spanCollector.finalVerificationMs(),
                            statePublishMs = ((publishEndNs - publishStartNs) / 1_000_000L).coerceAtLeast(0L),
                            totalFormalMs = ((publishEndNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            scope = SearchScope.ALL,
                            finalPhase = SearchPhase.COMPLETED,
                            cacheHitLevel = spanCollector.resolveCacheHitLevel(),
                            resultCount = items.size,
                            textInferenceCount = spanCollector.textInferenceCount,
                            modelReloadCount = spanCollector.modelReloadCount,
                            isColdModel = spanCollector.isColdModel,
                            isIndexingActive = indexingActiveAtStart || container.foregroundSearchCoordinator.isIndexingActive.value,
                            debounceMsConfig = configuredDebounce
                        )
                    )
                } catch (ce: CancellationException) {
                    localTimer.cancel()
                    if (stageTimerJob === localTimer) stageTimerJob = null
                    throw ce
                } catch (_: Throwable) {
                    localTimer.cancel()
                    if (stageTimerJob === localTimer) stageTimerJob = null
                    if (currentQuerySeq != seq) {
                        container.searchTelemetry.recordStaleBlocked()
                        return@launch
                    }
                    val totalElapsed = (elapsedMsProvider() - formalStartMs).coerceAtLeast(0L)
                    val publishStartNs = nanoTimeProvider()
                    _searchState.update { state ->
                        if (state.querySeq != seq) return@update state
                        state.copy(
                            results = emptyList(),
                            phase = SearchPhase.FAILED,
                            isSearching = false,
                            elapsedMs = totalElapsed,
                            errorMessage = "搜尋時發生錯誤，請稍後重試"
                        )
                    }
                    val publishEndNs = nanoTimeProvider()
                    val feedbackNs = firstFeedbackNs ?: publishEndNs
                    container.searchTelemetry.recordCompleted(
                        SearchTimingRecord(
                            querySeq = seq,
                            debounceWaitMs = 0L,
                            firstFeedbackMs = ((feedbackNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            dbAndNonSemanticMs = spanCollector.dbAndNonSemanticMs(),
                            modelLockWaitMs = spanCollector.modelLockWaitMs(),
                            modelLoadMs = spanCollector.modelLoadMs(),
                            tokenizeMs = spanCollector.tokenizeMs(),
                            textCacheLookupMs = spanCollector.textCacheLookupMs(),
                            textInferenceMs = spanCollector.textInferenceMs(),
                            vectorScanAndRankMs = spanCollector.vectorScanAndRankMs(),
                            finalVerificationMs = spanCollector.finalVerificationMs(),
                            statePublishMs = ((publishEndNs - publishStartNs) / 1_000_000L).coerceAtLeast(0L),
                            totalFormalMs = ((publishEndNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            scope = SearchScope.ALL,
                            finalPhase = SearchPhase.FAILED,
                            cacheHitLevel = spanCollector.resolveCacheHitLevel(),
                            resultCount = 0,
                            textInferenceCount = spanCollector.textInferenceCount,
                            modelReloadCount = spanCollector.modelReloadCount,
                            isColdModel = spanCollector.isColdModel,
                            isIndexingActive = indexingActiveAtStart || container.foregroundSearchCoordinator.isIndexingActive.value,
                            debounceMsConfig = configuredDebounce
                        )
                    )
                }
            } finally {
                container.foregroundSearchCoordinator.endForegroundSearch(seq)
            }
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

    /** 僅允許目前批次更新狀態，避免已取消的舊批次覆寫新批次。 */
    private fun publishPlaceResolveState(generation: Long, state: PlaceResolveState) {
        synchronized(placeResolveLock) {
            if (generation == placeResolveGeneration) {
                _placeResolveState.value = state
            }
        }
    }

    /** 直接向 MediaStore 確認該照片仍在授權範圍內，且內容與取得座標時相同。 */
    private fun isMediaStillReadable(mediaId: Long, expectedDateModifiedSeconds: Long): Boolean =
        try {
            appContext.contentResolver.query(
                ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId),
                arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_MODIFIED),
                null,
                null,
                null
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val modifiedCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
                var readable = false
                while (!readable && c.moveToNext()) {
                    readable = c.getLong(idCol) == mediaId &&
                        c.getLong(modifiedCol) == expectedDateModifiedSeconds
                }
                readable
            } ?: false
        } catch (_: Exception) {
            false
        }

    /** 設定頁的手動全量重解析；呼叫前必須已取得本次同意。 */
    fun reResolveAllPlaces() = startPlaceBatch(batch = null)

    /** 只解析使用者看到並同意的那批照片；呼叫前必須已取得本次同意。 */
    fun resolvePlaceBatch(batch: PlaceResolveBatch) {
        if (batch.photos.isNotEmpty()) startPlaceBatch(batch)
    }

    /** [batch] 為 null 時處理全部可見且具有效 GPS 的照片；無效座標一律不送出。 */
    private fun startPlaceBatch(batch: PlaceResolveBatch?) {
        val startLevel = MediaStoreScanner.resolveMediaAccessLevel(appContext)
        if (startLevel == MediaAccessLevel.NONE) {
            stopPlaceBatch()
            hidePlaceHint()
            return
        }
        val generation = synchronized(placeResolveLock) {
            if (placeBatchInFlight) return
            placeBatchInFlight = true
            ++placeResolveGeneration
        }
        hidePlaceHint()
        placeResolveJob?.cancel()
        placeResolveJob = viewModelScope.launch(Dispatchers.IO) {
            var updated = 0
            try {
                placeResolution.ensureInitialized()
                if (batch == null) OfflineGeoResolver.clearCache()
                val photos = container.photoDao.getPhotosWithGpsLite()
                    .filter { it.hasValidGps() && (batch == null || it.identity() in batch.photos) }
                val total = photos.size
                if (total == 0) {
                    publishPlaceResolveState(generation, PlaceResolveState.Done(updated = 0, total = 0))
                    return@launch
                }
                publishPlaceResolveState(generation, PlaceResolveState.Running(done = 0, total = total))
                placeResolution.beginBatch(
                    photos = photos.map { it.identity() },
                    includesOldPhotos = batch == null || batch.answersOldPhotosQuestion
                )
                val recentFailures = RecentPlaceFailures { elapsedMsProvider() }
                photos.forEachIndexed { idx, p ->
                    val readable = isMediaStillReadable(p.mediaId, p.dateModifiedSeconds)
                    // 權限與取消檢查放在最後，緊鄰送出座標之前
                    if (MediaStoreScanner.resolveMediaAccessLevel(appContext) != startLevel) {
                        publishPlaceResolveState(generation, PlaceResolveState.Idle)
                        return@launch
                    }
                    ensureActive()
                    if (!readable) {
                        publishPlaceResolveState(
                            generation,
                            PlaceResolveState.Running(done = idx + 1, total = total)
                        )
                        return@forEachIndexed
                    }
                    val place = OfflineGeoResolver.resolvePrecise(
                        context = appContext,
                        lat = p.latitude,
                        lon = p.longitude,
                        forceRefresh = false,
                        allowOfflineFallback = false,
                        recentFailures = recentFailures
                    )
                    // 已取得答案後，地點與成功紀錄要一起寫完，避免取消時只留下一半
                    if (place != null && withContext(NonCancellable) { applyResolvedPlace(p, place) }) {
                        updated++
                    }
                    val done = idx + 1
                    if (done % 5 == 0 || done == total) {
                        publishPlaceResolveState(generation, PlaceResolveState.Running(done = done, total = total))
                    }
                }
                publishPlaceResolveState(generation, PlaceResolveState.Done(updated = updated, total = total))
            } catch (e: CancellationException) {
                publishPlaceResolveState(generation, PlaceResolveState.Idle)
                throw e
            } finally {
                // 地點改變後，相同搜尋不可再取回解析前的快取結果
                if (updated > 0) container.searchEngine.bumpIndexGeneration()
                synchronized(placeResolveLock) {
                    if (generation == placeResolveGeneration) placeBatchInFlight = false
                }
                refreshPlaceHint()
            }
        }
    }

    /** 寫回地點並記錄成功，地點沒變也算成功；照片已換或不可見時兩者皆不寫。回傳地點是否有變動。 */
    private suspend fun applyResolvedPlace(photo: PhotoGpsRow, place: OfflinePlace): Boolean {
        val changed = place.cityName != photo.cityName || place.countryName != photo.countryName
        val stillCurrent = if (changed) {
            container.photoDao.updatePlaceGuarded(
                mediaId = photo.mediaId,
                expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                expectedContentVersion = photo.contentVersion,
                expectedLatitude = photo.latitude,
                expectedLongitude = photo.longitude,
                cityName = place.cityName,
                countryName = place.countryName,
                expectedMediaInstanceId = photo.mediaInstanceId
            ) > 0
        } else {
            val stamp = container.photoDao.getPhotoVisibilityStamp(photo.mediaId)
            stamp != null && stamp.isVisible &&
                stamp.mediaInstanceId == photo.mediaInstanceId &&
                stamp.contentVersion == photo.contentVersion
        }
        if (stillCurrent) {
            placeResolution.recordSuccess(photo.identity())
            if (changed) placeUpdateCounter.incrementAndGet()
        }
        return changed && stillCurrent
    }

    private suspend fun captureSearchDataSnapshot(): SearchDataSnapshot {
        val version = container.embedder.config.version
        return SearchDataSnapshot(
            visibleIndex = container.photoDao.getVisibleIndexFingerprint(),
            embedding = container.photoDao.getEmbeddingFingerprint(version),
            placeUpdateCount = placeUpdateCounter.get()
        )
    }

    private suspend fun recordSearchDataSnapshot(seq: Long) {
        val snapshot = captureSearchDataSnapshot()
        synchronized(searchDataSnapshotLock) {
            searchDataSnapshotBySeq[seq] = snapshot
        }
    }

    fun cancelReResolvePlaces() {
        if (stopPlaceBatch()) refreshPlaceHint()
    }

    /** 停止送出座標但不更新提示，供緊接著要收起提示的權限變更使用。回傳當時是否有批次進行中。 */
    private fun stopPlaceBatch(): Boolean {
        placeResolveJob?.cancel()
        placeResolveJob = null
        return synchronized(placeResolveLock) {
            placeResolveGeneration++
            _placeResolveState.value = PlaceResolveState.Idle
            placeBatchInFlight.also { placeBatchInFlight = false }
        }
    }

    private fun hidePlaceHint() {
        synchronized(placeResolveLock) {
            placeHintGeneration++
            placeHintJob?.cancel()
            _placeHint.value = PlaceHintState.Hidden
        }
    }

    /** 在背景執行緒重新核對待處理照片；只讀本機資料，不會送出座標。 */
    fun refreshPlaceHint() {
        synchronized(placeResolveLock) {
            val generation = ++placeHintGeneration
            placeHintJob?.cancel()
            placeHintJob = viewModelScope.launch(Dispatchers.IO) {
                val dismissed = PlacePrecisionHintPrefs.isDismissed(appContext)
                val suppressed = dismissed || placeResolution.hasSnoozed()
                val hint = if (dismissed) PlaceHintState.Hidden else computePlaceHint()
                synchronized(placeResolveLock) {
                    if (generation == placeHintGeneration) {
                        _placeReminderSuppressed.value = suppressed
                        if (!placeBatchInFlight) _placeHint.value = hint
                    }
                }
            }
        }
    }

    private suspend fun computePlaceHint(): PlaceHintState {
        if (MediaStoreScanner.resolveMediaAccessLevel(appContext) == MediaAccessLevel.NONE) {
            return PlaceHintState.Hidden
        }
        return try {
            placeResolution.ensureInitialized()
            val records = placeResolution.read() ?: return PlaceHintState.Hidden
            decidePlaceHint(container.photoDao.getVisibleValidGpsIdentities(), records)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 提示只是輔助資訊，讀不到就不顯示
            PlaceHintState.Hidden
        }
    }

    /** 「稍後」：記住使用者實際看到的這批，出現新的未完成照片才再提醒。 */
    fun snoozePlaceHint(batch: PlaceResolveBatch) {
        hidePlaceHint()
        viewModelScope.launch {
            placeResolution.snooze(batch.photos)
            refreshPlaceHint()
        }
    }

    fun confirmOldPlacesHandled() {
        hidePlaceHint()
        viewModelScope.launch {
            placeResolution.declareOldPhotosHandled()
            refreshPlaceHint()
        }
    }

    /** 解除「稍後」與「不再提醒」；只恢復提示，不代表同意連網。 */
    fun reenablePlaceReminder() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { PlacePrecisionHintPrefs.reenable(appContext) }
            placeResolution.clearSnoozed()
            refreshPlaceHint()
        }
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
            IndexCoordinator.enqueueUserRequested(appContext)
        }
    }

    fun requestJumpToTimeline(mediaId: Long) {
        _pendingTimelineJumpId.value = mediaId
    }

    fun consumeTimelineJump() {
        _pendingTimelineJumpId.value = null
    }

    fun clearSearch() {
        isImeComposing = false
        val prevPhase = _searchState.value.phase
        if (searchJob?.isActive == true && prevPhase != SearchPhase.IDLE && prevPhase != SearchPhase.CANCELLED) {
            container.searchTelemetry.recordCancelled()
        }
        val seq = ++currentQuerySeq
        searchJob?.cancel()
        searchJob = null
        stageTimerJob?.cancel()
        stageTimerJob = null
        lastRetryAction = null
        inFlightLexiconEnabled = null
        _searchState.value = SearchUiState(querySeq = seq, phase = SearchPhase.IDLE)
    }

    fun cancelActiveSearch() {
        val cur = _searchState.value
        val active = cur.isSearching || cur.phase == SearchPhase.DEBOUNCING ||
            cur.phase == SearchPhase.SEARCHING_LIGHT ||
            cur.phase == SearchPhase.SEARCHING_HINT ||
            cur.phase == SearchPhase.PRELIMINARY_MATCHED ||
            cur.phase == SearchPhase.SEARCHING_SLOW
        if (!active) return
        container.searchTelemetry.recordCancelled()
        val seq = ++currentQuerySeq
        searchJob?.cancel()
        searchJob = null
        stageTimerJob?.cancel()
        stageTimerJob = null
        inFlightLexiconEnabled = null
        _searchState.update {
            it.copy(
                querySeq = seq,
                phase = SearchPhase.CANCELLED,
                isSearching = false,
                results = emptyList(),
                inferredChips = emptyList(),
                highlightTerms = emptyList(),
                preliminaryCount = null,
                errorMessage = null,
                searchStage = null
            )
        }
    }

    fun retrySearch() {
        val cur = _searchState.value
        if (cur.filter.hasActiveConstraints) {
            triggerSearch(debounceMs = 0L)
        } else {
            lastRetryAction?.invoke()
        }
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
        container.searchEngine.clearResultCache()
        viewModelScope.launch { container.recentSearchDao.clearAll() }
    }

    fun observePhoto(mediaId: Long) = container.photoDao.observePhoto(mediaId)

    fun toggleFavorite(photo: PhotoEntity) {
        viewModelScope.launch {
            container.photoDao.setFavorite(photo.mediaId, !photo.isFavorite)
            container.searchEngine.bumpIndexGeneration()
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
            container.searchEngine.clearResultCache()
            removeFromDisplayedResults { it.mediaId == mediaId }
            onDone()
        }
    }

    /** 同步後移除畫面上已刪除、已不可見、同 ID 換圖或內容已改寫的照片；只以主鍵核對目前顯示的結果。 */
    private suspend fun pruneDisplayedResults() {
        val shown = _searchState.value
        val photos = (shown.results + shown.retained?.results.orEmpty()).map { it.photo }
        if (photos.isEmpty()) return
        val current = HashSet<PhotoIdentity>()
        photos.map { it.mediaId }.distinct().chunked(500).forEach { chunk ->
            for (stamp in container.photoDao.getVisibleStamps(chunk)) {
                current += PhotoIdentity(stamp.mediaId, stamp.mediaInstanceId, stamp.contentVersion)
            }
        }
        // 只移除本次核對過的照片，查詢期間才發布的新結果不受影響
        val gone = photos.mapTo(HashSet()) { it.identity() }
        gone.removeAll(current)
        if (gone.isEmpty()) return
        removeFromDisplayedResults { it.identity() in gone }
    }

    private fun PhotoEntity.identity() = PhotoIdentity(mediaId, mediaInstanceId, contentVersion)

    private fun removeFromDisplayedResults(shouldRemove: (PhotoEntity) -> Boolean) {
        _searchState.update { state ->
            state.copy(
                results = state.results.filterNot { shouldRemove(it.photo) },
                retained = state.retained
                    ?.let { kept -> kept.copy(results = kept.results.filterNot { shouldRemove(it.photo) }) }
                    ?.takeIf { it.results.isNotEmpty() }
            )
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
            IndexCoordinator.enqueueUserRequested(appContext)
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
                    if (!container.preferences.preferences.first().isIndexingPaused) {
                        IndexCoordinator.restartWithReadyModel(appContext)
                    }
                }
            }
        }
    }

    fun deleteModels() {
        val prewarmToCancel = conceptPrewarmJob
        conceptPrewarmJob = null
        prewarmToCancel?.cancel()
        container.embedder.clearPersistentConceptCache()
        container.searchEngine.clearResultCache()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { prewarmToCancel?.join() }
            container.embedder.unloadAllModels()
            container.modelManager.deleteModels()
            _embedderError.value = null
        }
    }

    fun clearConceptTextCache() {
        conceptPrewarmJob?.cancel()
        conceptPrewarmJob = null
        container.embedder.clearPersistentConceptCache()
        container.searchEngine.clearResultCache()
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
            val res = container.knowledgePackManager.checkAndUpdate()
            if ((res.getOrNull() ?: 0) > 0) {
                prewarmSearchEngine()
            }
        }
    }

    private fun triggerSearch(debounceMs: Long) {
        if (isImeComposing) {
            val prevPhase = _searchState.value.phase
            if (searchJob?.isActive == true && prevPhase != SearchPhase.IDLE && prevPhase != SearchPhase.CANCELLED) {
                container.searchTelemetry.recordCancelled()
            }
            val seq = ++currentQuerySeq
            searchJob?.cancel()
            searchJob = null
            stageTimerJob?.cancel()
            stageTimerJob = null
            lastRetryAction = null
            inFlightLexiconEnabled = null
            _searchState.update {
                it.copy(
                    querySeq = seq,
                    phase = SearchPhase.IDLE,
                    results = emptyList(),
                    inferredChips = emptyList(),
                    highlightTerms = emptyList(),
                    preliminaryCount = null,
                    isAiInferencePath = false,
                    elapsedMs = 0L,
                    errorMessage = null,
                    isSearching = false,
                    searchStage = null
                )
            }
            return
        }
        val prevPhase = _searchState.value.phase
        if (searchJob?.isActive == true &&
            (prevPhase == SearchPhase.SEARCHING_LIGHT ||
                prevPhase == SearchPhase.SEARCHING_HINT ||
                prevPhase == SearchPhase.PRELIMINARY_MATCHED ||
                prevPhase == SearchPhase.SEARCHING_SLOW)
        ) {
            container.searchTelemetry.recordCancelled()
        }
        val scheduledAtNs = nanoTimeProvider()
        val prefsReadyAtSchedule = _prefsReady.value
        val seq = ++currentQuerySeq
        searchJob?.cancel()
        searchJob = null
        stageTimerJob?.cancel()
        stageTimerJob = null
        lastRetryAction = null

        val filter = _searchState.value.filter
        if (!filter.hasActiveConstraints) {
            lastRetryAction = null
            inFlightLexiconEnabled = null
            _searchState.update {
                it.copy(
                    querySeq = seq,
                    phase = SearchPhase.IDLE,
                    activeHeaderTitle = null,
                    results = emptyList(),
                    inferredChips = emptyList(),
                    highlightTerms = emptyList(),
                    preliminaryCount = null,
                    isAiInferencePath = false,
                    elapsedMs = 0L,
                    errorMessage = null,
                    isSearching = false,
                    searchStage = null,
                    retained = null
                )
            }
            return
        }

        inFlightLexiconEnabled = container.visualConceptLexiconEnabled
        val aiPath = container.searchEngine.willAttemptSemanticInference(filter)
        _searchState.update {
            it.copy(
                querySeq = seq,
                phase = if (debounceMs > 0L) SearchPhase.DEBOUNCING else SearchPhase.SEARCHING_LIGHT,
                results = emptyList(),
                inferredChips = emptyList(),
                highlightTerms = emptyList(),
                preliminaryCount = null,
                isAiInferencePath = aiPath,
                elapsedMs = 0L,
                errorMessage = null,
                isSearching = (debounceMs == 0L),
                searchStage = null,
                retained = null
            )
        }

        searchJob = viewModelScope.launch {
            var effectiveDebounceMs = debounceMs
            if (debounceMs > 0L) {
                val waitStartNs = nanoTimeProvider()
                if (!prefsReadyAtSchedule && explicitDebounceOverrideMs == null) {
                    val persistedMs = if (_prefsReady.value) {
                        _indexingPrefs.value.searchDebounceMs
                    } else {
                        runCatching { container.preferences.preferences.first() }
                            .getOrNull()
                            ?.also { if (!_prefsReady.value) _indexingPrefs.value = it }
                            ?.searchDebounceMs
                    }
                    if (persistedMs != null) {
                        effectiveDebounceMs = explicitDebounceOverrideMs ?: persistedMs
                    }
                }
                val elapsedFetchMs = ((nanoTimeProvider() - waitStartNs) / 1_000_000L).coerceAtLeast(0L)
                val remainingMs = (effectiveDebounceMs - elapsedFetchMs).coerceAtLeast(0L)
                if (remainingMs > 0L) {
                    delay(remainingMs)
                }
                if (currentQuerySeq != seq) {
                    container.searchTelemetry.recordStaleBlocked()
                    return@launch
                }
                inFlightLexiconEnabled = container.visualConceptLexiconEnabled
                _searchState.update { state ->
                    if (state.querySeq != seq) return@update state
                    state.copy(
                        phase = SearchPhase.SEARCHING_LIGHT,
                        isSearching = true,
                        elapsedMs = 0L
                    )
                }
            }

            val configuredDebounce = if (debounceMs > 0L) effectiveDebounceMs else currentDebounceMs()
            val formalStartMs = elapsedMsProvider()
            val formalStartNs = nanoTimeProvider()
            synchronized(formalStartNsLock) {
                formalStartNsBySeq[seq] = formalStartNs
            }
            val debounceWaitMs = if (debounceMs > 0L) {
                ((formalStartNs - scheduledAtNs) / 1_000_000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val spanCollector = SearchSpanCollector()
            val indexingActiveAtStart = container.foregroundSearchCoordinator.isIndexingActive.value
            var firstFeedbackNs: Long? = null
            var reached400Ms = false
            container.foregroundSearchCoordinator.beginForegroundSearch(seq)
            try {
                val localTimer = launch {
                    delay(150L)
                    if (currentQuerySeq != seq) return@launch
                    val elapsed150 = (elapsedMsProvider() - formalStartMs).coerceAtLeast(150L)
                    _searchState.update { state ->
                        if (state.querySeq != seq || state.phase != SearchPhase.SEARCHING_LIGHT) return@update state
                        if (firstFeedbackNs == null) firstFeedbackNs = nanoTimeProvider()
                        state.copy(phase = SearchPhase.SEARCHING_HINT, elapsedMs = elapsed150)
                    }

                    delay(250L)
                    if (currentQuerySeq != seq) return@launch
                    reached400Ms = true
                    val elapsed400 = (elapsedMsProvider() - formalStartMs).coerceAtLeast(400L)
                    _searchState.update { state ->
                        if (state.querySeq != seq || state.phase != SearchPhase.SEARCHING_HINT) return@update state
                        if (firstFeedbackNs == null) firstFeedbackNs = nanoTimeProvider()
                        val nextPhase = if ((state.preliminaryCount ?: 0) > 0) {
                            SearchPhase.PRELIMINARY_MATCHED
                        } else {
                            SearchPhase.SEARCHING_HINT
                        }
                        state.copy(phase = nextPhase, elapsedMs = elapsed400)
                    }

                    delay(2600L)
                    if (currentQuerySeq != seq) return@launch
                    val elapsed3000 = (elapsedMsProvider() - formalStartMs).coerceAtLeast(3000L)
                    _searchState.update { state ->
                        if (state.querySeq != seq ||
                            (state.phase != SearchPhase.SEARCHING_HINT && state.phase != SearchPhase.PRELIMINARY_MATCHED)
                        ) {
                            return@update state
                        }
                        if (firstFeedbackNs == null) firstFeedbackNs = nanoTimeProvider()
                        state.copy(phase = SearchPhase.SEARCHING_SLOW, elapsedMs = elapsed3000)
                    }
                }
                stageTimerJob = localTimer

                try {
                    recordSearchDataSnapshot(seq)
                    val response = withContext(SearchTelemetryContext(spanCollector)) {
                        container.searchEngine.search(
                            filter = filter,
                            onPreliminaryCount = { count ->
                                if (currentQuerySeq != seq || count <= 0) return@search
                                val nowElapsed = (elapsedMsProvider() - formalStartMs).coerceAtLeast(0L)
                                _searchState.update { state ->
                                    if (state.querySeq != seq) return@update state
                                    val nextPhase = if ((reached400Ms || nowElapsed >= 400L) &&
                                        state.phase == SearchPhase.SEARCHING_HINT
                                    ) {
                                        if (firstFeedbackNs == null) firstFeedbackNs = nanoTimeProvider()
                                        SearchPhase.PRELIMINARY_MATCHED
                                    } else {
                                        state.phase
                                    }
                                    state.copy(
                                        preliminaryCount = count,
                                        phase = nextPhase,
                                        elapsedMs = maxOf(state.elapsedMs, nowElapsed)
                                    )
                                }
                            },
                            onSearchPathResolved = { isAiPath ->
                                if (currentQuerySeq != seq) return@search
                                _searchState.update { state ->
                                    if (state.querySeq != seq) return@update state
                                    state.copy(isAiInferencePath = isAiPath)
                                }
                            },
                            onStage = { stage ->
                                if (currentQuerySeq != seq) return@search
                                _searchState.update { state ->
                                    if (state.querySeq != seq) return@update state
                                    state.copy(searchStage = stage)
                                }
                            }
                        )
                    }
                    localTimer.cancel()
                    if (stageTimerJob === localTimer) stageTimerJob = null
                    if (currentQuerySeq != seq) {
                        container.searchTelemetry.recordStaleBlocked()
                        return@launch
                    }
                    val totalElapsed = (elapsedMsProvider() - formalStartMs).coerceAtLeast(0L)
                    val publishStartNs = nanoTimeProvider()
                    _searchState.update { state ->
                        if (state.querySeq != seq) return@update state
                        state.copy(
                            results = response.items,
                            inferredChips = response.parsedQuery.chips,
                            highlightTerms = response.highlightTerms,
                            phase = SearchPhase.COMPLETED,
                            isSearching = false,
                            elapsedMs = totalElapsed,
                            errorMessage = null,
                            searchStage = null
                        )
                    }
                    val publishEndNs = nanoTimeProvider()
                    if (shouldShowPrecisePlaceHint(_searchState.value, permanentlyDismissed = false)) {
                        refreshPlaceHint()
                    }
                    val feedbackNs = firstFeedbackNs ?: publishEndNs
                    container.searchTelemetry.recordCompleted(
                        SearchTimingRecord(
                            querySeq = seq,
                            debounceWaitMs = debounceWaitMs,
                            firstFeedbackMs = ((feedbackNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            dbAndNonSemanticMs = spanCollector.dbAndNonSemanticMs(),
                            modelLockWaitMs = spanCollector.modelLockWaitMs(),
                            modelLoadMs = spanCollector.modelLoadMs(),
                            tokenizeMs = spanCollector.tokenizeMs(),
                            textCacheLookupMs = spanCollector.textCacheLookupMs(),
                            textInferenceMs = spanCollector.textInferenceMs(),
                            vectorScanAndRankMs = spanCollector.vectorScanAndRankMs(),
                            finalVerificationMs = spanCollector.finalVerificationMs(),
                            statePublishMs = ((publishEndNs - publishStartNs) / 1_000_000L).coerceAtLeast(0L),
                            totalFormalMs = ((publishEndNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            scope = filter.scope,
                            finalPhase = SearchPhase.COMPLETED,
                            cacheHitLevel = spanCollector.resolveCacheHitLevel(),
                            resultCount = response.items.size,
                            textInferenceCount = spanCollector.textInferenceCount,
                            modelReloadCount = spanCollector.modelReloadCount,
                            isColdModel = spanCollector.isColdModel,
                            isIndexingActive = indexingActiveAtStart || container.foregroundSearchCoordinator.isIndexingActive.value,
                            debounceMsConfig = configuredDebounce
                        )
                    )
                } catch (ce: CancellationException) {
                    localTimer.cancel()
                    if (stageTimerJob === localTimer) stageTimerJob = null
                    throw ce
                } catch (_: Throwable) {
                    localTimer.cancel()
                    if (stageTimerJob === localTimer) stageTimerJob = null
                    if (currentQuerySeq != seq) {
                        container.searchTelemetry.recordStaleBlocked()
                        return@launch
                    }
                    val totalElapsed = (elapsedMsProvider() - formalStartMs).coerceAtLeast(0L)
                    val publishStartNs = nanoTimeProvider()
                    _searchState.update { state ->
                        if (state.querySeq != seq) return@update state
                        state.copy(
                            results = emptyList(),
                            inferredChips = emptyList(),
                            highlightTerms = emptyList(),
                            preliminaryCount = null,
                            phase = SearchPhase.FAILED,
                            isSearching = false,
                            elapsedMs = totalElapsed,
                            errorMessage = "搜尋時發生錯誤，請稍後重試",
                            searchStage = null
                        )
                    }
                    val publishEndNs = nanoTimeProvider()
                    val feedbackNs = firstFeedbackNs ?: publishEndNs
                    container.searchTelemetry.recordCompleted(
                        SearchTimingRecord(
                            querySeq = seq,
                            debounceWaitMs = debounceWaitMs,
                            firstFeedbackMs = ((feedbackNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            dbAndNonSemanticMs = spanCollector.dbAndNonSemanticMs(),
                            modelLockWaitMs = spanCollector.modelLockWaitMs(),
                            modelLoadMs = spanCollector.modelLoadMs(),
                            tokenizeMs = spanCollector.tokenizeMs(),
                            textCacheLookupMs = spanCollector.textCacheLookupMs(),
                            textInferenceMs = spanCollector.textInferenceMs(),
                            vectorScanAndRankMs = spanCollector.vectorScanAndRankMs(),
                            finalVerificationMs = spanCollector.finalVerificationMs(),
                            statePublishMs = ((publishEndNs - publishStartNs) / 1_000_000L).coerceAtLeast(0L),
                            totalFormalMs = ((publishEndNs - formalStartNs) / 1_000_000L).coerceAtLeast(0L),
                            scope = filter.scope,
                            finalPhase = SearchPhase.FAILED,
                            cacheHitLevel = spanCollector.resolveCacheHitLevel(),
                            resultCount = 0,
                            textInferenceCount = spanCollector.textInferenceCount,
                            modelReloadCount = spanCollector.modelReloadCount,
                            isColdModel = spanCollector.isColdModel,
                            isIndexingActive = indexingActiveAtStart || container.foregroundSearchCoordinator.isIndexingActive.value,
                            debounceMsConfig = configuredDebounce
                        )
                    )
                }
            } finally {
                container.foregroundSearchCoordinator.endForegroundSearch(seq)
            }
        }
    }

    companion object {
        private const val MIN_PREWARM_FREE_BYTES = 64L * 1024L * 1024L
    }
}
