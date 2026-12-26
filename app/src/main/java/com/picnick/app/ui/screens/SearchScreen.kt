package com.picnick.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Input
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.ImageSearch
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
import androidx.compose.runtime.LaunchedEffect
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
import com.picnick.app.domain.SearchResultItem
import com.picnick.app.domain.SearchScope
import com.picnick.app.domain.TimeRangeFilter
import com.picnick.app.ui.SearchUiState
import java.text.SimpleDateFormat
import java.util.Calendar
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
    var showSyntaxHelp by remember { mutableStateOf(false) }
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

    val showingResults = state.filter.hasActiveConstraints || state.activeHeaderTitle != null

    Column(modifier = Modifier.fillMaxSize()) {
        // 頂部搜尋框
        OutlinedTextField(
            value = state.filter.query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .onFocusChanged { isSearchFocused = it.isFocused },
            placeholder = { Text("搜文字、內容或活動（例：發票、地點:花博）") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (showingResults) {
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

        if (!showingResults) {
            // 清爽的搜尋首頁：最近搜尋 / 一鍵快捷入口 / 智慧相簿 / 可收合進階語法
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (recentSearches.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                }

                // 一鍵快捷入口
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isSearchFocused) "快速篩選" else "快速找圖",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AssistChip(
                            onClick = { onSelectScope(SearchScope.TEXT) },
                            leadingIcon = { Icon(Icons.Default.TextFields, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("僅搜文字") }
                        )
                        AssistChip(
                            onClick = { onSelectScope(SearchScope.CONTENT) },
                            leadingIcon = { Icon(Icons.Default.ImageSearch, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("僅搜內容") }
                        )
                        AssistChip(
                            onClick = { onSelectScope(SearchScope.EVENT_PLACE) },
                            leadingIcon = { Icon(Icons.Default.LocationOn, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("活動／地點") }
                        )
                        AssistChip(
                            onClick = onToggleScreenshots,
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Input, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("截圖") }
                        )
                        AssistChip(
                            onClick = { showDatePicker = true },
                            leadingIcon = { Icon(Icons.Default.DateRange, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("自訂日期") }
                        )
                    }
                }

                if (smartAlbums.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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

                // 可收合的進階語法面板（不再強迫新手一打開就看 6 列指令教學）
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showSyntaxHelp = !showSyntaxHelp }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("進階篩選語法", style = MaterialTheme.typography.titleSmall)
                            Icon(
                                imageVector = if (showSyntaxHelp) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null
                            )
                        }
                        AnimatedVisibility(visible = showSyntaxHelp) {
                            Column(modifier = Modifier.padding(bottom = 8.dp)) {
                                DiscordFilterRow(
                                    icon = Icons.Default.TextFields,
                                    title = "只搜尋圖片裡的文字",
                                    syntax = "範圍:文字",
                                    hint = "精準詞組比對，原圖螢光筆標記",
                                    onClick = { onSelectScope(SearchScope.TEXT) }
                                )
                                DiscordFilterRow(
                                    icon = Icons.Default.ImageSearch,
                                    title = "只搜尋畫面內容／主題",
                                    syntax = "範圍:內容",
                                    hint = "依端側語意與主題分類找圖",
                                    onClick = { onSelectScope(SearchScope.CONTENT) }
                                )
                                DiscordFilterRow(
                                    icon = Icons.Default.LocationOn,
                                    title = "指定地標或城市",
                                    syntax = "地點:花博",
                                    hint = "自動對應場館座標半徑或城市",
                                    onClick = { onAppendPrefix("地點:") }
                                )
                                DiscordFilterRow(
                                    icon = Icons.Default.DateRange,
                                    title = "指定年月區間",
                                    syntax = "時間:2025-03~2025-05",
                                    hint = "直接輸入或點日期選擇器",
                                    onClick = { showDatePicker = true }
                                )
                                DiscordFilterRow(
                                    icon = Icons.Default.Folder,
                                    title = "限定裝置資料夾",
                                    syntax = "資料夾:Screenshots",
                                    hint = "快速縮小到特定資料夾",
                                    onClick = { onAppendPrefix("資料夾:") }
                                )
                            }
                        }
                    }
                }
            }
        } else {
            // 結果列標頭＋一鍵存成動態智慧相簿
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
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

            // 動態追問縮小晶片（當結果超過 15 張時，依結果真實分佈自動建議）
            if (state.results.size > 15 && state.activeHeaderTitle == null) {
                val refineChips = remember(state.results, state.filter) {
                    buildRefineSuggestions(state.results, state.filter)
                }
                if (refineChips.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "縮小：",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        refineChips.forEach { suggestion ->
                            AssistChip(
                                onClick = {
                                    when (suggestion) {
                                        is RefineSuggestion.WithText -> onToggleWithText()
                                        is RefineSuggestion.Screenshots -> onToggleScreenshots()
                                        is RefineSuggestion.City -> onSelectCity(suggestion.name)
                                        is RefineSuggestion.YearMonth -> {
                                            val (s, e) = monthBounds(suggestion.year, suggestion.month)
                                            onSelectCustomDateRange(s, e)
                                        }
                                    }
                                },
                                label = { Text(suggestion.label) }
                            )
                        }
                    }
                }
            }

            if (state.results.isEmpty() && !state.isSearching) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("沒有符合條件的照片，試試換個關鍵字或放寬篩選條件", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                val resultGridState = rememberLazyGridState()
                LaunchedEffect(state.filter, state.activeHeaderTitle, state.results.firstOrNull()?.photo?.mediaId) {
                    if (state.results.isNotEmpty()) {
                        resultGridState.scrollToItem(0)
                    }
                }
                LazyVerticalGrid(
                    state = resultGridState,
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

private sealed class RefineSuggestion(val label: String) {
    class WithText(count: Int) : RefineSuggestion("含文字 $count")
    class Screenshots(count: Int) : RefineSuggestion("截圖 $count")
    class City(val name: String, count: Int) : RefineSuggestion("$name $count")
    class YearMonth(val year: Int, val month: Int, count: Int) : RefineSuggestion("${year}/${month}月 $count")
}

private fun buildRefineSuggestions(
    results: List<SearchResultItem>,
    filter: com.picnick.app.domain.SearchFilter
): List<RefineSuggestion> {
    val suggestions = mutableListOf<RefineSuggestion>()
    if (!filter.onlyWithText) {
        val cnt = results.count { it.photo.ocrText.isNotBlank() }
        if (cnt in 1 until results.size) suggestions += RefineSuggestion.WithText(cnt)
    }
    if (!filter.onlyScreenshots) {
        val cnt = results.count { it.photo.isScreenshot }
        if (cnt in 1 until results.size) suggestions += RefineSuggestion.Screenshots(cnt)
    }
    if (filter.cityName == null) {
        results.mapNotNull { it.photo.cityName }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(2)
            .forEach { (city, cnt) ->
                if (cnt in 2 until results.size) suggestions += RefineSuggestion.City(city, cnt)
            }
    }
    if (filter.timeRange == TimeRangeFilter.ALL) {
        val cal = Calendar.getInstance()
        val topYm = results.map { item ->
            cal.timeInMillis = item.photo.dateTakenMillis
            cal.get(Calendar.YEAR) to (cal.get(Calendar.MONTH) + 1)
        }.groupingBy { it }.eachCount().maxByOrNull { it.value }
        if (topYm != null && topYm.value in 2 until results.size) {
            suggestions += RefineSuggestion.YearMonth(topYm.key.first, topYm.key.second, topYm.value)
        }
    }
    return suggestions.take(5)
}

private fun monthBounds(year: Int, month: Int): Pair<Long, Long> {
    val startCal = Calendar.getInstance().apply {
        set(year, month - 1, 1, 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }
    val endCal = Calendar.getInstance().apply {
        set(year, month - 1, 1, 23, 59, 59)
        set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
        set(Calendar.MILLISECOND, 999)
    }
    return startCal.timeInMillis to endCal.timeInMillis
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
