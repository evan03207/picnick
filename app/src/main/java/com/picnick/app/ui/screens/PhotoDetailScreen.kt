package com.picnick.app.ui.screens

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.request.ImageRequest
import coil.request.Parameters
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.ui.MediaStoreThumbFetcher
import com.picnick.app.ai.OcrEngine
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoVisibilityStamp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private const val DETAIL_SETTLE_MS = 100L
private const val PARAM_RETRY = "picnick_detail_retry"

/** 分頁元件以此速度區分甩動與慢速放手 */
private val PAGER_MIN_FLING = 400.dp

/**
 * 每次手勢最多切換一頁，直接依目前頁碼、偏移比例與放手速度歸位到目標頁。
 * 內建 `PagerDefaults.flingBehavior` 會參考 `HorizontalPager` 內部以未消耗抬起事件記錄的
 * `upDownDifference`；一旦前一次手勢被系統 `ACTION_CANCEL` 中斷，該起點會停在舊的落指位置，
 * 使後續慢速切圖誤判距離而彈回原頁。這裡改以畫面實際偏移與放手速度直接歸位，完全不受
 * `upDownDifference` 污染，並以臨界阻尼彈簧避免高速甩動過衝至隔鄰頁。
 */
private class CancelSafePagerFling(
    private val pagerState: PagerState,
    private val minFlingPx: Float
) : TargetedFlingBehavior {
    override suspend fun ScrollScope.performFling(
        initialVelocity: Float,
        onRemainingDistanceUpdated: (Float) -> Unit
    ): Float {
        val pageStep = (pagerState.layoutInfo.pageSize + pagerState.layoutInfo.pageSpacing).toFloat()
        if (pageStep <= 0f || pagerState.pageCount <= 0) {
            onRemainingDistanceUpdated(0f)
            return 0f
        }

        val currentPage = pagerState.currentPage
        val fraction = pagerState.currentPageOffsetFraction
        val lastPage = (pagerState.pageCount - 1).coerceAtLeast(0)
        val targetPage = when {
            initialVelocity >= minFlingPx ->
                if (fraction < 0f) currentPage else (currentPage + 1).coerceAtMost(lastPage)
            initialVelocity <= -minFlingPx ->
                if (fraction > 0f) currentPage else (currentPage - 1).coerceAtLeast(0)
            else -> currentPage
        }
        val remainingPx = (targetPage - currentPage - fraction) * pageStep
        if (abs(remainingPx) <= 0.01f) {
            onRemainingDistanceUpdated(0f)
            return 0f
        }

        onRemainingDistanceUpdated(remainingPx)
        // 臨界阻尼彈簧（StiffnessMediumLow = 400, ω = 20 rad/s）在 |v0| <= ω * |remainingPx|
        // 且與剩餘位移同向時不會過衝至隔鄰頁；反向放手回彈時以 0 速啟動避免先往前衝再彈回
        val maxNoOvershootVelocity = abs(remainingPx) * 20f
        val animVelocity = if (initialVelocity * remainingPx > 0f) {
            initialVelocity.coerceIn(-maxNoOvershootVelocity, maxNoOvershootVelocity)
        } else {
            0f
        }

        var consumedTotal = 0f
        animate(
            initialValue = 0f,
            targetValue = remainingPx,
            initialVelocity = animVelocity,
            animationSpec = spring(
                stiffness = Spring.StiffnessMediumLow,
                visibilityThreshold = 0.5f
            )
        ) { value, _ ->
            val delta = value - consumedTotal
            if (delta != 0f) {
                val consumed = scrollBy(delta)
                consumedTotal += consumed
                onRemainingDistanceUpdated(remainingPx - consumedTotal)
            }
        }
        val actualRemaining = (targetPage - pagerState.currentPage - pagerState.currentPageOffsetFraction) * pageStep
        if (abs(actualRemaining) > 0.01f) {
            scrollBy(actualRemaining)
        }
        onRemainingDistanceUpdated(0f)
        return 0f
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoDetailScreen(
    photoIds: List<Long>,
    initialPhotoId: Long,
    loadPhoto: (Long) -> Flow<PhotoEntity?>,
    highlightTerms: List<String> = emptyList(),
    onBack: () -> Unit,
    onToggleFavorite: (PhotoEntity) -> Unit,
    onDeletedConfirmed: (Long) -> Unit,
    onFindSameSession: (PhotoEntity) -> Unit = {},
    onFindSimilar: (PhotoEntity) -> Unit = {},
    onJumpToTimeline: (Long) -> Unit = {},
    onShowMessage: (String) -> Unit = {},
    /** 供原檔細節解碼驗證授權與版本；為 null 時只顯示底圖，不讀取原檔細節 */
    loadStamp: (suspend (Long) -> PhotoVisibilityStamp?)? = null
) {
    val effectiveIds = remember(photoIds, initialPhotoId) {
        when {
            photoIds.isEmpty() -> listOf(initialPhotoId)
            initialPhotoId in photoIds -> photoIds.distinct()
            else -> (listOf(initialPhotoId) + photoIds).distinct()
        }
    }

    val initialPageIndex = remember(effectiveIds, initialPhotoId) {
        effectiveIds.indexOf(initialPhotoId).coerceAtLeast(0)
    }

    val pagerState = rememberPagerState(
        initialPage = initialPageIndex,
        pageCount = { effectiveIds.size }
    )

    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val pagerFling = remember(pagerState, density) {
        with(density) {
            CancelSafePagerFling(
                pagerState = pagerState,
                minFlingPx = PAGER_MIN_FLING.toPx()
            )
        }
    }

    val dismissThresholdPx = remember(density) { with(density) { 120.dp.toPx() } }
    val openInfoThresholdPx = remember(density) { with(density) { 90.dp.toPx() } }

    var showChrome by remember { mutableStateOf(true) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // 每頁各自保有縮放狀態；此處只追蹤是否放大，避免縮放逐幀重組整個畫面
    var currentPageZoomed by remember { mutableStateOf(false) }
    var multiTouchActive by remember { mutableStateOf(false) }
    var isVerticalDragging by remember { mutableStateOf(false) }
    var isDismissing by remember { mutableStateOf(false) }
    var liveVerticalDragY by remember { mutableFloatStateOf(0f) }
    val settleVerticalDragY = remember { Animatable(0f) }
    var containerHeightPx by remember { mutableFloatStateOf(1f) }

    // 切換頁面時重置當前縮放比例，避免鎖死 HorizontalPager
    LaunchedEffect(pagerState.currentPage) {
        currentPageZoomed = false
        multiTouchActive = false
        isVerticalDragging = false
        liveVerticalDragY = 0f
        if (!isDismissing && settleVerticalDragY.value != 0f) {
            settleVerticalDragY.snapTo(0f)
        }
    }

    val safePageIndex = pagerState.currentPage.coerceIn(0, (effectiveIds.size - 1).coerceAtLeast(0))
    val currentMediaId = effectiveIds.getOrNull(safePageIndex) ?: initialPhotoId
    val currentPhotoFlow = remember(currentMediaId, loadPhoto) { loadPhoto(currentMediaId) }
    val currentPhoto by currentPhotoFlow.collectAsStateWithLifecycle(initialValue = null)
    var hasLoadedCurrentPhoto by remember(currentMediaId) { mutableStateOf(false) }
    LaunchedEffect(currentMediaId, currentPhoto) {
        if (currentPhoto != null) {
            hasLoadedCurrentPhoto = true
        } else if (hasLoadedCurrentPhoto && !isDismissing) {
            // 目前檢視的照片在背景被撤權或刪除時立即關閉詳情頁，避免外洩舊資料
            isDismissing = true
            onBack()
        }
    }

    var pendingDeletePhoto by remember { mutableStateOf<PhotoEntity?>(null) }
    val latestPendingDelete by rememberUpdatedState(pendingDeletePhoto)

    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val target = latestPendingDelete
        if (result.resultCode == Activity.RESULT_OK && target != null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                runCatching { context.contentResolver.delete(Uri.parse(target.contentUri), null, null) }
            }
            pendingDeletePhoto = null
            onDeletedConfirmed(target.mediaId)
        } else {
            pendingDeletePhoto = null
        }
    }

    fun requestSystemDelete(photo: PhotoEntity) {
        val uri = Uri.parse(photo.contentUri)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pendingDeletePhoto = photo
            val pendingIntent = MediaStore.createDeleteRequest(context.contentResolver, listOf(uri))
            deleteLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
        } else {
            try {
                val deleted = context.contentResolver.delete(uri, null, null)
                if (deleted > 0) onDeletedConfirmed(photo.mediaId)
            } catch (e: SecurityException) {
                val recoverable = e as? RecoverableSecurityException
                if (recoverable != null) {
                    pendingDeletePhoto = photo
                    val sender = recoverable.userAction.actionIntent.intentSender
                    deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                }
            }
        }
    }

    fun handleBackWithDragCleanup() {
        if (isDismissing) return
        isDismissing = true
        onBack()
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
            // QA-46：只要此層有 pointerInput，觸控就不會落到底下的時間軸或搜尋頁。
            // 不可在此消耗事件：Final pass 由外往內，HorizontalPager 與點擊在達到觸控門檻前
            // 會檢查該 pass，事件一被消耗就放棄，使一般速度的切圖與稍有晃動的點擊全部失效
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = !currentPageZoomed && !multiTouchActive && !isVerticalDragging,
            beyondViewportPageCount = 1,
            flingBehavior = pagerFling,
            key = { page -> effectiveIds[page] },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = dragY
                    scaleX = pagerDragScale
                    scaleY = pagerDragScale
                }
        ) { page ->
            val mediaId = effectiveIds[page]
            val pagePhotoFlow = remember(mediaId, loadPhoto) { loadPhoto(mediaId) }
            val pagePhoto by pagePhotoFlow.collectAsStateWithLifecycle(initialValue = null)
            val isCurrentPage = pagerState.currentPage == page

            ZoomablePhotoPage(
                photo = pagePhoto,
                isCurrentPage = isCurrentPage,
                highlightTerms = highlightTerms,
                loadStamp = loadStamp,
                // 切圖途中第二指可能落在相鄰頁，不得當成點擊
                onTap = { if (isCurrentPage) showChrome = !showChrome },
                onZoomedChanged = { zoomed ->
                    if (isCurrentPage) currentPageZoomed = zoomed
                },
                onMultiTouchChanged = { active ->
                    if (isCurrentPage) multiTouchActive = active
                },
                onVerticalDragStart = {
                    if (isCurrentPage && !isDismissing) {
                        liveVerticalDragY = settleVerticalDragY.value
                        isVerticalDragging = true
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            settleVerticalDragY.stop()
                        }
                    }
                },
                onVerticalDragDelta = { deltaY ->
                    if (isCurrentPage && !isDismissing) {
                        liveVerticalDragY = (liveVerticalDragY + deltaY)
                            .coerceIn(-openInfoThresholdPx * 1.6f, containerHeightPx * 0.85f)
                    }
                },
                onVerticalDragCancel = {
                    if (!isCurrentPage || isDismissing) return@ZoomablePhotoPage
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
                },
                onVerticalDragEnd = {
                    if (!isCurrentPage || isDismissing) return@ZoomablePhotoPage
                    val releasedY = liveVerticalDragY
                    liveVerticalDragY = 0f
                    when {
                        releasedY > dismissThresholdPx -> {
                            isDismissing = true
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                settleVerticalDragY.snapTo(releasedY)
                                isVerticalDragging = false
                                settleVerticalDragY.animateTo(
                                    targetValue = containerHeightPx,
                                    animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing)
                                )
                                onBack()
                            }
                        }
                        -releasedY > openInfoThresholdPx -> {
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
                }
            )
        }

        // 上方工具列（浮層覆蓋，隱藏/顯示不觸發圖片重新排版）
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { -it },
            exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { -it },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = currentPhoto?.displayName ?: "",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (effectiveIds.size > 1) {
                            Text(
                                text = "${safePageIndex + 1} / ${effectiveIds.size}",
                                color = Color(0xCCFFFFFF),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = ::handleBackWithDragCleanup) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0x99000000)),
                modifier = Modifier.statusBarsPadding()
            )
        }

        // 下方工具列（順藤摸瓜三跳板 + 操作按鈕）
        AnimatedVisibility(
            visible = chromeVisible && currentPhoto != null,
            enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it },
            exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            val photo = currentPhoto
            if (photo != null) {
                // 翻頁後到新照片讀出前，這裡仍是上一張的資料；保留工具列不閃動，但不得對上一張動作
                fun ifCurrent(action: () -> Unit) {
                    if (photo.mediaId == currentMediaId) action()
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xAA000000))
                        .navigationBarsPadding()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AssistChip(
                            onClick = { ifCurrent { onFindSameSession(photo) } },
                            leadingIcon = { Icon(Icons.Default.Schedule, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text("同場拍攝") },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = Color(0x44FFFFFF),
                                labelColor = Color.White,
                                leadingIconContentColor = Color.White
                            )
                        )
                        if (photo.embedding != null) {
                            AssistChip(
                                onClick = { ifCurrent { onFindSimilar(photo) } },
                                leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                label = { Text("找類似畫面") },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = Color(0x44FFFFFF),
                                    labelColor = Color.White,
                                    leadingIconContentColor = Color.White
                                )
                            )
                        }
                        AssistChip(
                            onClick = { ifCurrent { onJumpToTimeline(photo.mediaId) } },
                            leadingIcon = { Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text("定位時間軸") },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = Color(0x44FFFFFF),
                                labelColor = Color.White,
                                leadingIconContentColor = Color.White
                            )
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        IconButton(onClick = { ifCurrent { onToggleFavorite(photo) } }) {
                            Icon(
                                imageVector = if (photo.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                contentDescription = "收藏",
                                tint = if (photo.isFavorite) Color(0xFFFF5252) else Color.White
                            )
                        }
                        IconButton(onClick = {
                            ifCurrent {
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/*"
                                    putExtra(Intent.EXTRA_STREAM, Uri.parse(photo.contentUri))
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, "分享照片"))
                            }
                        }) {
                            Icon(Icons.Default.Share, contentDescription = "分享", tint = Color.White)
                        }
                        IconButton(onClick = { showInfoSheet = true }) {
                            Icon(Icons.Default.Info, contentDescription = "照片資訊與 OCR", tint = Color.White)
                        }
                        IconButton(onClick = { showDeleteConfirm = true }) {
                            Icon(Icons.Default.Delete, contentDescription = "刪除", tint = Color.White)
                        }
                    }
                }
            }
        }
    }

    // 資訊頁與刪除確認只認目前頁的照片；剛翻頁時等新照片讀出後才顯示，不得刪到上一張
    val sheetPhoto = currentPhoto?.takeIf { it.mediaId == currentMediaId }
    if (showInfoSheet && sheetPhoto != null) {
        val dateText = remember(sheetPhoto.dateTakenMillis) {
            SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(sheetPhoto.dateTakenMillis))
        }
        ModalBottomSheet(onDismissRequest = { showInfoSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("照片資訊", style = MaterialTheme.typography.titleMedium)
                Text("拍攝時間：$dateText", style = MaterialTheme.typography.bodyMedium)
                Text("資料夾：${sheetPhoto.bucketName}", style = MaterialTheme.typography.bodyMedium)
                Text("尺寸：${sheetPhoto.width} × ${sheetPhoto.height}", style = MaterialTheme.typography.bodyMedium)
                if (sheetPhoto.cityName != null) {
                    val localizedCity = PlaceNameLocalizer.toChineseLabel(sheetPhoto.cityName)
                    val localizedCountry = sheetPhoto.countryName?.let { PlaceNameLocalizer.toChineseLabel(it) }.orEmpty()
                    val placeText = listOf(localizedCountry, localizedCity)
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                    if (placeText.isNotBlank()) {
                        Text(
                            "離線地點：$placeText",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
                if (sheetPhoto.categoryKey != null) {
                    Text(
                        "智慧分類：${DefaultCategories.displayNameFor(sheetPhoto.categoryKey)}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("圖內文字（OCR）", style = MaterialTheme.typography.titleSmall)
                    if (sheetPhoto.ocrText.isNotBlank()) {
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(sheetPhoto.ocrText))
                            onShowMessage("已複製圖內文字")
                        }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Text(" 複製")
                        }
                    }
                }
                Text(
                    text = if (sheetPhoto.ocrText.isNotBlank()) {
                        buildHighlightedText(sheetPhoto.ocrText, highlightTerms)
                    } else {
                        AnnotatedString("未辨識到文字")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showDeleteConfirm && sheetPhoto != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("確定要刪除這張照片嗎？") },
            text = { Text("照片將從裝置與 Picnick 索引中移除。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    requestSystemDelete(sheetPhoto)
                }) { Text("刪除") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun ZoomablePhotoPage(
    photo: PhotoEntity?,
    isCurrentPage: Boolean,
    highlightTerms: List<String>,
    loadStamp: (suspend (Long) -> PhotoVisibilityStamp?)?,
    onTap: () -> Unit,
    onZoomedChanged: (Boolean) -> Unit,
    onMultiTouchChanged: (Boolean) -> Unit,
    onVerticalDragStart: () -> Unit,
    onVerticalDragDelta: (Float) -> Unit,
    onVerticalDragCancel: () -> Unit,
    onVerticalDragEnd: () -> Unit
) {
    if (photo == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("載入中…", color = Color(0x99FFFFFF), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }

    val zoom = remember(photo.mediaId) { ZoomState() }
    val gestureScope = rememberCoroutineScope()
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(zoom, viewportSize, photo.width, photo.height) {
        zoom.updateLayout(viewportSize, photo.width, photo.height)
    }

    val latestPhoto by rememberUpdatedState(photo)
    val latestIsCurrentPage by rememberUpdatedState(isCurrentPage)
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnZoomedChanged by rememberUpdatedState(onZoomedChanged)
    val latestOnMultiTouchChanged by rememberUpdatedState(onMultiTouchChanged)
    val latestOnVerticalDragStart by rememberUpdatedState(onVerticalDragStart)
    val latestOnVerticalDragDelta by rememberUpdatedState(onVerticalDragDelta)
    val latestOnVerticalDragCancel by rememberUpdatedState(onVerticalDragCancel)
    val latestOnVerticalDragEnd by rememberUpdatedState(onVerticalDragEnd)

    LaunchedEffect(zoom, isCurrentPage) {
        if (isCurrentPage) {
            snapshotFlow { zoom.isZoomed }.collect { latestOnZoomedChanged(it) }
        } else {
            // 離開的頁面還原，翻回來時從完整照片開始
            zoom.reset()
        }
    }


    // 解析命中關鍵字的 OCR 行座標，並播放由左向右劃過的螢光筆動畫
    val matchedBoxes = remember(photo.ocrBoxesJson, highlightTerms) {
        if (highlightTerms.isEmpty() || photo.ocrBoxesJson.isBlank()) {
            emptyList()
        } else {
            OcrEngine.parseBoxes(photo.ocrBoxesJson).filter { box ->
                highlightTerms.any { term -> term.isNotBlank() && box.text.contains(term, ignoreCase = true) }
            }
        }
    }

    val sweepProgress = remember(photo.mediaId, highlightTerms) { Animatable(0f) }
    LaunchedEffect(isCurrentPage, photo.mediaId, highlightTerms, matchedBoxes.size) {
        if (isCurrentPage && matchedBoxes.isNotEmpty()) {
            sweepProgress.snapTo(0f)
            delay(180)
            sweepProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 520 + (matchedBoxes.size.coerceAtMost(5) * 90),
                    easing = FastOutSlowInEasing
                )
            )
        } else if (matchedBoxes.isNotEmpty()) {
            sweepProgress.snapTo(1f)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { viewportSize = it }
            .pointerInput(photo.mediaId) {
                detectTapGestures(
                    onTap = { latestOnTap() },
                    onDoubleTap = { position ->
                        if (latestIsCurrentPage) gestureScope.launch { zoom.toggle(position) }
                    }
                )
            }
            .pointerInput(zoom) {
                val touchSlop = viewConfiguration.touchSlop
                val maxFling = viewConfiguration.maximumFlingVelocity
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    gestureScope.launch { zoom.stop() }
                    val velocityTracker = VelocityTracker()
                    var hadMultiTouch = false
                    var lockedVertical = false
                    var lockedHorizontal = false
                    var panning = false
                    var cancelled = false
                    var accumulated = Offset.Zero

                    try {
                        do {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }

                            if (pressed.size >= 2) {
                                if (!hadMultiTouch) {
                                    hadMultiTouch = true
                                    latestOnMultiTouchChanged(true)
                                }
                                // 原本有垂直拖曳先取消歸位，不誤觸返回或開資訊頁
                                if (lockedVertical) {
                                    lockedVertical = false
                                    latestOnVerticalDragCancel()
                                }
                                velocityTracker.resetTracking()
                                val centroid = event.calculateCentroid(useCurrent = false)
                                if (centroid != Offset.Unspecified) {
                                    zoom.transformBy(centroid, event.calculatePan(), event.calculateZoom())
                                }
                                event.changes.forEach { it.consume() }
                            } else if (pressed.size == 1) {
                                val change = pressed.first()
                                val delta = change.positionChange()
                                if (hadMultiTouch || (zoom.isZoomed && !lockedVertical && !lockedHorizontal)) {
                                    // 放大中，或雙指放開一指後：只平移，直到全部手指離開前不翻頁、不關閉
                                    if (!panning) {
                                        accumulated += delta
                                        panning = hadMultiTouch || accumulated.getDistance() > touchSlop
                                    }
                                    if (panning) {
                                        velocityTracker.addPointerInputChange(change)
                                        zoom.panBy(delta)
                                        change.consume()
                                    }
                                } else if (!lockedVertical && !lockedHorizontal) {
                                    // 未放大：依滑動方向交給 HorizontalPager（水平）或垂直拖曳（關閉／開資訊）
                                    // 任一軸先達門檻即決定方向，之後不再改變，避免切圖途中又啟動下滑關閉
                                    accumulated += delta
                                    val x = abs(accumulated.x)
                                    val y = abs(accumulated.y)
                                    if (y > touchSlop && y > x * 1.15f) {
                                        lockedVertical = true
                                        latestOnVerticalDragStart()
                                        latestOnVerticalDragDelta(accumulated.y)
                                        change.consume()
                                    } else if (x > touchSlop || y > touchSlop) {
                                        lockedHorizontal = true
                                    }
                                } else if (lockedVertical) {
                                    latestOnVerticalDragDelta(delta.y)
                                    if (change.positionChanged()) change.consume()
                                }
                            } else {
                                // 系統取消手勢（例如被系統導覽手勢接手）時，Compose 送出的抬起事件已先被消耗
                                cancelled = event.changes.all { it.isConsumed }
                                // 停住後才放手不算甩動；追蹤器須收到抬起事件才知道中間停過
                                if (panning) event.changes.singleOrNull()?.let(velocityTracker::addPointerInputChange)
                                // 雙指同時放開不得被當成點擊
                                if (hadMultiTouch) event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })

                        // 被取消的拖曳不是使用者放手：交由 finally 歸位，不得關閉或開資訊頁
                        if (lockedVertical && !cancelled) {
                            lockedVertical = false
                            latestOnVerticalDragEnd()
                        }
                        if (!zoom.isZoomed) {
                            if (zoom.scale > 1f) gestureScope.launch { zoom.reset() }
                        } else if (panning && !cancelled) {
                            val velocity = velocityTracker.calculateVelocity(Velocity(maxFling, maxFling))
                            gestureScope.launch { zoom.fling(velocity) }
                        }
                    } finally {
                        if (lockedVertical) latestOnVerticalDragCancel()
                        if (hadMultiTouch) latestOnMultiTouchChanged(false)
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val context = LocalContext.current
        val identity = remember(photo.mediaId, photo.mediaInstanceId, photo.contentVersion, photo.contentUri) {
            DetailPhotoIdentity(photo.mediaId, photo.mediaInstanceId, photo.contentVersion, photo.contentUri)
        }
        var retryToken by remember(identity) { mutableIntStateOf(0) }
        var baseLoaded by remember(identity) { mutableStateOf(false) }
        var baseFailed by remember(identity) { mutableStateOf(false) }
        var detailFailed by remember(identity) { mutableStateOf(false) }
        var detailPatch by remember(identity) { mutableStateOf<DetailPatch?>(null) }

        // QA-45：手勢停穩後才以原檔補足可視範圍；移動中沿用已解碼影像
        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(identity, isCurrentPage, loadStamp, retryToken, lifecycleOwner) {
            detailPatch = null
            detailFailed = false
            if (!isCurrentPage || loadStamp == null) return@LaunchedEffect
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val loader = DetailRegionLoader(context.applicationContext, identity, loadStamp)
                try {
                    // 對齊像素自己造成的那次狀態通知，只略過一次。以物件身分比對：使用者的任何移動都會產生
                    // 新物件，即使回到相同數值也照常取消並重載；視窗尺寸不同時也不略過
                    var alignmentEcho: Pair<ZoomTransform, IntSize>? = null
                    snapshotFlow { zoom.transform to zoom.viewport }.filter { (t, viewport) ->
                        val echo = alignmentEcho
                        alignmentEcho = null
                        echo == null || echo.first !== t || echo.second != viewport
                    }.collectLatest { (t, viewport) ->
                        val s = t.scale
                        if (s <= ZoomState.ZOOMED_THRESHOLD) {
                            detailPatch = null
                            return@collectLatest
                        }
                        val w = latestPhoto.width
                        val h = latestPhoto.height
                        val sizeKnown = w > 0 && h > 0
                        if (viewport == IntSize.Zero ||
                            (sizeKnown && !DetailRegionMath.needsDetail(viewport, w, h, s))
                        ) return@collectLatest
                        delay(DETAIL_SETTLE_MS)
                        // 對齊後直接以新位置載入，不等狀態通知繞一圈回來，也不讓該通知取消這次載入
                        val before = zoom.transform
                        zoom.alignToPixels()
                        val settled = zoom.transform
                        // 等待期間使用者已移動時不登記，讓其通知照常取消這次載入
                        if (before === t && settled !== t) alignmentEcho = settled to viewport
                        when (val result = loader.load(viewport, settled.scale, settled.offset, w, h, detailPatch)) {
                            is DetailResult.Ready -> {
                                detailPatch = result.patch
                                detailFailed = false
                            }
                            DetailResult.Rejected -> detailPatch = null
                            DetailResult.Failed -> detailFailed = true
                            DetailResult.NotNeeded -> Unit
                        }
                    }
                } finally {
                    // 離頁、撤權、換圖或退到背景時釋放高解析影像與檔案
                    detailPatch = null
                    loader.close()
                }
            }
        }
        DisposableEffect(context, identity) {
            val callbacks = object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit
                @Deprecated("Deprecated in Java")
                override fun onLowMemory() {
                    detailPatch = null
                }
                override fun onTrimMemory(level: Int) {
                    @Suppress("DEPRECATION")
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) detailPatch = null
                }
            }
            context.applicationContext.registerComponentCallbacks(callbacks)
            onDispose { context.applicationContext.unregisterComponentCallbacks(callbacks) }
        }

        fun stampParams(memoryOnly: Boolean) = Parameters.Builder()
            .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, identity.mediaInstanceId)
            .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, identity.contentVersion)
            .apply {
                if (memoryOnly) set(MediaStoreThumbFetcher.PARAM_MEMORY_ONLY, true)
                // 讓重試成為不同的請求；不影響記憶體快取鍵
                if (!memoryOnly) set(PARAM_RETRY, retryToken, memoryCacheKey = null)
            }
            .build()

        val detailRequest = remember(identity, retryToken) {
            ImageRequest.Builder(context)
                .data(identity.contentUri)
                .memoryCacheKey(
                    MediaStoreThumbFetcher.detailMemoryKey(
                        identity.mediaId,
                        identity.mediaInstanceId,
                        identity.contentVersion
                    )
                )
                // 全域允許 RGB_565 是為了縮圖；檢視照片固定全彩避免色帶
                .allowRgb565(false)
                .parameters(stampParams(memoryOnly = false))
                .build()
        }
        val previewRequests = remember(identity) {
            listOf(UNIFIED_THUMB_PX, DETAIL_THUMB_PX).map { px ->
                ImageRequest.Builder(context)
                    .data(identity.contentUri)
                    .size(px)
                    .memoryCacheKey(
                        MediaStoreThumbFetcher.memoryKey(
                            px,
                            identity.mediaId,
                            identity.mediaInstanceId,
                            identity.contentVersion
                        )
                    )
                    .parameters(stampParams(memoryOnly = true))
                    .build()
            }
        }
        val patchPaint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    // 只在圖層階段讀取，手勢期間不重組、不重新解碼
                    val t = zoom.transform
                    scaleX = t.scale
                    scaleY = t.scale
                    translationX = t.offset.x
                    translationY = t.offset.y
                }
        ) {
            if (!baseLoaded) {
                // 只取記憶體中已有的縮圖先行顯示，仍經過 VisibilityGuardInterceptor 驗證
                previewRequests.forEach { preview ->
                    AsyncImage(
                        model = preview,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            AsyncImage(
                model = detailRequest,
                contentDescription = photo.displayName,
                contentScale = ContentScale.Fit,
                onState = { state ->
                    when (state) {
                        is AsyncImagePainter.State.Success -> {
                            baseLoaded = true
                            baseFailed = false
                        }
                        is AsyncImagePainter.State.Error -> {
                            baseLoaded = false
                            baseFailed = true
                        }
                        else -> Unit
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            detailPatch?.let { patch ->
                val matrix = remember(patch, viewportSize) { patch.matrixFor(viewportSize) }
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawIntoCanvas { it.nativeCanvas.drawBitmap(patch.bitmap, matrix, patchPaint) }
                }
            }

            if (matchedBoxes.isNotEmpty()) {
                val imgRatio = if (photo.width > 0 && photo.height > 0) {
                    photo.width.toFloat() / photo.height.toFloat()
                } else 1f

                Canvas(modifier = Modifier.fillMaxSize()) {
                    val canvasRatio = size.width / size.height.coerceAtLeast(1f)
                    val drawW: Float
                    val drawH: Float
                    if (imgRatio > canvasRatio) {
                        drawW = size.width
                        drawH = size.width / imgRatio
                    } else {
                        drawH = size.height
                        drawW = size.height * imgRatio
                    }
                    val offsetX = (size.width - drawW) / 2f
                    val offsetY = (size.height - drawH) / 2f

                    val totalBoxes = matchedBoxes.size.toFloat()
                    val overall = sweepProgress.value

                    matchedBoxes.forEachIndexed { idx, box ->
                        // 逐行錯開劃線，模擬螢光筆手寫感
                        val segStart = (idx / (totalBoxes + 0.6f)).coerceIn(0f, 0.9f)
                        val segEnd = ((idx + 1.4f) / (totalBoxes + 0.6f)).coerceAtMost(1f)
                        val localProgress = ((overall - segStart) / (segEnd - segStart)).coerceIn(0f, 1f)
                        if (localProgress <= 0f) return@forEachIndexed

                        val padX = 6f
                        val padY = 4f
                        val left = offsetX + box.left * drawW - padX
                        val top = offsetY + box.top * drawH - padY
                        val fullW = (box.right - box.left) * drawW + padX * 2
                        val h = (box.bottom - box.top) * drawH + padY * 2
                        val currentW = (fullW * localProgress).coerceAtLeast(0f)

                        drawRoundRect(
                            color = Color(0x80FFEB3B),
                            topLeft = Offset(left, top),
                            size = Size(currentW, h),
                            cornerRadius = CornerRadius(10f, 10f)
                        )
                        drawRoundRect(
                            color = Color(0xCCFFC107),
                            topLeft = Offset(left, top),
                            size = Size(currentW, h),
                            cornerRadius = CornerRadius(10f, 10f),
                            style = Stroke(width = 3f)
                        )
                    }
                }
            }
        }

        if (baseFailed || detailFailed) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color(0xCC1E1E1E), RoundedCornerShape(20.dp))
                    .padding(start = 16.dp, end = 4.dp)
            ) {
                Text(
                    text = if (baseFailed) "無法載入照片" else "無法載入原始畫質",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(onClick = {
                    baseFailed = false
                    detailFailed = false
                    retryToken++
                }) { Text("重試") }
            }
        }
    }
}
