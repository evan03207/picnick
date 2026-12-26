package com.picnick.app.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.data.local.PhotoEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TimelineScale(
    val columns: Int,
    val label: String,
    val datePattern: String,
    val thumbPx: Int
) {
    DETAIL(1, "大圖", "yyyy 年 M 月 d 日", 480),
    DAY(2, "日", "yyyy 年 M 月 d 日", 320),
    MONTH(3, "月", "yyyy 年 M 月", 240),
    COMPACT_MONTH(4, "密月", "yyyy 年 M 月", 192),
    YEAR(6, "年", "yyyy 年", 144);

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
    data class Header(override val key: String, val title: String) : TimelineGridItem
    data class Photo(override val key: String, val entity: PhotoEntity) : TimelineGridItem
}

private data class PendingAnchor(
    val mediaId: Long,
    val screenOffsetY: Int
)

@Composable
fun TimelineScreen(
    photos: List<PhotoEntity>,
    onPhotoClick: (Long) -> Unit
) {
    if (photos.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("尚未掃描到照片", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    val context = LocalContext.current
    var scale by remember { mutableStateOf(TimelineScale.MONTH) }
    var pendingAnchor by remember { mutableStateOf<PendingAnchor?>(null) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var originX by remember { mutableFloatStateOf(0.5f) }
    var originY by remember { mutableFloatStateOf(0.5f) }
    var isPinching by remember { mutableStateOf(false) }
    var liveZoom by remember { mutableFloatStateOf(1f) }
    val gridState = rememberLazyGridState()

    val animatedResetZoom by animateFloatAsState(
        targetValue = if (isPinching) liveZoom else 1f,
        animationSpec = tween(durationMillis = if (isPinching) 0 else 140),
        label = "timeline_zoom_reset"
    )

    val gridItems = remember(photos, scale) {
        val fmt = SimpleDateFormat(scale.datePattern, Locale.TRADITIONAL_CHINESE)
        val grouped = photos.groupBy { fmt.format(Date(it.dateTakenMillis)) }
        buildList<TimelineGridItem> {
            grouped.forEach { (label, groupPhotos) ->
                add(
                    TimelineGridItem.Header(
                        key = "header_${scale.name}_$label",
                        title = "$label（${groupPhotos.size}）"
                    )
                )
                groupPhotos.forEach { p ->
                    add(TimelineGridItem.Photo(key = "photo_${p.mediaId}", entity = p))
                }
            }
        }
    }

    val latestScale by rememberUpdatedState(scale)
    val latestItems by rememberUpdatedState(gridItems)
    val latestContainerSize by rememberUpdatedState(containerSize)

    // 切換尺度後，將原本雙指中心那張照片精準鎖回原本的螢幕垂直位置
    LaunchedEffect(scale, pendingAnchor) {
        val anchor = pendingAnchor ?: return@LaunchedEffect
        val targetKey = "photo_${anchor.mediaId}"
        val targetIdx = latestItems.indexOfFirst { it.key == targetKey }
        if (targetIdx >= 0) {
            gridState.scrollToItem(index = targetIdx, scrollOffset = -anchor.screenOffsetY)
        }
        pendingAnchor = null
        liveZoom = 1f
    }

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

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            val centroid = event.calculateCentroid(useCurrent = true)
                            if (!pinchingNow) {
                                pinchingNow = true
                                isPinching = true
                                val sz = latestContainerSize
                                if (sz.width > 0 && sz.height > 0) {
                                    originX = (centroid.x / sz.width).coerceIn(0f, 1f)
                                    originY = (centroid.y / sz.height).coerceIn(0f, 1f)
                                }
                                val visible = gridState.layoutInfo.visibleItemsInfo
                                val hit = visible.firstOrNull { info ->
                                    val keyStr = info.key as? String ?: return@firstOrNull false
                                    keyStr.startsWith("photo_") &&
                                        centroid.y.toInt() in info.offset.y..(info.offset.y + info.size.height) &&
                                        centroid.x.toInt() in info.offset.x..(info.offset.x + info.size.width)
                                } ?: visible.firstOrNull { (it.key as? String)?.startsWith("photo_") == true }

                                val hitKey = hit?.key as? String
                                val mediaId = hitKey?.removePrefix("photo_")?.toLongOrNull()
                                if (mediaId != null) {
                                    anchorItem = PendingAnchor(mediaId = mediaId, screenOffsetY = hit.offset.y)
                                }
                            }

                            val zoomChange = event.calculateZoom()
                            cumulativeZoom = (cumulativeZoom * zoomChange).coerceIn(0.65f, 1.50f)
                            liveZoom = cumulativeZoom.coerceIn(0.82f, 1.24f)
                            event.changes.forEach { it.consume() }

                            val cur = latestScale
                            val nextScale = when {
                                cumulativeZoom >= 1.20f -> cur.zoomIn()
                                cumulativeZoom <= 0.83f -> cur.zoomOut()
                                else -> cur
                            }
                            if (nextScale != cur) {
                                pendingAnchor = anchorItem
                                scale = nextScale
                                cumulativeZoom = 1f
                                liveZoom = 1f
                                pinchingNow = false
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
            contentPadding = PaddingValues(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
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
                        val photo = item.entity
                        val request = remember(photo.contentUri, scale.thumbPx) {
                            ImageRequest.Builder(context)
                                .data(photo.contentUri)
                                .size(scale.thumbPx)
                                .crossfade(false)
                                .build()
                        }
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clickable { onPhotoClick(photo.mediaId) }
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
