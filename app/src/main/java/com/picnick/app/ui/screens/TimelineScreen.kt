package com.picnick.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.data.local.TimelinePhotoRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Calendar
import kotlin.math.roundToInt

private const val UNIFIED_THUMB_PX = 256
private const val DETAIL_THUMB_PX = 800

enum class TimelineScale(
    val columns: Int,
    val label: String
) {
    DETAIL(1, "大圖"),
    DAY(2, "日"),
    MONTH(3, "月"),
    COMPACT_MONTH(4, "密月"),
    YEAR(8, "年");

    fun zoomIn(): TimelineScale = when (this) {
        YEAR -> COMPACT_MONTH
        COMPACT_MONTH -> MONTH
        MONTH -> DAY
        DAY -> DETAIL
        DETAIL -> DETAIL
    }

    fun zoomOut(): TimelineScale = when (this) {
        DETAIL -> DAY
        DAY -> MONTH
        MONTH -> COMPACT_MONTH
        COMPACT_MONTH -> YEAR
        YEAR -> YEAR
    }

    fun nextCycle(): TimelineScale = when (this) {
        DETAIL -> DAY
        DAY -> MONTH
        MONTH -> COMPACT_MONTH
        COMPACT_MONTH -> YEAR
        YEAR -> DETAIL
    }
}

private sealed interface TimelineGridItem {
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

private data class PendingAnchor(
    val mediaId: Long,
    val screenOffsetY: Int
)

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
    var scale by remember { mutableStateOf(TimelineScale.MONTH) }
    var pendingAnchor by remember { mutableStateOf<PendingAnchor?>(null) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var originX by remember { mutableFloatStateOf(0.5f) }
    var originY by remember { mutableFloatStateOf(0.5f) }
    var isPinching by remember { mutableStateOf(false) }
    var liveZoom by remember { mutableFloatStateOf(1f) }
    val gridState = rememberLazyGridState()

    val orderedPhotoIds = remember(photos) { photos.map { it.mediaId } }

    val animatedResetZoom by animateFloatAsState(
        targetValue = if (isPinching) liveZoom else 1f,
        animationSpec = tween(durationMillis = if (isPinching) 0 else 140),
        label = "timeline_zoom_reset"
    )

    // 於背景執行緒使用純整數年月日分組，避免主執行緒 SimpleDateFormat 造成掉幀
    val gridItems by produceState<List<TimelineGridItem>>(initialValue = emptyList(), key1 = photos, key2 = scale) {
        value = withContext(Dispatchers.Default) {
            buildGroupedItems(photos, scale)
        }
    }

    val latestScale by rememberUpdatedState(scale)
    val latestContainerSize by rememberUpdatedState(containerSize)

    // 計算目前捲動頂端照片所屬的「yyyy 年 M 月」與垂直捲動比例
    val currentBubbleInfo by remember {
        derivedStateOf {
            val layoutInfo = gridState.layoutInfo
            val visible = layoutInfo.visibleItemsInfo
            if (visible.isEmpty() || gridItems.isEmpty()) return@derivedStateOf null

            val firstInfo = visible.firstOrNull { info ->
                val idx = info.index
                idx in gridItems.indices && gridItems[idx] is TimelineGridItem.Photo
            } ?: visible.firstOrNull { it.index in gridItems.indices }
                ?: return@derivedStateOf null

            val label = when (val item = gridItems[firstInfo.index]) {
                is TimelineGridItem.Photo -> "${item.year} 年 ${item.month} 月"
                is TimelineGridItem.Header -> "${item.year} 年 ${item.month} 月"
            }
            val total = layoutInfo.totalItemsCount.coerceAtLeast(1)
            val maxFirstIndex = (total - visible.size).coerceAtLeast(1)
            val fraction = (gridState.firstVisibleItemIndex.toFloat() / maxFirstIndex.toFloat()).coerceIn(0f, 1f)
            label to fraction
        }
    }

    // 捲動時顯示右側年月指示氣泡，停止捲動約 900ms 後淡出
    var showDateBubble by remember { mutableStateOf(false) }
    LaunchedEffect(gridState.isScrollInProgress) {
        if (gridState.isScrollInProgress) {
            showDateBubble = true
        } else if (showDateBubble) {
            delay(900)
            showDateBubble = false
        }
    }

    // 切換尺度後，將原本雙指中心那張照片精準鎖回原本的螢幕垂直位置
    LaunchedEffect(gridItems, pendingAnchor) {
        val anchor = pendingAnchor ?: return@LaunchedEffect
        val targetKey = "photo_${anchor.mediaId}"
        val targetIdx = gridItems.indexOfFirst { it.key == targetKey }
        if (targetIdx >= 0) {
            gridState.scrollToItem(index = targetIdx, scrollOffset = -anchor.screenOffsetY)
            pendingAnchor = null
            liveZoom = 1f
        }
    }

    // 從照片詳情頁「定位時間軸」跳轉至此
    LaunchedEffect(gridItems, jumpToMediaId) {
        val targetId = jumpToMediaId ?: return@LaunchedEffect
        if (gridItems.isEmpty()) return@LaunchedEffect
        val targetIdx = gridItems.indexOfFirst { it.key == "photo_$targetId" }
        if (targetIdx >= 0) {
            gridState.scrollToItem(index = targetIdx)
        }
        onJumpConsumed()
    }

    val gridSpacing = if (scale == TimelineScale.YEAR) 1.dp else 2.dp
    val bubbleTopMarginPx = remember(density) { with(density) { 16.dp.toPx() } }
    val bubbleBottomReservePx = remember(density) { with(density) { 108.dp.toPx() } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var cumulativeZoom = 1f
                    var pinchingNow = false
                    var anchorItem: PendingAnchor? = null
                    // 防連跳：單次雙指手勢同方向最多切換 1 級，需放手或反向才能再切
                    var lastSwitchDirection = 0

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            val centroid = event.calculateCentroid(useCurrent = true)
                            fun resolveAnchor(c: androidx.compose.ui.geometry.Offset): PendingAnchor? {
                                val visible = gridState.layoutInfo.visibleItemsInfo
                                val hit = visible.firstOrNull { info ->
                                    val keyStr = info.key as? String ?: return@firstOrNull false
                                    keyStr.startsWith("photo_") &&
                                        c.y.toInt() in info.offset.y..(info.offset.y + info.size.height) &&
                                        c.x.toInt() in info.offset.x..(info.offset.x + info.size.width)
                                } ?: visible.firstOrNull { (it.key as? String)?.startsWith("photo_") == true }

                                val hitKey = hit?.key as? String
                                val mediaId = hitKey?.removePrefix("photo_")?.toLongOrNull() ?: return null
                                return PendingAnchor(mediaId = mediaId, screenOffsetY = hit.offset.y)
                            }

                            if (!pinchingNow) {
                                pinchingNow = true
                                isPinching = true
                                val sz = latestContainerSize
                                if (sz.width > 0 && sz.height > 0) {
                                    originX = (centroid.x / sz.width).coerceIn(0f, 1f)
                                    originY = (centroid.y / sz.height).coerceIn(0f, 1f)
                                }
                                anchorItem = resolveAnchor(centroid)
                            }

                            val zoomChange = event.calculateZoom()
                            cumulativeZoom = (cumulativeZoom * zoomChange).coerceIn(0.65f, 1.50f)
                            event.changes.forEach { it.consume() }

                            val cur = latestScale
                            when {
                                cumulativeZoom >= 1.22f && lastSwitchDirection != 1 -> {
                                    val nextScale = cur.zoomIn()
                                    if (nextScale != cur) {
                                        if (lastSwitchDirection != 0) anchorItem = resolveAnchor(centroid)
                                        pendingAnchor = anchorItem
                                        scale = nextScale
                                        lastSwitchDirection = 1
                                        cumulativeZoom = 1f
                                        liveZoom = 1f
                                    } else {
                                        liveZoom = 1.04f
                                    }
                                }
                                cumulativeZoom <= 0.82f && lastSwitchDirection != -1 -> {
                                    val nextScale = cur.zoomOut()
                                    if (nextScale != cur) {
                                        if (lastSwitchDirection != 0) anchorItem = resolveAnchor(centroid)
                                        pendingAnchor = anchorItem
                                        scale = nextScale
                                        lastSwitchDirection = -1
                                        cumulativeZoom = 1f
                                        liveZoom = 1f
                                    } else {
                                        liveZoom = 0.96f
                                    }
                                }
                                else -> {
                                    // 已切換過同方向時收斂視覺縮放，避免連跳誤導
                                    liveZoom = if (lastSwitchDirection == 0) {
                                        cumulativeZoom.coerceIn(0.84f, 1.22f)
                                    } else {
                                        1f
                                    }
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })

                    isPinching = false
                    liveZoom = 1f
                }
            }
    ) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(scale.columns),
            contentPadding = PaddingValues(
                start = if (scale == TimelineScale.DETAIL) 8.dp else 3.dp,
                end = if (scale == TimelineScale.DETAIL) 8.dp else 3.dp,
                top = 3.dp,
                bottom = 72.dp
            ),
            horizontalArrangement = Arrangement.spacedBy(gridSpacing),
            verticalArrangement = Arrangement.spacedBy(if (scale == TimelineScale.DETAIL) 8.dp else gridSpacing),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val z = if (isPinching) liveZoom else animatedResetZoom
                    scaleX = z
                    scaleY = z
                    transformOrigin = TransformOrigin(originX, originY)
                }
        ) {
            items(
                count = gridItems.size,
                key = { idx -> gridItems[idx].key },
                contentType = { idx ->
                    if (gridItems[idx] is TimelineGridItem.Header) "header" else "photo_${scale.name}"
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
                            style = when (scale) {
                                TimelineScale.DETAIL -> MaterialTheme.typography.titleMedium
                                TimelineScale.DAY -> MaterialTheme.typography.titleMedium
                                TimelineScale.MONTH -> MaterialTheme.typography.titleSmall
                                TimelineScale.COMPACT_MONTH -> MaterialTheme.typography.labelLarge
                                TimelineScale.YEAR -> MaterialTheme.typography.titleLarge
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                    is TimelineGridItem.Photo -> {
                        val photo = item.row
                        val isDetail = scale == TimelineScale.DETAIL
                        // 2/3/4/8 欄統一固定 256px 縮圖鍵值，切欄數 100% 命中同一份記憶體快取；
                        // 1 欄大圖則改用 800px 保持清晰度
                        val targetPx = if (isDetail) DETAIL_THUMB_PX else UNIFIED_THUMB_PX
                        val request = remember(photo.contentUri, targetPx) {
                            ImageRequest.Builder(context)
                                .data(photo.contentUri)
                                .size(targetPx)
                                .crossfade(false)
                                .build()
                        }
                        if (isDetail) {
                            // 友善 4:3 容器搭配 Fit，避免硬切成 1:1 裁掉直式人像頭腳，同時維持穩定排版不跳動
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(4f / 3f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                                    .clickable { onPhotoClick(photo.mediaId, orderedPhotoIds) },
                                contentAlignment = Alignment.Center
                            ) {
                                AsyncImage(
                                    model = request,
                                    contentDescription = photo.displayName,
                                    contentScale = ContentScale.Fit,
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
                                    .clickable { onPhotoClick(photo.mediaId, orderedPhotoIds) }
                            ) {
                                AsyncImage(
                                    model = request,
                                    contentDescription = photo.displayName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                                if (photo.isFavorite && scale.columns <= 3) {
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

        // 右側浮動年月指示氣泡（捲動時跟隨進度顯示，方便萬張相簿快速定位）
        val bubbleInfo = currentBubbleInfo
        AnimatedVisibility(
            visible = showDateBubble && bubbleInfo != null,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(260)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = 12.dp)
                .offset {
                    val trackHeight = (containerSize.height - bubbleTopMarginPx - bubbleBottomReservePx)
                        .coerceAtLeast(0f)
                    val fraction = bubbleInfo?.second ?: 0f
                    IntOffset(0, (bubbleTopMarginPx + trackHeight * fraction).roundToInt())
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

        // 右下角尺度指示膠囊（捏合時同步變化，亦可直接點擊切換）
        Surface(
            color = Color(0xCC1E1E1E),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .clickable { scale = scale.nextCycle() }
        ) {
            Text(
                text = "${scale.label}檢視 · ${scale.columns} 欄",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
}

private fun buildGroupedItems(
    photos: List<TimelinePhotoRow>,
    scale: TimelineScale
): List<TimelineGridItem> {
    if (photos.isEmpty()) return emptyList()
    val cal = Calendar.getInstance()
    val buckets = LinkedHashMap<Int, MutableList<Triple<TimelinePhotoRow, Int, Int>>>()

    for (p in photos) {
        cal.timeInMillis = p.dateTakenMillis
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val bucketKey = when (scale) {
            TimelineScale.DETAIL, TimelineScale.DAY -> year * 10000 + month * 100 + day
            TimelineScale.MONTH, TimelineScale.COMPACT_MONTH -> year * 100 + month
            TimelineScale.YEAR -> year
        }
        buckets.getOrPut(bucketKey) { mutableListOf() }.add(Triple(p, year, month))
    }

    val out = ArrayList<TimelineGridItem>(photos.size + buckets.size)
    for ((k, list) in buckets) {
        val sample = list.first()
        val title = when (scale) {
            TimelineScale.DETAIL, TimelineScale.DAY -> {
                val y = k / 10000
                val m = (k / 100) % 100
                val d = k % 100
                "$y 年 $m 月 $d 日（${list.size}）"
            }
            TimelineScale.MONTH, TimelineScale.COMPACT_MONTH -> {
                val y = k / 100
                val m = k % 100
                "$y 年 $m 月（${list.size}）"
            }
            TimelineScale.YEAR -> "$k 年（${list.size}）"
        }
        out.add(
            TimelineGridItem.Header(
                key = "header_${scale.name}_$k",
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
