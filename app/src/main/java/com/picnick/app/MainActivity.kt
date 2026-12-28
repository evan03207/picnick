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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.screens.AlbumsScreen
import com.picnick.app.ui.screens.IndexSettingsSheet
import com.picnick.app.ui.screens.OnboardingPolicy
import com.picnick.app.ui.screens.OnboardingScreen
import com.picnick.app.ui.screens.OnboardingStep
import com.picnick.app.ui.screens.PhotoDetailScreen
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.screens.TimelineScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.launch

private enum class MainTab(val label: String, val icon: ImageVector) {
    SEARCH("搜尋", Icons.Default.Search),
    ALBUMS("相簿", Icons.Default.PhotoAlbum),
    TIMELINE("時間軸", Icons.Default.PhotoLibrary)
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
                onClearSearchResultCache = vm::clearSearchResultCache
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

    LaunchedEffect(pendingExampleQuery) {
        val example = pendingExampleQuery ?: return@LaunchedEffect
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
    val categories by vm.categories.collectAsStateWithLifecycle()
    val buckets by vm.buckets.collectAsStateWithLifecycle()
    val cities by vm.cities.collectAsStateWithLifecycle()
    val sourceCounts by vm.sourceCounts.collectAsStateWithLifecycle()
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

    // 多層系統返回鍵邏輯，避免直接退出 App
    BackHandler(
        enabled = selectedPhotoId != null ||
            showSettings ||
            (selectedTab == MainTab.SEARCH && (searchState.filter.hasActiveConstraints || searchState.draftQuery.isNotEmpty())) ||
            selectedTab != MainTab.SEARCH
    ) {
        when {
            selectedPhotoId != null -> closePhotoViewer()
            showSettings -> showSettings = false
            selectedTab == MainTab.SEARCH && (searchState.filter.hasActiveConstraints || searchState.draftQuery.isNotEmpty()) -> vm.clearSearch()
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
                                if (tab == MainTab.SEARCH && selectedTab == MainTab.SEARCH) {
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
                        onFirstScreenComplete = vm::reportFirstScreenComplete
                    )

                    MainTab.ALBUMS -> AlbumsScreen(
                        eventCapsules = eventCapsules,
                        sourceCounts = sourceCounts,
                        categories = categories,
                        smartAlbums = smartAlbums,
                        buckets = buckets,
                        cities = cities,
                        venues = venues,
                        onEventCapsuleClick = { capsule ->
                            vm.openEventCapsule(capsule)
                            selectedTab = MainTab.SEARCH
                        },
                        onRenameEventCapsule = { capsule, newTitle ->
                            vm.renameEventCapsule(capsule, newTitle)
                            showToast(if (newTitle.isBlank()) "已恢復自動活動名稱" else "已命名活動「${newTitle.trim()}」")
                        },
                        onSourceTypeClick = { src ->
                            vm.openSourceTypeInSearch(src)
                            selectedTab = MainTab.SEARCH
                        },
                        onCategoryClick = { key, title ->
                            vm.openCategoryInSearch(key, title)
                            selectedTab = MainTab.SEARCH
                        },
                        onSmartAlbumClick = { album ->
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
                            vm.openBucketInSearch(bucket)
                            selectedTab = MainTab.SEARCH
                        }
                    )

                    MainTab.TIMELINE -> TimelineScreen(
                        photos = timelinePhotos,
                        jumpToMediaId = pendingTimelineJumpId,
                        onJumpConsumed = vm::consumeTimelineJump,
                        onPhotoClick = ::openPhotoViewer
                    )
                }
            }
        }

        if (selectedPhotoId != null) {
            PhotoDetailScreen(
                photoIds = selectedPhotoIds,
                initialPhotoId = selectedPhotoId!!,
                loadPhoto = vm::observePhoto,
                highlightTerms = searchState.highlightTerms,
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
                    vm.openSameSession(target)
                    closePhotoViewer()
                    selectedTab = MainTab.SEARCH
                },
                onFindSimilar = { target ->
                    vm.openSimilarPhotos(target)
                    closePhotoViewer()
                    selectedTab = MainTab.SEARCH
                },
                onJumpToTimeline = { mediaId ->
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
