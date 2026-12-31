package com.picnick.app.ui.screens

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.data.media.DuplicatePhoto
import com.picnick.app.data.media.DuplicatePhotoSource
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import com.picnick.app.data.media.MediaStorePhotoPixelSource
import com.picnick.app.data.media.PhotoFileStamp
import com.picnick.app.data.media.PhotoPixelSource
import com.picnick.app.data.media.PhotoScans
import com.picnick.app.data.media.ScanEnd
import com.picnick.app.data.media.SimilarScanProgress
import com.picnick.app.data.media.SimilarScanResult
import com.picnick.app.data.media.SimilarScanSession
import com.picnick.app.data.media.SimilarSkips
import com.picnick.app.ui.PhotoScanUiState
import com.picnick.app.ui.SimilarScanController
import com.picnick.app.ui.SimilarScanUiState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val THUMB_RETRY_LIMIT = 4
private const val THUMB_RETRY_DELAY_MS = 1_500L

/**
 * 相似照片檢視：由使用者手動開始，只列出結果；離開此頁或 App 仍在背景掃描，結果保留到下次掃描完成。
 * 這裡只說明畫面相似，不宣稱檔案重複；整組檔案內容相同的照片交由重複照片頁列出。
 * 指定 [source] 時只在此頁範圍內掃描，不使用背景工作。
 */
@Composable
fun SimilarPhotosScreen(
    onBack: () -> Unit,
    source: DuplicatePhotoSource? = null,
    pixelSource: PhotoPixelSource? = null
) {
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val session = remember {
        if (source == null) {
            PhotoScans.get(appContext).similar
        } else {
            PhotoScans.localSimilarSession(
                appContext,
                source,
                pixelSource ?: MediaStorePhotoPixelSource(appContext),
                scope
            )
        }
    }
    SimilarPhotosScreen(session, onBack, source)
}

/** [previewSource] 供看大圖時核對檔案，null 時直接向系統相片庫核對。 */
@Composable
internal fun SimilarPhotosScreen(
    session: SimilarScanSession,
    onBack: () -> Unit,
    previewSource: DuplicatePhotoSource? = null
) {
    val controller = remember(session) { SimilarScanController(session) }
    BackHandler(onBack = onBack)
    LaunchedEffect(controller) { controller.observe() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { controller.onResume() }

    // 放在列表之外，回到前景重新核對後仍停在原本的位置
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    var viewMode by rememberSaveable { mutableStateOf(ScanResultViewMode.GRID) }
    val state: SimilarScanUiState = controller.state
    ScanPreviewHost(
        state = state,
        findGroup = { stamp -> state.previewGroup(stamp) },
        source = previewSource
    ) { onOpenPhoto ->
        Column(modifier = Modifier.fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回相簿")
                }
                Text("相似照片", style = MaterialTheme.typography.titleMedium)
            }
            when (state) {
                PhotoScanUiState.Loading -> ProgressPanel("正在讀取先前的紀錄…")
                is PhotoScanUiState.Empty -> StartPanel(state.end, controller::start)
                is PhotoScanUiState.Scanning -> ScanningPanel(state.progress, controller::cancel)
                PhotoScanUiState.Rechecking -> ProgressPanel("正在重新確認結果…")
                is PhotoScanUiState.Showing -> when (val result = state.result) {
                    is SimilarScanResult.Completed -> {
                        val savedNotes = savedResultNotes("掃描", state.completedAtMillis, state.end)
                        if (viewMode == ScanResultViewMode.GRID && result.groups.isNotEmpty()) {
                            val gridGroups = remember(result.groups) {
                                result.groups.mapIndexed { idx, group ->
                                    val photos = group.photos.map { it.photo }
                                    ScanGroupGridItem(
                                        groupKey = photos.first().mediaId.toString(),
                                        groupIndex = idx,
                                        photos = photos,
                                        latestDateMillis = photos.maxOfOrNull { it.dateTakenMillis } ?: 0L
                                    )
                                }
                            }
                            ScanDateSectionedGroupGrid(
                                groups = gridGroups,
                                gridState = gridState,
                                summaryContent = {
                                    ResultSummary(
                                        result = result,
                                        savedNotes = savedNotes,
                                        viewMode = viewMode,
                                        onViewModeChange = { viewMode = it },
                                        onRestart = controller::start,
                                        compact = true
                                    )
                                },
                                onOpenGroupFirstPhoto = onOpenPhoto
                            )
                        } else {
                            CompletedList(
                                result = result,
                                savedNotes = savedNotes,
                                listState = listState,
                                viewMode = viewMode,
                                onViewModeChange = { viewMode = it },
                                onRestart = controller::start,
                                onOpenPhoto = onOpenPhoto
                            )
                        }
                    }
                    SimilarScanResult.PermissionDenied,
                    SimilarScanResult.AccessChanged,
                    SimilarScanResult.Failed -> StartPanel(result.end, controller::start)
                }
            }
        }
    }
}

private const val SIMILAR_NOTE = "只代表畫面相似，內容可能仍有差異，請自行確認。"

/** 目前結果中含有這個檔案版本的那一組；沒有結果或照片已被剔除時為 null。 */
private fun SimilarScanUiState.previewGroup(stamp: PhotoFileStamp): ScanPreviewGroup? {
    val result = (this as? PhotoScanUiState.Showing)?.result as? SimilarScanResult.Completed ?: return null
    val group = result.groups.firstOrNull { group -> group.photos.any { it.photo.stamp == stamp } } ?: return null
    return ScanPreviewGroup(group.photos.map { it.photo }, result.access, SIMILAR_NOTE)
}

/** 沒有結果可顯示的原因；從未掃描過時為 null。 */
private fun endMessage(end: ScanEnd?): String? = when (end) {
    null, ScanEnd.COMPLETED -> null
    ScanEnd.CANCELLED -> "掃描已停止，這次沒有結果。"
    ScanEnd.PERMISSION_DENIED -> "沒有照片存取權，無法掃描。請先允許存取照片。"
    ScanEnd.ACCESS_CHANGED -> "照片存取權已變更，為避免顯示過時的內容，請重新掃描。"
    ScanEnd.FAILED -> "掃描時發生問題，這次沒有結果。請再試一次。"
}

@Composable
private fun StartPanel(end: ScanEnd?, onStart: () -> Unit) {
    val message = endMessage(end)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (message != null) {
            Text(message, style = MaterialTheme.typography.bodyLarge)
        }
        Text(
            text = "用縮小圖找出畫面相似的照片，例如連拍、重新壓縮、縮放或輕微裁切。" +
                "全程在手機上進行，不需要下載模型，只會列出結果，不會刪除或修改照片。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "畫面相似不代表是同一個檔案。照片很多時需要較久，可以離開此頁或切換到其他 App，" +
                "中斷後會從已完成的進度接續。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(onClick = onStart) { Text(if (message == null) "開始掃描" else "重新開始") }
    }
}

/** [fraction] 為 null 時顯示不定進度。 */
@Composable
private fun ProgressPanel(
    message: String,
    fraction: Float? = null,
    detail: String? = null
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(message, style = MaterialTheme.typography.bodyLarge)
        if (fraction == null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        }
        if (detail != null) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ScanningPanel(progress: SimilarScanProgress?, onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        when (progress) {
            null -> ProgressPanel("正在準備掃描…")
            SimilarScanProgress.Listing -> ProgressPanel("正在讀取照片清單…")
            SimilarScanProgress.Confirming -> ProgressPanel("正在確認結果…")
            is SimilarScanProgress.Comparing -> ProgressPanel(
                message = "已掃描 ${progress.done} / ${progress.total} 張照片",
                fraction = progress.done.toFloat() / progress.total.coerceAtLeast(1),
                detail = "目前找到 ${progress.groupsFound} 組可能相似的照片"
            )
            is SimilarScanProgress.Retrying -> ProgressPanel(
                message = "正在重試先前讀不到的照片 ${progress.done} / ${progress.total}",
                fraction = progress.done.toFloat() / progress.total.coerceAtLeast(1)
            )
            is SimilarScanProgress.CheckingFiles -> ProgressPanel(
                message = "正在核對檔案內容 ${progress.done} / ${progress.total}",
                fraction = progress.done.toFloat() / progress.total.coerceAtLeast(1)
            )
        }
        ScanningControls(action = "掃描", onCancel = onCancel)
    }
}

@Composable
private fun CompletedList(
    result: SimilarScanResult.Completed,
    savedNotes: List<String>,
    listState: LazyListState,
    viewMode: ScanResultViewMode,
    onViewModeChange: (ScanResultViewMode) -> Unit,
    onRestart: () -> Unit,
    onOpenPhoto: (DuplicatePhoto) -> Unit
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "summary") { ResultSummary(result, savedNotes, viewMode, onViewModeChange, onRestart) }
        result.groups.forEachIndexed { index, group ->
            item(key = "group-${group.photos.first().photo.mediaId}") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider()
                    Text(
                        text = "第 ${index + 1} 組 · ${group.photos.size} 張",
                        style = MaterialTheme.typography.titleSmall
                    )
                }
            }
            items(group.photos, key = { "photo-${it.photo.mediaId}" }) {
                SimilarPhotoRow(it.photo, onOpen = { onOpenPhoto(it.photo) })
            }
        }
    }
}

@Composable
private fun ResultSummary(
    result: SimilarScanResult.Completed,
    savedNotes: List<String>,
    viewMode: ScanResultViewMode,
    onViewModeChange: (ScanResultViewMode) -> Unit,
    onRestart: () -> Unit,
    compact: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
        Text(
            text = if (result.groups.isEmpty()) {
                "沒有找到相似的照片"
            } else {
                "找到 ${result.groups.size} 組，共 ${result.groups.sumOf { it.photos.size }} 張相似的照片"
            },
            style = MaterialTheme.typography.titleMedium
        )
        if (result.groups.isNotEmpty() && !compact) {
            Text(
                text = SIMILAR_NOTE,
                style = MaterialTheme.typography.bodyMedium
            )
        }
        val notes = if (compact) {
            savedNotes + buildList {
                if (result.access.level == MediaAccessLevel.PARTIAL) {
                    add("目前只允許存取部分照片，其他照片沒有掃描。")
                }
            }
        } else {
            savedNotes + resultNotes(result)
        }
        notes.forEach { note ->
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (compact) 2 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = onRestart) { Text("重新掃描") }
            if (result.groups.isNotEmpty()) {
                ScanResultViewModeToggle(mode = viewMode, onModeChange = onViewModeChange)
            }
        }
    }
}

private fun resultNotes(result: SimilarScanResult.Completed): List<String> = buildList {
    add("這次檢查了 ${result.scannedCount} 張照片，不含 GIF。")
    if (result.skips.total > 0) add(skipNote(result.skips))
    if (result.identicalGroupCount > 0) {
        val kind = if (result.access.readsOriginalBytes) "檔案完全相同" else "可讀內容相同（原檔未確認）"
        add("另有 ${result.identicalGroupCount} 組照片${kind}，未列在這裡，可到「尋找重複照片」查看。")
    }
    if (result.beyondLimitCount > 0) {
        add("照片數超過單次上限，較舊的 ${result.beyondLimitCount} 張沒有掃描。")
    }
    if (result.limitedCount > 0) {
        add("有 ${result.limitedCount} 張照片的可能對象太多，只確認了最接近的部分，結果可能不完整。")
    }
    if (result.access.level == MediaAccessLevel.PARTIAL) {
        add("目前只允許存取部分照片，其他照片沒有掃描。")
    }
}

private fun skipNote(skips: SimilarSkips): String {
    val reasons = buildList {
        if (skips.unreadable > 0) add("無法讀取 ${skips.unreadable} 張")
        if (skips.lowDetail > 0) add("畫面太單純或太小 ${skips.lowDetail} 張")
        if (skips.changed > 0) add("檔案已變動或無法再存取 ${skips.changed} 張")
    }
    return "略過 ${skips.total} 張：${reasons.joinToString("、")}。"
}

@Composable
private fun SimilarPhotoRow(photo: DuplicatePhoto, onOpen: () -> Unit) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "看大圖", onClick = onOpen),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SimilarThumb(photo)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = photo.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val date = remember(photo.dateTakenMillis) {
                SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault()).format(Date(photo.dateTakenMillis))
            }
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

/** 部分授權下每次回前景都會重新同步，期間可見性檢查會暫時擋下縮圖，因此有限次重試。 */
@Composable
private fun SimilarThumb(photo: DuplicatePhoto) {
    val context = LocalContext.current
    var attempt by remember(photo.stamp) { mutableIntStateOf(0) }
    var failed by remember(photo.stamp) { mutableStateOf(false) }
    if (failed && attempt < THUMB_RETRY_LIMIT) {
        LaunchedEffect(photo.stamp, attempt) {
            delay(THUMB_RETRY_DELAY_MS)
            failed = false
            attempt++
        }
    }
    val request = remember(photo.stamp) {
        ImageRequest.Builder(context)
            .data(MediaStoreDuplicatePhotoSource.photoUri(photo.mediaId).toString())
            .size(256)
            .crossfade(false)
            .build()
    }
    Box(
        modifier = Modifier
            .size(96.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        key(photo.stamp, attempt) {
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                onError = { failed = true },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
