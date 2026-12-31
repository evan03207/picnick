package com.picnick.app.ui.screens

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.data.media.DuplicatePhoto
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val GRID_THUMB_RETRY_LIMIT = 4
private const val GRID_THUMB_RETRY_DELAY_MS = 1_500L

internal enum class ScanResultViewMode {
    LIST,
    GRID
}

internal data class ScanGroupGridItem(
    val groupKey: String,
    val groupIndex: Int,
    val photos: List<DuplicatePhoto>,
    val latestDateMillis: Long
)

private data class ScanDateSection(
    val dateLabel: String,
    val groups: List<ScanGroupGridItem>
)

@Composable
internal fun ScanResultViewModeToggle(
    mode: ScanResultViewMode,
    onModeChange: (ScanResultViewMode) -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = mode == ScanResultViewMode.GRID,
            onClick = { onModeChange(ScanResultViewMode.GRID) },
            label = { Text("封面網格") }
        )
        FilterChip(
            selected = mode == ScanResultViewMode.LIST,
            onClick = { onModeChange(ScanResultViewMode.LIST) },
            label = { Text("條列檢視") }
        )
    }
}

/**
 * F-087：重複／相似照片結果的日期分區方形群組封面網格。
 * 每組一張方形封面，右上角方形數字標示組內張數，右側提供快速日期滑塊。
 */
@Composable
internal fun ScanDateSectionedGroupGrid(
    groups: List<ScanGroupGridItem>,
    gridState: LazyGridState,
    summaryContent: @Composable () -> Unit,
    onOpenGroupFirstPhoto: (DuplicatePhoto) -> Unit
) {
    val sections = remember(groups) {
        val formatter = SimpleDateFormat("yyyy年M月d日", Locale.getDefault())
        groups
            .sortedByDescending { it.latestDateMillis }
            .groupBy { formatter.format(Date(it.latestDateMillis)) }
            .entries
            .map { (label, items) -> ScanDateSection(dateLabel = label, groups = items) }
    }

    // 記錄每個 LazyVerticalGrid item index 對應的日期標籤，供快速滑塊顯示與跳轉
    val indexDateLabels = remember(sections) {
        buildList {
            add(sections.firstOrNull()?.dateLabel.orEmpty()) // index 0 = summary
            sections.forEach { section ->
                add(section.dateLabel) // section header
                repeat(section.groups.size) { add(section.dateLabel) }
            }
        }
    }

    val scope = rememberCoroutineScope()
    var trackHeightPx by remember { mutableFloatStateOf(1f) }
    var isDraggingScrubber by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }

    val scrollFraction by remember(indexDateLabels.size) {
        derivedStateOf {
            val maxIdx = (indexDateLabels.size - 1).coerceAtLeast(1)
            (gridState.firstVisibleItemIndex.toFloat() / maxIdx).coerceIn(0f, 1f)
        }
    }
    val activeFraction = if (isDraggingScrubber) dragFraction else scrollFraction
    val activeDateLabel = remember(indexDateLabels, activeFraction) {
        if (indexDateLabels.isEmpty()) ""
        else indexDateLabels[((indexDateLabels.size - 1) * activeFraction).roundToInt().coerceIn(0, indexDateLabels.lastIndex)]
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            state = gridState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 24.dp, top = 12.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item(key = "grid-summary", span = { GridItemSpan(maxLineSpan) }) {
                Box(modifier = Modifier.padding(bottom = 8.dp)) {
                    summaryContent()
                }
            }
            sections.forEach { section ->
                item(key = "date-${section.dateLabel}", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = section.dateLabel,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                    )
                }
                items(section.groups, key = { "cover-${it.groupKey}" }) { group ->
                    val coverPhoto = group.photos.first()
                    SquareGroupCoverCard(
                        coverPhoto = coverPhoto,
                        groupIndex = group.groupIndex,
                        count = group.photos.size,
                        onClick = { onOpenGroupFirstPhoto(coverPhoto) }
                    )
                }
            }
        }

        // 右側快速日期滑塊
        if (groups.isNotEmpty()) {
            val density = LocalDensity.current
            val thumbHeightPx = with(density) { 44.dp.toPx() }
            val usableTrackPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
            val thumbOffsetY = (usableTrackPx * activeFraction).roundToInt()

            if (isDraggingScrubber && activeDateLabel.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 36.dp)
                        .offset { IntOffset(0, thumbOffsetY) }
                ) {
                    Text(
                        text = activeDateLabel,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(24.dp)
                    .padding(vertical = 12.dp)
                    .onSizeChanged { trackHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                    .semantics { contentDescription = "快速日期滑塊" }
                    .pointerInput(indexDateLabels.size) {
                        detectTapGestures { offset ->
                            val frac = (offset.y / trackHeightPx).coerceIn(0f, 1f)
                            val target = ((indexDateLabels.size - 1) * frac).roundToInt()
                                .coerceIn(0, (indexDateLabels.size - 1).coerceAtLeast(0))
                            scope.launch { gridState.scrollToItem(target) }
                        }
                    }
                    .pointerInput(indexDateLabels.size) {
                        detectVerticalDragGestures(
                            onDragStart = { offset ->
                                isDraggingScrubber = true
                                dragFraction = (offset.y / trackHeightPx).coerceIn(0f, 1f)
                                val target = ((indexDateLabels.size - 1) * dragFraction).roundToInt()
                                    .coerceIn(0, (indexDateLabels.size - 1).coerceAtLeast(0))
                                scope.launch { gridState.scrollToItem(target) }
                            },
                            onDragEnd = { isDraggingScrubber = false },
                            onDragCancel = { isDraggingScrubber = false },
                            onVerticalDrag = { change, _ ->
                                change.consume()
                                dragFraction = (change.position.y / trackHeightPx).coerceIn(0f, 1f)
                                val target = ((indexDateLabels.size - 1) * dragFraction).roundToInt()
                                    .coerceIn(0, (indexDateLabels.size - 1).coerceAtLeast(0))
                                scope.launch { gridState.scrollToItem(target) }
                            }
                        )
                    }
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .offset { IntOffset(0, thumbOffsetY) }
                        .width(6.dp)
                        .height(44.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = if (isDraggingScrubber) 0.95f else 0.55f))
                )
            }
        }
    }
}

@Composable
private fun SquareGroupCoverCard(
    coverPhoto: DuplicatePhoto,
    groupIndex: Int,
    count: Int,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var attempt by remember(coverPhoto.stamp) { mutableIntStateOf(0) }
    var failed by remember(coverPhoto.stamp) { mutableStateOf(false) }
    if (failed && attempt < GRID_THUMB_RETRY_LIMIT) {
        LaunchedEffect(coverPhoto.stamp, attempt) {
            delay(GRID_THUMB_RETRY_DELAY_MS)
            failed = false
            attempt++
        }
    }
    val request = remember(coverPhoto.stamp) {
        ImageRequest.Builder(context)
            .data(MediaStoreDuplicatePhotoSource.photoUri(coverPhoto.mediaId).toString())
            .size(256)
            .crossfade(false)
            .build()
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .semantics {
                contentDescription = "第 ${groupIndex + 1} 組，共 $count 張，封面 ${coverPhoto.displayName}"
            }
            .clickable(role = Role.Button, onClickLabel = "開啟第 ${groupIndex + 1} 組大圖", onClick = onClick)
    ) {
        key(coverPhoto.stamp, attempt) {
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { failed = true },
                modifier = Modifier.fillMaxSize()
            )
        }
        // 右上角方形數字徽章：代表本組張數
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .size(24.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0xCC000000))
        ) {
            Text(
                text = count.toString(),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}

/**
 * F-087 / QA27：末張再左滑進入的組內條列式差異比較畫面。
 * 保留垂直捲動與單張點開；手指向右滑返回本組最後一張大圖。
 */
@Composable
internal fun ScanGroupComparisonList(
    group: ScanPreviewGroup,
    onOpenPhotoIndex: (Int) -> Unit,
    onSwipeRightToLastPhoto: () -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val density = LocalDensity.current
    val swipeThresholdPx = remember(density) { with(density) { 48.dp.toPx() } }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            // 僅鎖定明確水平右滑，不干擾條列垂直捲動
            .pointerInput(swipeThresholdPx, onSwipeRightToLastPhoto) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var totalDx = 0f
                    var totalDy = 0f
                    var horizontalLocked = false
                    var cancelled = false
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size == 1) {
                            val change = pressed.first()
                            val delta = change.positionChange()
                            totalDx += delta.x
                            totalDy += delta.y
                            if (!horizontalLocked &&
                                abs(totalDx) > touchSlop &&
                                abs(totalDx) > abs(totalDy) * 1.2f
                            ) {
                                horizontalLocked = true
                            }
                            if (horizontalLocked) {
                                change.consume()
                            }
                        } else if (pressed.isEmpty()) {
                            cancelled = event.changes.all { it.isConsumed }
                        }
                    } while (event.changes.any { it.pressed })

                    if (horizontalLocked && !cancelled && totalDx >= swipeThresholdPx) {
                        onSwipeRightToLastPhoto()
                    }
                }
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回大圖")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "條列式差異比較（共 ${group.photos.size} 張）",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = group.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            HorizontalDivider()
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(group.photos, key = { _, photo -> "cmp-${photo.mediaId}" }) { index, photo ->
                    val request = remember(photo.stamp) {
                        ImageRequest.Builder(context)
                            .data(MediaStoreDuplicatePhotoSource.photoUri(photo.mediaId).toString())
                            .size(256)
                            .crossfade(false)
                            .build()
                    }
                    val date = remember(photo.dateTakenMillis) {
                        SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault()).format(Date(photo.dateTakenMillis))
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClickLabel = "檢視第 ${index + 1} 張大圖") { onOpenPhotoIndex(index) }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            AsyncImage(
                                model = request,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${index + 1}. ${photo.displayName}",
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = date,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "${photo.bucketName} · ${Formatter.formatFileSize(context, photo.stamp.sizeBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
