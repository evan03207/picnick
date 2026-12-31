package com.picnick.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CategoryCount
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.data.local.SourceCount
import com.picnick.app.data.media.SourceAppAlbumSummary
import com.picnick.app.data.media.SourceAppSelection
import com.picnick.app.domain.EventCapsule
import com.picnick.app.domain.SearchScope

@Composable
fun AlbumsScreen(
    eventCapsules: List<EventCapsule>,
    categories: List<CategoryCount>,
    sourceCounts: List<SourceCount> = emptyList(),
    sourceAppSummaries: Map<PhotoSourceType, SourceAppAlbumSummary> = emptyMap(),
    selectedSourceSubAlbumType: PhotoSourceType? = null,
    onSelectedSourceSubAlbumTypeChange: ((PhotoSourceType?) -> Unit)? = null,
    smartAlbums: List<SmartAlbumEntity>,
    buckets: List<BucketCount>,
    cities: List<String> = emptyList(),
    venues: List<String> = emptyList(),
    onEventCapsuleClick: (EventCapsule) -> Unit,
    onRenameEventCapsule: (EventCapsule, String) -> Unit,
    onCategoryClick: (String, String) -> Unit,
    onSourceTypeClick: (PhotoSourceType) -> Unit = {},
    onSourceAppClick: (PhotoSourceType, SourceAppSelection) -> Unit = { type, _ -> onSourceTypeClick(type) },
    onSmartAlbumClick: (SmartAlbumEntity) -> Unit,
    onSaveSmartAlbum: (
        id: Long,
        title: String,
        query: String,
        onlyScreenshots: Boolean,
        onlyWithText: Boolean,
        cityFilter: String?,
        scopeName: String,
        bucketFilter: String?,
        sourceFilter: String?
    ) -> Unit,
    onDeleteSmartAlbum: (Long) -> Unit,
    onBucketClick: (String) -> Unit,
    onOpenDuplicatePhotos: (() -> Unit)? = null,
    onOpenSimilarPhotos: (() -> Unit)? = null
) {
    var editingAlbum by remember { mutableStateOf<SmartAlbumEntity?>(null) }
    var showDialog by remember { mutableStateOf(false) }
    var renamingEvent by remember { mutableStateOf<EventCapsule?>(null) }
    var eventTitleInput by remember { mutableStateOf("") }
    var showDuplicates by remember { mutableStateOf(false) }
    var showSimilar by remember { mutableStateOf(false) }
    var internalSourceSubAlbumType by remember { mutableStateOf<PhotoSourceType?>(null) }
    val activeSourceSubAlbumType = if (onSelectedSourceSubAlbumTypeChange != null) {
        selectedSourceSubAlbumType
    } else {
        internalSourceSubAlbumType
    }
    val setSourceSubAlbumType: (PhotoSourceType?) -> Unit = { next ->
        if (onSelectedSourceSubAlbumTypeChange != null) {
            onSelectedSourceSubAlbumTypeChange(next)
        } else {
            internalSourceSubAlbumType = next
        }
    }
    val listState = rememberLazyListState()

    if (showDuplicates) {
        CompositionLocalProvider(LocalScanPreviewFullscreenDialog provides true) {
            DuplicatePhotosScreen(onBack = { showDuplicates = false })
        }
        return
    }
    if (showSimilar) {
        CompositionLocalProvider(LocalScanPreviewFullscreenDialog provides true) {
            SimilarPhotosScreen(onBack = { showSimilar = false })
        }
        return
    }
    if (activeSourceSubAlbumType != null) {
        val summary = sourceAppSummaries[activeSourceSubAlbumType]
            ?: SourceAppAlbumSummary(activeSourceSubAlbumType)
        SourceAppSubAlbumsScreen(
            sourceType = activeSourceSubAlbumType,
            summary = summary,
            onSelect = { selection -> onSourceAppClick(activeSourceSubAlbumType, selection) },
            onBack = { setSourceSubAlbumType(null) }
        )
        return
    }

    // 封面停穩後才提升清晰度；三個清單任何一個在捲動都算移動中

    val eventRowState = rememberLazyListState()
    val categoryRowState = rememberLazyListState()
    val covers = rememberCoverThumbHost {
        listState.isScrollInProgress || eventRowState.isScrollInProgress || categoryRowState.isScrollInProgress
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 12.dp, horizontal = 0.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // 0. 離線自動偵測「活動與事件膠囊」
        if (eventCapsules.isNotEmpty()) {
            item {
                Column {
                    Text(
                        text = "活動與拍攝場次",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "自動依連續拍攝時間與地點聚類，點擊鉛筆命名後可直接從搜尋叫出整場。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    LazyRow(
                        state = eventRowState,
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(eventCapsules, key = { it.eventKey }) { capsule ->
                            EventCapsuleCard(
                                capsule = capsule,
                                covers = covers,
                                onClick = { onEventCapsuleClick(capsule) },
                                onRename = {
                                    renamingEvent = capsule
                                    eventTitleInput = capsule.title
                                }
                            )
                        }
                    }
                }
            }
        }

        // 0.5 來源智慧分類（區分相機實拍、下載／存圖、螢幕截圖）
        item {
            val sourceMap = remember(sourceCounts) {
                sourceCounts.mapNotNull { sc ->
                    PhotoSourceType.fromKey(sc.sourceType)?.let { it to sc }
                }.toMap()
            }
            Column {
                Text(
                    text = "來源智慧分類",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "自動區分鏡頭實拍、下載／社群存圖與螢幕截圖。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    PhotoSourceType.entries.forEach { sourceType ->
                        val stat = sourceMap[sourceType]
                        val count = stat?.count ?: 0
                        val coverUri = stat?.coverUri.orEmpty()
                        val icon = when (sourceType) {
                            PhotoSourceType.CAMERA -> Icons.Default.PhotoCamera
                            PhotoSourceType.DOWNLOADED -> Icons.Default.Download
                            PhotoSourceType.SCREENSHOT -> Icons.Default.Screenshot
                        }
                        SourceCategoryCard(
                            title = sourceType.label,
                            subtitle = "$count 張",
                            coverUri = coverUri,
                            covers = covers,
                            fallbackIcon = icon,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (sourceType == PhotoSourceType.SCREENSHOT ||
                                    sourceType == PhotoSourceType.DOWNLOADED
                                ) {
                                    setSourceSubAlbumType(sourceType)
                                } else {
                                    onSourceTypeClick(sourceType)
                                }
                            }
                        )
                    }
                }
            }
        }

        // 1. 系統預設智慧主題分類
        item {
            Column {
                Text(
                    text = "智慧主題分類",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                if (categories.isEmpty()) {
                    Text(
                        text = "完成照片索引後，系統會自動依內容整理主題分類。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                } else {
                    LazyRow(
                        state = categoryRowState,
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(categories, key = { it.categoryKey }) { cat ->
                            val label = DefaultCategories.displayNameFor(cat.categoryKey)
                            AlbumCoverCard(
                                title = label,
                                subtitle = "${cat.count} 張",
                                coverUri = cat.coverUri,
                                covers = covers,
                                modifier = Modifier.width(136.dp),
                                onClick = { onCategoryClick(cat.categoryKey, label) }
                            )
                        }
                    }
                }
            }
        }

        // 2. 使用者自訂「動態智慧相簿」
        item {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("動態智慧相簿", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = {
                        editingAlbum = null
                        showDialog = true
                    }) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("新增")
                    }
                }
                if (smartAlbums.isEmpty()) {
                    Text(
                        text = "建立自訂規則（例如「咖啡廳」「發票收據」「我的貓」），未來新拍的照片會自動歸類。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                } else {
                    smartAlbums.forEach { album ->
                        ListItem(
                            headlineContent = { Text(album.title) },
                            supportingContent = {
                                val scopeEnum = runCatching { SearchScope.valueOf(album.scopeName) }
                                    .getOrDefault(SearchScope.ALL)
                                val sourceEnum = PhotoSourceType.fromKey(album.sourceFilter)
                                    ?: if (album.onlyScreenshots) PhotoSourceType.SCREENSHOT else null
                                val tags = buildList {
                                    if (album.queryText.isNotBlank()) add("條件：${album.queryText}")
                                    if (scopeEnum != SearchScope.ALL) add("範圍：${scopeEnum.label}")
                                    if (sourceEnum != null) add("來源：${sourceEnum.label}")
                                    if (album.onlyWithText) add("含文字")
                                    album.cityFilter?.takeIf { it.isNotBlank() }?.let { add("地點：$it") }
                                    album.bucketFilter?.takeIf { it.isNotBlank() }?.let { add("資料夾：$it") }
                                }.joinToString(" · ")
                                Text(tags.ifBlank { "自訂動態相簿" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            leadingContent = { Icon(Icons.Default.AutoAwesome, contentDescription = null) },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = {
                                        editingAlbum = album
                                        showDialog = true
                                    }) {
                                        Icon(Icons.Default.Edit, contentDescription = "編輯智慧相簿")
                                    }
                                    IconButton(onClick = { onDeleteSmartAlbum(album.id) }) {
                                        Icon(Icons.Default.Delete, contentDescription = "刪除智慧相簿")
                                    }
                                }
                            },
                            modifier = Modifier.clickable { onSmartAlbumClick(album) }
                        )
                    }
                }
            }
        }

        // 2.5 重複照片檢視（只列出，不刪改）
        item {
            ListItem(
                headlineContent = { Text("尋找重複照片") },
                supportingContent = { Text("在手機上比對檔案內容，只列出結果，不會刪除照片") },
                leadingContent = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                modifier = Modifier.clickable {
                    if (onOpenDuplicatePhotos != null) {
                        onOpenDuplicatePhotos()
                    } else {
                        showDuplicates = true
                    }
                }
            )
        }

        // 2.6 相似照片檢視（只列出，不刪改）
        item {
            ListItem(
                headlineContent = { Text("尋找相似照片") },
                supportingContent = { Text("用縮小圖找連拍、重壓縮或輕微裁切的照片，只列出結果，不會刪除照片") },
                leadingContent = { Icon(Icons.Default.PhotoLibrary, contentDescription = null) },
                modifier = Modifier.clickable {
                    if (onOpenSimilarPhotos != null) {
                        onOpenSimilarPhotos()
                    } else {
                        showSimilar = true
                    }
                }
            )
        }

        // 3. 裝置原始資料夾（改為往下排列的 2 欄網格）
        if (buckets.isNotEmpty()) {
            item {
                Text(
                    text = "裝置資料夾",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            val rows = buckets.chunked(2)
            items(rows.size) { rowIndex ->
                val pair = rows[rowIndex]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    pair.forEach { bucket ->
                        AlbumCoverCard(
                            title = bucket.bucketName,
                            subtitle = "${bucket.count} 張",
                            coverUri = bucket.coverUri,
                            covers = covers,
                            modifier = Modifier.weight(1f),
                            onClick = { onBucketClick(bucket.bucketName) }
                        )
                    }
                    if (pair.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }

    if (renamingEvent != null) {
        val target = renamingEvent!!
        AlertDialog(
            onDismissRequest = { renamingEvent = null },
            title = { Text("命名這場活動") },
            text = {
                OutlinedTextField(
                    value = eventTitleInput,
                    onValueChange = { eventTitleInput = it },
                    label = { Text("活動名稱（例：FF48 外拍、部門聚餐）") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRenameEventCapsule(target, eventTitleInput)
                        renamingEvent = null
                    }
                ) { Text("儲存") }
            },
            dismissButton = {
                TextButton(onClick = { renamingEvent = null }) { Text("取消") }
            }
        )
    }

    if (showDialog) {
        val current = editingAlbum
        SmartAlbumEditorDialog(
            existing = current,
            cities = cities,
            venues = venues,
            buckets = buckets,
            onDismiss = { showDialog = false },
            onConfirm = { title, query, onlyScreenshots, onlyWithText, cityFilter, scopeName, bucketFilter, sourceFilter ->
                onSaveSmartAlbum(
                    current?.id ?: 0L,
                    title,
                    query,
                    onlyScreenshots,
                    onlyWithText,
                    cityFilter,
                    scopeName,
                    bucketFilter,
                    sourceFilter
                )
                showDialog = false
            }
        )
    }
}

@Composable
private fun SourceCategoryCard(
    title: String,
    subtitle: String,
    coverUri: String,
    covers: CoverThumbHost,
    fallbackIcon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column {
            if (coverUri.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                ) {
                    CoverThumbnail(
                        uri = coverUri,
                        contentDescription = title,
                        host = covers,
                        modifier = Modifier.fillMaxSize()
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(Color(0x99000000), RoundedCornerShape(10.dp))
                            .padding(5.dp)
                    ) {
                        Icon(
                            imageVector = fallbackIcon,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = fallbackIcon,
                        contentDescription = title,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            Column(modifier = Modifier.padding(10.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun EventCapsuleCard(
    capsule: EventCapsule,
    covers: CoverThumbHost,
    onClick: () -> Unit,
    onRename: () -> Unit
) {
    val uris = remember(capsule.coverUris, capsule.coverUri) {
        capsule.coverUris.filter { it.isNotBlank() }.ifEmpty { listOf(capsule.coverUri) }
    }
    Card(
        modifier = Modifier
            .width(188.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(116.dp)
                    .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
            ) {
                if (uris.size >= 3) {
                    // 1 大 2 小拼貼封面
                    Row(modifier = Modifier.fillMaxSize()) {
                        CoverThumbnail(
                            uri = uris[0],
                            contentDescription = capsule.title,
                            host = covers,
                            modifier = Modifier
                                .weight(1.6f)
                                .fillMaxHeight()
                        )
                        Spacer(
                            modifier = Modifier
                                .width(2.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.surface)
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        ) {
                            CoverThumbnail(
                                uri = uris[1],
                                contentDescription = null,
                                host = covers,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            )
                            Spacer(
                                modifier = Modifier
                                    .height(2.dp)
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surface)
                            )
                            CoverThumbnail(
                                uri = uris[2],
                                contentDescription = null,
                                host = covers,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            )
                        }
                    }
                } else {
                    // 少於 3 張時優雅降級為單張封面
                    CoverThumbnail(
                        uri = uris.first(),
                        contentDescription = capsule.title,
                        host = covers,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                IconButton(
                    onClick = onRename,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(28.dp)
                        .background(Color(0x99000000), RoundedCornerShape(14.dp))
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "命名活動",
                        tint = Color.White,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            Column(modifier = Modifier.padding(10.dp)) {
                Text(
                    text = capsule.title,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${capsule.dateLabel} · ${capsule.photoCount} 張",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun AlbumCoverCard(
    title: String,
    subtitle: String,
    coverUri: String,
    covers: CoverThumbHost,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column {
            CoverThumbnail(
                uri = coverUri,
                contentDescription = title,
                host = covers,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
            )
            Column(modifier = Modifier.padding(10.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartAlbumEditorDialog(
    existing: SmartAlbumEntity?,
    cities: List<String>,
    venues: List<String>,
    buckets: List<BucketCount>,
    onDismiss: () -> Unit,
    onConfirm: (
        title: String,
        query: String,
        onlyScreenshots: Boolean,
        onlyWithText: Boolean,
        cityFilter: String?,
        scopeName: String,
        bucketFilter: String?,
        sourceFilter: String?
    ) -> Unit
) {
    var title by remember(existing) { mutableStateOf(existing?.title ?: "") }
    var query by remember(existing) { mutableStateOf(existing?.queryText ?: "") }
    var sourceFilter by remember(existing) {
        mutableStateOf(
            PhotoSourceType.fromKey(existing?.sourceFilter)?.key
                ?: if (existing?.onlyScreenshots == true) PhotoSourceType.SCREENSHOT.key else null
        )
    }
    var onlyWithText by remember(existing) { mutableStateOf(existing?.onlyWithText ?: false) }
    var cityFilter by remember(existing) { mutableStateOf(existing?.cityFilter ?: "") }
    var bucketFilter by remember(existing) { mutableStateOf(existing?.bucketFilter ?: "") }
    var scopeName by remember(existing) {
        mutableStateOf(
            runCatching { SearchScope.valueOf(existing?.scopeName ?: "ALL").name }.getOrDefault("ALL")
        )
    }
    var showCityMenu by remember { mutableStateOf(false) }
    var showBucketMenu by remember { mutableStateOf(false) }

    val placeOptions = remember(cities, venues) { (cities + venues).distinct() }

    val canSave = title.isNotBlank() && (
        query.isNotBlank() ||
            sourceFilter != null ||
            onlyWithText ||
            cityFilter.isNotBlank() ||
            bucketFilter.isNotBlank()
        )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "新增動態智慧相簿" else "編輯動態智慧相簿") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("相簿名稱（例：旅遊收據）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("語意或文字關鍵字（例：收據 發票 帳單）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 搜尋範圍晶片選擇
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "比對範圍",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        SearchScope.entries.forEach { scope ->
                            FilterChip(
                                selected = scopeName == scope.name,
                                onClick = { scopeName = scope.name },
                                label = { Text(scope.label) }
                            )
                        }
                    }
                }

                // 地點篩選（可手動輸入、下拉挑選或清除）
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = cityFilter,
                        onValueChange = { cityFilter = it },
                        label = { Text("地點條件（選填）") },
                        placeholder = { Text("不限地點") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        trailingIcon = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (cityFilter.isNotBlank()) {
                                    IconButton(
                                        onClick = { cityFilter = "" },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Clear,
                                            contentDescription = "清除地點條件",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                if (placeOptions.isNotEmpty()) {
                                    IconButton(
                                        onClick = { showCityMenu = true },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.ArrowDropDown,
                                            contentDescription = "選擇地點"
                                        )
                                    }
                                }
                            }
                        }
                    )
                    DropdownMenu(
                        expanded = showCityMenu,
                        onDismissRequest = { showCityMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("不限地點") },
                            onClick = {
                                cityFilter = ""
                                showCityMenu = false
                            }
                        )
                        HorizontalDivider()
                        placeOptions.take(20).forEach { place ->
                            DropdownMenuItem(
                                text = { Text(place) },
                                onClick = {
                                    cityFilter = place
                                    showCityMenu = false
                                }
                            )
                        }
                    }
                }

                // 資料夾篩選（可下拉挑選或清除）
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = bucketFilter,
                        onValueChange = { bucketFilter = it },
                        label = { Text("資料夾條件（選填）") },
                        placeholder = { Text("不限資料夾") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        trailingIcon = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (bucketFilter.isNotBlank()) {
                                    IconButton(
                                        onClick = { bucketFilter = "" },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Clear,
                                            contentDescription = "清除資料夾條件",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                if (buckets.isNotEmpty()) {
                                    IconButton(
                                        onClick = { showBucketMenu = true },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.ArrowDropDown,
                                            contentDescription = "選擇資料夾"
                                        )
                                    }
                                }
                            }
                        }
                    )
                    DropdownMenu(
                        expanded = showBucketMenu,
                        onDismissRequest = { showBucketMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("不限資料夾") },
                            onClick = {
                                bucketFilter = ""
                                showBucketMenu = false
                            }
                        )
                        HorizontalDivider()
                        buckets.forEach { bucket ->
                            DropdownMenuItem(
                                text = { Text("${bucket.bucketName}（${bucket.count} 張）") },
                                onClick = {
                                    bucketFilter = bucket.bucketName
                                    showBucketMenu = false
                                }
                            )
                        }
                    }
                }

                // 來源類型晶片選擇（全部來源 / 相機實拍 / 下載／存圖 / 螢幕截圖）
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "照片來源",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        FilterChip(
                            selected = sourceFilter == null,
                            onClick = { sourceFilter = null },
                            label = { Text("全部來源") }
                        )
                        PhotoSourceType.entries.forEach { src ->
                            FilterChip(
                                selected = sourceFilter == src.key,
                                onClick = { sourceFilter = src.key },
                                label = { Text(src.label) }
                            )
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = onlyWithText, onCheckedChange = { onlyWithText = it })
                    Text("只包含辨識出文字的照片")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave,
                onClick = {
                    val onlyScreenshots = sourceFilter == PhotoSourceType.SCREENSHOT.key
                    onConfirm(
                        title.trim(),
                        query.trim(),
                        onlyScreenshots,
                        onlyWithText,
                        cityFilter.trim().ifBlank { null },
                        scopeName,
                        bucketFilter.trim().ifBlank { null },
                        sourceFilter
                    )
                }
            ) { Text(if (existing == null) "建立" else "儲存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
