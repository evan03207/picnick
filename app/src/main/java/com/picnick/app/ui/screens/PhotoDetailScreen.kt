package com.picnick.app.ui.screens

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Intent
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
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.Parameters
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.ui.MediaStoreThumbFetcher
import com.picnick.app.ai.OcrEngine
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.local.PhotoEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private const val MAX_ZOOM_SCALE = 5f
private const val DOUBLE_TAP_SCALE = 2.5f
private const val PAGER_UNLOCK_SCALE_THRESHOLD = 1.05f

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
    onShowMessage: (String) -> Unit = {}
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

    val dismissThresholdPx = remember(density) { with(density) { 120.dp.toPx() } }
    val openInfoThresholdPx = remember(density) { with(density) { 90.dp.toPx() } }

    var showChrome by remember { mutableStateOf(true) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var currentPageScale by remember { mutableFloatStateOf(1f) }
    var isVerticalDragging by remember { mutableStateOf(false) }
    var isDismissing by remember { mutableStateOf(false) }
    var liveVerticalDragY by remember { mutableFloatStateOf(0f) }
    val settleVerticalDragY = remember { Animatable(0f) }
    var containerHeightPx by remember { mutableFloatStateOf(1f) }

    // 切換頁面時重置當前縮放比例，避免鎖死 HorizontalPager
    LaunchedEffect(pagerState.currentPage) {
        currentPageScale = 1f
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
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        event.changes.forEach { it.consume() }
                    }
                }
            }
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = currentPageScale <= PAGER_UNLOCK_SCALE_THRESHOLD && !isVerticalDragging,
            beyondViewportPageCount = 1,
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
                onTap = { showChrome = !showChrome },
                onScaleChanged = { newScale ->
                    if (isCurrentPage) {
                        currentPageScale = newScale
                    }
                },
                onVerticalDragStart = {
                    if (isCurrentPage && !isDismissing) {
                        liveVerticalDragY = settleVerticalDragY.value
                        isVerticalDragging = true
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
                    scope.launch {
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
                    when {
                        releasedY > dismissThresholdPx -> {
                            isDismissing = true
                            scope.launch {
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
                            scope.launch {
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
                            scope.launch {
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
                            onClick = { onFindSameSession(photo) },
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
                                onClick = { onFindSimilar(photo) },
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
                            onClick = { onJumpToTimeline(photo.mediaId) },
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
                        IconButton(onClick = { onToggleFavorite(photo) }) {
                            Icon(
                                imageVector = if (photo.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                contentDescription = "收藏",
                                tint = if (photo.isFavorite) Color(0xFFFF5252) else Color.White
                            )
                        }
                        IconButton(onClick = {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "image/*"
                                putExtra(Intent.EXTRA_STREAM, Uri.parse(photo.contentUri))
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(intent, "分享照片"))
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

    val sheetPhoto = currentPhoto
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
    onTap: () -> Unit,
    onScaleChanged: (Float) -> Unit,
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

    var scale by remember(photo.mediaId) { mutableFloatStateOf(1f) }
    var offset by remember(photo.mediaId) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    val latestScale by rememberUpdatedState(scale)
    val latestOffset by rememberUpdatedState(offset)
    val latestViewportSize by rememberUpdatedState(viewportSize)
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnScaleChanged by rememberUpdatedState(onScaleChanged)
    val latestOnVerticalDragStart by rememberUpdatedState(onVerticalDragStart)
    val latestOnVerticalDragDelta by rememberUpdatedState(onVerticalDragDelta)
    val latestOnVerticalDragCancel by rememberUpdatedState(onVerticalDragCancel)
    val latestOnVerticalDragEnd by rememberUpdatedState(onVerticalDragEnd)

    fun clampOffset(raw: Offset, currentScale: Float): Offset {
        val sz = latestViewportSize
        if (currentScale <= 1f || sz.width == 0 || sz.height == 0) {
            return Offset.Zero
        }
        val maxX = (sz.width * (currentScale - 1f)) / 2f
        val maxY = (sz.height * (currentScale - 1f)) / 2f
        return Offset(
            x = raw.x.coerceIn(-maxX, maxX),
            y = raw.y.coerceIn(-maxY, maxY)
        )
    }

    // 離頁時自動還原至 1x，避免滑回來仍停留在放大狀態
    LaunchedEffect(isCurrentPage, photo.mediaId) {
        if (!isCurrentPage && scale != 1f) {
            scale = 1f
            offset = Offset.Zero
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
                    onDoubleTap = { tapOffset ->
                        if (latestScale > 1.2f) {
                            scale = 1f
                            offset = Offset.Zero
                            latestOnScaleChanged(1f)
                        } else {
                            val sz = latestViewportSize
                            val targetScale = DOUBLE_TAP_SCALE
                            val center = Offset(sz.width / 2f, sz.height / 2f)
                            val rawOffset = (center - tapOffset) * (targetScale - 1f)
                            scale = targetScale
                            offset = clampOffset(rawOffset, targetScale)
                            latestOnScaleChanged(targetScale)
                        }
                    }
                )
            }
            .pointerInput(photo.mediaId) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var gestureLockedVertical = false
                    var gestureLockedHorizontal = false
                    var accumulatedX = 0f
                    var accumulatedY = 0f

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        val pointerCount = pressed.size

                        if (pointerCount >= 2) {
                            // 雙指縮放與平移：若原本有垂直拖曳先取消歸位，不誤觸返回或開資訊頁
                            if (gestureLockedVertical) {
                                gestureLockedVertical = false
                                latestOnVerticalDragCancel()
                            }
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val nextScale = (latestScale * zoomChange).coerceIn(1f, MAX_ZOOM_SCALE)
                            val nextOffset = if (nextScale > 1f) {
                                clampOffset(latestOffset + panChange, nextScale)
                            } else {
                                Offset.Zero
                            }
                            scale = nextScale
                            offset = nextOffset
                            latestOnScaleChanged(nextScale)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } else if (pointerCount == 1) {
                            val change = pressed.first()
                            val delta = change.positionChange()
                            if (latestScale > PAGER_UNLOCK_SCALE_THRESHOLD) {
                                // 放大狀態下單指平移，完全不讓 HorizontalPager 搶事件
                                val nextOffset = clampOffset(latestOffset + delta, latestScale)
                                offset = nextOffset
                                if (change.positionChanged()) change.consume()
                            } else {
                                // 未放大狀態：依滑動方向決定交給 HorizontalPager（水平）或垂直拖曳（關閉/開資訊）
                                if (!gestureLockedVertical && !gestureLockedHorizontal) {
                                    accumulatedX += delta.x
                                    accumulatedY += delta.y
                                    if (abs(accumulatedY) > touchSlop && abs(accumulatedY) > abs(accumulatedX) * 1.15f) {
                                        gestureLockedVertical = true
                                        latestOnVerticalDragStart()
                                        latestOnVerticalDragDelta(accumulatedY)
                                        change.consume()
                                    } else if (abs(accumulatedX) > touchSlop && abs(accumulatedX) > abs(accumulatedY)) {
                                        gestureLockedHorizontal = true
                                    }
                                } else if (gestureLockedVertical) {
                                    latestOnVerticalDragDelta(delta.y)
                                    if (change.positionChanged()) change.consume()
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })

                    if (gestureLockedVertical) {
                        latestOnVerticalDragEnd()
                    }
                    if (latestScale <= 1.01f) {
                        scale = 1f
                        offset = Offset.Zero
                        latestOnScaleChanged(1f)
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val context = LocalContext.current
        val detailRequest = remember(
            photo.mediaId,
            photo.mediaInstanceId,
            photo.contentVersion,
            photo.contentUri
        ) {
            ImageRequest.Builder(context)
                .data(photo.contentUri)
                .memoryCacheKey(
                    MediaStoreThumbFetcher.detailMemoryKey(
                        photo.mediaId,
                        photo.mediaInstanceId,
                        photo.contentVersion
                    )
                )
                .parameters(
                    Parameters.Builder()
                        .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, photo.mediaInstanceId)
                        .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, photo.contentVersion)
                        .build()
                )
                .build()
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        ) {
            AsyncImage(
                model = detailRequest,
                contentDescription = photo.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )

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
    }
}
