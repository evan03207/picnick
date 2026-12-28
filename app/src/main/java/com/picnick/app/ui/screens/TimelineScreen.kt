package com.picnick.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import android.util.LruCache
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.Parameters
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.MediaStoreThumbFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val UNIFIED_THUMB_PX = 256
private const val DETAIL_THUMB_PX = 800

internal enum class GroupingGranularity(val label: String) {
    DAY("日"),
    MONTH("月"),
    YEAR("年");

    companion object {
        fun fromColumns(columns: Int): GroupingGranularity = when {
            columns <= 2 -> DAY
            columns <= 5 -> MONTH
            else -> YEAR
        }
    }
}

internal sealed interface TimelineGridItem {
    val key: String
    data class Header(
        override val key: String,
        val title: String,
        val year: Int,
        val month: Int
    ) : TimelineGridItem
    data class Photo(
        override val key: String,
        val row: TimelinePhotoRow,
        val year: Int,
        val month: Int
    ) : TimelineGridItem
}

private data class GroupedGridData(
    val granularity: GroupingGranularity,
    val items: List<TimelineGridItem>
)

private data class PendingAnchor(
    val mediaId: Long,
    val screenY: Float,
    val pivotY: Float
)

/** 輕量 3 槽分組結果快取（日／月／年各留一份），使用完整內容 64-bit 雜湊防中間換圖碰撞 */
internal object TimelineGroupCache {
    private val cache = LruCache<String, List<TimelineGridItem>>(3)

    fun key(photos: List<TimelinePhotoRow>, granularity: GroupingGranularity): String {
        var h = 1125899906842597L
        for (p in photos) {
            h = h * 31L + p.mediaId
            h = h * 31L + p.mediaInstanceId
            h = h * 31L + p.contentVersion
            h = h * 31L + p.dateTakenMillis
            h = h * 31L + (if (p.isFavorite) 1L else 0L)
        }
        return "${granularity.name}_${photos.size}_$h"
    }

    fun get(key: String): List<TimelineGridItem>? = synchronized(cache) { cache.get(key) }

    fun put(key: String, items: List<TimelineGridItem>) {
        synchronized(cache) { cache.put(key, items) }
    }

    fun clear() {
        synchronized(cache) { cache.evictAll() }
    }
}

@Composable
fun TimelineScreen(
    photos: List<TimelinePhotoRow>,
    jumpToMediaId: Long? = null,
    onJumpConsumed: () -> Unit = {},
    onPhotoClick: (mediaId: Long, orderedIds: List<Long>) -> Unit
) {
    if (photos.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("尚未掃描到照片", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    val context = LocalContext.current
    val density = LocalDensity.current
    var continuousColumns by remember { mutableFloatStateOf(3f) }
    var isPinching by remember { mutableStateOf(false) }
    var settleTrigger by remember { mutableIntStateOf(0) }
    var pendingAnchor by remember { mutableStateOf<PendingAnchor?>(null) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var originX by remember { mutableFloatStateOf(0.5f) }
    var originY by remember { mutableFloatStateOf(0.5f) }
    val gridState = rememberLazyGridState()

    val activeColumns = ceil(continuousColumns).toInt().coerceIn(1, 8)
    val visualScale = (activeColumns.toFloat() / continuousColumns).coerceAtLeast(1f)
    val groupingGranularity = GroupingGranularity.fromColumns(activeColumns)

    val orderedPhotoIds = remember(photos) { photos.map { it.mediaId } }

    // 放開雙指後平滑收斂至最近整數欄數（不回彈至捏合前狀態）
    LaunchedEffect(isPinching, settleTrigger) {
        if (isPinching || settleTrigger == 0) return@LaunchedEffect
        val start = continuousColumns
        val target = start.roundToInt().coerceIn(1, 8).toFloat()
        if (abs(start - target) > 0.001f) {
            val anim = Animatable(start)
            anim.animateTo(
                targetValue = target,
                animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing)
            ) {
                val prevCols = ceil(continuousColumns).toInt().coerceIn(1, 8)
                val nextCols = ceil(value).toInt().coerceIn(1, 8)
                if (nextCols != prevCols && pendingAnchor == null) {
                    val visible = gridState.layoutInfo.visibleItemsInfo
                    val hit = visible.firstOrNull { (it.key as? String)?.startsWith("photo_") == true }
                    val mediaId = (hit?.key as? String)?.removePrefix("photo_")?.toLongOrNull()
                    if (hit != null && mediaId != null) {
                        val prevScale = (prevCols.toFloat() / continuousColumns).coerceAtLeast(1f)
                        val pivotY = originY * containerSize.height.toFloat()
                        val screenY = pivotY + (hit.offset.y - pivotY) * prevScale
                        pendingAnchor = PendingAnchor(mediaId = mediaId, screenY = screenY, pivotY = pivotY)
                    }
                }
                continuousColumns = value
            }
        }
        continuousColumns = target
    }

    // 僅依 photos 與 groupingGranularity 分組並透過 3 槽快取命中秒開（同粒度欄數切換如 4 <-> 3 不重建列表）
    val cacheKey = remember(photos, groupingGranularity) {
        TimelineGroupCache.key(photos, groupingGranularity)
    }
    val cachedItems = remember(cacheKey) { TimelineGroupCache.get(cacheKey) }
    val groupedData by produceState(
        initialValue = GroupedGridData(
            granularity = groupingGranularity,
            items = cachedItems ?: emptyList()
        ),
        key1 = cacheKey
    ) {
        val hit = TimelineGroupCache.get(cacheKey)
        if (hit != null) {
            value = GroupedGridData(granularity = groupingGranularity, items = hit)
            return@produceState
        }
        val built = withContext(Dispatchers.Default) {
            buildGroupedItems(photos, groupingGranularity)
        }
        TimelineGroupCache.put(cacheKey, built)
        value = GroupedGridData(granularity = groupingGranularity, items = built)
    }
    val gridItems = groupedData.items

    // T1：單一速度／拖曳狀態機與有界可取消預載器（可見格與預載器共用 loadState）
    val imageLoader = remember(context) { context.imageLoader }
    val velocityMachine = remember { TimelineVelocityStateMachine() }
    val prefetchController = remember { TimelinePrefetchController() }
    var loadState by remember { mutableStateOf(TimelineLoadState.SETTLED) }
    var pendingScrubScrollApply by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            prefetchController.disposeAll()
            velocityMachine.resetToSettled()
        }
    }

    // 垂直捲動軸拖曳／點擊狀態
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    var showScrubber by remember { mutableStateOf(false) }
    var scrubInteractionToken by remember { mutableIntStateOf(0) }
    var scrubSeq by remember { mutableIntStateOf(0) }
    var scrubRequest by remember { mutableStateOf<Pair<Float, Int>?>(null) }

    fun emitScrub(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        scrubFraction = clamped
        scrubSeq++
        pendingScrubScrollApply = true
        loadState = velocityMachine.onScrubbingChanged(isScrubbing = true, pendingScrubScrollApply = true)
        prefetchController.disposeAll()
        scrubRequest = clamped to scrubSeq
    }

    LaunchedEffect(isScrubbing, pendingScrubScrollApply) {
        val next = velocityMachine.onScrubbingChanged(isScrubbing, pendingScrubScrollApply)
        loadState = next
        if (next.memoryOnlyVisible) {
            prefetchController.disposeAll()
        }
        if (!isScrubbing && !pendingScrubScrollApply && velocityMachine.needsSettleDelay) {
            delay(velocityMachine.settleDelayMs)
            loadState = velocityMachine.onSettleDelayElapsed(
                isScrollInProgress = gridState.isScrollInProgress,
                isScrubbing = isScrubbing
            )
        }
    }

    LaunchedEffect(gridState, gridItems, activeColumns) {
        snapshotFlow {
            val layoutInfo = gridState.layoutInfo
            val visibleCount = layoutInfo.visibleItemsInfo.size
            val lastIdx = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            intArrayOf(
                gridState.firstVisibleItemIndex,
                gridState.firstVisibleItemScrollOffset,
                visibleCount,
                lastIdx,
                if (gridState.isScrollInProgress) 1 else 0
            )
        }.collectLatest { sample ->
            val firstIdx = sample[0]
            val firstOffset = sample[1]
            val visibleCount = sample[2]
            val lastIdx = sample[3]
            val scrolling = sample[4] == 1

            val next = velocityMachine.onScrollSample(
                firstVisibleIndex = firstIdx,
                firstVisibleOffsetPx = firstOffset,
                visibleItemCount = visibleCount,
                totalItemCount = gridItems.size,
                activeColumns = activeColumns,
                viewportHeightPx = containerSize.height,
                isScrollInProgress = scrolling,
                isScrubbing = isScrubbing,
                pendingScrubScrollApply = pendingScrubScrollApply
            )
            loadState = next
            val targetPx = if (activeColumns == 1) DETAIL_THUMB_PX else UNIFIED_THUMB_PX
            if (next.memoryOnlyVisible) {
                prefetchController.disposeAll()
            } else {
                prefetchController.updateWindow(
                    state = next,
                    items = gridItems,
                    firstVisibleIndex = firstIdx,
                    lastVisibleIndex = lastIdx,
                    direction = velocityMachine.lastDirection,
                    targetPx = targetPx
                ) { row, key, onResult ->
                    val req = ImageRequest.Builder(context)
                        .data(row.contentUri)
                        .size(key.targetPx)
                        .memoryCacheKey(
                            MediaStoreThumbFetcher.memoryKey(
                                key.targetPx,
                                row.mediaId,
                                row.mediaInstanceId,
                                row.contentVersion
                            )
                        )
                        .parameters(
                            Parameters.Builder()
                                .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, row.mediaInstanceId)
                                .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, row.contentVersion)
                                .build()
                        )
                        .listener(
                            onSuccess = { _, _ -> onResult(true) },
                            onError = { _, _ -> onResult(false) },
                            onCancel = { onResult(false) }
                        )
                        .crossfade(false)
                        .build()
                    imageLoader.enqueue(req)
                }
            }

            if (!scrolling && !isScrubbing && !pendingScrubScrollApply && velocityMachine.needsSettleDelay) {
                delay(velocityMachine.settleDelayMs)
                val settled = velocityMachine.onSettleDelayElapsed(
                    isScrollInProgress = gridState.isScrollInProgress,
                    isScrubbing = isScrubbing
                )
                loadState = settled
                if (!settled.memoryOnlyVisible && gridItems.isNotEmpty()) {
                    val visLast = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: lastIdx
                    prefetchController.updateWindow(
                        state = settled,
                        items = gridItems,
                        firstVisibleIndex = gridState.firstVisibleItemIndex,
                        lastVisibleIndex = visLast,
                        direction = velocityMachine.lastDirection,
                        targetPx = targetPx
                    ) { row, key, onResult ->
                        val req = ImageRequest.Builder(context)
                            .data(row.contentUri)
                            .size(key.targetPx)
                            .memoryCacheKey(
                                MediaStoreThumbFetcher.memoryKey(
                                    key.targetPx,
                                    row.mediaId,
                                    row.mediaInstanceId,
                                    row.contentVersion
                                )
                            )
                            .parameters(
                                Parameters.Builder()
                                    .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, row.mediaInstanceId)
                                    .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, row.contentVersion)
                                    .build()
                            )
                            .listener(
                                onSuccess = { _, _ -> onResult(true) },
                                onError = { _, _ -> onResult(false) },
                                onCancel = { onResult(false) }
                            )
                            .crossfade(false)
                            .build()
                        imageLoader.enqueue(req)
                    }
                }
            }
        }
    }

    val latestContainerSize by rememberUpdatedState(containerSize)

    // 計算目前捲動頂端照片所屬的「yyyy 年 M 月」與垂直捲動比例
    val currentBubbleInfo by remember {
        derivedStateOf {
            val layoutInfo = gridState.layoutInfo
            val visible = layoutInfo.visibleItemsInfo
            val items = groupedData.items
            if (visible.isEmpty() || items.isEmpty()) return@derivedStateOf null

            val firstInfo = visible.firstOrNull { info ->
                val idx = info.index
                idx in items.indices && items[idx] is TimelineGridItem.Photo
            } ?: visible.firstOrNull { it.index in items.indices }
                ?: return@derivedStateOf null

            val label = when (val item = items[firstInfo.index]) {
                is TimelineGridItem.Photo -> "${item.year} 年 ${item.month} 月"
                is TimelineGridItem.Header -> "${item.year} 年 ${item.month} 月"
            }
            val total = layoutInfo.totalItemsCount.coerceAtLeast(1)
            val maxFirstIndex = (total - visible.size).coerceAtLeast(1)
            val fraction = (gridState.firstVisibleItemIndex.toFloat() / maxFirstIndex.toFloat()).coerceIn(0f, 1f)
            label to fraction
        }
    }

    val canScroll by remember {
        derivedStateOf { gridState.canScrollForward || gridState.canScrollBackward }
    }

    LaunchedEffect(gridState) {
        snapshotFlow { scrubRequest }
            .collectLatest { req ->
                val frac = req?.first ?: return@collectLatest
                val layoutInfo = gridState.layoutInfo
                val visible = layoutInfo.visibleItemsInfo
                val total = layoutInfo.totalItemsCount
                if (total > 0) {
                    val maxFirstIndex = (total - visible.size).coerceAtLeast(1)
                    val targetIndex = (frac * maxFirstIndex).roundToInt().coerceIn(0, maxFirstIndex)
                    gridState.scrollToItem(targetIndex)
                }
                pendingScrubScrollApply = false
            }
    }

    // 捲動或拖曳捲軸時顯示滑塊與年月氣泡，結束後保留 1200ms 才淡出
    LaunchedEffect(gridState.isScrollInProgress, isScrubbing, scrubInteractionToken) {
        if (gridState.isScrollInProgress || isScrubbing) {
            showScrubber = true
        } else if (showScrubber) {
            delay(1200)
            showScrubber = false
        }
    }

    // 欄數變更時將雙指中心照片鎖回原螢幕位置（同粒度不需等 gridItems 重建）
    LaunchedEffect(activeColumns, groupedData, pendingAnchor) {
        val anchor = pendingAnchor ?: return@LaunchedEffect
        if (groupedData.granularity != groupingGranularity || groupedData.items.isEmpty()) {
            return@LaunchedEffect
        }
        val targetIdx = groupedData.items.indexOfFirst { it.key == "photo_${anchor.mediaId}" }
        if (targetIdx >= 0) {
            val currentScale = (activeColumns.toFloat() / continuousColumns).coerceAtLeast(1f)
            val desiredLayoutY = anchor.pivotY + (anchor.screenY - anchor.pivotY) / currentScale
            gridState.scrollToItem(index = targetIdx, scrollOffset = -desiredLayoutY.roundToInt())
        }
        pendingAnchor = null
    }

    // 從照片詳情頁「定位時間軸」跳轉至此
    LaunchedEffect(groupedData, jumpToMediaId) {
        val targetId = jumpToMediaId ?: return@LaunchedEffect
        if (groupedData.items.isEmpty()) return@LaunchedEffect
        val targetIdx = groupedData.items.indexOfFirst { it.key == "photo_$targetId" }
        if (targetIdx >= 0) {
            gridState.scrollToItem(index = targetIdx)
        }
        onJumpConsumed()
    }

    val gridSpacing = if (activeColumns >= 6) 1.dp else 2.dp
    val bubbleTopMargin = 16.dp
    val bubbleBottomReserve = 108.dp
    val thumbHeight = 42.dp
    val bubbleTopMarginPx = remember(density) { with(density) { bubbleTopMargin.toPx() } }
    val thumbHeightPx = remember(density) { with(density) { thumbHeight.toPx() } }
    var trackHeightPx by remember { mutableFloatStateOf(1f) }
    var bubbleHeightPx by remember { mutableIntStateOf(0) }
    val usableTravelPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)

    val latestUsableTravelPx by rememberUpdatedState(usableTravelPx)
    val latestThumbHeightPx by rememberUpdatedState(thumbHeightPx)

    fun fractionForTrackY(y: Float): Float =
        ((y - latestThumbHeightPx / 2f) / latestUsableTravelPx).coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var pinchingNow = false

                    fun resolveAnchor(
                        centroid: Offset,
                        currentScale: Float,
                        pivotX: Float,
                        pivotY: Float
                    ): PendingAnchor? {
                        val visible = gridState.layoutInfo.visibleItemsInfo
                        val unscaledX = (pivotX + (centroid.x - pivotX) / currentScale).toInt()
                        val unscaledY = (pivotY + (centroid.y - pivotY) / currentScale).toInt()
                        val hit = visible.firstOrNull { info ->
                            val keyStr = info.key as? String ?: return@firstOrNull false
                            keyStr.startsWith("photo_") &&
                                unscaledY in info.offset.y..(info.offset.y + info.size.height) &&
                                unscaledX in info.offset.x..(info.offset.x + info.size.width)
                        } ?: visible.firstOrNull { (it.key as? String)?.startsWith("photo_") == true }

                        val hitKey = hit?.key as? String
                        val mediaId = hitKey?.removePrefix("photo_")?.toLongOrNull() ?: return null
                        val screenY = pivotY + (hit.offset.y - pivotY) * currentScale
                        return PendingAnchor(mediaId = mediaId, screenY = screenY, pivotY = pivotY)
                    }

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            val centroid = event.calculateCentroid(useCurrent = true)
                            val sz = latestContainerSize
                            if (!pinchingNow) {
                                pinchingNow = true
                                isPinching = true
                                if (sz.width > 0 && sz.height > 0) {
                                    originX = (centroid.x / sz.width).coerceIn(0f, 1f)
                                    originY = (centroid.y / sz.height).coerceIn(0f, 1f)
                                }
                            }

                            val zoomChange = event.calculateZoom()
                            event.changes.forEach { it.consume() }

                            val prevCont = continuousColumns
                            val nextCont = (prevCont / zoomChange).coerceIn(1f, 8f)
                            val prevActive = ceil(prevCont).toInt().coerceIn(1, 8)
                            val nextActive = ceil(nextCont).toInt().coerceIn(1, 8)

                            if (nextActive != prevActive && pendingAnchor == null) {
                                val prevScale = (prevActive.toFloat() / prevCont).coerceAtLeast(1f)
                                val pivotX = originX * sz.width.toFloat()
                                val pivotY = originY * sz.height.toFloat()
                                pendingAnchor = resolveAnchor(centroid, prevScale, pivotX, pivotY)
                            }
                            continuousColumns = nextCont
                        } else if (pinchingNow) {
                            pinchingNow = false
                            isPinching = false
                            settleTrigger++
                        }
                    } while (event.changes.any { it.pressed })

                    if (pinchingNow) {
                        pinchingNow = false
                        isPinching = false
                        settleTrigger++
                    }
                }
            }
    ) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(activeColumns),
            contentPadding = PaddingValues(
                start = if (activeColumns == 1) 8.dp else 3.dp,
                end = if (activeColumns == 1) 8.dp else 3.dp,
                top = 3.dp,
                bottom = 72.dp
            ),
            horizontalArrangement = Arrangement.spacedBy(gridSpacing),
            verticalArrangement = Arrangement.spacedBy(if (activeColumns == 1) 8.dp else gridSpacing),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = visualScale
                    scaleY = visualScale
                    transformOrigin = TransformOrigin(originX, originY)
                }
        ) {
            items(
                count = gridItems.size,
                key = { idx -> gridItems[idx].key },
                contentType = { idx ->
                    when {
                        gridItems[idx] is TimelineGridItem.Header -> "header_${groupingGranularity.name}"
                        activeColumns == 1 -> "photo_detail"
                        else -> "photo_grid"
                    }
                },
                span = { idx ->
                    if (gridItems[idx] is TimelineGridItem.Header) {
                        GridItemSpan(maxLineSpan)
                    } else {
                        GridItemSpan(1)
                    }
                }
            ) { idx ->
                when (val item = gridItems[idx]) {
                    is TimelineGridItem.Header -> {
                        Text(
                            text = item.title,
                            style = when {
                                activeColumns <= 2 -> MaterialTheme.typography.titleMedium
                                activeColumns == 3 -> MaterialTheme.typography.titleSmall
                                activeColumns <= 5 -> MaterialTheme.typography.labelLarge
                                else -> MaterialTheme.typography.titleLarge
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                    is TimelineGridItem.Photo -> {
                        val photo = item.row
                        val isSingleColumn = activeColumns == 1
                        // 2..8 欄統一固定 256px 縮圖鍵值，切欄數命中同一份記憶體快取；1 欄大圖用 800px
                        val targetPx = if (isSingleColumn) DETAIL_THUMB_PX else UNIFIED_THUMB_PX
                        val memoryOnly = loadState.memoryOnlyVisible
                        val request = remember(
                            photo.mediaId,
                            photo.mediaInstanceId,
                            photo.contentVersion,
                            photo.contentUri,
                            targetPx,
                            memoryOnly
                        ) {
                            prefetchController.recordVisibleRequest(memoryOnly)
                            ImageRequest.Builder(context)
                                .data(photo.contentUri)
                                .size(targetPx)
                                .memoryCacheKey(
                                    MediaStoreThumbFetcher.memoryKey(
                                        targetPx,
                                        photo.mediaId,
                                        photo.mediaInstanceId,
                                        photo.contentVersion
                                    )
                                )
                                .apply {
                                    if (memoryOnly) {
                                        diskCachePolicy(CachePolicy.DISABLED)
                                        networkCachePolicy(CachePolicy.DISABLED)
                                    }
                                }
                                .parameters(
                                    Parameters.Builder()
                                        .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, photo.mediaInstanceId)
                                        .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, photo.contentVersion)
                                        .set(MediaStoreThumbFetcher.PARAM_MEMORY_ONLY, memoryOnly)
                                        .build()
                                )
                                .crossfade(false)
                                .build()
                        }
                        if (isSingleColumn) {
                            val rawRatio = if (photo.width > 0 && photo.height > 0) {
                                photo.width.toFloat() / photo.height.toFloat()
                            } else {
                                4f / 3f
                            }
                            val isExtremeAspect = rawRatio < 0.35f || rawRatio > 3.0f
                            val ratio = rawRatio.coerceIn(0.35f, 3.0f)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(ratio)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                                    .clickable { onPhotoClick(photo.mediaId, orderedPhotoIds) },
                                contentAlignment = Alignment.Center
                            ) {
                                AsyncImage(
                                    model = request,
                                    contentDescription = photo.displayName,
                                    contentScale = if (isExtremeAspect) ContentScale.Crop else ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                                if (photo.isFavorite) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(10.dp)
                                            .size(28.dp)
                                            .background(Color(0x66000000), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Favorite,
                                            contentDescription = "已收藏",
                                            tint = Color(0xFFFF5252),
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                                    .clickable { onPhotoClick(photo.mediaId, orderedPhotoIds) }
                            ) {
                                AsyncImage(
                                    model = request,
                                    contentDescription = photo.displayName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                                if (photo.isFavorite && activeColumns <= 3) {
                                    Icon(
                                        imageVector = Icons.Default.Favorite,
                                        contentDescription = "已收藏",
                                        tint = Color(0xFFFF5252),
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(4.dp)
                                            .size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val bubbleInfo = currentBubbleInfo
        val displayFraction = if (isScrubbing) scrubFraction else (bubbleInfo?.second ?: 0f)

        // 右側互動式垂直捲動軌道（避開右下角尺度膠囊）
        if (canScroll && bubbleInfo != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = bubbleTopMargin, bottom = bubbleBottomReserve)
                    .width(36.dp)
                    .fillMaxHeight()
                    .onSizeChanged { trackHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = { offset ->
                                isScrubbing = true
                                showScrubber = true
                                scrubInteractionToken++
                                val frac = ((offset.y - latestThumbHeightPx / 2f) / latestUsableTravelPx).coerceIn(0f, 1f)
                                emitScrub(frac)
                            },
                            onVerticalDrag = { change, _ ->
                                change.consume()
                                val frac = ((change.position.y - latestThumbHeightPx / 2f) / latestUsableTravelPx).coerceIn(0f, 1f)
                                emitScrub(frac)
                            },
                            onDragEnd = {
                                isScrubbing = false
                                scrubInteractionToken++
                            },
                            onDragCancel = {
                                isScrubbing = false
                                scrubInteractionToken++
                            }
                        )
                    }
            ) {
                AnimatedVisibility(
                    visible = showScrubber || isScrubbing,
                    enter = fadeIn(tween(120)),
                    exit = fadeOut(tween(260)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTapGestures { offset ->
                                    showScrubber = true
                                    scrubInteractionToken++
                                    emitScrub(fractionForTrackY(offset.y))
                                }
                            }
                    ) {
                        // 細軌道導引線
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 11.dp)
                                .width(2.dp)
                                .fillMaxHeight()
                                .background(Color(0x33888888), RoundedCornerShape(1.dp))
                        )

                        // 可拖曳握把滑塊
                        Surface(
                            color = if (isScrubbing) MaterialTheme.colorScheme.primary else Color(0xD91E1E1E),
                            shape = RoundedCornerShape(14.dp),
                            shadowElevation = 4.dp,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(end = 4.dp)
                                .offset {
                                    IntOffset(0, (usableTravelPx * displayFraction).roundToInt())
                                }
                                .width(22.dp)
                                .height(thumbHeight)
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)
                            ) {
                                repeat(3) {
                                    Box(
                                        modifier = Modifier
                                            .width(10.dp)
                                            .height(2.dp)
                                            .background(Color.White.copy(alpha = 0.9f), RoundedCornerShape(1.dp))
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 配對於滑塊左側同一垂直位置的年月氣泡
        AnimatedVisibility(
            visible = (showScrubber || isScrubbing) && canScroll && bubbleInfo != null,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(260)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = 44.dp)
                .onSizeChanged { bubbleHeightPx = it.height }
                .offset {
                    val thumbCenterY = bubbleTopMarginPx + usableTravelPx * displayFraction + thumbHeightPx / 2f
                    val maxBubbleTop = (bubbleTopMarginPx + trackHeightPx - bubbleHeightPx).coerceAtLeast(bubbleTopMarginPx)
                    val bubbleY = (thumbCenterY - bubbleHeightPx / 2f).coerceIn(bubbleTopMarginPx, maxBubbleTop)
                    IntOffset(0, bubbleY.roundToInt())
                }
        ) {
            if (bubbleInfo != null) {
                Surface(
                    color = Color(0xD91E1E1E),
                    shape = RoundedCornerShape(16.dp),
                    shadowElevation = 4.dp
                ) {
                    Text(
                        text = bubbleInfo.first,
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // 右下角尺度指示膠囊（捏合時即時更新，亦可點擊依序循環切換）
        Surface(
            color = Color(0xCC1E1E1E),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .clickable {
                    val nextCols = when (activeColumns) {
                        8 -> 4
                        6, 7 -> 4
                        4, 5 -> 3
                        3 -> 2
                        2 -> 1
                        else -> 8
                    }
                    val visible = gridState.layoutInfo.visibleItemsInfo
                    val hit = visible.firstOrNull { (it.key as? String)?.startsWith("photo_") == true }
                    val mediaId = (hit?.key as? String)?.removePrefix("photo_")?.toLongOrNull()
                    if (hit != null && mediaId != null) {
                        val pivotY = containerSize.height.toFloat() * 0.5f
                        val screenY = pivotY + (hit.offset.y - pivotY) * visualScale
                        pendingAnchor = PendingAnchor(mediaId = mediaId, screenY = screenY, pivotY = pivotY)
                    }
                    isPinching = false
                    settleTrigger = 0
                    continuousColumns = nextCols.toFloat()
                }
        ) {
            Text(
                text = "${groupingGranularity.label}檢視 · ${activeColumns} 欄",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
}

private fun buildGroupedItems(
    photos: List<TimelinePhotoRow>,
    granularity: GroupingGranularity
): List<TimelineGridItem> {
    if (photos.isEmpty()) return emptyList()
    val cal = Calendar.getInstance()
    val buckets = LinkedHashMap<Int, MutableList<Triple<TimelinePhotoRow, Int, Int>>>()

    for (p in photos) {
        cal.timeInMillis = p.dateTakenMillis
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val bucketKey = when (granularity) {
            GroupingGranularity.DAY -> year * 10000 + month * 100 + day
            GroupingGranularity.MONTH -> year * 100 + month
            GroupingGranularity.YEAR -> year
        }
        buckets.getOrPut(bucketKey) { mutableListOf() }.add(Triple(p, year, month))
    }

    val out = ArrayList<TimelineGridItem>(photos.size + buckets.size)
    for ((k, list) in buckets) {
        val sample = list.first()
        val title = when (granularity) {
            GroupingGranularity.DAY -> {
                val y = k / 10000
                val m = (k / 100) % 100
                val d = k % 100
                "$y 年 $m 月 $d 日（${list.size}）"
            }
            GroupingGranularity.MONTH -> {
                val y = k / 100
                val m = k % 100
                "$y 年 $m 月（${list.size}）"
            }
            GroupingGranularity.YEAR -> "$k 年（${list.size}）"
        }
        out.add(
            TimelineGridItem.Header(
                key = "header_${granularity.name}_$k",
                title = title,
                year = sample.second,
                month = sample.third
            )
        )
        for ((p, y, m) in list) {
            out.add(TimelineGridItem.Photo(key = "photo_${p.mediaId}", row = p, year = y, month = m))
        }
    }
    return out
}
