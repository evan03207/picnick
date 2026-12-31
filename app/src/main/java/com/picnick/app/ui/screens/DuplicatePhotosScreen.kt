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
import com.picnick.app.data.media.DuplicateScanAccess
import com.picnick.app.data.media.DuplicateScanProgress
import com.picnick.app.data.media.DuplicateScanResult
import com.picnick.app.data.media.DuplicateScanSession
import com.picnick.app.data.media.DuplicateSkips
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import com.picnick.app.data.media.PhotoFileStamp
import com.picnick.app.data.media.PhotoScans
import com.picnick.app.data.media.ScanEnd
import com.picnick.app.ui.DuplicateScanController
import com.picnick.app.ui.DuplicateScanUiState
import com.picnick.app.ui.PhotoScanUiState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val THUMB_RETRY_LIMIT = 4
private const val THUMB_RETRY_DELAY_MS = 1_500L

/**
 * 重複照片檢視：由使用者手動開始，只列出結果；離開此頁或 App 仍在背景比對，結果保留到下次比對完成。
 * 只有讀得到原始檔案時才可寫「完全相同」；系統遮蔽 GPS 時一律標為「疑似重複」，也不主動要求權限。
 * 指定 [source] 時只在此頁範圍內比對，不使用背景工作。
 */
@Composable
fun DuplicatePhotosScreen(
    onBack: () -> Unit,
    source: DuplicatePhotoSource? = null
) {
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val session = remember {
        if (source == null) {
            PhotoScans.get(appContext).duplicates
        } else {
            PhotoScans.localDuplicateSession(appContext, source, scope)
        }
    }
    DuplicatePhotosScreen(session, onBack, source)
}

/** [previewSource] 供看大圖時核對檔案，null 時直接向系統相片庫核對。 */
@Composable
internal fun DuplicatePhotosScreen(
    session: DuplicateScanSession,
    onBack: () -> Unit,
    previewSource: DuplicatePhotoSource? = null
) {
    val controller = remember(session) { DuplicateScanController(session) }
    BackHandler(onBack = onBack)
    LaunchedEffect(controller) { controller.observe() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { controller.onResume() }

    DuplicatePhotosContent(
        state = controller.state,
        onStart = controller::start,
        onCancel = controller::cancel,
        onBack = onBack,
        previewSource = previewSource
    )
}

@Composable
internal fun DuplicatePhotosContent(
    state: DuplicateScanUiState,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onBack: () -> Unit,
    previewSource: DuplicatePhotoSource? = null
) {
    // 放在列表之外，回到前景重新核對後仍停在原本的位置
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    var viewMode by rememberSaveable { mutableStateOf(ScanResultViewMode.GRID) }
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
                Text("重複照片", style = MaterialTheme.typography.titleMedium)
            }
            when (state) {
                PhotoScanUiState.Loading -> BusyPanel("正在讀取先前的紀錄…")
                is PhotoScanUiState.Empty -> StartPanel(state.end, onStart)
                is PhotoScanUiState.Scanning -> ScanningPanel(state.progress, onCancel)
                PhotoScanUiState.Rechecking -> BusyPanel("正在重新確認結果…")
                is PhotoScanUiState.Showing -> when (val result = state.result) {
                    is DuplicateScanResult.Completed -> {
                        val savedNotes = savedResultNotes("比對", state.completedAtMillis, state.end)
                        if (viewMode == ScanResultViewMode.GRID && result.groups.isNotEmpty()) {
                            val gridGroups = remember(result.groups) {
                                result.groups.mapIndexed { idx, group ->
                                    ScanGroupGridItem(
                                        groupKey = "${group.sha256}-${group.sizeBytes}",
                                        groupIndex = idx,
                                        photos = group.photos,
                                        latestDateMillis = group.photos.maxOfOrNull { it.dateTakenMillis } ?: 0L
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
                                        onRestart = onStart,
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
                                onRestart = onStart,
                                onOpenPhoto = onOpenPhoto
                            )
                        }
                    }
                    DuplicateScanResult.PermissionDenied,
                    DuplicateScanResult.AccessChanged,
                    DuplicateScanResult.Failed -> StartPanel(result.end, onStart)
                }
            }
        }
    }
}

/** 目前結果中含有這個檔案版本的那一組；沒有結果或照片已被剔除時為 null。 */
private fun DuplicateScanUiState.previewGroup(stamp: PhotoFileStamp): ScanPreviewGroup? {
    val result = (this as? PhotoScanUiState.Showing)?.result as? DuplicateScanResult.Completed ?: return null
    val group = result.groups.firstOrNull { group -> group.photos.any { it.stamp == stamp } } ?: return null
    return ScanPreviewGroup(group.photos, result.access, groupNote(result.access))
}

private fun groupNote(access: DuplicateScanAccess): String =
    if (access.readsOriginalBytes) "檔案完全相同" else "疑似重複：可讀內容相同，原檔未確認"

/** 沒有結果可顯示的原因；從未比對過時為 null。 */
private fun endMessage(end: ScanEnd?): String? = when (end) {
    null, ScanEnd.COMPLETED -> null
    ScanEnd.CANCELLED -> "比對已停止，這次沒有結果。"
    ScanEnd.PERMISSION_DENIED -> "沒有照片存取權，無法比對。請先允許存取照片。"
    ScanEnd.ACCESS_CHANGED -> "照片存取權已變更，為避免顯示過時的內容，請重新比對。"
    ScanEnd.FAILED -> "比對時發生問題，這次沒有結果。請再試一次。"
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
            text = "比對照片的檔案內容，找出重複的照片。全程在手機上進行，只會列出結果，不會刪除或修改照片；" +
                "只是看起來相似的照片不會列出。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "未允許讀取照片位置時，系統會遮蔽 GPS，結果只能標為「疑似重複」。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "照片很多時可能需要幾分鐘，可以離開此頁或切換到其他 App，中斷後會從已完成的進度接續。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(onClick = onStart) { Text(if (message == null) "開始比對" else "重新開始") }
    }
}

@Composable
private fun BusyPanel(message: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(message, style = MaterialTheme.typography.bodyLarge)
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ScanningPanel(progress: DuplicateScanProgress?, onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        when (progress) {
            null -> BusyPanel("正在準備比對…")
            DuplicateScanProgress.Listing -> BusyPanel("正在讀取照片清單…")
            DuplicateScanProgress.Confirming -> BusyPanel("正在確認結果…")
            is DuplicateScanProgress.Hashing -> HashingPanel(progress)
        }
        ScanningControls(action = "比對", onCancel = onCancel)
    }
}

@Composable
private fun HashingPanel(progress: DuplicateScanProgress.Hashing) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "已比對 ${progress.done} / ${progress.total} 張大小相同的照片",
            style = MaterialTheme.typography.bodyLarge
        )
        LinearProgressIndicator(
            progress = { progress.done.toFloat() / progress.total.coerceAtLeast(1) },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = "目前找到 ${progress.groupsFound} 組可能重複的照片",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun CompletedList(
    result: DuplicateScanResult.Completed,
    savedNotes: List<String>,
    listState: LazyListState,
    viewMode: ScanResultViewMode,
    onViewModeChange: (ScanResultViewMode) -> Unit,
    onRestart: () -> Unit,
    onOpenPhoto: (DuplicatePhoto) -> Unit
) {
    val context = LocalContext.current
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "summary") { ResultSummary(result, savedNotes, viewMode, onViewModeChange, onRestart) }
        result.groups.forEachIndexed { index, group ->
            item(key = "group-${group.sha256}-${group.sizeBytes}") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider()
                    Text(
                        text = "第 ${index + 1} 組 · ${group.photos.size} 張 · 每張 " +
                            Formatter.formatFileSize(context, group.sizeBytes),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = groupNote(result.access),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items(group.photos, key = { "photo-${it.mediaId}" }) { photo ->
                DuplicatePhotoRow(photo, onOpen = { onOpenPhoto(photo) })
            }
        }
    }
}

@Composable
private fun ResultSummary(
    result: DuplicateScanResult.Completed,
    savedNotes: List<String>,
    viewMode: ScanResultViewMode,
    onViewModeChange: (ScanResultViewMode) -> Unit,
    onRestart: () -> Unit,
    compact: Boolean = false
) {
    val confirmed = result.access.readsOriginalBytes
    val kind = if (confirmed) "完全相同" else "疑似重複"
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
        Text(
            text = if (result.groups.isEmpty()) {
                "沒有找到${kind}的照片"
            } else {
                "找到 ${result.groups.size} 組，共 ${result.groups.sumOf { it.photos.size }} 張${kind}的照片"
            },
            style = MaterialTheme.typography.titleMedium
        )
        if (!confirmed && !compact) {
            Text(
                text = if (result.groups.isEmpty()) {
                    "只比對了可讀內容，原檔未確認。尚未允許讀取照片位置，系統會遮蔽 GPS。"
                } else {
                    "可讀內容相同，原檔未確認。尚未允許讀取照片位置，系統會遮蔽 GPS，原檔的拍攝位置可能不同。"
                },
                style = MaterialTheme.typography.bodyMedium
            )
        } else if (!confirmed && compact) {
            Text(
                text = "原檔未確認（系統遮蔽 GPS）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        val notes = if (compact) {
            savedNotes + buildList {
                if (result.access.level == MediaAccessLevel.PARTIAL) {
                    add("目前只允許存取部分照片，其他照片沒有比對。")
                }
            }
        } else {
            savedNotes + buildList {
                add("這次檢查了 ${result.scannedCount} 張照片，不含 GIF。")
                if (result.skips.total > 0) add(skipNote(result.skips))
                if (result.access.level == MediaAccessLevel.PARTIAL) {
                    add("目前只允許存取部分照片，其他照片沒有比對。")
                }
            }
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
            OutlinedButton(onClick = onRestart) { Text("重新比對") }
            if (result.groups.isNotEmpty()) {
                ScanResultViewModeToggle(mode = viewMode, onModeChange = onViewModeChange)
            }
        }
    }
}

private fun skipNote(skips: DuplicateSkips): String {
    val reasons = buildList {
        if (skips.emptyOrUnknownSize > 0) add("空檔或大小不明 ${skips.emptyOrUnknownSize} 張")
        if (skips.unreadable > 0) add("無法讀取 ${skips.unreadable} 張")
        if (skips.changed > 0) add("檔案已變動或無法再存取 ${skips.changed} 張")
    }
    return "略過 ${skips.total} 張：${reasons.joinToString("、")}。"
}

@Composable
private fun DuplicatePhotoRow(photo: DuplicatePhoto, onOpen: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "看大圖", onClick = onOpen),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DuplicateThumb(photo)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = photo.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val date = remember(photo.dateTakenMillis) {
                SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(photo.dateTakenMillis))
            }
            Text(
                text = "${photo.bucketName} · $date",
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
private fun DuplicateThumb(photo: DuplicatePhoto) {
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
            .size(72.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        key(photo.stamp, attempt) {
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { failed = true },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
