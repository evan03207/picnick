package com.picnick.app.ui.screens

import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.Coil
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Precision
import com.picnick.app.PicnickApp
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.media.DuplicatePhoto
import com.picnick.app.data.media.DuplicatePhotoSource
import com.picnick.app.data.media.DuplicateScanAccess
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import com.picnick.app.data.media.PhotoFileStamp
import com.picnick.app.ui.PhotoScanUiState
import com.picnick.app.ui.PicnickViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private const val PREVIEW_RETRY_LIMIT = 4
private const val PREVIEW_RETRY_DELAY_MS = 1_500L
private const val SCAN_MAX_ZOOM_SCALE = 5f
private const val SCAN_DOUBLE_TAP_SCALE = 2.5f
private const val SCAN_ZOOM_LOCK_THRESHOLD = 1.05f

/** 記憶體上限：即使視窗很大，單張預覽的邊長也不超過此值。 */
private const val MAX_PREVIEW_PX = 2_560

/** 結果中同一組的照片，以及比對這份結果時的存取權。 */
internal class ScanPreviewGroup(
    val photos: List<DuplicatePhoto>,
    val access: DuplicateScanAccess,
    /** 該組結果的限制，例如「原檔未確認」；看大圖時也必須保留。 */
    val note: String
)

/**
 * 當掃描頁位於外層 Scaffold（含頂部與底部導覽列）之內時（例如由相簿分頁進入），
 * 由外層入口提供 true，讓 [ScanPreviewHost] 以全螢幕 Dialog 承載大圖與比較頁，避免露出外層頂底導覽。
 * 已位在全螢幕頂層的入口（例如搜尋篩選清單覆蓋層）維持 false。
 */
internal val LocalScanPreviewFullscreenDialog = compositionLocalOf { false }

/**
 * 供測試覆寫 [ScanPreviewHost] 列表內容層的安全區 insets；預設 null 表示使用系統 [WindowInsets.safeDrawing]。
 */
internal val LocalScanContentWindowInsets = compositionLocalOf<WindowInsets?> { null }

/**
 * 在掃描結果上加入唯讀大圖。[content] 全程保留在底下，關閉後仍是原來的結果與捲動位置。
 *
 * 大圖只在 [state] 仍是結果、且 [findGroup] 找得到點選的那個檔案版本時存在：
 * 結果重新核對期間會先收起，核對後照片仍在才恢復；結果被撤銷或照片被剔除就直接關閉。
 */
@Composable
internal fun ScanPreviewHost(
    state: PhotoScanUiState<*, *>,
    findGroup: (PhotoFileStamp) -> ScanPreviewGroup?,
    source: DuplicatePhotoSource?,
    content: @Composable (onOpenPhoto: (DuplicatePhoto) -> Unit) -> Unit
) {
    var selected by remember { mutableStateOf<PhotoFileStamp?>(null) }
    var showGroupComparison by remember { mutableStateOf(false) }
    val group = selected?.let(findGroup)
    val rechecking = state == PhotoScanUiState.Rechecking
    LaunchedEffect(selected, group == null, rechecking) {
        if (group == null && !rechecking) {
            selected = null
            showGroupComparison = false
        }
    }

    val contentInsets = LocalScanContentWindowInsets.current ?: WindowInsets.safeDrawing
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(contentInsets)
                // 被大圖蓋住的列表不應再被螢幕報讀操作
                .then(if (group != null) Modifier.clearAndSetSemantics {} else Modifier)
        ) {
            content { photo ->
                showGroupComparison = false
                selected = photo.stamp
            }
        }
        val stamp = selected
        if (group != null && stamp != null) {
            val appContext = LocalContext.current.applicationContext
            val resolvedSource = source ?: remember { MediaStoreDuplicatePhotoSource(appContext) }
            val explicitActions = LocalScanPreviewActions.current
            val resolvedActions = when {
                explicitActions != null -> explicitActions
                source == null -> {
                    val vm = viewModel<PicnickViewModel>()
                    remember(vm) {
                        ScanPreviewActions(
                            loadPhoto = vm::observePhoto,
                            onToggleFavorite = vm::toggleFavorite,
                            onDeletedConfirmed = { id -> vm.removeDeletedPhotoFromIndex(id) {} }
                        )
                    }
                }
                else -> remember { ScanPreviewActions() }
            }
            val useFullscreenDialog = LocalScanPreviewFullscreenDialog.current
            val closePreview: () -> Unit = {
                showGroupComparison = false
                selected = null
            }
            val previewContent: @Composable () -> Unit = {
                ScanPhotoPreview(
                    group = group,
                    initial = stamp,
                    source = resolvedSource,
                    actions = resolvedActions,
                    showGroupComparison = showGroupComparison,
                    onShowGroupComparisonChange = { showGroupComparison = it },
                    // 關閉後才到的翻頁通知不可重新打開
                    onPhotoShown = { if (selected != null) selected = it },
                    onClose = closePreview
                )
            }
            if (useFullscreenDialog) {
                Dialog(
                    onDismissRequest = {
                        if (showGroupComparison) {
                            showGroupComparison = false
                        } else {
                            closePreview()
                        }
                    },
                    properties = DialogProperties(
                        dismissOnBackPress = true,
                        dismissOnClickOutside = false,
                        usePlatformDefaultWidth = false,
                        decorFitsSystemWindows = false
                    )
                ) {
                    val dialogView = LocalView.current
                    SideEffect {
                        (dialogView.parent as? DialogWindowProvider)?.window?.let { window ->
                            WindowCompat.setDecorFitsSystemWindows(window, false)
                            window.setLayout(
                                WindowManager.LayoutParams.MATCH_PARENT,
                                WindowManager.LayoutParams.MATCH_PARENT
                            )
                            window.setDimAmount(0f)
                        }
                    }
                    previewContent()
                }
            } else {
                previewContent()
            }
        }
    }
}

@Composable
private fun ScanPhotoPreview(
    group: ScanPreviewGroup,
    initial: PhotoFileStamp,
    source: DuplicatePhotoSource,
    actions: ScanPreviewActions,
    showGroupComparison: Boolean,
    onShowGroupComparisonChange: (Boolean) -> Unit,
    onPhotoShown: (PhotoFileStamp) -> Unit,
    onClose: () -> Unit
) {
    BackHandler(enabled = !showGroupComparison, onBack = onClose)
    val context = LocalContext.current
    val photos = group.photos
    val latestOnPhotoShown by rememberUpdatedState(onPhotoShown)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val swipeThresholdPx = remember(density) { with(density) { 48.dp.toPx() } }
    val dismissThresholdPx = remember(density) { with(density) { 120.dp.toPx() } }
    val openInfoThresholdPx = remember(density) { with(density) { 90.dp.toPx() } }

    var showChrome by remember { mutableStateOf(true) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var pendingDeleteConfirmStamp by remember { mutableStateOf<PhotoFileStamp?>(null) }
    var isFavoriteInFlight by remember { mutableStateOf(false) }
    var isShareInFlight by remember { mutableStateOf(false) }
    var currentPageZoomed by remember { mutableStateOf(false) }
    var isVerticalDragging by remember { mutableStateOf(false) }
    var isDismissing by remember { mutableStateOf(false) }
    var liveVerticalDragY by remember { mutableFloatStateOf(0f) }
    val settleVerticalDragY = remember { Animatable(0f) }
    var containerHeightPx by remember { mutableFloatStateOf(1f) }

    // 不還原先前的頁碼：每次都必須從點選的那張開始
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        val pagerState = rememberPagerState(
            initialPage = photos.indexOfFirst { it.stamp == initial }.coerceAtLeast(0),
            pageCount = { photos.size }
        )
        LaunchedEffect(pagerState.currentPage) {
            currentPageZoomed = false
            isVerticalDragging = false
            liveVerticalDragY = 0f
            if (!isDismissing && settleVerticalDragY.value != 0f) {
                settleVerticalDragY.snapTo(0f)
            }
        }
        LaunchedEffect(pagerState, photos) {
            snapshotFlow { pagerState.settledPage }.collect { page ->
                photos.getOrNull(page)?.let { latestOnPhotoShown(it.stamp) }
            }
        }
        val currentIndex = pagerState.currentPage.coerceIn(photos.indices)
        val current = photos[currentIndex]
        val latestCurrentStamp by rememberUpdatedState(current.stamp)
        val latestGroupAccess by rememberUpdatedState(group.access)
        val latestSource by rememberUpdatedState(source)
        val latestShowGroupComparison by rememberUpdatedState(showGroupComparison)

        LaunchedEffect(current.stamp, showGroupComparison, group, group.access) {
            val confirmStamp = pendingDeleteConfirmStamp
            if (
                confirmStamp != null &&
                (showGroupComparison || confirmStamp != current.stamp || group.photos.none { it.stamp == confirmStamp })
            ) {
                pendingDeleteConfirmStamp = null
            }
        }

        val currentEntityFlow = remember(current.mediaId, actions.loadPhoto) {
            actions.loadPhoto?.invoke(current.mediaId) ?: flowOf(null)
        }
        val currentEntity by currentEntityFlow.collectAsStateWithLifecycle(initialValue = null)
        val verifiedEntity = currentEntity?.takeIf { it.matchesStamp(current.stamp) }
        val latestVerifiedEntity by rememberUpdatedState(verifiedEntity)

        val photoDeleter = actions.onDeletedConfirmed?.let { onDeleted ->
            rememberScanSinglePhotoDeleter(
                verifyIdentity = { targetStamp ->
                    if (latestShowGroupComparison || latestCurrentStamp != targetStamp) {
                        false
                    } else {
                        val expectedUri = MediaStoreDuplicatePhotoSource.photoUri(targetStamp.mediaId)
                        if (!isCanonicalMediaStoreImageUri(expectedUri, targetStamp.mediaId)) {
                            false
                        } else {
                            val unchanged = isUnchanged(latestSource, targetStamp, latestGroupAccess)
                            unchanged && !latestShowGroupComparison && latestCurrentStamp == targetStamp
                        }
                    }
                },
                onDeletedConfirmed = onDeleted,
                deletePlatform = actions.deletePlatform,
                customAuthLauncher = actions.launchDeleteAuthorization
            )
        }

        if (showGroupComparison) {
            ScanGroupComparisonList(
                group = group,
                onOpenPhotoIndex = { targetIndex ->
                    onShowGroupComparisonChange(false)
                    scope.launch { pagerState.scrollToPage(targetIndex.coerceIn(photos.indices)) }
                },
                onSwipeRightToLastPhoto = {
                    onShowGroupComparisonChange(false)
                    scope.launch { pagerState.scrollToPage(photos.lastIndex) }
                },
                onBack = {
                    onShowGroupComparisonChange(false)
                    scope.launch { pagerState.scrollToPage(photos.lastIndex) }
                }
            )
            return@CompositionLocalProvider
        }

        val dragY = if (isVerticalDragging) liveVerticalDragY else settleVerticalDragY.value
        val downFraction = (dragY / (containerHeightPx * 0.5f).coerceAtLeast(1f)).coerceIn(0f, 1f)
        val backgroundAlpha = (1f - downFraction).coerceIn(0f, 1f)
        val pagerDragScale = if (dragY > 0f) (1f - downFraction * 0.16f).coerceIn(0.84f, 1f) else 1f
        val chromeVisible = showChrome && !isVerticalDragging && !isDismissing && downFraction < 0.05f

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = backgroundAlpha))
                .onSizeChanged { containerHeightPx = it.height.toFloat().coerceAtLeast(1f) }
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationY = dragY
                        scaleX = pagerDragScale
                        scaleY = pagerDragScale
                    }
                    // QA28：未放大時支援輕點切換沉浸、左進右退與末張進比較、上滑資訊、下滑跟手關閉；放大時放行給單頁縮放平移不誤觸
                    .pointerInput(photos.size, swipeThresholdPx, currentPageZoomed) {
                        if (currentPageZoomed) return@pointerInput
                        val touchSlop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            var totalDx = 0f
                            var totalDy = 0f
                            var horizontalLocked = false
                            var verticalLocked = false
                            var multiTouch = false
                            var cancelled = false
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val pressed = event.changes.filter { it.pressed }
                                    if (pressed.size > 1) {
                                        multiTouch = true
                                        if (verticalLocked) {
                                            verticalLocked = false
                                            val startY = liveVerticalDragY
                                            liveVerticalDragY = 0f
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                settleVerticalDragY.snapTo(startY)
                                                isVerticalDragging = false
                                                settleVerticalDragY.animateTo(
                                                    targetValue = 0f,
                                                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                                )
                                            }
                                        }
                                    } else if (pressed.size == 1 && !multiTouch) {
                                        val change = pressed.first()
                                        val delta = change.positionChange()
                                        totalDx += delta.x
                                        totalDy += delta.y
                                        if (!horizontalLocked && !verticalLocked) {
                                            if (abs(totalDy) > touchSlop && abs(totalDy) > abs(totalDx) * 1.15f) {
                                                verticalLocked = true
                                                if (!isDismissing) {
                                                    liveVerticalDragY = settleVerticalDragY.value
                                                    isVerticalDragging = true
                                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                        settleVerticalDragY.stop()
                                                    }
                                                    liveVerticalDragY = (liveVerticalDragY + totalDy)
                                                        .coerceIn(-openInfoThresholdPx * 1.6f, containerHeightPx * 0.85f)
                                                }
                                                change.consume()
                                            } else if (abs(totalDx) > touchSlop && abs(totalDx) >= abs(totalDy)) {
                                                horizontalLocked = true
                                                change.consume()
                                            }
                                        } else if (verticalLocked) {
                                            if (!isDismissing) {
                                                liveVerticalDragY = (liveVerticalDragY + delta.y)
                                                    .coerceIn(-openInfoThresholdPx * 1.6f, containerHeightPx * 0.85f)
                                            }
                                            change.consume()
                                        } else if (horizontalLocked) {
                                            change.consume()
                                        }
                                    } else if (pressed.isEmpty()) {
                                        cancelled = event.changes.all { it.isConsumed }
                                    }
                                } while (event.changes.any { it.pressed })

                                if (cancelled || multiTouch) return@awaitEachGesture

                                if (verticalLocked) {
                                    verticalLocked = false
                                    val releasedY = liveVerticalDragY
                                    liveVerticalDragY = 0f
                                    when {
                                        releasedY > dismissThresholdPx && !isDismissing -> {
                                            isDismissing = true
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                settleVerticalDragY.snapTo(releasedY)
                                                isVerticalDragging = false
                                                settleVerticalDragY.animateTo(
                                                    targetValue = containerHeightPx,
                                                    animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing)
                                                )
                                                onClose()
                                            }
                                        }
                                        -releasedY > openInfoThresholdPx && !isDismissing -> {
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                settleVerticalDragY.snapTo(releasedY)
                                                isVerticalDragging = false
                                                settleVerticalDragY.animateTo(
                                                    targetValue = 0f,
                                                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                                )
                                            }
                                            showInfoSheet = true
                                        }
                                        else -> {
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                settleVerticalDragY.snapTo(releasedY)
                                                isVerticalDragging = false
                                                settleVerticalDragY.animateTo(
                                                    targetValue = 0f,
                                                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                                )
                                            }
                                        }
                                    }
                                } else if (horizontalLocked && abs(totalDx) >= swipeThresholdPx) {
                                    val cur = pagerState.currentPage
                                    if (totalDx < 0f) {
                                        // 手指向左滑：下一張；末張再左滑進條列式差異比較
                                        if (cur < photos.lastIndex) {
                                            scope.launch { pagerState.animateScrollToPage(cur + 1) }
                                        } else {
                                            onShowGroupComparisonChange(true)
                                        }
                                    } else {
                                        // 手指向右滑：上一張；第一張右滑保持
                                        if (cur > 0) {
                                            scope.launch { pagerState.animateScrollToPage(cur - 1) }
                                        }
                                    }
                                }
                            } finally {
                                if (verticalLocked) {
                                    val startY = liveVerticalDragY
                                    liveVerticalDragY = 0f
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        settleVerticalDragY.snapTo(startY)
                                        isVerticalDragging = false
                                        settleVerticalDragY.animateTo(
                                            targetValue = 0f,
                                            animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                        )
                                    }
                                }
                            }
                        }
                    }
            ) {
                val widthPx = constraints.maxWidth.coerceIn(1, MAX_PREVIEW_PX)
                val heightPx = constraints.maxHeight.coerceIn(1, MAX_PREVIEW_PX)
                HorizontalPager(
                    state = pagerState,
                    userScrollEnabled = !currentPageZoomed && !isVerticalDragging,
                    key = { photos[it].mediaId },
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    photos.getOrNull(page)?.let { photo ->
                        val isCurrentPage = pagerState.currentPage == page
                        PreviewPage(
                            photo = photo,
                            access = group.access,
                            source = source,
                            widthPx = widthPx,
                            heightPx = heightPx,
                            isCurrentPage = isCurrentPage,
                            onSingleTap = { showChrome = !showChrome },
                            onZoomedChanged = { zoomed ->
                                if (isCurrentPage) currentPageZoomed = zoomed
                            }
                        )
                    }
                }
            }

            // 上方工具列：與 PhotoDetailScreen 一致，輕點時向上滑出淡出、再點滑入；保留頂部與側邊安全區
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { -it },
                exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { -it },
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x99000000))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(vertical = 4.dp)
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回結果",
                            tint = Color.White
                        )
                    }
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "本組第 ${currentIndex + 1} / ${photos.size} 張",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (group.note.isNotBlank()) {
                            Text(
                                text = group.note,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xCCFFFFFF),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 下方浮層：由上至下「組內小縮圖 → 單行檔名 → 最底部四個純圖示（與時間軸一致）」，
            // 先量測四鍵操作列優先保留空間並避開底部與側邊安全區
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it },
                exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { it },
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                val minPhotoAndTopReservePx = with(density) { 112.dp.roundToPx() }
                ScanPreviewBottomChromeLayout(
                    minPhotoAndTopReservePx = minPhotoAndTopReservePx,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xAA000000))
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                        )
                        .padding(top = 6.dp, bottom = 4.dp),
                    actionBar = {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val toggleFavorite = actions.onToggleFavorite
                            if (toggleFavorite != null) {
                                val favoriteEntity = verifiedEntity
                                val favoriteEnabled = favoriteEntity != null && !isFavoriteInFlight
                                IconButton(
                                    enabled = favoriteEnabled,
                                    onClick = {
                                        val targetStamp = current.stamp
                                        val targetEntity = favoriteEntity ?: return@IconButton
                                        if (isFavoriteInFlight) return@IconButton
                                        isFavoriteInFlight = true
                                        scope.launch {
                                            try {
                                                val unchanged = isUnchanged(latestSource, targetStamp, latestGroupAccess)
                                                val freshEntity = latestVerifiedEntity
                                                if (
                                                    unchanged &&
                                                    !latestShowGroupComparison &&
                                                    latestCurrentStamp == targetStamp &&
                                                    freshEntity != null &&
                                                    freshEntity.matchesStamp(targetStamp)
                                                ) {
                                                    toggleFavorite(targetEntity)
                                                }
                                            } finally {
                                                isFavoriteInFlight = false
                                            }
                                        }
                                    }
                                ) {
                                    Icon(
                                        imageVector = if (favoriteEntity?.isFavorite == true) {
                                            Icons.Default.Favorite
                                        } else {
                                            Icons.Default.FavoriteBorder
                                        },
                                        contentDescription = "收藏",
                                        tint = when {
                                            favoriteEntity == null -> Color.White.copy(alpha = 0.38f)
                                            favoriteEntity.isFavorite -> Color(0xFFFF5252)
                                            else -> Color.White
                                        },
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }
                            IconButton(
                                enabled = !isShareInFlight,
                                onClick = {
                                    val targetStamp = current.stamp
                                    val expectedUri = MediaStoreDuplicatePhotoSource.photoUri(targetStamp.mediaId)
                                    if (isShareInFlight || !isCanonicalMediaStoreImageUri(expectedUri, targetStamp.mediaId)) {
                                        return@IconButton
                                    }
                                    isShareInFlight = true
                                    scope.launch {
                                        try {
                                            val unchanged = isUnchanged(latestSource, targetStamp, latestGroupAccess)
                                            if (unchanged && !latestShowGroupComparison && latestCurrentStamp == targetStamp) {
                                                sharePhotoUri(context, expectedUri.toString())
                                            }
                                        } finally {
                                            isShareInFlight = false
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Share,
                                    contentDescription = "分享",
                                    tint = Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            IconButton(onClick = { showInfoSheet = true }) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = "照片資訊與 OCR",
                                    tint = Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            if (photoDeleter != null) {
                                IconButton(
                                    onClick = {
                                        if (!photoDeleter.isBusy && pendingDeleteConfirmStamp == null) {
                                            pendingDeleteConfirmStamp = current.stamp
                                        }
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "刪除",
                                        tint = Color.White,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }
                        }
                    },
                    infoBlock = {
                        Text(
                            text = current.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                    },
                    thumbnailStrip = {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            itemsIndexed(photos, key = { _, photo -> "strip-${photo.mediaId}" }) { index, photo ->
                                val selected = index == currentIndex
                                val thumbRequest = remember(photo.stamp) {
                                    ImageRequest.Builder(context)
                                        .data(MediaStoreDuplicatePhotoSource.photoUri(photo.mediaId).toString())
                                        .size(128)
                                        .crossfade(false)
                                        .build()
                                }
                                Box(
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .border(
                                            width = if (selected) 2.5.dp else 1.dp,
                                            color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                            shape = RoundedCornerShape(8.dp)
                                        )
                                        .semantics { contentDescription = "縮圖：${photo.displayName}" }
                                        .clickable(onClickLabel = "切換至第 ${index + 1} 張") {
                                            scope.launch { pagerState.animateScrollToPage(index) }
                                        }
                                ) {
                                    AsyncImage(
                                        model = thumbRequest,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }

        if (showInfoSheet) {
            SharedPhotoInfoBottomSheet(
                photoEntity = verifiedEntity,
                fallbackPhoto = current,
                onShowMessage = actions.onShowMessage,
                onDismiss = { showInfoSheet = false }
            )
        }

        val confirmStamp = pendingDeleteConfirmStamp
        if (confirmStamp != null && photoDeleter != null) {
            PhotoDeleteConfirmDialog(
                onConfirm = {
                    pendingDeleteConfirmStamp = null
                    if (!showGroupComparison && current.stamp == confirmStamp) {
                        val expectedUri = MediaStoreDuplicatePhotoSource.photoUri(confirmStamp.mediaId)
                        photoDeleter.requestDelete(confirmStamp, expectedUri)
                    }
                },
                onDismiss = { pendingDeleteConfirmStamp = null }
            )
        }
    }
}

/**
 * 底部工具列優先配置版面：
 * 1. 先量測 [actionBar] 確保四鍵操作列一定取得完整高度、貼齊底部安全區且不被裁切；
 * 2. 扣除頂部與照片最小保留空間後，將剩餘高度依序配給 [infoBlock] 與 [thumbnailStrip]；
 * 3. 若剩餘高度不足（橫屏、窄矮屏或大字體），主動省略無法容納的輔助區塊，絕不把操作列擠出畫面。
 */
@Composable
private fun ScanPreviewBottomChromeLayout(
    minPhotoAndTopReservePx: Int,
    actionBar: @Composable () -> Unit,
    infoBlock: @Composable () -> Unit,
    thumbnailStrip: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    Layout(
        content = {
            Box { actionBar() }
            Box { infoBlock() }
            Box { thumbnailStrip() }
        },
        modifier = modifier
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val actionPlaceable = measurables[0].measure(loose)

        val maxHeight = constraints.maxHeight
        val availableForAux = if (maxHeight == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            val nonAction = (maxHeight - actionPlaceable.height).coerceAtLeast(0)
            val reserve = minOf(minPhotoAndTopReservePx, nonAction / 2)
            (nonAction - reserve).coerceAtLeast(0)
        }

        val infoCandidate = if (availableForAux > 0) measurables[1].measure(loose) else null
        val infoPlaceable = infoCandidate?.takeIf { it.height > 0 && it.height <= availableForAux }
        val infoHeight = infoPlaceable?.height ?: 0

        val remainingForThumb = if (availableForAux == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            (availableForAux - infoHeight).coerceAtLeast(0)
        }
        val thumbCandidate = if (remainingForThumb > 0) measurables[2].measure(loose) else null
        val thumbPlaceable = thumbCandidate?.takeIf { it.height > 0 && it.height <= remainingForThumb }
        val thumbHeight = thumbPlaceable?.height ?: 0

        val totalHeight = (thumbHeight + infoHeight + actionPlaceable.height)
            .coerceIn(constraints.minHeight, maxHeight)
        val width = maxOf(
            constraints.minWidth,
            actionPlaceable.width,
            infoPlaceable?.width ?: 0,
            thumbPlaceable?.width ?: 0
        ).coerceAtMost(constraints.maxWidth)

        layout(width, totalHeight) {
            var y = 0
            if (thumbPlaceable != null) {
                thumbPlaceable.placeRelative(0, y)
                y += thumbPlaceable.height
            }
            if (infoPlaceable != null) {
                infoPlaceable.placeRelative(0, y)
                y += infoPlaceable.height
            }
            val actionY = (totalHeight - actionPlaceable.height).coerceAtLeast(0)
            actionPlaceable.placeRelative(0, actionY)
        }
    }
}

private sealed interface PreviewImage {
    data object Loading : PreviewImage
    class Ready(val bitmap: Bitmap) : PreviewImage

    /** 照片仍在，但目前讀不到或索引尚未確認可見。 */
    data object Unavailable : PreviewImage

    /** 檔案已更換、移除或收回授權，不再是結果中的那張照片。 */
    data object Outdated : PreviewImage
}

/** 只有這一頁在畫面上時才持有圖片；離開畫面即釋放。放大時僅於本頁內平移，不誤觸翻頁或下滑關閉。 */
@Composable
private fun PreviewPage(
    photo: DuplicatePhoto,
    access: DuplicateScanAccess,
    source: DuplicatePhotoSource,
    widthPx: Int,
    heightPx: Int,
    isCurrentPage: Boolean,
    onSingleTap: () -> Unit,
    onZoomedChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var image by remember(photo.stamp, access) { mutableStateOf<PreviewImage>(PreviewImage.Loading) }
    var scale by remember(photo.stamp) { mutableFloatStateOf(1f) }
    var offset by remember(photo.stamp) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val latestOnZoomedChanged by rememberUpdatedState(onZoomedChanged)
    val latestOnSingleTap by rememberUpdatedState(onSingleTap)

    fun clampOffset(raw: Offset, targetScale: Float): Offset {
        if (targetScale <= 1f || viewportSize == IntSize.Zero) return Offset.Zero
        val maxX = ((viewportSize.width * (targetScale - 1f)) / 2f).coerceAtLeast(0f)
        val maxY = ((viewportSize.height * (targetScale - 1f)) / 2f).coerceAtLeast(0f)
        return Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
    }

    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage) {
            scale = 1f
            offset = Offset.Zero
        }
    }
    LaunchedEffect(scale, isCurrentPage) {
        if (isCurrentPage) {
            latestOnZoomedChanged(scale > SCAN_ZOOM_LOCK_THRESHOLD)
        }
    }
    LaunchedEffect(photo.stamp, access, source, widthPx, heightPx) {
        // 每次回到前景都先收起圖片，重新核對後才再顯示
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            image = PreviewImage.Loading
            mediaChanges(context).collect {
                if (!isUnchanged(source, photo.stamp, access)) {
                    image = PreviewImage.Outdated
                } else if (image !is PreviewImage.Ready) {
                    image = PreviewImage.Loading
                    image = loadPreview(context, source, photo.stamp, access, widthPx, heightPx)
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { viewportSize = it }
            .pointerInput(photo.stamp) {
                detectTapGestures(
                    onTap = { latestOnSingleTap() },
                    onDoubleTap = {
                        if (scale > SCAN_ZOOM_LOCK_THRESHOLD) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = SCAN_DOUBLE_TAP_SCALE
                            offset = Offset.Zero
                        }
                    }
                )
            }
            .pointerInput(photo.stamp) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val nextScale = (scale * zoomChange).coerceIn(1f, SCAN_MAX_ZOOM_SCALE)
                            scale = nextScale
                            offset = clampOffset(offset + panChange, nextScale)
                            event.changes.forEach { it.consume() }
                        } else if (pressed.size == 1 && scale > SCAN_ZOOM_LOCK_THRESHOLD) {
                            val change = pressed.first()
                            val delta = change.positionChange()
                            if (delta != Offset.Zero) {
                                offset = clampOffset(offset + delta, scale)
                                change.consume()
                            }
                        }
                    } while (event.changes.any { it.pressed })
                    if (scale <= SCAN_ZOOM_LOCK_THRESHOLD) {
                        scale = 1f
                        offset = Offset.Zero
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        when (val shown = image) {
            PreviewImage.Loading -> CircularProgressIndicator(color = Color.White)
            is PreviewImage.Ready -> Image(
                bitmap = remember(shown) { shown.bitmap.asImageBitmap() },
                contentDescription = "大圖：${photo.displayName}",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
            )
            PreviewImage.Unavailable -> PreviewMessage("目前無法顯示這張照片，請稍後再試。")
            PreviewImage.Outdated -> PreviewMessage("這張照片已變更、移除或無法再存取，不再顯示。")
        }
    }
}

@Composable
private fun PreviewMessage(text: String) {
    Text(
        text = text,
        color = Color.White,
        style = MaterialTheme.typography.bodyLarge,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(24.dp)
    )
}

/** 開始收集時先送出一次，之後每當系統相片庫有變動再送出。 */
private fun mediaChanges(context: Context): Flow<Unit> = callbackFlow {
    val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            trySend(Unit)
        }
    }
    val resolver = context.contentResolver
    resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
    trySend(Unit)
    awaitClose { resolver.unregisterContentObserver(observer) }
}.conflate()

/** 直接向系統核對，不依賴索引是否已同步；權限不同或檔案不同都視為已變更。 */
private suspend fun isUnchanged(
    source: DuplicatePhotoSource,
    stamp: PhotoFileStamp,
    access: DuplicateScanAccess
): Boolean = withContext(Dispatchers.IO) {
    try {
        source.access() == access && source.loadPhotos(listOf(stamp.mediaId)).singleOrNull()?.stamp == stamp
    } catch (_: RuntimeException) {
        // 收回授權或 provider 出錯時無法確認，一律不顯示
        false
    }
}

/**
 * 沿用 App 的載圖流程（含索引可見性檢查）。讀取前後各核對一次檔案，確定是結果中的那個版本才交給畫面。
 * 快取鍵帶有檔案版本，換圖後不會取到舊圖。
 */
private suspend fun loadPreview(
    context: Context,
    source: DuplicatePhotoSource,
    stamp: PhotoFileStamp,
    access: DuplicateScanAccess,
    widthPx: Int,
    heightPx: Int
): PreviewImage {
    val request = ImageRequest.Builder(context)
        .data(MediaStoreDuplicatePhotoSource.photoUri(stamp.mediaId).toString())
        .memoryCacheKey(
            "scan_preview_${stamp.mediaId}_${stamp.sizeBytes}_${stamp.dateModifiedSeconds}_" +
                "${stamp.generationModified}_${widthPx}x$heightPx"
        )
        .size(widthPx, heightPx)
        .precision(Precision.INEXACT)
        .crossfade(false)
        .build()
    var syncedOnce = false
    for (attempt in 0..PREVIEW_RETRY_LIMIT) {
        // 部分授權下回到前景會重新同步，期間可見性檢查會暫時擋下，因此有限次重試
        if (attempt > 0) {
            if (!syncedOnce) {
                // 剛加入的新副本尚未同步進 Room 索引時，主動觸發一次增量同步後立即重試（仍走 Coil 可見性檢查）
                syncedOnce = true
                val app = context.applicationContext as? PicnickApp
                if (app != null) {
                    runCatching { app.container.mediaStoreScanner.syncMediaStoreWithResult() }
                }
            } else {
                delay(PREVIEW_RETRY_DELAY_MS)
            }
            if (!isUnchanged(source, stamp, access)) return PreviewImage.Outdated
        }
        val result = Coil.imageLoader(context).execute(request)
        if (!isUnchanged(source, stamp, access)) return PreviewImage.Outdated
        if (result is SuccessResult) {
            val drawable = result.drawable
            return PreviewImage.Ready((drawable as? BitmapDrawable)?.bitmap ?: drawable.toBitmap())
        }
    }
    return PreviewImage.Unavailable
}
