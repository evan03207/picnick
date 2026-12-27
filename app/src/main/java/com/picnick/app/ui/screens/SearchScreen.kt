package com.picnick.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Input
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CityCount
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.RecentSearchEntity
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.domain.SearchFilter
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
    val tokenStartIndex: Int,
    val tokenEndIndex: Int
)

private sealed interface AutocompleteAction {
    data class SelectCity(val value: String) : AutocompleteAction
    data class SelectBucket(val value: String) : AutocompleteAction
    data class SelectTimeRange(val range: TimeRangeFilter) : AutocompleteAction
    data class SelectCustomDateRange(val startMillis: Long, val endMillis: Long) : AutocompleteAction
    data object OpenDatePicker : AutocompleteAction
    data class SelectScope(val scope: SearchScope) : AutocompleteAction
    data class SelectSourceType(val sourceType: PhotoSourceType) : AutocompleteAction
    data object EnableWithText : AutocompleteAction
}

private data class AutocompleteOption(
    val label: String,
    val subtitle: String? = null,
    val icon: ImageVector,
    val action: AutocompleteAction
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    state: SearchUiState,
    recentSearches: List<RecentSearchEntity>,
    smartAlbums: List<SmartAlbumEntity>,
    cities: List<String>,
    cityCounts: List<CityCount> = emptyList(),
    venues: List<String>,
    buckets: List<BucketCount>,
    modelState: ModelDownloadState,
    onQueryChange: (String) -> Unit,
    onSubmitSearch: (String) -> Unit,
    onClearSearch: () -> Unit,
    onDismissInference: (String) -> Unit,
    onSelectScope: (SearchScope) -> Unit,
    onToggleScreenshots: () -> Unit,
    onSelectSourceType: (PhotoSourceType?) -> Unit = {},
    onToggleWithText: () -> Unit,
    onSelectTimeRange: (TimeRangeFilter) -> Unit,
    onSelectCustomDateRange: (Long?, Long?) -> Unit,
    onSelectCity: (String?) -> Unit,
    onSelectBucket: (String?) -> Unit,
    onAppendPrefix: (String) -> Unit = {},
    onOpenSmartAlbum: (SmartAlbumEntity) -> Unit,
    onSaveCurrentAsSmartAlbum: (String) -> Unit,
    onClearRecent: () -> Unit,
    onOpenSettings: () -> Unit,
    onPhotoClick: (mediaId: Long, orderedIds: List<Long>) -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val searchFocusRequester = remember { FocusRequester() }
    var showDatePicker by remember { mutableStateOf(false) }
    var pendingRemoveToken by remember { mutableStateOf<ActivePrefixToken?>(null) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var albumTitleInput by remember { mutableStateOf("") }
    var isSearchFocused by remember { mutableStateOf(false) }
    var isFilterDrawerExpanded by remember { mutableStateOf(false) }
    var isAutocompleteDismissed by remember { mutableStateOf(false) }

    // 使用 TextFieldValue 管理游標，讓前綴偵測支援游標所在位置
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(state.filter.query, TextRange(state.filter.query.length)))
    }
    LaunchedEffect(state.filter.query) {
        if (state.filter.query != fieldValue.text) {
            fieldValue = TextFieldValue(state.filter.query, TextRange(state.filter.query.length))
        }
    }

    fun removeTokenFromField(token: ActivePrefixToken?) {
        if (token == null) return
        val raw = fieldValue.text
        val safeStart = token.tokenStartIndex.coerceIn(0, raw.length)
        val safeEnd = token.tokenEndIndex.coerceIn(safeStart, raw.length)
        val before = raw.substring(0, safeStart).trimEnd()
        val after = raw.substring(safeEnd).trimStart()
        val cleaned = when {
            before.isEmpty() -> after
            after.isEmpty() -> before
            else -> "$before $after"
        }
        val newCursor = before.length.coerceIn(0, cleaned.length)
        fieldValue = TextFieldValue(cleaned, TextRange(newCursor))
        onQueryChange(cleaned)
    }

    fun insertPrefixAndFocus(prefix: String) {
        val current = fieldValue.text
        val trimmed = current.trimEnd()
        val next = when {
            current.isBlank() -> prefix
            trimmed.endsWith(prefix) -> trimmed
            else -> "$trimmed $prefix"
        }
        isFilterDrawerExpanded = false
        isAutocompleteDismissed = false
        fieldValue = TextFieldValue(next, TextRange(next.length))
        onQueryChange(next)
        runCatching { searchFocusRequester.requestFocus() }
    }

    val activePrefix = remember(fieldValue.text, fieldValue.selection) {
        parseActivePrefixToken(fieldValue)
    }

    val autocompleteOptions = remember(activePrefix, cities, cityCounts, venues, buckets) {
        val token = activePrefix ?: return@remember emptyList()
        val rawPartial = token.partialValue.trim()
        val partial = rawPartial.lowercase()
        val partialNoSpace = partial.replace(" ", "")
        when (token.prefixKey) {
            "地點", "loc", "city" -> {
                buildLocationAutocompleteOptions(
                    rawPartial = rawPartial,
                    cities = cities,
                    cityCounts = cityCounts,
                    venues = venues
                )
            }
            "資料夾", "folder", "bucket" -> {
                buckets.filter { partial.isBlank() || it.bucketName.lowercase().contains(partial) }
                    .take(10)
                    .map { b ->
                        AutocompleteOption(
                            label = b.bucketName,
                            subtitle = "${b.count} 張照片",
                            icon = Icons.Default.Folder,
                            action = AutocompleteAction.SelectBucket(b.bucketName)
                        )
                    }
            }
            "時間", "time", "date" -> {
                val (last3mStart, last3mEnd) = rollingScaleBounds(months = 3)
                val (last9yStart, last9yEnd) = rollingScaleBounds(months = 12 * 9)
                val items = listOf(
                    AutocompleteOption("近 7 天", icon = Icons.Default.Schedule, action = AutocompleteAction.SelectTimeRange(TimeRangeFilter.LAST_7_DAYS)),
                    AutocompleteOption("近 30 天", icon = Icons.Default.Schedule, action = AutocompleteAction.SelectTimeRange(TimeRangeFilter.LAST_30_DAYS)),
                    AutocompleteOption("近 3 個月", icon = Icons.Default.Schedule, action = AutocompleteAction.SelectCustomDateRange(last3mStart, last3mEnd)),
                    AutocompleteOption("今年", icon = Icons.Default.Schedule, action = AutocompleteAction.SelectTimeRange(TimeRangeFilter.THIS_YEAR)),
                    AutocompleteOption("去年", icon = Icons.Default.Schedule, action = AutocompleteAction.SelectTimeRange(TimeRangeFilter.LAST_YEAR)),
                    AutocompleteOption("近 9 年", icon = Icons.Default.Schedule, action = AutocompleteAction.SelectCustomDateRange(last9yStart, last9yEnd)),
                    AutocompleteOption(
                        label = "點選年月區間…",
                        subtitle = "開啟 9 年～1 個月點選器",
                        icon = Icons.Default.DateRange,
                        action = AutocompleteAction.OpenDatePicker
                    )
                )
                items.filter {
                    partialNoSpace.isBlank() ||
                        it.label.replace(" ", "").lowercase().contains(partialNoSpace)
                }
            }
            "範圍", "scope" -> {
                listOf(
                    AutocompleteOption("文字", "只比對照片內 OCR 文字", Icons.Default.TextFields, AutocompleteAction.SelectScope(SearchScope.TEXT)),
                    AutocompleteOption("內容", "只比對 AI 語意與主題", Icons.Default.ImageSearch, AutocompleteAction.SelectScope(SearchScope.CONTENT)),
                    AutocompleteOption("活動", "只比對活動、節日與地點", Icons.Default.LocationOn, AutocompleteAction.SelectScope(SearchScope.EVENT_PLACE)),
                    AutocompleteOption("全部", "綜合所有條件搜尋", Icons.Default.Search, AutocompleteAction.SelectScope(SearchScope.ALL))
                ).filter { partial.isBlank() || it.label.lowercase().contains(partial) }
            }
            "類型", "type" -> {
                listOf(
                    AutocompleteOption(
                        label = PhotoSourceType.CAMERA.label,
                        subtitle = "鏡頭拍攝的原圖",
                        icon = Icons.Default.PhotoCamera,
                        action = AutocompleteAction.SelectSourceType(PhotoSourceType.CAMERA)
                    ),
                    AutocompleteOption(
                        label = PhotoSourceType.DOWNLOADED.label,
                        subtitle = "瀏覽器或通訊軟體下載圖",
                        icon = Icons.Default.Download,
                        action = AutocompleteAction.SelectSourceType(PhotoSourceType.DOWNLOADED)
                    ),
                    AutocompleteOption(
                        label = PhotoSourceType.SCREENSHOT.label,
                        subtitle = "只看手機螢幕截圖",
                        icon = Icons.Default.Screenshot,
                        action = AutocompleteAction.SelectSourceType(PhotoSourceType.SCREENSHOT)
                    ),
                    AutocompleteOption(
                        label = "含文字",
                        subtitle = "只看辨識出文字的照片",
                        icon = Icons.Default.TextFields,
                        action = AutocompleteAction.EnableWithText
                    )
                ).filter {
                    partial.isBlank() ||
                        it.label.lowercase().contains(partial) ||
                        (it.action is AutocompleteAction.SelectSourceType && it.action.sourceType.key.contains(partial))
                }
            }
            else -> emptyList()
        }
    }

    val timeLabel = remember(state.filter.timeRange, state.filter.customStartMillis, state.filter.customEndMillis) {
        if (state.filter.timeRange == TimeRangeFilter.CUSTOM &&
            (state.filter.customStartMillis != null || state.filter.customEndMillis != null)
        ) {
            formatCustomDateRangeLabel(state.filter.customStartMillis, state.filter.customEndMillis)
        } else {
            state.filter.timeRange.label
        }
    }

    val activeSourceType = remember(state.filter.sourceType, state.filter.onlyScreenshots) {
        state.filter.sourceType
            ?: if (state.filter.onlyScreenshots) PhotoSourceType.SCREENSHOT else null
    }

    val hasFilterCapsules = remember(state.filter, activeSourceType, state.inferredChips) {
        state.filter.cityName != null ||
            state.filter.bucketName != null ||
            state.filter.timeRange != TimeRangeFilter.ALL ||
            state.filter.scope != SearchScope.ALL ||
            activeSourceType != null ||
            state.filter.onlyWithText ||
            state.filter.categoryKey != null ||
            state.inferredChips.isNotEmpty()
    }

    val showAutocompleteDrawer = activePrefix != null &&
        autocompleteOptions.isNotEmpty() &&
        isSearchFocused &&
        !isAutocompleteDismissed
    val showingResults = state.filter.hasActiveConstraints || state.activeHeaderTitle != null

    Column(modifier = Modifier.fillMaxSize()) {
        // 頂部真・膠囊化 Discord 搜尋框
        OutlinedTextField(
            value = fieldValue,
            onValueChange = { next ->
                isAutocompleteDismissed = false
                fieldValue = next
                onQueryChange(next.text)
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .focusRequester(searchFocusRequester)
                .onFocusChanged { isSearchFocused = it.isFocused },
            placeholder = { Text("搜尋內容、文字或活動", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (showingResults || fieldValue.text.isNotEmpty()) {
                    IconButton(onClick = {
                        fieldValue = TextFieldValue("")
                        isFilterDrawerExpanded = false
                        isAutocompleteDismissed = true
                        focusManager.clearFocus()
                        onClearSearch()
                    }) {
                        Icon(Icons.Default.Clear, contentDescription = "清除搜尋")
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                isFilterDrawerExpanded = false
                isAutocompleteDismissed = true
                focusManager.clearFocus()
                onSubmitSearch(fieldValue.text)
            })
        )

        // 單一真相來源：已套用條件膠囊列（FlowRow，點 × 立即移除單一條件）
        if (hasFilterCapsules) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                state.filter.cityName?.let { city ->
                    val displayCity = PlaceNameLocalizer.toChineseLabel(city).ifBlank { city }
                    AppliedFilterCapsule(
                        label = "📍 $displayCity",
                        onRemove = { onSelectCity(null) }
                    )
                }
                state.filter.bucketName?.let { bucket ->
                    AppliedFilterCapsule(
                        label = "📁 $bucket",
                        onRemove = { onSelectBucket(null) }
                    )
                }
                if (state.filter.timeRange != TimeRangeFilter.ALL) {
                    AppliedFilterCapsule(
                        label = "📅 $timeLabel",
                        onRemove = { onSelectTimeRange(TimeRangeFilter.ALL) }
                    )
                }
                if (state.filter.scope != SearchScope.ALL) {
                    AppliedFilterCapsule(
                        label = "🎯 ${state.filter.scope.label}",
                        onRemove = { onSelectScope(SearchScope.ALL) }
                    )
                }
                activeSourceType?.let { src ->
                    val prefix = when (src) {
                        PhotoSourceType.CAMERA -> "📷"
                        PhotoSourceType.DOWNLOADED -> "⬇"
                        PhotoSourceType.SCREENSHOT -> "🖼"
                    }
                    AppliedFilterCapsule(
                        label = "$prefix ${src.label}",
                        onRemove = { onSelectSourceType(null) }
                    )
                }
                if (state.filter.onlyWithText) {
                    AppliedFilterCapsule(
                        label = "📝 含文字",
                        onRemove = onToggleWithText
                    )
                }
                state.filter.categoryKey?.let { catKey ->
                    AppliedFilterCapsule(
                        label = "🏷 ${DefaultCategories.displayNameFor(catKey)}",
                        onRemove = onClearSearch
                    )
                }
                state.inferredChips.forEach { chip ->
                    InputChip(
                        selected = true,
                        onClick = { onDismissInference(chip.key) },
                        label = { Text(chip.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Default.Clear,
                                contentDescription = "取消推斷",
                                modifier = Modifier.size(14.dp)
                            )
                        },
                        colors = InputChipDefaults.inputChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            selectedLeadingIconColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            selectedTrailingIconColor = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    )
                }
            }
        }

        // 輕量「＋篩選」捷徑列（含明確「篩選清單 ▾ / 收起篩選 ▴」開關，不自動撐開佔據畫面）
        if (!showAutocompleteDrawer) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = isFilterDrawerExpanded,
                    onClick = { isFilterDrawerExpanded = !isFilterDrawerExpanded },
                    label = {
                        Text(
                            text = if (isFilterDrawerExpanded) "收起篩選 ▴" else "篩選清單 ▾",
                            maxLines = 1
                        )
                    }
                )
                AssistChip(
                    onClick = { insertPrefixAndFocus("地點:") },
                    leadingIcon = { Icon(Icons.Default.LocationOn, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("地點") }
                )
                AssistChip(
                    onClick = { insertPrefixAndFocus("資料夾:") },
                    leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("資料夾") }
                )
                AssistChip(
                    onClick = {
                        isFilterDrawerExpanded = false
                        focusManager.clearFocus()
                        pendingRemoveToken = null
                        showDatePicker = true
                    },
                    leadingIcon = { Icon(Icons.Default.DateRange, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("日期") }
                )
                AssistChip(
                    onClick = { insertPrefixAndFocus("範圍:") },
                    leadingIcon = { Icon(Icons.Default.Category, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("範圍") }
                )
                AssistChip(
                    onClick = { insertPrefixAndFocus("類型:") },
                    leadingIcon = { Icon(Icons.Default.TextFields, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("類型") }
                )
            }
        }

        // Discord 風格懸浮感自動補全抽屜：點選後立即轉成膠囊、移除文字前綴並自動收合
        if (showAutocompleteDrawer) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .heightIn(max = 200.dp)
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${activePrefix!!.prefixKey}：點選加入條件膠囊",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "收起 ▴",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    if (activePrefix.partialValue.isBlank()) {
                                        removeTokenFromField(activePrefix)
                                    }
                                    isAutocompleteDismissed = true
                                    isFilterDrawerExpanded = false
                                    focusManager.clearFocus()
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    autocompleteOptions.forEach { opt ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .clickable {
                                    when (val act = opt.action) {
                                        is AutocompleteAction.SelectCity -> {
                                            removeTokenFromField(activePrefix)
                                            onSelectCity(act.value)
                                        }
                                        is AutocompleteAction.SelectBucket -> {
                                            removeTokenFromField(activePrefix)
                                            onSelectBucket(act.value)
                                        }
                                        is AutocompleteAction.SelectTimeRange -> {
                                            removeTokenFromField(activePrefix)
                                            onSelectTimeRange(act.range)
                                        }
                                        is AutocompleteAction.SelectCustomDateRange -> {
                                            removeTokenFromField(activePrefix)
                                            onSelectCustomDateRange(act.startMillis, act.endMillis)
                                        }
                                        AutocompleteAction.OpenDatePicker -> {
                                            pendingRemoveToken = activePrefix
                                            showDatePicker = true
                                        }
                                        is AutocompleteAction.SelectScope -> {
                                            removeTokenFromField(activePrefix)
                                            onSelectScope(act.scope)
                                        }
                                        is AutocompleteAction.SelectSourceType -> {
                                            removeTokenFromField(activePrefix)
                                            onSelectSourceType(act.sourceType)
                                        }
                                        AutocompleteAction.EnableWithText -> {
                                            removeTokenFromField(activePrefix)
                                            if (!state.filter.onlyWithText) onToggleWithText()
                                        }
                                    }
                                    isFilterDrawerExpanded = false
                                    isAutocompleteDismissed = true
                                    focusManager.clearFocus()
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                opt.icon,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = opt.label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            opt.subtitle?.let { sub ->
                                Text(
                                    text = sub,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }

        // 僅在使用者主動點擊「篩選清單 ▾」時才展開精簡單行篩選列表
        AnimatedVisibility(visible = isFilterDrawerExpanded && !showAutocompleteDrawer) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "加入篩選膠囊",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "收起 ▴",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    isFilterDrawerExpanded = false
                                    focusManager.clearFocus()
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    CompactFilterDrawerRow(Icons.Default.LocationOn, "地點", "縣市、鄉鎮區或場館") {
                        insertPrefixAndFocus("地點:")
                    }
                    CompactFilterDrawerRow(Icons.Default.Folder, "資料夾", "Camera、LINE 等資料夾") {
                        insertPrefixAndFocus("資料夾:")
                    }
                    CompactFilterDrawerRow(Icons.Default.DateRange, "時間", "9 年～1 個月點選器") {
                        isFilterDrawerExpanded = false
                        focusManager.clearFocus()
                        pendingRemoveToken = null
                        showDatePicker = true
                    }
                    CompactFilterDrawerRow(Icons.Default.Category, "範圍", "僅文字、僅內容、活動") {
                        insertPrefixAndFocus("範圍:")
                    }
                    CompactFilterDrawerRow(Icons.AutoMirrored.Filled.Input, "類型", "實拍、下載、截圖、含文字") {
                        insertPrefixAndFocus("類型:")
                    }
                }
            }
        }

        if (state.isSearching) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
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
                            text = "快速組合篩選（點選加入膠囊）",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                        DiscordFilterRow(Icons.Default.LocationOn, "地點:", "地點:胡志明市 / 台北", "點擊選取已去過的城市或輸入地點") {
                            insertPrefixAndFocus("地點:")
                        }
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        DiscordFilterRow(Icons.Default.Folder, "資料夾:", "資料夾:Camera", "依裝置資料夾與其他條件自由疊加") {
                            insertPrefixAndFocus("資料夾:")
                        }
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        DiscordFilterRow(Icons.Default.DateRange, "時間:", "近 1 個月 ～ 近 9 年", "點選年月或快速尺標，免手動輸入日期格式") {
                            insertPrefixAndFocus("時間:")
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
                if (state.filter.hasActiveConstraints && state.activeHeaderTitle == null) {
                    TextButton(
                        onClick = {
                            albumTitleInput = state.filter.query.ifBlank {
                                listOfNotNull(
                                    state.filter.cityName?.let { PlaceNameLocalizer.toChineseLabel(it).ifBlank { it } },
                                    state.filter.bucketName,
                                    activeSourceType?.label,
                                    if (state.filter.onlyWithText) "含文字" else null
                                ).joinToString(" ")
                            }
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
                                        is RefineSuggestion.Screenshots -> onSelectSourceType(PhotoSourceType.SCREENSHOT)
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
                    Text(
                        "沒有符合條件的照片，試試換個關鍵字或移除部分膠囊條件",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                val resultGridState = rememberLazyGridState()
                val orderedIds = remember(state.results) { state.results.map { it.photo.mediaId } }
                LaunchedEffect(state.filter, state.activeHeaderTitle) {
                    if (state.results.isNotEmpty()) {
                        resultGridState.scrollToItem(0)
                    }
                }
                LaunchedEffect(resultGridState.isScrollInProgress) {
                    if (resultGridState.isScrollInProgress) {
                        isFilterDrawerExpanded = false
                        isAutocompleteDismissed = true
                        focusManager.clearFocus()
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
                                .clickable { onPhotoClick(item.photo.mediaId, orderedIds) }
                        ) {
                            AsyncImage(
                                model = thumbReq,
                                contentDescription = item.photo.displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            // 純淨照片牆：只有 OCR 命中（matchedSnippet 非空）才在底部顯示高亮摘錄
                            if (item.matchedSnippet.isNotBlank()) {
                                Text(
                                    text = buildHighlightedText(item.matchedSnippet, state.highlightTerms),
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
                            } else {
                                val highMatch = item.matchReason.contains("高度") ||
                                    item.matchReason.contains("極為")
                                val isCurrentAnchor = item.matchReason == "目前照片"
                                if (highMatch || isCurrentAnchor) {
                                    Row(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(5.dp)
                                            .background(Color(0x99000000), RoundedCornerShape(10.dp))
                                            .padding(horizontal = 5.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .background(
                                                    if (isCurrentAnchor) Color(0xFFFFD54F) else Color(0xFF80CBC4),
                                                    CircleShape
                                                )
                                                .border(0.5.dp, Color.White.copy(alpha = 0.7f), CircleShape)
                                        )
                                        Text(
                                            text = if (isCurrentAnchor) "目前" else "高度相符",
                                            color = Color.White,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Medium,
                                            lineHeight = 10.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        TapYearMonthDateDialog(
            initialStartMillis = state.filter.customStartMillis,
            initialEndMillis = state.filter.customEndMillis,
            onDismiss = {
                pendingRemoveToken = null
                showDatePicker = false
            },
            onApply = { localStart, localEnd ->
                removeTokenFromField(pendingRemoveToken)
                pendingRemoveToken = null
                onSelectCustomDateRange(localStart, localEnd)
                showDatePicker = false
            }
        )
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
private fun AppliedFilterCapsule(
    label: String,
    onRemove: () -> Unit
) {
    InputChip(
        selected = true,
        onClick = onRemove,
        label = {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        trailingIcon = {
            Icon(
                imageVector = Icons.Default.Clear,
                contentDescription = "移除條件",
                modifier = Modifier.size(14.dp)
            )
        }
    )
}

private val knownPrefixKeys = setOf(
    "地點", "loc", "city",
    "資料夾", "folder", "bucket",
    "時間", "time", "date",
    "範圍", "scope",
    "類型", "type"
)

private fun parseActivePrefixToken(value: TextFieldValue): ActivePrefixToken? {
    val raw = value.text
    if (raw.isEmpty()) return null
    val cursor = value.selection.end.coerceIn(0, raw.length)
    if (cursor == 0) return null
    // 若游標前一個字元就是空白，代表前綴詞已結束
    if (raw[cursor - 1].isWhitespace()) return null

    var startIdx = cursor
    while (startIdx > 0 && !raw[startIdx - 1].isWhitespace()) {
        startIdx--
    }
    var endIdx = cursor
    while (endIdx < raw.length && !raw[endIdx].isWhitespace()) {
        endIdx++
    }
    val token = raw.substring(startIdx, endIdx)
    val sepIdx = token.indexOfAny(charArrayOf(':', '：'))
    if (sepIdx <= 0) return null
    val key = token.substring(0, sepIdx).lowercase()
    if (key !in knownPrefixKeys) return null
    val partial = token.substring(sepIdx + 1)
    return ActivePrefixToken(
        prefixKey = key,
        partialValue = partial,
        tokenStartIndex = startIdx,
        tokenEndIndex = endIdx
    )
}

private data class YearMonthPoint(
    val year: Int,
    val month: Int
) : Comparable<YearMonthPoint> {
    override fun compareTo(other: YearMonthPoint): Int =
        (year * 12 + month).compareTo(other.year * 12 + other.month)
}

private data class QuickScalePreset(
    val label: String,
    val months: Int
)

private val QUICK_SCALE_PRESETS = listOf(
    QuickScalePreset("近 1 個月", 1),
    QuickScalePreset("近 3 個月", 3),
    QuickScalePreset("近 6 個月", 6),
    QuickScalePreset("近 1 年", 12),
    QuickScalePreset("近 3 年", 36),
    QuickScalePreset("近 5 年", 60),
    QuickScalePreset("近 9 年", 108)
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TapYearMonthDateDialog(
    initialStartMillis: Long?,
    initialEndMillis: Long?,
    onDismiss: () -> Unit,
    onApply: (Long, Long) -> Unit
) {
    val nowCal = remember { Calendar.getInstance() }
    val currentYear = remember { nowCal.get(Calendar.YEAR) }
    val years = remember(currentYear) { ((currentYear - 8)..currentYear).toList() }
    val minPoint = remember(currentYear) { YearMonthPoint(currentYear - 8, 1) }
    val maxPoint = remember(currentYear) { YearMonthPoint(currentYear, 12) }

    val initialPair = remember(initialStartMillis, initialEndMillis, currentYear) {
        val s = initialStartMillis?.let { millisToYearMonthPoint(it).coerceIn(minPoint, maxPoint) }
        val e = initialEndMillis?.let { millisToYearMonthPoint(it).coerceIn(minPoint, maxPoint) }
        when {
            s != null && e != null -> minOf(s, e) to maxOf(s, e)
            s != null -> s to s
            e != null -> e to e
            else -> null
        }
    }

    var focusedYear by remember(initialPair, currentYear) {
        mutableStateOf(initialPair?.second?.year ?: currentYear)
    }
    var firstTap by remember(initialPair) {
        mutableStateOf(initialPair?.first)
    }
    var secondTap by remember(initialPair) {
        mutableStateOf(
            if (initialPair != null && initialPair.second != initialPair.first) {
                initialPair.second
            } else {
                null
            }
        )
    }

    val selectedRange = remember(firstTap, secondTap) {
        when {
            firstTap == null -> null
            secondTap == null -> firstTap!! to firstTap!!
            else -> minOf(firstTap!!, secondTap!!) to maxOf(firstTap!!, secondTap!!)
        }
    }

    val previewText = remember(selectedRange) {
        val range = selectedRange ?: return@remember "請點選下方月份（最小 1 個月，可跨年選取最長 9 年）"
        val (s, e) = range
        if (s == e) {
            String.format(Locale.US, "%d年%02d月（1 個月）", s.year, s.month)
        } else {
            val totalMonths = (e.year - s.year) * 12 + (e.month - s.month) + 1
            String.format(Locale.US, "%d年%02d月 ～ %d年%02d月（共 %d 個月）", s.year, s.month, e.year, e.month, totalMonths)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("點選時間尺標（9 年 ～ 1 個月）") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 1. 快速尺標（一鍵套用）
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "快速尺標（點一下直接套用）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        QUICK_SCALE_PRESETS.forEach { preset ->
                            AssistChip(
                                onClick = {
                                    val (s, e) = rollingScaleBounds(preset.months)
                                    onApply(s, e)
                                },
                                label = { Text(preset.label) }
                            )
                        }
                    }
                }

                HorizontalDivider()

                // 2. 近 9 年選擇器（3x3 格狀）＋ 整年一鍵套用
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "選擇年份（${years.first()} ～ ${years.last()}）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(
                            onClick = {
                                val (s, _) = monthBounds(focusedYear, 1)
                                val (_, e) = monthBounds(focusedYear, 12)
                                onApply(s, e)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("整年 ($focusedYear)")
                        }
                    }
                    years.chunked(3).forEach { rowYears ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            rowYears.forEach { year ->
                                val isFocused = year == focusedYear
                                val hasSelectedInYear = selectedRange != null &&
                                    year in selectedRange.first.year..selectedRange.second.year
                                FilterChip(
                                    selected = isFocused,
                                    onClick = { focusedYear = year },
                                    label = {
                                        Text(
                                            text = if (hasSelectedInYear && !isFocused) "$year •" else "$year",
                                            maxLines = 1
                                        )
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                // 3. 12 個月點選格（4x3）：第 1 下選單月、第 2 下跨年範圍、第 3 下重選
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "${focusedYear} 年月份（點 1 下單月、點 2 下區間）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    (1..12).chunked(4).forEach { rowMonths ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            rowMonths.forEach { month ->
                                val point = YearMonthPoint(focusedYear, month)
                                val isEndpoint = selectedRange != null &&
                                    (point == selectedRange.first || point == selectedRange.second)
                                val isInRange = selectedRange != null &&
                                    point > selectedRange.first && point < selectedRange.second
                                val onMonthTap = {
                                    if (firstTap == null || secondTap != null) {
                                        firstTap = point
                                        secondTap = null
                                    } else {
                                        secondTap = point
                                    }
                                }
                                when {
                                    isEndpoint -> FilledTonalButton(
                                        onClick = onMonthTap,
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.primary,
                                            contentColor = MaterialTheme.colorScheme.onPrimary
                                        ),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("${month}月", maxLines = 1, fontSize = 13.sp)
                                    }
                                    isInRange -> FilledTonalButton(
                                        onClick = onMonthTap,
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                        ),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("${month}月", maxLines = 1, fontSize = 13.sp)
                                    }
                                    else -> OutlinedButton(
                                        onClick = onMonthTap,
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("${month}月", maxLines = 1, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. 即時區間預覽
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = previewText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selectedRange != null,
                onClick = {
                    val range = selectedRange ?: return@TextButton
                    val (startMillis, _) = monthBounds(range.first.year, range.first.month)
                    val (_, endMillis) = monthBounds(range.second.year, range.second.month)
                    onApply(startMillis, endMillis)
                }
            ) { Text("套用") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun buildLocationAutocompleteOptions(
    rawPartial: String,
    cities: List<String>,
    cityCounts: List<CityCount>,
    venues: List<String>
): List<AutocompleteOption> {
    val sourceCounts = if (cityCounts.isNotEmpty()) {
        cityCounts
    } else {
        cities.map { CityCount(it, 0) }
    }

    val detailedCounts = LinkedHashMap<String, Int>()
    val cityLevelCounts = LinkedHashMap<String, Int>()
    for (entry in sourceCounts) {
        val localized = PlaceNameLocalizer.toChineseLabel(entry.cityName).ifBlank { entry.cityName.trim() }
        if (localized.isBlank()) continue
        detailedCounts[localized] = (detailedCounts[localized] ?: 0) + entry.count
        val cityLevel = localized.substringBefore('·').trim()
        if (cityLevel.isNotBlank()) {
            cityLevelCounts[cityLevel] = (cityLevelCounts[cityLevel] ?: 0) + entry.count
        }
    }

    if (rawPartial.isBlank()) {
        val sortedTopCities = cityLevelCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(8)
        if (sortedTopCities.isNotEmpty()) {
            return sortedTopCities.map { (city, cnt) ->
                AutocompleteOption(
                    label = city,
                    subtitle = if (cnt > 0) "$cnt 張照片" else "照片位置",
                    icon = Icons.Default.LocationOn,
                    action = AutocompleteAction.SelectCity(city)
                )
            }
        }
        return venues.distinct().take(8).map { venue ->
            AutocompleteOption(
                label = venue,
                subtitle = "公開場館／地標",
                icon = Icons.Default.LocationOn,
                action = AutocompleteAction.SelectCity(venue)
            )
        }
    }

    val partialLower = rawPartial.lowercase()
    val strippedPartial = PlaceNameLocalizer.stripDiacritics(rawPartial).lowercase()
    val queryAliases = PlaceNameLocalizer.aliasesForQuery(rawPartial)

    fun matchesLocation(label: String): Boolean {
        if (label.lowercase().contains(partialLower)) return true
        val strippedLabel = PlaceNameLocalizer.stripDiacritics(label).lowercase()
        if (strippedLabel.contains(strippedPartial)) return true
        if (queryAliases.any { alias -> label.contains(alias, ignoreCase = true) }) return true
        val labelAliases = PlaceNameLocalizer.aliasesForQuery(label)
        return labelAliases.any { alias ->
            alias.contains(rawPartial, ignoreCase = true) ||
                PlaceNameLocalizer.stripDiacritics(alias).lowercase().contains(strippedPartial)
        }
    }

    val mergedCandidates = LinkedHashMap<String, Int>()
    cityLevelCounts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .forEach { (k, v) -> mergedCandidates[k] = v }
    detailedCounts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .forEach { (k, v) -> mergedCandidates.putIfAbsent(k, v) }

    val options = mutableListOf<AutocompleteOption>()
    val seen = HashSet<String>()
    for ((place, cnt) in mergedCandidates) {
        if (matchesLocation(place) && seen.add(place)) {
            options += AutocompleteOption(
                label = place,
                subtitle = if (cnt > 0) "$cnt 張照片" else "照片位置",
                icon = Icons.Default.LocationOn,
                action = AutocompleteAction.SelectCity(place)
            )
        }
    }
    for (venue in venues) {
        if (matchesLocation(venue) && seen.add(venue)) {
            options += AutocompleteOption(
                label = venue,
                subtitle = "公開場館／地標",
                icon = Icons.Default.LocationOn,
                action = AutocompleteAction.SelectCity(venue)
            )
        }
    }
    return options.take(10)
}

private fun millisToYearMonthPoint(millis: Long): YearMonthPoint {
    val cal = Calendar.getInstance().apply { timeInMillis = millis }
    return YearMonthPoint(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
}

private fun rollingScaleBounds(months: Int, nowMillis: Long = System.currentTimeMillis()): Pair<Long, Long> {
    val startCal = Calendar.getInstance().apply {
        timeInMillis = nowMillis
        add(Calendar.MONTH, -months)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return startCal.timeInMillis to nowMillis
}

private fun formatCustomDateRangeLabel(startMillis: Long?, endMillis: Long?): String {
    val ymFullFmt = SimpleDateFormat("yyyy/MM", Locale.US)
    val ymShortFmt = SimpleDateFormat("yy/MM", Locale.US)
    val fullDayFmt = SimpleDateFormat("yy/MM/dd", Locale.US)
    val mdFmt = SimpleDateFormat("MM/dd", Locale.US)
    if (startMillis == null && endMillis == null) return "自訂區間"
    if (startMillis != null && endMillis == null) return "${ymFullFmt.format(Date(startMillis))}~"
    if (startMillis == null && endMillis != null) return "~${ymFullFmt.format(Date(endMillis))}"
    val sCal = Calendar.getInstance().apply { timeInMillis = startMillis!! }
    val eCal = Calendar.getInstance().apply { timeInMillis = endMillis!! }
    val sYear = sCal.get(Calendar.YEAR)
    val eYear = eCal.get(Calendar.YEAR)
    val sMonth = sCal.get(Calendar.MONTH)
    val eMonth = eCal.get(Calendar.MONTH)
    val sameYear = sYear == eYear
    val sameMonth = sameYear && sMonth == eMonth
    val sameDay = sameMonth && sCal.get(Calendar.DAY_OF_MONTH) == eCal.get(Calendar.DAY_OF_MONTH)
    val isStartOfMonth = sCal.get(Calendar.DAY_OF_MONTH) == 1
    val isEndOfMonth = eCal.get(Calendar.DAY_OF_MONTH) == eCal.getActualMaximum(Calendar.DAY_OF_MONTH)
    val isFullJanToDec = sMonth == Calendar.JANUARY && isStartOfMonth &&
        eMonth == Calendar.DECEMBER && isEndOfMonth

    return when {
        sameMonth && isStartOfMonth && isEndOfMonth -> ymFullFmt.format(Date(startMillis!!))
        sameDay -> fullDayFmt.format(Date(startMillis!!))
        sameMonth -> "${fullDayFmt.format(Date(startMillis!!))}~${mdFmt.format(Date(endMillis!!))}"
        sameYear && isFullJanToDec -> sYear.toString()
        !sameYear && isFullJanToDec -> "$sYear~$eYear"
        else -> "${ymShortFmt.format(Date(startMillis!!))}~${ymShortFmt.format(Date(endMillis!!))}"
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
    filter: SearchFilter
): List<RefineSuggestion> {
    val suggestions = mutableListOf<RefineSuggestion>()
    if (!filter.onlyWithText) {
        val cnt = results.count { it.photo.ocrText.isNotBlank() }
        if (cnt in 1 until results.size) suggestions += RefineSuggestion.WithText(cnt)
    }
    val hasSourceFilter = filter.sourceType != null || filter.onlyScreenshots
    if (!hasSourceFilter) {
        val cnt = results.count { it.photo.isScreenshot }
        if (cnt in 1 until results.size) suggestions += RefineSuggestion.Screenshots(cnt)
    }
    if (filter.cityName == null) {
        results.mapNotNull { item ->
            item.photo.cityName?.let { raw ->
                PlaceNameLocalizer.toChineseLabel(raw).ifBlank { raw }
            }
        }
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
        clear()
        set(year, month - 1, 1, 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }
    val endCal = Calendar.getInstance().apply {
        clear()
        set(year, month - 1, 1, 23, 59, 59)
        set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
        set(Calendar.MILLISECOND, 999)
    }
    return startCal.timeInMillis to endCal.timeInMillis
}

@Composable
private fun CompactFilterDrawerRow(
    icon: ImageVector,
    title: String,
    hint: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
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
