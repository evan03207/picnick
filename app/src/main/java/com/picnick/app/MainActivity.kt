package com.picnick.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.screens.AlbumsScreen
import com.picnick.app.ui.screens.IndexSettingsSheet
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
private fun PicnickRoot(vm: PicnickViewModel = viewModel()) {
    val context = LocalContext.current
    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            add(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }.toTypedArray()
    }

    fun hasMediaAccess(): Boolean {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
            }
            else -> {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
        }
    }

    var granted by remember { mutableStateOf(hasMediaAccess()) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        granted = hasMediaAccess()
    }

    LaunchedEffect(granted) {
        if (granted) vm.onPermissionGranted()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, granted) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && granted) {
                vm.onAppResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!granted) {
        Column(
            modifier = Modifier.fillMaxSize().padding(28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("歡迎使用 Picnick", style = MaterialTheme.typography.headlineMedium)
            Text(
                text = "請授權存取裝置照片，我們會在你的手機端完全離線建立語意與文字索引，絕不上傳雲端。",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 16.dp)
            )
            Button(onClick = { launcher.launch(requiredPermissions) }) {
                Text("授權並開始索引")
            }
        }
        return
    }

    var selectedTab by remember { mutableStateOf(MainTab.SEARCH) }
    var selectedPhotoId by remember { mutableStateOf<Long?>(null) }
    var selectedPhotoIds by remember { mutableStateOf<List<Long>>(emptyList()) }
    var showSettings by remember { mutableStateOf(false) }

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
    val indexStats by vm.indexStats.collectAsStateWithLifecycle()
    val categories by vm.categories.collectAsStateWithLifecycle()
    val buckets by vm.buckets.collectAsStateWithLifecycle()
    val cities by vm.cities.collectAsStateWithLifecycle()
    val sourceCounts by vm.sourceCounts.collectAsStateWithLifecycle()
    val cityCounts by vm.cityCounts.collectAsStateWithLifecycle()
    val smartAlbums by vm.smartAlbums.collectAsStateWithLifecycle()
    val recentSearches by vm.recentSearches.collectAsStateWithLifecycle()
    val prefs by vm.indexingPrefs.collectAsStateWithLifecycle()
    val modelState by vm.modelDownloadState.collectAsStateWithLifecycle()
    val knowledgeSnapshot by vm.knowledgeSnapshot.collectAsStateWithLifecycle()
    val knowledgeSyncState by vm.knowledgeSyncState.collectAsStateWithLifecycle()
    val eventCapsules by vm.eventCapsules.collectAsStateWithLifecycle()
    val pendingTimelineJumpId by vm.pendingTimelineJumpId.collectAsStateWithLifecycle()
    val placeResolveState by vm.placeResolveState.collectAsStateWithLifecycle()
    val failedIndexCount by vm.failedIndexCount.collectAsStateWithLifecycle()
    val embedderError by vm.embedderError.collectAsStateWithLifecycle()
    val venues = remember(knowledgeSnapshot) { knowledgeSnapshot.venues.map { it.name } }

    LaunchedEffect(showSettings, indexStats) {
        if (showSettings) {
            vm.refreshSettingsDiagnostics()
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    fun showToast(msg: String) {
        snackbarScope.launch { snackbarHostState.showSnackbar(msg) }
    }

    // 多層系統返回鍵邏輯，避免直接退出 App
    BackHandler(
        enabled = selectedPhotoId != null ||
            showSettings ||
            (selectedTab == MainTab.SEARCH && searchState.filter.hasActiveConstraints) ||
            selectedTab != MainTab.SEARCH
    ) {
        when {
            selectedPhotoId != null -> closePhotoViewer()
            showSettings -> showSettings = false
            selectedTab == MainTab.SEARCH && searchState.filter.hasActiveConstraints -> vm.clearSearch()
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
                        IconButton(onClick = { showSettings = true }) {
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
                        onPhotoClick = ::openPhotoViewer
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
            onCancelReResolvePlaces = vm::cancelReResolvePlaces
        )
    }
}
