package com.picnick.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.Input
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.RecentSearchEntity
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.domain.SearchScope
import com.picnick.app.domain.TimeRangeFilter
import com.picnick.app.ui.SearchUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    state: SearchUiState,
    recentSearches: List<RecentSearchEntity>,
    smartAlbums: List<SmartAlbumEntity>,
    cities: List<String>,
    buckets: List<BucketCount>,
    modelState: ModelDownloadState,
    onQueryChange: (String) -> Unit,
    onSubmitSearch: (String) -> Unit,
    onClearSearch: () -> Unit,
    onDismissInference: (String) -> Unit,
    onSelectScope: (SearchScope) -> Unit,
    onToggleScreenshots: () -> Unit,
    onToggleWithText: () -> Unit,
    onSelectTimeRange: (TimeRangeFilter) -> Unit,
    onSelectCustomDateRange: (Long?, Long?) -> Unit,
    onSelectCity: (String?) -> Unit,
    onSelectBucket: (String?) -> Unit,
    onAppendPrefix: (String) -> Unit,
    onOpenSmartAlbum: (SmartAlbumEntity) -> Unit,
    onSaveCurrentAsSmartAlbum: (String) -> Unit,
    onClearRecent: () -> Unit,
    onOpenSettings: () -> Unit,
    onPhotoClick: (Long) -> Unit
) {
    val context = LocalContext.current
    var showTimeMenu by remember { mutableStateOf(false) }
    var showCityMenu by remember { mutableStateOf(false) }
    var showBucketMenu by remember { mutableStateOf(false) }
    var showScopeMenu by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var albumTitleInput by remember { mutableStateOf("") }
    var isSearchFocused by remember { mutableStateOf(false) }

    val timeLabel = remember(state.filter.timeRange, state.filter.customStartMillis, state.filter.customEndMillis) {
        if (state.filter.timeRange == TimeRangeFilter.CUSTOM &&
            (state.filter.customStartMillis != null || state.filter.customEndMillis != null)
        ) {
            val fmt = SimpleDateFormat("yy/MM/dd", Locale.US)
            val s = state.filter.customStartMillis?.let { fmt.format(Date(it)) } ?: "最早"
            val e = state.filter.customEndMillis?.let { fmt.format(Date(it)) } ?: "最新"
            "$s~$e"
        } else {
            state.filter.timeRange.label
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 頂部搜尋框
        OutlinedTextField(
            value = state.filter.query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .onFocusChanged { isSearchFocused = it.isFocused },
            placeholder = { Text("搜文字、內容或活動（例：發票、地點:台北）") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (state.filter.hasActiveConstraints) {
                    IconButton(onClick = onClearSearch) {
                        Icon(Icons.Default.Clear, contentDescription = "清除搜尋")
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSubmitSearch(state.filter.query) })
        )

        // 快捷複合篩選晶片
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 搜尋範圍（全部 / 僅文字 / 僅內容 / 活動／地點）
            Box {
                FilterChip(
                    selected = state.filter.scope != SearchScope.ALL,
                    onClick = { showScopeMenu = true },
                    leadingIcon = { Icon(Icons.Default.Category, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("範圍：${state.filter.scope.label}") }
                )
                DropdownMenu(expanded = showScopeMenu, onDismissRequest = { showScopeMenu = false }) {
                    SearchScope.entries.forEach { scope ->
                        DropdownMenuItem(
                            text = { Text(scope.label) },
                            onClick = {
                                onSelectScope(scope)
                                showScopeMenu = false
                            }
                        )
                    }
                }
            }

            FilterChip(
                selected = state.filter.onlyWithText,
                onClick = onToggleWithText,
                label = { Text("含文字") }
            )
            FilterChip(
                selected = state.filter.onlyScreenshots,
                onClick = onToggleScreenshots,
                label = { Text("截圖") }
            )
            Box {
                FilterChip(
                    selected = state.filter.timeRange != TimeRangeFilter.ALL,
                    onClick = { showTimeMenu = true },
                    leadingIcon = { Icon(Icons.Default.Schedule, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(timeLabel) }
                )
                DropdownMenu(expanded = showTimeMenu, onDismissRequest = { showTimeMenu = false }) {
                    TimeRangeFilter.entries.filter { it != TimeRangeFilter.CUSTOM }.forEach { range ->
                        DropdownMenuItem(
                            text = { Text(range.label) },
                            onClick = {
                                onSelectTimeRange(range)
                                showTimeMenu = false
                            }
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("自訂日期區間…") },
                        leadingIcon = { Icon(Icons.Default.DateRange, contentDescription = null) },
                        onClick = {
                            showTimeMenu = false
                            showDatePicker = true
                        }
                    )
                }
            }
            Box {
                FilterChip(
                    selected = state.filter.cityName != null,
                    onClick = { showCityMenu = true },
                    leadingIcon = { Icon(Icons.Default.LocationOn, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(state.filter.cityName ?: "地點") }
                )
                DropdownMenu(expanded = showCityMenu, onDismissRequest = { showCityMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("全部地點") },
                        onClick = {
                            onSelectCity(null)
                            showCityMenu = false
                        }
                    )
                    if (cities.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text("尚未從照片 EXIF 解析出城市") },
                            onClick = { showCityMenu = false },
                            enabled = false
                        )
                    } else {
                        cities.forEach { city ->
                            DropdownMenuItem(
                                text = { Text(city) },
                                onClick = {
                                    onSelectCity(city)
                                    showCityMenu = false
                                }
                            )
                        }
                    }
                }
            }
            if (buckets.isNotEmpty()) {
                Box {
                    FilterChip(
                        selected = state.filter.bucketName != null,
                        onClick = { showBucketMenu = true },
                        leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text(state.filter.bucketName ?: "資料夾") }
                    )
                    DropdownMenu(expanded = showBucketMenu, onDismissRequest = { showBucketMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("全部資料夾") },
                            onClick = {
                                onSelectBucket(null)
                                showBucketMenu = false
                            }
                        )
                        buckets.forEach { bucket ->
                            DropdownMenuItem(
                                text = { Text("${bucket.bucketName}（${bucket.count}）") },
                                onClick = {
                                    onSelectBucket(bucket.bucketName)
                                    showBucketMenu = false
                                }
                            )
                        }
                    }
                }
            }
        }

        // 知識包推斷晶片
        if (state.inferredChips.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "推斷：",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                state.inferredChips.forEach { chip ->
                    InputChip(
                        selected = true,
                        onClick = { onDismissInference(chip.key) },
                        label = { Text(chip.label) },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Default.Clear,
                                contentDescription = "取消此推斷",
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    )
                }
            }
        }

        if (state.isSearching) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }

        if (!state.filter.hasActiveConstraints) {
            // Discord 風格篩選引導面板 ＋ 狀態與捷徑
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(vertical = 8.dp)) {
                        Text(
                            text = if (isSearchFocused) "快速套用篩選" else "篩選",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                        DiscordFilterRow(
                            icon = Icons.Default.TextFields,
                            title = "只搜尋圖片裡的文字",
                            syntax = "範圍:文字",
                            hint = "精準詞組比對，點進原圖播放螢光筆標記",
                            onClick = { onSelectScope(SearchScope.TEXT) }
                        )
                        DiscordFilterRow(
                            icon = Icons.Default.ImageSearch,
                            title = "只搜尋畫面內容／主題",
                            syntax = "範圍:內容",
                            hint = "依端側語意與主題分類找圖（不受文字干擾）",
                            onClick = { onSelectScope(SearchScope.CONTENT) }
                        )
                        DiscordFilterRow(
                            icon = Icons.Default.LocationOn,
                            title = "搜尋公開活動與地點",
                            syntax = "範圍:活動",
                            hint = "依節日、場館、活動日期與 EXIF 地點找圖",
                            onClick = { onSelectScope(SearchScope.EVENT_PLACE) }
                        )
                        DiscordFilterRow(
                            icon = Icons.Default.DateRange,
                            title = "指定日期區間",
                            syntax = "時間:YYYY-MM~YYYY-MM",
                            hint = "打開日曆範圍選擇器",
                            onClick = { showDatePicker = true }
                        )
                        DiscordFilterRow(
                            icon = Icons.Default.Input,
                            title = "只看截圖",
                            syntax = "類型:截圖",
                            hint = "快速篩出手機畫面截圖",
                            onClick = onToggleScreenshots
                        )
                        if (cities.isNotEmpty()) {
                            DiscordFilterRow(
                                icon = Icons.Default.Folder,
                                title = "依地點或資料夾篩選",
                                syntax = "地點: / 資料夾:",
                                hint = "插入語法後接著輸入名稱",
                                onClick = { onAppendPrefix("地點:") }
                            )
                        }
                    }
                }

                if (modelState !is ModelDownloadState.Ready) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenSettings)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "端側語意模型尚未下載",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "目前可直接使用精準離線 OCR、節日／地標與日期區間篩選；下載端側模型後即可開啟自然語言語意找圖。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }

                if (recentSearches.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("最近搜尋", style = MaterialTheme.typography.titleSmall)
                        TextButton(onClick = onClearRecent) { Text("清除") }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        recentSearches.forEach { item ->
                            AssistChip(
                                onClick = { onSubmitSearch(item.query) },
                                label = { Text(item.query) }
                            )
                        }
                    }
                }

                if (smartAlbums.isNotEmpty()) {
                    Text("動態智慧相簿捷徑", style = MaterialTheme.typography.titleSmall)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        smartAlbums.forEach { album ->
                            AssistChip(
                                onClick = { onOpenSmartAlbum(album) },
                                label = { Text(album.title) }
                            )
                        }
                    }
                }
            }
        } else {
            // 結果列標頭＋一鍵存成動態智慧相簿
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.activeHeaderTitle?.let { "$it（${state.results.size} 張）" }
                        ?: "找到 ${state.results.size} 張照片",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (state.filter.query.isNotBlank() && state.activeHeaderTitle == null) {
                    TextButton(
                        onClick = {
                            albumTitleInput = state.filter.query
                            showSaveDialog = true
                        }
                    ) {
                        Icon(Icons.Default.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("存為智慧相簿")
                    }
                }
            }

            if (state.results.isEmpty() && !state.isSearching) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("沒有符合條件的照片，試試換個關鍵字或放寬篩選條件", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(state.results, key = { it.photo.mediaId }) { item ->
                        val thumbReq = remember(item.photo.contentUri) {
                            ImageRequest.Builder(context)
                                .data(item.photo.contentUri)
                                .size(256)
                                .crossfade(false)
                                .build()
                        }
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { onPhotoClick(item.photo.mediaId) }
                        ) {
                            AsyncImage(
                                model = thumbReq,
                                contentDescription = item.photo.displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            val badgeText = item.matchedSnippet.ifBlank { item.matchReason }
                            if (badgeText.isNotBlank()) {
                                Text(
                                    text = buildHighlightedText(badgeText, state.highlightTerms),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .fillMaxWidth()
                                        .background(Color(0xB3000000))
                                        .padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        val pickerState = rememberDateRangePickerState(
            initialSelectedStartDateMillis = state.filter.customStartMillis,
            initialSelectedEndDateMillis = state.filter.customEndMillis
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        val start = pickerState.selectedStartDateMillis
                        val end = pickerState.selectedEndDateMillis?.let { it + 24L * 60 * 60 * 1000 - 1 }
                        onSelectCustomDateRange(start, end)
                        showDatePicker = false
                    }
                ) { Text("套用") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("取消") }
            }
        ) {
            DateRangePicker(
                state = pickerState,
                title = { Text("選擇日期區間", modifier = Modifier.padding(16.dp)) },
                modifier = Modifier.height(420.dp)
            )
        }
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("建立動態智慧相簿") },
            text = {
                OutlinedTextField(
                    value = albumTitleInput,
                    onValueChange = { albumTitleInput = it },
                    label = { Text("相簿名稱") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    enabled = albumTitleInput.isNotBlank(),
                    onClick = {
                        onSaveCurrentAsSmartAlbum(albumTitleInput)
                        showSaveDialog = false
                    }
                ) { Text("儲存") }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun DiscordFilterRow(
    icon: ImageVector,
    title: String,
    syntax: String,
    hint: String,
    onClick: () -> Unit
) {
    ListItem(
        headlineContent = { Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium) },
        supportingContent = {
            Text(
                "$syntax · $hint",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        leadingContent = { Icon(icon, contentDescription = null) },
        modifier = Modifier.clickable(onClick = onClick)
    )
}

internal fun buildHighlightedText(text: String, terms: List<String>) = buildAnnotatedString {
    append(text)
    if (terms.isEmpty()) return@buildAnnotatedString
    for (term in terms) {
        if (term.isBlank()) continue
        var startIdx = 0
        while (startIdx < text.length) {
            val found = text.indexOf(term, startIndex = startIdx, ignoreCase = true)
            if (found < 0) break
            addStyle(
                style = SpanStyle(
                    background = Color(0xFFFFEB3B),
                    color = Color.Black,
                    fontWeight = FontWeight.SemiBold
                ),
                start = found,
                end = found + term.length
            )
            startIdx = found + term.length
        }
    }
}
