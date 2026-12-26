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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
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

private data class ActivePrefixToken(
    val prefixKey: String,
    val partialValue: String,
    val tokenStartIndex: Int
)

private data class AutocompleteOption(
    val label: String,
    val subtitle: String? = null,
    val icon: ImageVector,
    val insertText: String,
    val openDatePicker: Boolean = false
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    state: SearchUiState,
    recentSearches: List<RecentSearchEntity>,
    smartAlbums: List<SmartAlbumEntity>,
    cities: List<String>,
    venues: List<String>,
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
    var datePickerWritesToken by remember { mutableStateOf(false) }

    // 使用 TextFieldValue 管理游標，讓 Discord 式前綴補完後游標自動移至結尾
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(state.filter.query, TextRange(state.filter.query.length)))
    }
    LaunchedEffect(state.filter.query) {
        if (state.filter.query != fieldValue.text) {
            fieldValue = TextFieldValue(state.filter.query, TextRange(state.filter.query.length))
        }
    }

    fun applyQueryText(newText: String, submitImmediately: Boolean = false) {
        fieldValue = TextFieldValue(newText, TextRange(newText.length))
        if (submitImmediately) onSubmitSearch(newText) else onQueryChange(newText)
    }

    fun replaceLastToken(prefixToken: ActivePrefixToken?, replacement: String) {
        val current = fieldValue.text
        val next = if (prefixToken != null) {
            current.substring(0, prefixToken.tokenStartIndex) + replacement
        } else {
            val sep = if (current.isBlank() || current.endsWith(' ')) "" else " "
            current + sep + replacement
        }
        applyQueryText(next, submitImmediately = !replacement.endsWith(':'))
    }

    val activePrefix = remember(fieldValue.text) { parseActivePrefixToken(fieldValue.text) }

    val autocompleteOptions = remember(activePrefix, cities, venues, buckets) {
        val token = activePrefix ?: return@remember emptyList()
        val partial = token.partialValue.lowercase()
        when (token.prefixKey) {
            "地點", "loc", "city" -> {
                val merged = (cities + venues).distinct()
                merged.filter { partial.isBlank() || it.lowercase().contains(partial) }
                    .take(10)
                    .map { place ->
                        AutocompleteOption(
                            label = place,
                            subtitle = if (place in venues) "公開場館／地標" else "照片位置",
                            icon = Icons.Default.LocationOn,
                            insertText = "地點:$place "
                        )
                    }
            }
            "資料夾", "folder", "bucket" -> {
                buckets.filter { partial.isBlank() || it.bucketName.lowercase().contains(partial) }
                    .take(10)
                    .map { b ->
                        AutocompleteOption(
                            label = b.bucketName,
                            subtitle = "${b.count} 張照片",
                            icon = Icons.Default.Folder,
                            insertText = "資料夾:${b.bucketName} "
                        )
                    }
            }
            "時間", "time", "date" -> {
                val items = listOf(
                    AutocompleteOption("近 7 天", icon = Icons.Default.Schedule, insertText = "時間:近7天 "),
                    AutocompleteOption("近 30 天", icon = Icons.Default.Schedule, insertText = "時間:近30天 "),
                    AutocompleteOption("今年", icon = Icons.Default.Schedule, insertText = "時間:今年 "),
                    AutocompleteOption("去年", icon = Icons.Default.Schedule, insertText = "時間:去年 "),
                    AutocompleteOption(
                        label = "自訂日期區間…",
                        subtitle = "開啟日曆挑選起訖日期",
                        icon = Icons.Default.DateRange,
                        insertText = "",
                        openDatePicker = true
                    )
                )
                items.filter { partial.isBlank() || it.label.lowercase().contains(partial) }
            }
            "範圍", "scope" -> {
                listOf(
                    AutocompleteOption("文字", "只比對照片內 OCR 文字", Icons.Default.TextFields, "範圍:文字 "),
                    AutocompleteOption("內容", "只比對 AI 語意與主題", Icons.Default.ImageSearch, "範圍:內容 "),
                    AutocompleteOption("活動", "只比對活動、節日與地點", Icons.Default.LocationOn, "範圍:活動 "),
                    AutocompleteOption("全部", "綜合所有條件搜尋", Icons.Default.Search, "範圍:全部 ")
                ).filter { partial.isBlank() || it.label.contains(partial) }
            }
            "類型", "type" -> {
                listOf(
                    AutocompleteOption("截圖", "只看手機螢幕截圖", Icons.AutoMirrored.Filled.Input, "類型:截圖 "),
                    AutocompleteOption("含文字", "只看辨識出文字的照片", Icons.Default.TextFields, "類型:含文字 ")
                ).filter { partial.isBlank() || it.label.contains(partial) }
            }
            else -> emptyList()
        }
    }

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
        // 頂部 Discord 風格搜尋框
        OutlinedTextField(
            value = fieldValue,
            onValueChange = { next ->
                fieldValue = next
                onQueryChange(next.text)
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .onFocusChanged { isSearchFocused = it.isFocused },
            placeholder = { Text("輸入條件，例：地點:雲林 資料夾:Camera") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (showingResults || fieldValue.text.isNotEmpty()) {
                    IconButton(onClick = {
                        fieldValue = TextFieldValue("")
                        onClearSearch()
                    }) {
                        Icon(Icons.Default.Clear, contentDescription = "清除搜尋")
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSubmitSearch(fieldValue.text) })
        )

        // Discord 風格即時篩選／值自動補全浮層（直接接在搜尋框下方）
        if (activePrefix != null && autocompleteOptions.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 6.dp,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp)
                    .heightIn(max = 260.dp)
            ) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
                    Text(
                        text = "${activePrefix.prefixKey}：請選擇或繼續輸入",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                    autocompleteOptions.forEach { opt ->
                        ListItem(
                            headlineContent = { Text(opt.label, style = MaterialTheme.typography.bodyMedium) },
                            supportingContent = opt.subtitle?.let { sub ->
                                { Text(sub, style = MaterialTheme.typography.bodySmall) }
                            },
                            leadingContent = { Icon(opt.icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            modifier = Modifier.clickable {
                                if (opt.openDatePicker) {
                                    datePickerWritesToken = true
                                    showDatePicker = true
                                } else {
                                    replaceLastToken(activePrefix, opt.insertText)
                                }
                            }
                        )
                    }
                }
            }
        } else if (isSearchFocused && fieldValue.text.isBlank()) {
            // 剛點進空白搜尋框：立刻跳出 Discord 風格前綴選擇清單
            Surface(
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 6.dp,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp)
            ) {
                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                    Text(
                        text = "篩選條件（點選後自動接續下一項）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                    DiscordFilterRow(Icons.Default.LocationOn, "地點", "地點:", "依縣市、鄉鎮區或場館篩選") {
                        replaceLastToken(null, "地點:")
                    }
                    DiscordFilterRow(Icons.Default.Folder, "資料夾", "資料夾:", "依裝置資料夾（Camera、LINE…）篩選") {
                        replaceLastToken(null, "資料夾:")
                    }
                    DiscordFilterRow(Icons.Default.DateRange, "時間", "時間:", "近 7 天、今年、或自訂日期區間") {
                        replaceLastToken(null, "時間:")
                    }
                    DiscordFilterRow(Icons.Default.TextFields, "範圍", "範圍:", "僅文字、僅內容、活動／地點") {
                        replaceLastToken(null, "範圍:")
                    }
                    DiscordFilterRow(Icons.AutoMirrored.Filled.Input, "類型", "類型:", "截圖或含文字照片") {
                        replaceLastToken(null, "類型:")
                    }
                }
            }
        }

        // 快捷複合篩選晶片（也可快速插入前綴語法）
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
            FilterChip(
                selected = false,
                onClick = { replaceLastToken(null, "地點:") },
                leadingIcon = { Icon(Icons.Default.LocationOn, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("地點:") }
            )
            FilterChip(
                selected = false,
                onClick = { replaceLastToken(null, "資料夾:") },
                leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("資料夾:") }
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
                            datePickerWritesToken = false
                            showDatePicker = true
                        }
                    )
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
                                text = "目前可直接使用精準離線 OCR、活動／地標與日期區間篩選；下載端側模型後即可開啟自然語言語意找圖。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                        Text(
                            text = "組合搜尋範例（點選直接插入）",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                        DiscordFilterRow(Icons.Default.LocationOn, "地點:", "地點:雲林 資料夾:Camera", "點擊選取已去過的縣市·鄉鎮區或場館") {
                            replaceLastToken(null, "地點:")
                        }
                        DiscordFilterRow(Icons.Default.Folder, "資料夾:", "資料夾:Screenshots", "與其他條件同時疊加篩選") {
                            replaceLastToken(null, "資料夾:")
                        }
                        DiscordFilterRow(Icons.Default.DateRange, "時間:", "時間:今年 / 時間:2025-03~2025-05", "或直接開啟日曆選範圍") {
                            replaceLastToken(null, "時間:")
                        }
                    }
                }
            }
        } else {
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
                                        is RefineSuggestion.City -> replaceLastToken(null, "地點:${suggestion.name} ")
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
                        if (datePickerWritesToken && start != null) {
                            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                            val sStr = fmt.format(Date(start))
                            val eStr = end?.let { fmt.format(Date(it)) } ?: sStr
                            replaceLastToken(activePrefix, "時間:$sStr~$eStr ")
                        } else {
                            onSelectCustomDateRange(start, end)
                        }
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

private val knownPrefixKeys = setOf("地點", "loc", "city", "資料夾", "folder", "bucket", "時間", "time", "date", "範圍", "scope", "類型", "type")

private fun parseActivePrefixToken(raw: String): ActivePrefixToken? {
    if (raw.isEmpty() || raw.endsWith(' ')) return null
    val lastSpace = raw.lastIndexOf(' ')
    val startIdx = if (lastSpace >= 0) lastSpace + 1 else 0
    val token = raw.substring(startIdx)
    val sepIdx = token.indexOfAny(charArrayOf(':', '：'))
    if (sepIdx <= 0) return null
    val key = token.substring(0, sepIdx).lowercase()
    if (key !in knownPrefixKeys) return null
    val partial = token.substring(sepIdx + 1)
    return ActivePrefixToken(prefixKey = key, partialValue = partial, tokenStartIndex = startIdx)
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
    if (filter.cityName == null && !filter.query.contains("地點:")) {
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
    if (filter.timeRange == TimeRangeFilter.ALL && !filter.query.contains("時間:")) {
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
        leadingContent = { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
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
