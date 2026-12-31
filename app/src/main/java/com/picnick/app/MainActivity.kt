package com.picnick.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.displayedHighlightTerms
import com.picnick.app.ui.hasContentToClear
import com.picnick.app.ui.screens.AlbumsScreen
import com.picnick.app.ui.screens.DuplicatePhotosScreen
import com.picnick.app.ui.screens.IndexSettingsSheet
import com.picnick.app.ui.screens.OnboardingPolicy
import com.picnick.app.ui.screens.OnboardingScreen
import com.picnick.app.ui.screens.OnboardingStep
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.ui.screens.PhotoDetailScreen
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.screens.SimilarPhotosScreen
import com.picnick.app.ui.screens.TimelineScreen
import com.picnick.app.ui.screens.prepareTimelineGrouping
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.launch

private enum class MainTab(val label: String, val icon: ImageVector) {
    SEARCH("搜尋", Icons.Default.Search),
    ALBUMS("相簿", Icons.Default.PhotoAlbum),
    TIMELINE("時間軸", Icons.Default.PhotoLibrary)
}

/**
 * 由時間軸大圖查看類似畫面時的返回目標。只記照片身分，不記整份清單；
 * [mediaInstanceId] 用來辨識同一個編號是否已換成另一張照片。
 */
private data class TimelineOrigin(val mediaId: Long, val mediaInstanceId: Long) : java.io.Serializable

/**
 * [visible] 為 false 時仍保留內容與狀態（捲動位置、欄數），但不放置：不繪製、不接收觸控，也不會被朗讀。
 */
@Composable
private fun RetainedPage(visible: Boolean, content: @Composable () -> Unit) {
    Layout(content = content, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            if (visible) placeables.forEach { it.place(0, 0) }
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PicnickTheme {
                PicnickRoot()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PicnickRoot(vm: PicnickViewModel = viewModel()) {
    val context = LocalContext.current
    // QA-45：詳情頁讀取原檔細節前後，沿用既有的可見性與內容版本查詢
    val loadPhotoStamp = remember(context) {
        val app = context.applicationContext as? PicnickApp
        val loader: (suspend (Long) -> PhotoVisibilityStamp?)? =
            app?.let { a -> { mediaId -> a.container.photoDao.getPhotoVisibilityStamp(mediaId) } }
        loader
    }
    val photoPermissions = remember { OnboardingPolicy.photoPermissionsForSdk() }
    val notificationPermission = remember { OnboardingPolicy.optionalNotificationPermission() }
    val locationPermission = remember { OnboardingPolicy.optionalLocationPermission() }

    fun currentAccessLevel(): MediaAccessLevel =
        MediaStoreScanner.resolveMediaAccessLevel(context)

    fun isPermissionGranted(perm: String?): Boolean =
        perm != null && ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    fun openAppSystemSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    var accessLevel by remember { mutableStateOf(currentAccessLevel()) }
    var notificationGranted by remember { mutableStateOf(isPermissionGranted(notificationPermission)) }
    var locationGranted by remember { mutableStateOf(isPermissionGranted(locationPermission)) }
    var permissionDeniedOnce by rememberSaveable { mutableStateOf(false) }
    var onboardingStep by rememberSaveable { mutableStateOf(OnboardingStep.PRIVACY) }
    var pendingExampleQuery by rememberSaveable { mutableStateOf<String?>(null) }
    var activeOnboardingSession by rememberSaveable { mutableStateOf(false) }
    var awaitingPhotoPermissionResult by remember { mutableStateOf(false) }
    var skipNextResumeSync by remember { mutableStateOf(false) }

    val prefsReady by vm.prefsReady.collectAsStateWithLifecycle()
    val prefs by vm.indexingPrefs.collectAsStateWithLifecycle()
    val replayingOnboarding by vm.replayingOnboarding.collectAsStateWithLifecycle()
    val indexStats by vm.indexStats.collectAsStateWithLifecycle()
    val modelState by vm.modelDownloadState.collectAsStateWithLifecycle()
    val knowledgeSnapshot by vm.knowledgeSnapshot.collectAsStateWithLifecycle()
    val knowledgeSyncState by vm.knowledgeSyncState.collectAsStateWithLifecycle()
    val placeResolveState by vm.placeResolveState.collectAsStateWithLifecycle()
    val placeHint by vm.placeHint.collectAsStateWithLifecycle()
    val placeReminderSuppressed by vm.placeReminderSuppressed.collectAsStateWithLifecycle()
    val failedIndexCount by vm.failedIndexCount.collectAsStateWithLifecycle()
    val embedderError by vm.embedderError.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    val photoPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val hadAwaiting = awaitingPhotoPermissionResult
        awaitingPhotoPermissionResult = false
        val updated = currentAccessLevel()
        accessLevel = updated
        if (updated == MediaAccessLevel.NONE) {
            permissionDeniedOnce = true
        } else {
            permissionDeniedOnce = false
            if (hadAwaiting && !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                skipNextResumeSync = true
            }
            vm.onAccessLevelObserved(
                level = updated,
                quickStartLimit = Int.MAX_VALUE,
                forceResync = true
            )
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationGranted = granted || isPermissionGranted(notificationPermission)
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        locationGranted = granted || isPermissionGranted(locationPermission)
    }

    LaunchedEffect(prefsReady) {
        if (!prefsReady) return@LaunchedEffect
        val initialAccess = currentAccessLevel()
        accessLevel = initialAccess
        val shouldAutoShow = OnboardingPolicy.shouldAutoShowOnboarding(
            prefs = prefs,
            accessLevel = initialAccess,
            inActiveSession = activeOnboardingSession
        )
        if (shouldAutoShow) {
            if (!activeOnboardingSession) {
                activeOnboardingSession = true
                vm.markOnboardingSessionStarted()
            }
        } else {
            vm.markExistingUserUpgradedIfNeeded(initialAccess, inActiveSession = activeOnboardingSession)
        }
        if (initialAccess != MediaAccessLevel.NONE) {
            vm.onAccessLevelObserved(initialAccess, quickStartLimit = Int.MAX_VALUE)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                skipNextResumeSync = false
            } else if (event == Lifecycle.Event.ON_RESUME) {
                val prevUiLevel = accessLevel
                val nowLevel = currentAccessLevel()
                accessLevel = nowLevel
                notificationGranted = isPermissionGranted(notificationPermission)
                locationGranted = isPermissionGranted(locationPermission)
                if (nowLevel != MediaAccessLevel.NONE) {
                    permissionDeniedOnce = false
                }
                if (awaitingPhotoPermissionResult) {
                    return@LifecycleEventObserver
                }
                if (skipNextResumeSync) {
                    skipNextResumeSync = false
                    return@LifecycleEventObserver
                }
                val grantedFromNone = prevUiLevel == MediaAccessLevel.NONE && nowLevel != MediaAccessLevel.NONE
                vm.onAccessLevelObserved(
                    level = nowLevel,
                    quickStartLimit = if (grantedFromNone) Int.MAX_VALUE else 30,
                    forceResync = (nowLevel == MediaAccessLevel.PARTIAL)
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var showSettings by remember { mutableStateOf(false) }

    LaunchedEffect(showSettings, indexStats) {
        if (showSettings) {
            vm.refreshSettingsDiagnostics()
        }
    }
    LaunchedEffect(showSettings) {
        if (showSettings) {
            vm.refreshPlaceHint()
        }
    }

    val settingsSheet: @Composable () -> Unit = {
        if (showSettings) {
            IndexSettingsSheet(
                stats = indexStats,
                prefs = prefs,
                modelState = modelState,
                modelSizeMb = vm.modelApproxSizeMb,
                knowledgeSnapshot = knowledgeSnapshot,
                knowledgeSyncState = knowledgeSyncState,
                placeResolveState = placeResolveState,
                failedIndexCount = failedIndexCount,
                embedderError = embedderError,
                onDismiss = { showSettings = false },
                onTogglePause = vm::togglePauseIndexing,
                onQuickIndexNow = vm::triggerQuickIndexNow,
                onRetryFailedIndex = vm::retryFailedIndex,
                onToggleChargingIdleOnly = vm::setBackgroundChargingIdleOnly,
                onDownloadModels = vm::downloadModels,
                onDeleteModels = vm::deleteModels,
                onToggleAutoUpdateKnowledge = vm::setAutoUpdateKnowledgePacks,
                onCheckKnowledgeUpdateNow = vm::checkKnowledgePackUpdateNow,
                onReResolvePlaces = vm::reResolveAllPlaces,
                onCancelReResolvePlaces = vm::cancelReResolvePlaces,
                onToggleVisualConceptLexicon = vm::setEnableVisualConceptLexicon,
                onReplayOnboarding = {
                    showSettings = false
                    onboardingStep = OnboardingStep.PRIVACY
                    vm.startOnboardingReplay()
                },
                hasMediaAccess = accessLevel != MediaAccessLevel.NONE,
                onRequestMediaPermission = {
                    awaitingPhotoPermissionResult = true
                    photoPermissionLauncher.launch(photoPermissions)
                },
                onOpenAppSettings = ::openAppSystemSettings,
                onSelectSearchDebounceMs = vm::setSearchDebounceMs,
                onClearConceptTextCache = vm::clearConceptTextCache,
                onToggleSearchResultCache = vm::setEnableSearchResultCache,
                onClearSearchResultCache = vm::clearSearchResultCache,
                placeReminderSuppressed = placeReminderSuppressed,
                onReenablePlaceReminder = vm::reenablePlaceReminder
            )
        }
    }

    if (!prefsReady) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {}
        return
    }

    val showOnboarding = replayingOnboarding ||
        OnboardingPolicy.shouldAutoShowOnboarding(
            prefs = prefs,
            accessLevel = accessLevel,
            inActiveSession = activeOnboardingSession
        )

    if (showOnboarding) {
        OnboardingScreen(
            step = onboardingStep,
            accessLevel = accessLevel,
            permissionDeniedOnce = permissionDeniedOnce,
            notificationGranted = notificationGranted,
            showNotificationOption = notificationPermission != null,
            locationGranted = locationGranted,
            modelState = modelState,
            modelSizeMb = vm.modelApproxSizeMb,
            indexStats = indexStats,
            isReplay = replayingOnboarding,
            onStepChange = { onboardingStep = it },
            onRequestPhotoPermission = {
                awaitingPhotoPermissionResult = true
                photoPermissionLauncher.launch(photoPermissions)
            },
            onRequestNotificationPermission = {
                notificationPermission?.let { notificationPermissionLauncher.launch(it) }
            },
            onRequestLocationPermission = {
                locationPermissionLauncher.launch(locationPermission)
            },
            onOpenAppSettings = ::openAppSystemSettings,
            onDownloadModels = vm::downloadModels,
            onTryExampleQuery = { query ->
                pendingExampleQuery = query
                activeOnboardingSession = false
                if (replayingOnboarding) vm.finishOnboardingReplay() else vm.completeOnboarding()
            },
            onSkip = {
                activeOnboardingSession = false
                if (replayingOnboarding) vm.finishOnboardingReplay() else vm.completeOnboarding()
            },
            onComplete = {
                activeOnboardingSession = false
                if (replayingOnboarding) vm.finishOnboardingReplay() else vm.completeOnboarding()
            }
        )
        return
    }

    if (accessLevel == MediaAccessLevel.NONE) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Picnick") },
                    actions = {
                        IconButton(
                            onClick = { showSettings = true },
                            modifier = Modifier.focusProperties { canFocus = false }
                        ) {
                            Icon(Icons.Default.Tune, contentDescription = "離線索引與設定")
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("尚未授權相片存取", style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = "Picnick 不會主動掃描裝置或上傳照片。授權後才會完全離線建立索引與搜尋。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = {
                    awaitingPhotoPermissionResult = true
                    photoPermissionLauncher.launch(photoPermissions)
                }) {
                    Text("授權相片存取")
                }
                OutlinedButton(onClick = ::openAppSystemSettings) {
                    Text("前往系統設定")
                }
                OutlinedButton(onClick = { showSettings = true }) {
                    Text("開啟離線設定")
                }
            }
        }
        settingsSheet()
        return
    }

    var selectedTab by remember { mutableStateOf(MainTab.SEARCH) }
    var selectedPhotoId by remember { mutableStateOf<Long?>(null) }
    var selectedPhotoIds by remember { mutableStateOf<List<Long>>(emptyList()) }
    var albumsSubSourceType by remember { mutableStateOf<PhotoSourceType?>(null) }
    var returnToSourceSubAlbumType by remember { mutableStateOf<PhotoSourceType?>(null) }
    var activeSearchScanOverlay by remember { mutableStateOf<String?>(null) }
    // QA27：只有一格，在類似結果中再找類似也不疊加，返回時一律回到最初那張
    var timelineOrigin by rememberSaveable { mutableStateOf<TimelineOrigin?>(null) }

    LaunchedEffect(pendingExampleQuery) {
        val example = pendingExampleQuery ?: return@LaunchedEffect
        timelineOrigin = null
        selectedTab = MainTab.SEARCH
        vm.submitSearch(example)
        pendingExampleQuery = null
    }

    fun openPhotoViewer(mediaId: Long, orderedIds: List<Long>) {
        selectedPhotoIds = if (orderedIds.isNotEmpty()) orderedIds else listOf(mediaId)
        selectedPhotoId = mediaId
    }

    fun closePhotoViewer() {
        selectedPhotoId = null
        selectedPhotoIds = emptyList()
    }

    val searchState by vm.searchState.collectAsStateWithLifecycle()
    val timelinePhotos by vm.timelinePhotos.collectAsStateWithLifecycle()
    val onTimeline = selectedTab == MainTab.TIMELINE
    // 查看類似畫面期間時間軸只是隱藏，返回時欄數與捲動位置才會與離開時相同
    val keepTimeline = onTimeline || timelineOrigin != null
    LaunchedEffect(timelinePhotos, keepTimeline) { if (!keepTimeline) prepareTimelineGrouping(timelinePhotos) }
    // 類似結果被清除，或改了文字、篩選而成為另一次搜尋時，返回目標即失效；重試與權限重新同步會保留標題，不受影響
    val showsDirectResults = searchState.activeHeaderTitle != null &&
        !searchState.filter.hasActiveConstraints && searchState.draftQuery.isEmpty()
    LaunchedEffect(showsDirectResults) { if (!showsDirectResults) timelineOrigin = null }
    val categories by vm.categories.collectAsStateWithLifecycle()
    val buckets by vm.buckets.collectAsStateWithLifecycle()
    val cities by vm.cities.collectAsStateWithLifecycle()
    val sourceCounts by vm.sourceCounts.collectAsStateWithLifecycle()
    val screenshotSourceAppSummary by vm.screenshotSourceAppSummary.collectAsStateWithLifecycle()
    val downloadedSourceAppSummary by vm.downloadedSourceAppSummary.collectAsStateWithLifecycle()
    val cityCounts by vm.cityCounts.collectAsStateWithLifecycle()
    val smartAlbums by vm.smartAlbums.collectAsStateWithLifecycle()
    val recentSearches by vm.recentSearches.collectAsStateWithLifecycle()
    val eventCapsules by vm.eventCapsules.collectAsStateWithLifecycle()
    val pendingTimelineJumpId by vm.pendingTimelineJumpId.collectAsStateWithLifecycle()
    val venues = remember(knowledgeSnapshot) { knowledgeSnapshot.venues.map { it.name } }

    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    fun showToast(msg: String) {
        snackbarScope.launch { snackbarHostState.showSnackbar(msg) }
    }

    /** 由類似結果回到時間軸並重新開啟 [origin]；照片已刪除、撤權或換成另一張時只回時間軸 */
    fun returnToTimeline(origin: TimelineOrigin) {
        timelineOrigin = null
        vm.clearSearch()
        selectedTab = MainTab.TIMELINE
        if (timelinePhotos.none { it.mediaId == origin.mediaId && it.mediaInstanceId == origin.mediaInstanceId }) {
            showToast("原本的照片已無法查看")
            return
        }
        openPhotoViewer(origin.mediaId, timelinePhotos.map { it.mediaId })
        // 清單可能晚於資料庫一步更新：再核對一次，否則從未讀到照片的詳情頁不會自行關閉
        val loadStamp = loadPhotoStamp ?: return
        snackbarScope.launch {
            val stamp = loadStamp(origin.mediaId)
            val isSamePhoto = stamp != null && stamp.isVisible && stamp.mediaInstanceId == origin.mediaInstanceId
            if (!isSamePhoto && selectedPhotoId == origin.mediaId) closePhotoViewer()
        }
    }

    // 多層系統返回鍵邏輯，避免直接退出 App
    BackHandler(
        enabled = selectedPhotoId != null ||
            activeSearchScanOverlay != null ||
            showSettings ||
            (selectedTab == MainTab.SEARCH && (returnToSourceSubAlbumType != null || searchState.hasContentToClear())) ||
            timelineOrigin != null ||
            selectedTab != MainTab.SEARCH
    ) {
        val origin = timelineOrigin
        when {
            selectedPhotoId != null -> closePhotoViewer()
            activeSearchScanOverlay != null -> activeSearchScanOverlay = null
            showSettings -> showSettings = false
            origin != null -> returnToTimeline(origin)
            selectedTab == MainTab.SEARCH && returnToSourceSubAlbumType != null -> {
                val targetSource = returnToSourceSubAlbumType
                returnToSourceSubAlbumType = null
                vm.clearSearch()
                albumsSubSourceType = targetSource
                selectedTab = MainTab.ALBUMS
            }
            selectedTab == MainTab.SEARCH && searchState.hasContentToClear() -> vm.clearSearch()
            selectedTab != MainTab.SEARCH -> selectedTab = MainTab.SEARCH
        }
    }

    val progress = if (indexStats.totalCount > 0) {
        indexStats.indexedCount.toFloat() / indexStats.totalCount.toFloat()
    } else 1f

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = { Text("Picnick") },
                    actions = {
                        IconButton(
                            onClick = { showSettings = true },
                            modifier = Modifier.focusProperties { canFocus = false }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (indexStats.totalCount > 0 && indexStats.indexedCount < indexStats.totalCount) {
                                    CircularProgressIndicator(
                                        progress = { progress },
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(30.dp)
                                    )
                                }
                                Icon(Icons.Default.Tune, contentDescription = "索引狀態與設定", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                )
            },
            bottomBar = {
                NavigationBar {
                    MainTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = selectedTab == tab,
                            onClick = {
                                timelineOrigin = null
                                if (tab == MainTab.SEARCH &&selectedTab == MainTab.SEARCH) {
                                    vm.clearSearch()
                                } else {
                                    selectedTab = tab
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                if (keepTimeline) {
                    RetainedPage(visible = onTimeline) {
                        TimelineScreen(
                            photos = timelinePhotos,
                            jumpToMediaId = pendingTimelineJumpId,
                            onJumpConsumed = vm::consumeTimelineJump,
                            onPhotoClick = ::openPhotoViewer
                        )
                    }
                }
                when (selectedTab) {
                    MainTab.SEARCH -> SearchScreen(
                        state = searchState,
                        recentSearches = recentSearches,
                        smartAlbums = smartAlbums,
                        cities = cities,
                        cityCounts = cityCounts,
                        sourceCounts = sourceCounts,
                        venues = venues,
                        buckets = buckets,
                        modelState = modelState,
                        indexStats = indexStats,
                        onQueryChange = vm::updateQuery,
                        onSubmitSearch = vm::submitSearch,
                        onClearSearch = vm::clearSearch,
                        onDismissInference = vm::dismissInferenceChip,
                        onSelectScope = vm::setScope,
                        onToggleScreenshots = vm::toggleScreenshotsFilter,
                        onSelectSourceType = vm::setSourceTypeFilter,
                        onToggleWithText = vm::toggleWithTextFilter,
                        onSelectTimeRange = vm::setTimeRange,
                        onSelectCustomDateRange = vm::setCustomDateRange,
                        onSelectCity = vm::setCityFilter,
                        onSelectBucket = vm::setBucketFilter,
                        onAppendPrefix = vm::appendPrefixToken,
                        onOpenSmartAlbum = vm::openSmartAlbumInSearch,
                        onSaveCurrentAsSmartAlbum = { title ->
                            val f = searchState.filter
                            vm.saveSmartAlbum(
                                title = title,
                                queryText = f.query,
                                onlyScreenshots = f.onlyScreenshots,
                                onlyWithText = f.onlyWithText,
                                cityFilter = f.cityName,
                                scopeName = f.scope.name,
                                bucketFilter = f.bucketName,
                                sourceFilter = f.sourceType?.key
                            )
                            showToast("已建立智慧相簿「${title.trim()}」")
                        },
                        onClearRecent = vm::clearRecentSearches,
                        onOpenSettings = { showSettings = true },
                        onPhotoClick = ::openPhotoViewer,
                        onCancelSearch = vm::cancelActiveSearch,
                        onRetrySearch = vm::retrySearch,
                        onQueryStateChange = vm::updateQuery,
                        onFirstThumbVisible = vm::reportFirstThumbVisible,
                        onFirstScreenComplete = vm::reportFirstScreenComplete,
                        placeHint = placeHint,
                        onResolvePlaceBatch = { batch ->
                            vm.resolvePlaceBatch(batch)
                            showToast("開始解析 ${batch.size} 張照片的地點，可到設定查看進度或停止")
                        },
                        onSnoozePlaceHint = vm::snoozePlaceHint,
                        onConfirmOldPlacesHandled = vm::confirmOldPlacesHandled,
                        onPlaceHintDismissed = vm::refreshPlaceHint,
                        onOpenDuplicatePhotos = { activeSearchScanOverlay = "duplicates" },
                        onOpenSimilarPhotos = { activeSearchScanOverlay = "similar" }
                    )

                    MainTab.ALBUMS -> AlbumsScreen(
                        eventCapsules = eventCapsules,
                        sourceCounts = sourceCounts,
                        sourceAppSummaries = mapOf(
                            PhotoSourceType.SCREENSHOT to screenshotSourceAppSummary,
                            PhotoSourceType.DOWNLOADED to downloadedSourceAppSummary
                        ),
                        selectedSourceSubAlbumType = albumsSubSourceType,
                        onSelectedSourceSubAlbumTypeChange = { albumsSubSourceType = it },
                        categories = categories,
                        smartAlbums = smartAlbums,
                        buckets = buckets,
                        cities = cities,
                        venues = venues,
                        onEventCapsuleClick = { capsule ->
                            returnToSourceSubAlbumType = null
                            vm.openEventCapsule(capsule)
                            selectedTab = MainTab.SEARCH
                        },
                        onRenameEventCapsule = { capsule, newTitle ->
                            vm.renameEventCapsule(capsule, newTitle)
                            showToast(if (newTitle.isBlank()) "已恢復自動活動名稱" else "已命名活動「${newTitle.trim()}」")
                        },
                        onSourceTypeClick = { src ->
                            returnToSourceSubAlbumType = null
                            vm.openSourceTypeInSearch(src)
                            selectedTab = MainTab.SEARCH
                        },
                        onSourceAppClick = { src, selection ->
                            returnToSourceSubAlbumType = src
                            vm.openSourceAppInSearch(src, selection)
                            selectedTab = MainTab.SEARCH
                        },
                        onCategoryClick = { key, title ->
                            returnToSourceSubAlbumType = null
                            vm.openCategoryInSearch(key, title)
                            selectedTab = MainTab.SEARCH
                        },
                        onSmartAlbumClick = { album ->
                            returnToSourceSubAlbumType = null
                            vm.openSmartAlbumInSearch(album)
                            selectedTab = MainTab.SEARCH
                        },
                        onSaveSmartAlbum = { id, title, query, onlyScreenshots, onlyWithText, cityFilter, scopeName, bucketFilter, sourceFilter ->
                            vm.saveSmartAlbum(
                                id = id,
                                title = title,
                                queryText = query,
                                onlyScreenshots = onlyScreenshots,
                                onlyWithText = onlyWithText,
                                cityFilter = cityFilter,
                                scopeName = scopeName,
                                bucketFilter = bucketFilter,
                                sourceFilter = sourceFilter
                            )
                            showToast(if (id == 0L) "已建立智慧相簿「${title.trim()}」" else "已更新智慧相簿「${title.trim()}」")
                        },
                        onDeleteSmartAlbum = vm::deleteSmartAlbum,
                        onBucketClick = { bucket ->
                            returnToSourceSubAlbumType = null
                            vm.openBucketInSearch(bucket)
                            selectedTab = MainTab.SEARCH
                        },
                        onOpenDuplicatePhotos = { activeSearchScanOverlay = "duplicates" },
                        onOpenSimilarPhotos = { activeSearchScanOverlay = "similar" }
                    )

                    // 由上方的 RetainedPage 顯示
                    MainTab.TIMELINE -> Unit
                }
            }
        }

        if (activeSearchScanOverlay != null) {
            Surface(modifier = Modifier.fillMaxSize()) {
                when (activeSearchScanOverlay) {
                    "duplicates" -> DuplicatePhotosScreen(onBack = { activeSearchScanOverlay = null })
                    "similar" -> SimilarPhotosScreen(onBack = { activeSearchScanOverlay = null })
                }
            }
        }

        if (selectedPhotoId != null) {
            PhotoDetailScreen(
                photoIds = selectedPhotoIds,
                initialPhotoId = selectedPhotoId!!,
                loadPhoto = vm::observePhoto,
                loadStamp = loadPhotoStamp,
                highlightTerms = searchState.displayedHighlightTerms(),
                onBack = ::closePhotoViewer,
                onToggleFavorite = vm::toggleFavorite,
                onDeletedConfirmed = { deletedId ->
                    vm.removeDeletedPhotoFromIndex(deletedId) {
                        val remaining = selectedPhotoIds.filterNot { it == deletedId }
                        if (remaining.isEmpty()) {
                            closePhotoViewer()
                        } else {
                            selectedPhotoIds = remaining
                            if (selectedPhotoId == deletedId) {
                                selectedPhotoId = remaining.first()
                            }
                        }
                    }
                },
                onFindSameSession = { target ->
                    timelineOrigin = null
                    vm.openSameSession(target)
                    closePhotoViewer()
                    selectedTab = MainTab.SEARCH
                },
                onFindSimilar = { target ->
                    // 目前檢視的這張，不一定是當初點開的那張；由類似結果再找類似時保留原目標
                    if (selectedTab == MainTab.TIMELINE) {
                        timelineOrigin = TimelineOrigin(target.mediaId, target.mediaInstanceId)
                    }
                    vm.openSimilarPhotos(target)
                    closePhotoViewer()
                    selectedTab = MainTab.SEARCH
                },
                onJumpToTimeline = { mediaId ->
                    timelineOrigin = null
                    vm.requestJumpToTimeline(mediaId)
                    closePhotoViewer()
                    selectedTab = MainTab.TIMELINE
                },
                onShowMessage = ::showToast
            )
        }
    }

    settingsSheet()
}
