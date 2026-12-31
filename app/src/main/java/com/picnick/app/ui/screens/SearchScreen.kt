package com.picnick.app.ui.screens

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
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
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.Parameters
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.ui.MediaStoreThumbFetcher
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CityCount
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.RecentSearchEntity
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.data.local.SourceCount
import com.picnick.app.data.media.SourceAppClassifier
import com.picnick.app.domain.InferredChip
import com.picnick.app.domain.QueryIntentDetector
import com.picnick.app.domain.SearchFilter
import com.picnick.app.domain.SearchResultItem
import com.picnick.app.domain.SearchScope
import com.picnick.app.domain.SearchStage
import com.picnick.app.domain.SuggestedTag
import com.picnick.app.domain.TimeRangeFilter
import com.picnick.app.ui.PlaceHintState
import com.picnick.app.ui.PlaceResolveBatch
import com.picnick.app.ui.SearchPhase
import com.picnick.app.ui.SearchResultSnapshot
import com.picnick.app.ui.SearchUiState
import com.picnick.app.ui.toResultSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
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
    sourceCounts: List<SourceCount> = emptyList(),
    venues: List<String>,
    buckets: List<BucketCount>,
    modelState: ModelDownloadState,
    indexStats: IndexProgressStats = IndexProgressStats(0, 0),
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
    onPhotoClick: (mediaId: Long, orderedIds: List<Long>) -> Unit,
    onCancelSearch: () -> Unit = {},
    onRetrySearch: () -> Unit = {},
    onQueryStateChange: ((String, Boolean) -> Unit)? = null,
    onFirstThumbVisible: ((Long) -> Unit)? = null,
    onFirstScreenComplete: ((Long) -> Unit)? = null,
    placeHint: PlaceHintState = PlaceHintState.Hidden,
    onResolvePlaceBatch: (PlaceResolveBatch) -> Unit = {},
    onSnoozePlaceHint: (PlaceResolveBatch) -> Unit = {},
    onConfirmOldPlacesHandled: () -> Unit = {},
    onPlaceHintDismissed: () -> Unit = {},
    onOpenDuplicatePhotos: (() -> Unit)? = null,
    onOpenSimilarPhotos: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val searchFocusRequester = remember { FocusRequester() }
    val idleFocusRequester = remember { FocusRequester() }
    var showDatePicker by remember { mutableStateOf(false) }
    var pendingRemoveToken by remember { mutableStateOf<ActivePrefixToken?>(null) }
    // 條件一變（改草稿、清除、撤權）就作廢開啟中的儲存對話框，避免存到不同的條件
    var showSaveDialog by remember(state.filter) { mutableStateOf(false) }
    var albumTitleInput by remember { mutableStateOf("") }
    var isSearchFocused by remember { mutableStateOf(false) }
    var isFilterDrawerExpanded by remember { mutableStateOf(false) }
    var isAutocompleteDismissed by remember { mutableStateOf(false) }
    var activeScanOverlay by remember { mutableStateOf<String?>(null) }
    var precisePlaceHintDismissed by remember(context) {
        mutableStateOf(PlacePrecisionHintPrefs.isDismissed(context))
    }
    // 設定頁重新開啟提醒時，本畫面仍在底下組合中，須跟著更新
    DisposableEffect(context) {
        val stopObserving = PlacePrecisionHintPrefs.observe(context) { precisePlaceHintDismissed = it }
        onDispose { stopObserving() }
    }
    // 使用者按下當時看到的那批；同意窗開著時新增的照片不會進入這批
    var placeConsentBatch by remember { mutableStateOf<PlaceResolveBatch?>(null) }
    LaunchedEffect(placeHint) {
        if (placeHint !is PlaceHintState.Visible) placeConsentBatch = null
    }
    // QA-40：攔截實體鍵盤 Enter / NumpadEnter（Down + Up），在 KeyUp 消費前絕不釋放焦點，避免 KeyUp 落到 TopAppBar 設定鈕
    var hardwareEnterPendingUp by remember { mutableStateOf(false) }
    var lastKeySubmitNs by remember { mutableLongStateOf(0L) }
    var lastSubmittedText by remember { mutableStateOf<String?>(null) }

    // 判斷是否處於非 ASCII（例如中文注音／倉頡／日韓文）組字選字中；純英文拼字底線（Gboard composing）不阻擋 Enter 送出
    fun isNonAsciiComposing(v: TextFieldValue): Boolean {
        val comp = v.composition ?: return false
        if (comp.collapsed) return false
        val start = comp.min.coerceIn(0, v.text.length)
        val end = comp.max.coerceIn(start, v.text.length)
        if (start >= end) return false
        return v.text.substring(start, end).any { ch -> ch.code > 0x7F }
    }

    // 使用 TextFieldValue 管理游標，讓前綴偵測支援游標所在位置
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(state.draftQuery, TextRange(state.draftQuery.length)))
    }
    // 組合完成到 effect 執行之間使用者可能又輸入了字；此時這次的草稿已過期，不可蓋回輸入框
    val draftAtCompose = fieldValue.text
    LaunchedEffect(state.draftQuery) {
        if (fieldValue.text != draftAtCompose) return@LaunchedEffect
        if (fieldValue.composition == null && state.draftQuery != fieldValue.text) {
            fieldValue = TextFieldValue(state.draftQuery, TextRange(state.draftQuery.length))
        }
    }

    fun updateDraftText(text: String) {
        isAutocompleteDismissed = false
        fieldValue = TextFieldValue(text, TextRange(text.length))
        if (onQueryStateChange != null) {
            onQueryStateChange(text, false)
        } else {
            onQueryChange(text)
        }
    }

    fun releaseSearchFocus() {
        keyboardController?.hide()
        // 將焦點轉移至無互動的靜默焦點節點，避免 Android View.clearFocus() 觸發 rootViewRequestFocus()
        // 把焦點彈回 TopAppBar 設定鈕或重新聚焦輸入框而重啟 IME
        val moved = runCatching { idleFocusRequester.requestFocus() }.isSuccess
        if (!moved) {
            runCatching { focusManager.clearFocus() }
        }
    }

    fun submitCurrentDraft(clearFocusNow: Boolean = true, deferClearFocus: Boolean = false) {
        val trimmed = fieldValue.text.trim()
        lastSubmittedText = trimmed
        lastKeySubmitNs = System.nanoTime()
        fieldValue = TextFieldValue(trimmed, TextRange(trimmed.length))
        isFilterDrawerExpanded = false
        isAutocompleteDismissed = true
        keyboardController?.hide()
        if (clearFocusNow && !deferClearFocus) {
            releaseSearchFocus()
        } else if (deferClearFocus) {
            scope.launch {
                delay(60L)
                hardwareEnterPendingUp = false
                releaseSearchFocus()
            }
        }
        onSubmitSearch(trimmed)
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

    val activeFilterCount = remember(state.filter, state.inferredChips) {
        countActiveSearchFilters(state.filter, state.inferredChips)
    }

    val showAutocompleteDrawer = activePrefix != null &&
        autocompleteOptions.isNotEmpty() &&
        isSearchFocused &&
        !isAutocompleteDismissed
    // 編輯草稿時沿用上次完成的結果；僅供瀏覽，儲存相簿與縮小結果等操作仍只看目前狀態
    val retained = state.retained?.takeIf { state.phase == SearchPhase.IDLE }
    val displayed = retained ?: state.toResultSnapshot()
    val showingResults = state.filter.hasActiveConstraints || state.activeHeaderTitle != null || retained != null
    val showSearchSpinner = shouldShowActiveSearchSpinner(state)
    val collapseSecondaryFilters = shouldCollapseSecondaryFilterBar(
        showingResults = showingResults,
        showAutocompleteDrawer = showAutocompleteDrawer
    )
    val fontScale = LocalDensity.current.fontScale
    val singleLineResultsControls = shouldUseSingleLineResultsControlBar(fontScale)
    val countSummaryText = retained?.let { formatRetainedResultsLabel(it) }
        ?: state.activeHeaderTitle?.let { "$it（${state.results.size} 張）" }
        ?: "找到 ${state.results.size} 張照片"
    val canSaveSmartAlbum = state.phase == SearchPhase.COMPLETED &&
        state.filter.hasActiveConstraints &&
        state.activeHeaderTitle == null
    val openSaveSmartAlbum: () -> Unit = {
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

    val refineChips = remember(state.phase, state.results, state.filter, state.inferredChips, state.activeHeaderTitle) {
        if (state.phase == SearchPhase.COMPLETED &&
            state.results.size > 15 &&
            state.activeHeaderTitle == null
        ) {
            buildRefineSuggestions(state.results, state.filter, state.inferredChips)
        } else {
            emptyList()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { keyEvent ->
                val isEnter = keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter
                if (isEnter && keyEvent.type == KeyEventType.KeyUp) {
                    val recentSubmit = (System.nanoTime() - lastKeySubmitNs) < 350_000_000L
                    if (hardwareEnterPendingUp || recentSubmit) {
                        hardwareEnterPendingUp = false
                        releaseSearchFocus()
                        return@onPreviewKeyEvent true
                    }
                }
                false
            }
    ) {
        // 靜默焦點承接節點：接收送出／收鍵盤後的焦點，防止焦點回退到 TopAppBar 或反彈回輸入框
        Box(
            modifier = Modifier
                .size(0.dp)
                .focusRequester(idleFocusRequester)
                .focusable()
        )
        // 頂部真・膠囊化 Discord 搜尋框（S4 明確送出 ＋ QA-40 實體 Enter 焦點防護）
        OutlinedTextField(
            value = fieldValue,
            onValueChange = { next ->
                val prevText = fieldValue.text
                val prevComposing = fieldValue.composition != null
                val nextComposing = next.composition != null
                val postSubmitSameTextBounce = lastSubmittedText != null &&
                    next.text.trim() == lastSubmittedText &&
                    (System.nanoTime() - lastKeySubmitNs) < 350_000_000L
                if (postSubmitSameTextBounce) {
                    fieldValue = next.copy(composition = null)
                    return@OutlinedTextField
                }
                fieldValue = next
                if (next.text != prevText || nextComposing != prevComposing) {
                    if (next.text != prevText) {
                        lastSubmittedText = null
                    }
                    isAutocompleteDismissed = false
                    if (onQueryStateChange != null) {
                        onQueryStateChange(next.text, nextComposing)
                    } else if (!nextComposing) {
                        onQueryChange(next.text)
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = if (showingResults) 0.dp else 6.dp,
                    bottom = if (showingResults) 0.dp else 6.dp
                )
                .focusRequester(searchFocusRequester)
                .onFocusChanged { isSearchFocused = it.isFocused }
                .onPreviewKeyEvent { keyEvent ->
                    val isEnter = keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter
                    if (!isEnter) return@onPreviewKeyEvent false
                    // 中文／日韓文組字選字中，放行交給 IME 確認候選字
                    if (isNonAsciiComposing(fieldValue)) return@onPreviewKeyEvent false
                    when (keyEvent.type) {
                        KeyEventType.KeyDown -> {
                            val native = keyEvent.nativeKeyEvent
                            if (!native.isCanceled && native.repeatCount == 0 && !hardwareEnterPendingUp) {
                                hardwareEnterPendingUp = true
                                submitCurrentDraft(clearFocusNow = false, deferClearFocus = true)
                            }
                            true
                        }
                        KeyEventType.KeyUp -> {
                            hardwareEnterPendingUp = false
                            releaseSearchFocus()
                            true
                        }
                        else -> true
                    }
                },
            placeholder = { Text("搜尋內容、文字或活動", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = {
                IconButton(onClick = { submitCurrentDraft(clearFocusNow = true) }) {
                    Icon(Icons.Default.Search, contentDescription = "搜尋")
                }
            },
            trailingIcon = {
                val showClear = showingResults || fieldValue.text.isNotEmpty()
                if (showSearchSpinner || showClear) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = if (showClear) 0.dp else 12.dp)
                    ) {
                        if (showSearchSpinner) {
                            SearchInlineSpinner(
                                modifier = Modifier
                                    .padding(start = 8.dp, end = if (showClear) 2.dp else 0.dp)
                            )
                        }
                        if (showClear) {
                            IconButton(onClick = {
                                fieldValue = TextFieldValue("")
                                isFilterDrawerExpanded = false
                                isAutocompleteDismissed = true
                                hardwareEnterPendingUp = false
                                releaseSearchFocus()
                                onClearSearch()
                            }) {
                                Icon(Icons.Default.Clear, contentDescription = "清除搜尋")
                            }
                        }
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                val recentHardwareSubmit = hardwareEnterPendingUp ||
                    (System.nanoTime() - lastKeySubmitNs) < 350_000_000L
                if (!recentHardwareSubmit) {
                    lastKeySubmitNs = System.nanoTime()
                    // 延遲清除焦點，避免同次實體 Enter 的 KeyUp 落到 TopAppBar 設定鈕
                    submitCurrentDraft(clearFocusNow = false, deferClearFocus = true)
                }
            })
        )

        // 智慧關鍵字推薦標籤列（偵測「截圖」、地點、資料夾、年份等，已套用或已推斷的條件不重複推薦）
        // 偵測在背景執行緒進行；結果綁定查詢與篩選，兩者都相符時才顯示或可點。
        // 索引期間只有張數變動時，重新偵測完成前沿用仍有來源的舊標籤，不清空重現
        val suggestionInput = remember(fieldValue.text, state.filter, cityCounts, venues, buckets, sourceCounts) {
            SuggestionInput(
                rawQuery = fieldValue.text,
                filter = state.filter,
                cityCounts = cityCounts,
                venues = venues,
                buckets = buckets,
                sourceCounts = sourceCounts
            )
        }
        val latestSuggestionInput by rememberUpdatedState(suggestionInput)
        var suggestionSnapshot by remember { mutableStateOf<SuggestionSnapshot?>(null) }
        LaunchedEffect(Unit) {
            // 逐一收集：同時最多一個偵測，連續按鍵時略過中間輸入、直接處理最新輸入
            snapshotFlow { latestSuggestionInput }.collect { input ->
                suggestionSnapshot = computeSuggestionSnapshot(input)
            }
        }
        val suggestedTags = remember(suggestionSnapshot, suggestionInput, state.inferredChips) {
            filterDuplicateSuggestedTags(
                tags = suggestionSnapshot?.tagsFor(suggestionInput).orEmpty(),
                filter = state.filter,
                inferredChips = state.inferredChips
            )
        }
        val showSuggestedTagsRow = shouldShowSuggestedTagsRow(
            filteredTags = suggestedTags,
            showingResults = showingResults,
            isSearchFocused = isSearchFocused,
            draftQuery = fieldValue.text,
            submittedQuery = state.filter.query
        )
        // 新結果未到前僅保留舊列高度（不顯示舊標籤），避免每按一鍵版面上下跳動
        var suggestedTagsRowHeightPx by remember { mutableStateOf(0) }
        val reserveSuggestedTagsRow = !showSuggestedTagsRow &&
            fieldValue.text.isNotBlank() &&
            suggestionSnapshot?.isFor(suggestionInput) == false &&
            shouldShowSuggestedTagsRow(
                filteredTags = filterDuplicateSuggestedTags(
                    tags = suggestionSnapshot?.tags.orEmpty(),
                    filter = state.filter,
                    inferredChips = state.inferredChips
                ),
                showingResults = showingResults,
                isSearchFocused = isSearchFocused,
                draftQuery = fieldValue.text,
                submittedQuery = state.filter.query
            )

        // 結果態合併精簡控制列：單行橫捲（大字體自動改 FlowRow 換行），合併張數、篩選數／展開、可移除條件與存智慧相簿入口
        if (collapseSecondaryFilters) {
            val renderResultsControls: @Composable () -> Unit = {
                if (state.phase == SearchPhase.COMPLETED || retained != null) {
                    Text(
                        text = countSummaryText,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(vertical = 4.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
                CompactFilterToggleChip(
                    label = formatFilterToggleLabel(activeFilterCount, isFilterDrawerExpanded),
                    selected = isFilterDrawerExpanded || activeFilterCount > 0,
                    onClick = {
                        val nextExpanded = !isFilterDrawerExpanded
                        isFilterDrawerExpanded = nextExpanded
                        if (nextExpanded) {
                            keyboardController?.hide()
                        }
                    }
                )
                state.filter.cityName?.let { city ->
                    val displayCity = PlaceNameLocalizer.toChineseLabel(city).ifBlank { city }
                    CompactAppliedFilterCapsule(
                        label = "📍 $displayCity",
                        onRemove = { onSelectCity(null) }
                    )
                }
                state.filter.bucketName?.let { bucket ->
                    CompactAppliedFilterCapsule(
                        label = "📁 $bucket",
                        onRemove = { onSelectBucket(null) }
                    )
                }
                if (state.filter.timeRange != TimeRangeFilter.ALL) {
                    CompactAppliedFilterCapsule(
                        label = "📅 $timeLabel",
                        onRemove = { onSelectTimeRange(TimeRangeFilter.ALL) }
                    )
                }
                if (state.filter.scope != SearchScope.ALL) {
                    CompactAppliedFilterCapsule(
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
                    val appSuffix = state.filter.sourceApp?.let { raw ->
                        val label = if (raw == SourceAppClassifier.UNKNOWN_APP_FILTER) {
                            SourceAppClassifier.UNKNOWN_LABEL
                        } else {
                            raw
                        }
                        " · $label"
                    }.orEmpty()
                    CompactAppliedFilterCapsule(
                        label = "$prefix ${src.label}$appSuffix",
                        onRemove = { onSelectSourceType(null) }
                    )
                }
                if (state.filter.onlyWithText) {
                    CompactAppliedFilterCapsule(
                        label = "📝 含文字",
                        onRemove = onToggleWithText
                    )
                }
                state.filter.categoryKey?.let { catKey ->
                    CompactAppliedFilterCapsule(
                        label = "🏷 ${DefaultCategories.displayNameFor(catKey)}",
                        onRemove = onClearSearch
                    )
                }
                state.inferredChips.forEach { chip ->
                    CompactInferredChip(
                        label = chip.label,
                        onDismiss = { onDismissInference(chip.key) }
                    )
                }
                if (canSaveSmartAlbum) {
                    CompactSaveSmartAlbumAction(onClick = openSaveSmartAlbum)
                }
            }

            if (singleLineResultsControls) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = ResultsControlBarVerticalPadding),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    renderResultsControls()
                }
            } else {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = ResultsControlBarVerticalPadding),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    renderResultsControls()
                }
            }
        } else if (hasFilterCapsules) {
            // 非結果態（例如自動補全開啟時）維持單一真相來源的已套用條件膠囊列
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                state.filter.cityName?.let { city ->
                    val displayCity = PlaceNameLocalizer.toChineseLabel(city).ifBlank { city }
                    CompactAppliedFilterCapsule(
                        label = "📍 $displayCity",
                        onRemove = { onSelectCity(null) }
                    )
                }
                state.filter.bucketName?.let { bucket ->
                    CompactAppliedFilterCapsule(
                        label = "📁 $bucket",
                        onRemove = { onSelectBucket(null) }
                    )
                }
                if (state.filter.timeRange != TimeRangeFilter.ALL) {
                    CompactAppliedFilterCapsule(
                        label = "📅 $timeLabel",
                        onRemove = { onSelectTimeRange(TimeRangeFilter.ALL) }
                    )
                }
                if (state.filter.scope != SearchScope.ALL) {
                    CompactAppliedFilterCapsule(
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
                    val appSuffix = state.filter.sourceApp?.let { raw ->
                        val label = if (raw == SourceAppClassifier.UNKNOWN_APP_FILTER) {
                            SourceAppClassifier.UNKNOWN_LABEL
                        } else {
                            raw
                        }
                        " · $label"
                    }.orEmpty()
                    CompactAppliedFilterCapsule(
                        label = "$prefix ${src.label}$appSuffix",
                        onRemove = { onSelectSourceType(null) }
                    )
                }
                if (state.filter.onlyWithText) {
                    CompactAppliedFilterCapsule(
                        label = "📝 含文字",
                        onRemove = onToggleWithText
                    )
                }
                state.filter.categoryKey?.let { catKey ->
                    CompactAppliedFilterCapsule(
                        label = "🏷 ${DefaultCategories.displayNameFor(catKey)}",
                        onRemove = onClearSearch
                    )
                }
                state.inferredChips.forEach { chip ->
                    CompactInferredChip(
                        label = chip.label,
                        onDismiss = { onDismissInference(chip.key) }
                    )
                }
            }
        }

        if (reserveSuggestedTagsRow) {
            Spacer(Modifier.height(with(LocalDensity.current) { suggestedTagsRowHeightPx.toDp() }))
        }
        if (showSuggestedTagsRow) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { suggestedTagsRowHeightPx = it.height }
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "推薦標籤：",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                suggestedTags.forEach { tag ->
                    // 以條件為身分：前面的標籤被撤下時，按到一半的點擊不會落到遞補上來的另一個條件
                    androidx.compose.runtime.key(tag.key) {
                        val tagIcon = when (tag) {
                            is SuggestedTag.Source -> when (tag.sourceType) {
                                PhotoSourceType.CAMERA -> Icons.Default.PhotoCamera
                                PhotoSourceType.DOWNLOADED -> Icons.Default.Download
                                PhotoSourceType.SCREENSHOT -> Icons.Default.Screenshot
                            }
                            is SuggestedTag.WithText -> Icons.Default.TextFields
                            is SuggestedTag.Location -> Icons.Default.LocationOn
                            is SuggestedTag.Bucket -> Icons.Default.Folder
                            is SuggestedTag.TimePreset, is SuggestedTag.TimeYear -> Icons.Default.DateRange
                        }
                        FilterChip(
                            selected = false,
                            onClick = {
                                // 文字已變但畫面尚未重組時，忽略對過期標籤的點擊
                                if (fieldValue.text != suggestionInput.rawQuery) return@FilterChip
                                val remaining = QueryIntentDetector.stripMatchedTerm(fieldValue.text, tag.matchedTerm)
                                fieldValue = TextFieldValue(remaining, TextRange(remaining.length))
                                onQueryChange(remaining)
                                when (tag) {
                                    is SuggestedTag.Source -> onSelectSourceType(tag.sourceType)
                                    is SuggestedTag.WithText -> if (!state.filter.onlyWithText) onToggleWithText()
                                    is SuggestedTag.Location -> onSelectCity(tag.placeName)
                                    is SuggestedTag.Bucket -> onSelectBucket(tag.bucketName)
                                    is SuggestedTag.TimePreset -> onSelectTimeRange(tag.range)
                                    is SuggestedTag.TimeYear -> onSelectCustomDateRange(tag.startMillis, tag.endMillis)
                                }
                                if (remaining.isBlank()) {
                                    isFilterDrawerExpanded = false
                                    isAutocompleteDismissed = true
                                    releaseSearchFocus()
                                }
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = tagIcon,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            label = {
                                Text(
                                    text = tag.label,
                                    maxLines = 1,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        )
                    }
                }
            }
        }

        // 輕量「＋篩選」捷徑列：僅在探索／尚未套用結果態顯示，結果態已收合至上方精簡篩選控制列
        if (!showAutocompleteDrawer && !collapseSecondaryFilters) {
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
                            text = if (isFilterDrawerExpanded) {
                                formatFilterToggleLabel(activeFilterCount, expanded = true)
                            } else if (activeFilterCount > 0) {
                                formatFilterToggleLabel(activeFilterCount, expanded = false)
                            } else {
                                "篩選清單 ▾"
                            },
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

        // 僅在使用者主動點擊展開篩選時才顯示所有篩選條件與縮小建議（支援大字捲動）
        AnimatedVisibility(visible = isFilterDrawerExpanded && !showAutocompleteDrawer) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .heightIn(max = 320.dp)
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
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                    CompactFilterDrawerRow(Icons.Default.ContentCopy, "重複照片", "前往比對檔案相同或疑似重複的照片") {
                        isFilterDrawerExpanded = false
                        releaseSearchFocus()
                        if (onOpenDuplicatePhotos != null) {
                            onOpenDuplicatePhotos()
                        } else {
                            activeScanOverlay = "duplicates"
                        }
                    }
                    CompactFilterDrawerRow(Icons.Default.PhotoLibrary, "相似照片", "前往尋找連拍或畫面相似的照片") {
                        isFilterDrawerExpanded = false
                        releaseSearchFocus()
                        if (onOpenSimilarPhotos != null) {
                            onOpenSimilarPhotos()
                        } else {
                            activeScanOverlay = "similar"
                        }
                    }
                    if (refineChips.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "縮小目前結果",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                refineChips.forEach { suggestion ->
                                    CompactRefineChip(
                                        label = suggestion.label,
                                        onClick = {
                                            isFilterDrawerExpanded = false
                                            when (suggestion) {
                                                is RefineSuggestion.WithText -> onToggleWithText()
                                                is RefineSuggestion.Screenshots -> onSelectSourceType(PhotoSourceType.SCREENSHOT)
                                                is RefineSuggestion.City -> onSelectCity(suggestion.name)
                                                is RefineSuggestion.YearMonth -> {
                                                    val (s, e) = monthBounds(suggestion.year, suggestion.month)
                                                    onSelectCustomDateRange(s, e)
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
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
                                    onClick = {
                                        updateDraftText(item.query)
                                        runCatching { searchFocusRequester.requestFocus() }
                                    },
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
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("語意內容搜尋範例", style = MaterialTheme.typography.titleSmall)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OnboardingPolicy.readyContentExamples.forEach { example ->
                                AssistChip(
                                    onClick = {
                                        updateDraftText(example)
                                        runCatching { searchFocusRequester.requestFocus() }
                                    },
                                    label = { Text(example) }
                                )
                            }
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
            // 保留的結果與剛完成的結果共用同一個網格，改草稿時捲動位置才不會重置
            val contentPhase = if (retained != null) SearchPhase.COMPLETED else state.phase
            when (contentPhase) {
                SearchPhase.IDLE,
                SearchPhase.DEBOUNCING -> {
                    // 防抖與閒置期間保持靜默，不出舊圖、不閃進度條或「找到 0 張照片」
                }

                SearchPhase.SEARCHING_LIGHT -> {
                    val immediatePreliminaryText = resolveImmediatePreliminaryFeedbackText(state)
                    if (immediatePreliminaryText != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 24.dp, vertical = 32.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = immediatePreliminaryText,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                            )
                        }
                    }
                }

                SearchPhase.SEARCHING_HINT,
                SearchPhase.PRELIMINARY_MATCHED,
                SearchPhase.SEARCHING_SLOW -> {
                    val stageText = resolveSearchWaitText(state)
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stageText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                        if (state.phase == SearchPhase.SEARCHING_SLOW) {
                            Text(
                                text = "等待時間較長，可隨時取消或修改條件",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(onClick = onCancelSearch) {
                                Text("取消")
                            }
                        }
                    }
                }

                SearchPhase.CANCELLED -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "已取消搜尋",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                        Text(
                            text = "可修改條件或重新搜尋",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(onClick = onRetrySearch) {
                            Text("重新搜尋")
                        }
                    }
                }

                SearchPhase.FAILED -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = state.errorMessage ?: "搜尋時發生錯誤，請稍後重試",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                        OutlinedButton(onClick = onRetrySearch) {
                            Text("重試")
                        }
                    }
                }

                SearchPhase.COMPLETED -> {
                    if (!collapseSecondaryFilters) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = countSummaryText,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { liveRegion = LiveRegionMode.Polite }
                            )
                            if (canSaveSmartAlbum) {
                                CompactSaveSmartAlbumAction(onClick = openSaveSmartAlbum)
                            }
                        }
                    }

                    if (placeHint is PlaceHintState.Visible &&
                        shouldShowPrecisePlaceHint(state, precisePlaceHintDismissed)
                    ) {
                        PrecisePlaceHintBanner(
                            hint = placeHint,
                            onResolve = { placeConsentBatch = placeHint.batch },
                            onSnooze = { onSnoozePlaceHint(placeHint.batch) },
                            onConfirmOldHandled = onConfirmOldPlacesHandled,
                            onOpenSettings = onOpenSettings,
                            onDismissPermanently = {
                                PlacePrecisionHintPrefs.dismissPermanently(context)
                                precisePlaceHintDismissed = true
                                onPlaceHintDismissed()
                            }
                        )
                    }

                    if (displayed.results.isEmpty()) {
                        val emptyMessage = when {
                            indexStats.totalCount == 0 -> "目前沒有可顯示的已授權照片"
                            indexStats.indexedCount < indexStats.totalCount ->
                                "索引仍在進行中（${indexStats.indexedCount} / ${indexStats.totalCount} 張），尚有照片未完成辨識；也可調整條件再試"
                            else -> "沒有符合條件的照片，試試換個關鍵字或移除部分膠囊條件"
                        }
                        Box(modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                emptyMessage,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        val resultGridState = rememberLazyGridState()
                        val orderedIds = remember(displayed.results) { displayed.results.map { it.photo.mediaId } }
                        var reportedFirstThumbSeq by remember { mutableStateOf(-1L) }
                        var reportedFirstScreenSeq by remember { mutableStateOf(-1L) }
                        val loadedThumbIdsForSeq = remember(displayed.querySeq) { HashSet<Long>() }
                        LaunchedEffect(displayed.querySeq, displayed.filter, displayed.activeHeaderTitle) {
                            if (displayed.results.isNotEmpty()) {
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
                            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 0.dp, bottom = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(displayed.results, key = { it.photo.mediaId }) { item ->
                                val thumbReq = remember(
                                    item.photo.mediaId,
                                    item.photo.mediaInstanceId,
                                    item.photo.contentVersion,
                                    item.photo.contentUri
                                ) {
                                    ImageRequest.Builder(context)
                                        .data(item.photo.contentUri)
                                        .size(256)
                                        .memoryCacheKey(
                                            MediaStoreThumbFetcher.memoryKey(
                                                256,
                                                item.photo.mediaId,
                                                item.photo.mediaInstanceId,
                                                item.photo.contentVersion
                                            )
                                        )
                                        .parameters(
                                            Parameters.Builder()
                                                .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, item.photo.mediaInstanceId)
                                                .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, item.photo.contentVersion)
                                                .build()
                                        )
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
                                        onSuccess = {
                                            if (reportedFirstThumbSeq != displayed.querySeq) {
                                                reportedFirstThumbSeq = displayed.querySeq
                                                onFirstThumbVisible?.invoke(displayed.querySeq)
                                            }
                                            loadedThumbIdsForSeq.add(item.photo.mediaId)
                                            if (reportedFirstScreenSeq != displayed.querySeq) {
                                                val visibleKeys = resultGridState.layoutInfo.visibleItemsInfo
                                                    .mapNotNull { it.key as? Long }
                                                val screenComplete = if (visibleKeys.isNotEmpty()) {
                                                    visibleKeys.all { it in loadedThumbIdsForSeq }
                                                } else {
                                                    loadedThumbIdsForSeq.size >= minOf(displayed.results.size, 9)
                                                }
                                                if (screenComplete) {
                                                    reportedFirstScreenSeq = displayed.querySeq
                                                    onFirstScreenComplete?.invoke(displayed.querySeq)
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                    // 純淨照片牆：只有 OCR 命中（matchedSnippet 非空）才在底部顯示高亮摘錄
                                    if (item.matchedSnippet.isNotBlank()) {
                                        Text(
                                            text = buildHighlightedText(item.matchedSnippet, displayed.highlightTerms),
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
        }
    }
    if (activeScanOverlay != null) {
        Surface(modifier = Modifier.fillMaxSize()) {
            when (activeScanOverlay) {
                "duplicates" -> DuplicatePhotosScreen(onBack = { activeScanOverlay = null })
                "similar" -> SimilarPhotosScreen(onBack = { activeScanOverlay = null })
            }
        }
    }
    }

    if (showDatePicker) {
        SketchDatePickerDialog(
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
                isFilterDrawerExpanded = false
                isAutocompleteDismissed = true
                focusManager.clearFocus()
                showDatePicker = false
            }
        )
    }

    val consentBatch = placeConsentBatch
    if (consentBatch != null && placeHint is PlaceHintState.Visible) {
        AlertDialog(
            onDismissRequest = { placeConsentBatch = null },
            title = { Text("確認解析這 ${consentBatch.size} 張照片的地點") },
            text = {
                Text(
                    "這 ${consentBatch.size} 張照片的 GPS 經緯度會交由系統地理編碼服務查詢縣市與鄉鎮區，系統服務可能會連線網路。" +
                        "Picnick 不會上傳照片檔案。此同意僅限這批照片，不會保存；之後新增的照片會另外詢問。",
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        // 先關窗再啟動，連點也只會送出一次
                        if (placeConsentBatch != null) {
                            placeConsentBatch = null
                            onResolvePlaceBatch(consentBatch)
                        }
                    }
                ) { Text("僅此次允許") }
            },
            dismissButton = {
                TextButton(onClick = { placeConsentBatch = null }) { Text("取消") }
            }
        )
    }

    if (showSaveDialog && canSaveSmartAlbum) {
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
private fun SearchInlineSpinner(
    modifier: Modifier = Modifier
) {
    val color = MaterialTheme.colorScheme.primary
    val angleState = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(32L)
            angleState.floatValue = (angleState.floatValue + 12f) % 360f
        }
    }
    Canvas(
        modifier = modifier
            .size(18.dp)
            .semantics { contentDescription = "搜尋中" }
    ) {
        val strokePx = 2.dp.toPx()
        val inset = strokePx / 2f
        val diameter = (size.minDimension - strokePx).coerceAtLeast(0f)
        drawArc(
            color = color,
            startAngle = angleState.floatValue,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(diameter, diameter),
            style = Stroke(width = strokePx, cap = StrokeCap.Round)
        )
    }
}

@Composable
private fun CompactFilterToggleChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    Surface(
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        border = border,
        modifier = Modifier
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 38.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompactAppliedFilterCapsule(
    label: String,
    onRemove: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier
            .clip(shape)
            .clickable(role = Role.Button, onClick = onRemove)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 38.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 220.dp)
            )
            Icon(
                imageVector = Icons.Default.Clear,
                contentDescription = "移除條件",
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

@Composable
private fun CompactInferredChip(
    label: String,
    onDismiss: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = Modifier
            .clip(shape)
            .clickable(role = Role.Button, onClick = onDismiss)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 38.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 220.dp)
            )
            Icon(
                imageVector = Icons.Default.Clear,
                contentDescription = "取消推斷",
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

@Composable
private fun CompactRefineChip(
    label: String,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 38.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompactSaveSmartAlbumAction(
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 38.dp)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.BookmarkAdd,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp)
        )
        Text(
            text = "存為智慧相簿",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

internal fun countActiveSearchFilters(
    filter: SearchFilter,
    inferredChips: List<InferredChip>
): Int {
    val activeSourceType = filter.sourceType
        ?: if (filter.onlyScreenshots) PhotoSourceType.SCREENSHOT else null
    var count = 0
    if (filter.cityName != null) count++
    if (filter.bucketName != null) count++
    if (filter.timeRange != TimeRangeFilter.ALL) count++
    if (filter.scope != SearchScope.ALL) count++
    if (activeSourceType != null) count++
    if (filter.onlyWithText) count++
    if (filter.categoryKey != null) count++
    count += inferredChips.size
    return count
}

internal fun formatFilterToggleLabel(
    activeFilterCount: Int,
    expanded: Boolean
): String = when {
    expanded && activeFilterCount > 0 -> "收起篩選 ($activeFilterCount) ▴"
    expanded -> "收起篩選 ▴"
    activeFilterCount > 0 -> "篩選 ($activeFilterCount) ▾"
    else -> "篩選 ▾"
}

internal fun shouldCollapseSecondaryFilterBar(
    showingResults: Boolean,
    showAutocompleteDrawer: Boolean
): Boolean = showingResults && !showAutocompleteDrawer

/** 結果態篩選控制列的上下留白（QA-47） */
internal val ResultsControlBarVerticalPadding = 5.dp

/** 一次推薦偵測的完整輸入；刻意不用 data class，以物件身分判斷是否需要重新偵測。 */
internal class SuggestionInput(
    val rawQuery: String,
    val filter: SearchFilter,
    val cityCounts: List<CityCount> = emptyList(),
    val venues: List<String> = emptyList(),
    val buckets: List<BucketCount> = emptyList(),
    val sourceCounts: List<SourceCount> = emptyList()
)

internal class SuggestionSnapshot(
    private val input: SuggestionInput,
    val tags: List<SuggestedTag>
) {
    /** 是否就是針對這份輸入（含目前張數）算出的結果。 */
    fun isFor(current: SuggestionInput): Boolean = input === current

    /**
     * 對 [current] 仍可顯示與點擊的標籤。查詢或篩選不同時一律不給；
     * 只有張數等來源資料更新時，在新結果算出前沿用舊標籤，但來源已消失的立即撤下。
     */
    fun tagsFor(current: SuggestionInput): List<SuggestedTag> = when {
        isFor(current) -> tags
        input.rawQuery != current.rawQuery || input.filter != current.filter -> emptyList()
        else -> tags.filter { hasSourceIn(it, current) }
    }

    private fun hasSourceIn(tag: SuggestedTag, current: SuggestionInput): Boolean = when (tag) {
        // 張數為 0 的來源與地點本來就不是依相簿內容推薦的
        is SuggestedTag.Source ->
            tag.count == 0 || current.sourceCounts.any { it.sourceType == tag.sourceType.key && it.count > 0 }
        is SuggestedTag.Bucket ->
            current.buckets.any { it.bucketName == tag.bucketName && (tag.count == 0 || it.count > 0) }
        is SuggestedTag.Location -> when {
            tag.count > 0 -> current.cityCounts.any { it.count > 0 && cityLevelLabel(it.cityName) == tag.placeName }
            tag.placeName in input.venues -> tag.placeName in current.venues
            else -> true
        }
        is SuggestedTag.WithText, is SuggestedTag.TimePreset, is SuggestedTag.TimeYear -> true
    }

    /** 與 [QueryIntentDetector] 彙整城市時使用相同的名稱。 */
    private fun cityLevelLabel(cityName: String): String =
        PlaceNameLocalizer.toChineseLabel(cityName).ifBlank { cityName.trim() }.substringBefore('·').trim()
}

internal suspend fun computeSuggestionSnapshot(
    input: SuggestionInput,
    detect: (SuggestionInput) -> List<SuggestedTag> = {
        QueryIntentDetector.detect(
            rawQuery = it.rawQuery,
            currentFilter = it.filter,
            cityCounts = it.cityCounts,
            venues = it.venues,
            buckets = it.buckets,
            sourceCounts = it.sourceCounts
        )
    }
): SuggestionSnapshot = withContext(Dispatchers.Default) {
    SuggestionSnapshot(input, detect(input))
}

internal fun shouldUseSingleLineResultsControlBar(fontScale: Float): Boolean =
    fontScale < 1.25f

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrecisePlaceHintBanner(
    hint: PlaceHintState.Visible,
    onResolve: () -> Unit,
    onSnooze: () -> Unit,
    onConfirmOldHandled: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissPermanently: () -> Unit
) {
    val count = hint.batch.size
    val title = when (hint) {
        is PlaceHintState.Intro -> "想找更精確的地點？"
        is PlaceHintState.Pending -> "有 $count 張照片尚未精準解析，要立即解析嗎？"
        is PlaceHintState.OldPhotosQuestion -> "有 $count 張舊照片沒有精準解析紀錄"
    }
    val body = when (hint) {
        is PlaceHintState.Intro ->
            "背景索引僅用本機城市表離線比對；可將 $count 張含 GPS 照片升級為精準縣市·鄉鎮區（需當次允許，可能連網）。"
        is PlaceHintState.Pending ->
            "包含新增、內容已更換、先前失敗或取消後剩餘的照片（需當次允許，可能連網）。"
        is PlaceHintState.OldPhotosQuestion ->
            "舊版本沒有逐張記錄，無法判斷是否解析過。標為已處理只會停止提醒這些照片；重新核對需當次允許，可能連網。"
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 2.dp,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (hint is PlaceHintState.OldPhotosQuestion) {
                    FilledTonalButton(onClick = onConfirmOldHandled) {
                        Text("已處理舊照片")
                    }
                    TextButton(onClick = onResolve) {
                        Text("重新核對")
                    }
                } else {
                    FilledTonalButton(onClick = onResolve) {
                        Text("立即解析")
                    }
                    TextButton(onClick = onSnooze) {
                        Text("稍後")
                    }
                }
                if (hint is PlaceHintState.Intro) {
                    TextButton(onClick = onOpenSettings) {
                        Text("前往設定")
                    }
                }
                TextButton(onClick = onDismissPermanently) {
                    Text("不要，不再提醒")
                }
            }
        }
    }
}

internal object PlacePrecisionHintPrefs {
    const val PREFS_NAME = "picnick_place_precision_hint"
    const val KEY_DISMISSED = "dismissed_permanently"

    fun isDismissed(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DISMISSED, false)

    fun dismissPermanently(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DISMISSED, true)
            .apply()
    }

    /** 只恢復提示，不影響任何解析同意。 */
    fun reenable(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_DISMISSED)
            .apply()
    }

    /** 監看是否已關閉提醒，回傳停止監看的函式；系統只弱參考監聽器，呼叫端須持有回傳值。 */
    fun observe(context: Context, onChange: (Boolean) -> Unit): () -> Unit {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange(isDismissed(appContext)) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}

internal fun shouldShowPrecisePlaceHint(
    state: SearchUiState,
    permanentlyDismissed: Boolean
): Boolean {
    if (permanentlyDismissed) return false
    if (state.phase != SearchPhase.COMPLETED) return false
    val hasExplicitPlaceFilter = !state.filter.cityName.isNullOrBlank()
    val hasConfirmedPlaceInference = state.inferredChips.any { chip ->
        // 只認使用者直接查詢的地點；由活動名稱帶出的 event_*_venue_* 不算
        chip.key.startsWith("auto_loc_") || chip.key.startsWith("direct_venue_")
    }
    return hasExplicitPlaceFilter || hasConfirmedPlaceInference
}

internal fun shouldShowActiveSearchSpinner(state: SearchUiState): Boolean =
    state.phase == SearchPhase.SEARCHING_LIGHT ||
        state.phase == SearchPhase.SEARCHING_HINT ||
        state.phase == SearchPhase.PRELIMINARY_MATCHED ||
        state.phase == SearchPhase.SEARCHING_SLOW

internal fun resolveImmediatePreliminaryFeedbackText(state: SearchUiState): String? {
    val count = state.preliminaryCount ?: return null
    if (count <= 0) return null
    return when (state.phase) {
        SearchPhase.SEARCHING_LIGHT,
        SearchPhase.SEARCHING_HINT -> "已找到 $count 張相關照片，仍在搜尋…"
        else -> null
    }
}

private fun searchStageLabel(stage: SearchStage): String = when (stage) {
    SearchStage.PREPARING -> "正在整理條件"
    SearchStage.MATCHING_TEXT_AND_PLACE -> "正在比對文字與地點"
    SearchStage.UNDERSTANDING_QUERY -> "正在理解搜尋詞"
    SearchStage.COMPARING_PHOTOS -> "正在比對照片"
    SearchStage.VERIFYING -> "正在核對結果"
}

/** 等待文字：有可靠張數時張數優先；其後接引擎實際回報的階段，尚無階段時用一般說明。 */
internal fun resolveSearchWaitText(state: SearchUiState): String {
    resolveImmediatePreliminaryFeedbackText(state)?.let { return it }
    val stageLabel = state.searchStage?.let(::searchStageLabel)
    val count = state.preliminaryCount ?: 0
    if (count > 0) {
        val activity = stageLabel ?: if (state.isAiInferencePath) "正在比對更多相關畫面" else "正在整理結果"
        return "已找到 $count 張照片，$activity…"
    }
    val activity = stageLabel ?: if (state.isAiInferencePath) "正在比對相關畫面" else "正在尋找照片"
    return "$activity…"
}

/** 標明畫面上仍是哪一次搜尋的結果；過長的搜尋詞截短，避免把篩選鈕推出畫面。 */
internal fun formatRetainedResultsLabel(retained: SearchResultSnapshot): String {
    val submitted = retained.activeHeaderTitle ?: retained.filter.query.trim().ifBlank { "上次篩選" }
    val shortened = if (submitted.length > 12) submitted.take(12) + "…" else submitted
    return "仍顯示「$shortened」的 ${retained.results.size} 張結果，按搜尋才更新"
}

internal fun filterDuplicateSuggestedTags(
    tags: List<SuggestedTag>,
    filter: SearchFilter,
    inferredChips: List<InferredChip>
): List<SuggestedTag> {
    if (tags.isEmpty()) return emptyList()
    val activeSourceType = filter.sourceType
        ?: if (filter.onlyScreenshots) PhotoSourceType.SCREENSHOT else null
    return tags.filterNot { tag ->
        when (tag) {
            is SuggestedTag.Source -> {
                activeSourceType == tag.sourceType ||
                    inferredChips.any { it.key == "auto_source_${tag.sourceType.key}" }
            }
            is SuggestedTag.WithText -> filter.onlyWithText
            is SuggestedTag.Location -> {
                filter.cityName != null ||
                    inferredChips.any { chip -> isLocationInferenceCovering(chip, tag) }
            }
            is SuggestedTag.Bucket -> filter.bucketName != null
            is SuggestedTag.TimePreset -> {
                filter.timeRange != TimeRangeFilter.ALL ||
                    inferredChips.any {
                        it.key.startsWith("event_date_") ||
                            it.key.startsWith("holiday_") ||
                            it.key.startsWith("event_months_")
                    }
            }
            is SuggestedTag.TimeYear -> {
                filter.timeRange != TimeRangeFilter.ALL ||
                    inferredChips.any { chip ->
                        chip.key.startsWith("event_date_") ||
                            (chip.key.startsWith("holiday_") && chip.key.endsWith("_${tag.year}")) ||
                            chip.label.contains(tag.year.toString())
                    }
            }
        }
    }
}

private fun isLocationInferenceCovering(
    chip: InferredChip,
    tag: SuggestedTag.Location
): Boolean {
    if (chip.key.startsWith("auto_loc_")) {
        val inferredLoc = chip.key.removePrefix("auto_loc_").trim()
        if (inferredLoc.isBlank()) return false
        return locationTermsEquivalent(inferredLoc, tag.placeName) ||
            locationTermsEquivalent(inferredLoc, tag.matchedTerm) ||
            PlaceNameLocalizer.matchesLocation(inferredLoc, tag.placeName) ||
            PlaceNameLocalizer.matchesLocation(tag.placeName, inferredLoc)
    }
    if (chip.key.contains("_venue_")) {
        return chip.label.contains(tag.placeName, ignoreCase = true) ||
            chip.label.contains(tag.matchedTerm, ignoreCase = true) ||
            PlaceNameLocalizer.matchesLocation(chip.label, tag.placeName)
    }
    return false
}

private fun locationTermsEquivalent(a: String, b: String): Boolean {
    val normA = a.trim().replace('臺', '台').removeSuffix("市").removeSuffix("縣").removeSuffix("區")
    val normB = b.trim().replace('臺', '台').removeSuffix("市").removeSuffix("縣").removeSuffix("區")
    if (normA.isBlank() || normB.isBlank()) return false
    return normA.equals(normB, ignoreCase = true)
}

internal fun shouldShowSuggestedTagsRow(
    filteredTags: List<SuggestedTag>,
    showingResults: Boolean,
    isSearchFocused: Boolean,
    draftQuery: String,
    submittedQuery: String
): Boolean {
    if (filteredTags.isEmpty()) return false
    if (!showingResults) return true
    return isSearchFocused || draftQuery.trim() != submittedQuery.trim()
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

private enum class PickerStage { OVERVIEW, MONTH_GRID, YEAR_WHEEL, DAY_GRID }
private enum class DateScopeMode(val label: String) { YEAR("整年"), MONTH("整月"), DAY("單日") }

private data class SimpleDateValue(val year: Int, val month: Int, val day: Int) {
    fun clampedDay(): SimpleDateValue {
        val maxDay = maxDaysInMonth(year, month)
        return if (day > maxDay) copy(day = maxDay) else this
    }
}

private fun maxDaysInMonth(year: Int, month: Int): Int =
    Calendar.getInstance().apply {
        set(Calendar.YEAR, year)
        set(Calendar.MONTH, (month - 1).coerceIn(0, 11))
        set(Calendar.DAY_OF_MONTH, 1)
    }.getActualMaximum(Calendar.DAY_OF_MONTH)

private fun dayBounds(year: Int, month: Int, day: Int): Pair<Long, Long> {
    val safeDay = day.coerceIn(1, maxDaysInMonth(year, month))
    val s = Calendar.getInstance().apply {
        set(year, month - 1, safeDay, 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val e = Calendar.getInstance().apply {
        set(year, month - 1, safeDay, 23, 59, 59)
        set(Calendar.MILLISECOND, 999)
    }.timeInMillis
    return s to e
}

private fun yearBoundsLocal(year: Int): Pair<Long, Long> {
    val (s, _) = monthBounds(year, 1)
    val (_, e) = monthBounds(year, 12)
    return s to e
}

private fun millisToSimpleDate(millis: Long): SimpleDateValue {
    val cal = Calendar.getInstance().apply { timeInMillis = millis }
    return SimpleDateValue(
        year = cal.get(Calendar.YEAR),
        month = cal.get(Calendar.MONTH) + 1,
        day = cal.get(Calendar.DAY_OF_MONTH)
    )
}

/**
 * 依手繪示意圖設計的三段式日期點選器：
 * 1. 總覽卡（預設顯示今天）：依序點擊 `年份`、`月份`、`日期` 三列
 * 2. 點月份：展開 `1~12 月` 3×4 格狀選擇＋「不限月份（整年）」
 * 3. 點年份：垂直卷軸滾輪（Snap 對齊＋右側可拖曳捲動軸，2024 / 2025 / 2026 漸層層級）
 * 4. 支援切換「指定日期／年月」與「起迄區間」兩種模式
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SketchDatePickerDialog(
    initialStartMillis: Long?,
    initialEndMillis: Long?,
    onDismiss: () -> Unit,
    onApply: (Long, Long) -> Unit
) {
    val nowCal = remember { Calendar.getInstance() }
    val today = remember {
        SimpleDateValue(
            year = nowCal.get(Calendar.YEAR),
            month = nowCal.get(Calendar.MONTH) + 1,
            day = nowCal.get(Calendar.DAY_OF_MONTH)
        )
    }
    val initStart = remember(initialStartMillis) { initialStartMillis?.let(::millisToSimpleDate) ?: today }
    val initEnd = remember(initialEndMillis) { initialEndMillis?.let(::millisToSimpleDate) ?: today }

    val minYear = remember(today.year, initStart.year, initEnd.year) {
        minOf(today.year - 40, initStart.year, initEnd.year)
    }
    val maxYear = remember(today.year, initStart.year, initEnd.year) {
        maxOf(today.year, initStart.year, initEnd.year)
    }
    val years = remember(minYear, maxYear) { (minYear..maxYear).toList() }

    var isRangeMode by remember { mutableStateOf(false) }
    var editingEnd by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf(PickerStage.OVERVIEW) }
    var scopeMode by remember { mutableStateOf(DateScopeMode.MONTH) }

    var startDate by remember { mutableStateOf(initStart) }
    var endDate by remember { mutableStateOf(initEnd) }

    val activeDate = if (isRangeMode && editingEnd) endDate else startDate
    fun updateActiveDate(next: SimpleDateValue) {
        val clamped = next.clampedDay()
        if (isRangeMode && editingEnd) {
            endDate = clamped
        } else {
            startDate = clamped
        }
    }

    val previewLabel = remember(isRangeMode, scopeMode, startDate, endDate) {
        if (!isRangeMode) {
            when (scopeMode) {
                DateScopeMode.YEAR -> "${startDate.year} 年（整年）"
                DateScopeMode.MONTH -> "${startDate.year} 年 ${startDate.month} 月（整月）"
                DateScopeMode.DAY -> "${startDate.year} 年 ${startDate.month} 月 ${startDate.day} 日（單日）"
            }
        } else {
            val sStr = when (scopeMode) {
                DateScopeMode.YEAR -> "${startDate.year}"
                DateScopeMode.MONTH -> String.format(Locale.US, "%d/%02d", startDate.year, startDate.month)
                DateScopeMode.DAY -> String.format(Locale.US, "%d/%02d/%02d", startDate.year, startDate.month, startDate.day)
            }
            val eStr = when (scopeMode) {
                DateScopeMode.YEAR -> "${endDate.year}"
                DateScopeMode.MONTH -> String.format(Locale.US, "%d/%02d", endDate.year, endDate.month)
                DateScopeMode.DAY -> String.format(Locale.US, "%d/%02d/%02d", endDate.year, endDate.month, endDate.day)
            }
            "$sStr ～ $eStr"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("選擇日期") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 模式切換：指定日期／年月 vs 起迄區間
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = !isRangeMode,
                        onClick = {
                            isRangeMode = false
                            editingEnd = false
                            stage = PickerStage.OVERVIEW
                        },
                        label = { Text("指定日期／年月", maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = isRangeMode,
                        onClick = {
                            isRangeMode = true
                            stage = PickerStage.OVERVIEW
                        },
                        label = { Text("起迄區間", maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                }

                if (isRangeMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = !editingEnd,
                            onClick = {
                                editingEnd = false
                                stage = PickerStage.OVERVIEW
                            },
                            label = {
                                Text(
                                    "起 ${startDate.year}/${startDate.month}/${startDate.day}",
                                    maxLines = 1
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = editingEnd,
                            onClick = {
                                editingEnd = true
                                stage = PickerStage.OVERVIEW
                            },
                            label = {
                                Text(
                                    "迄 ${endDate.year}/${endDate.month}/${endDate.day}",
                                    maxLines = 1
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Crossfade(targetState = stage, label = "date_picker_stage") { currentStage ->
                    when (currentStage) {
                        PickerStage.OVERVIEW -> {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                // 對應手繪圖左側方框：上 Year、中 月、下 日
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { stage = PickerStage.YEAR_WHEEL }
                                                .padding(horizontal = 18.dp, vertical = 14.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "${activeDate.year} 年",
                                                fontSize = 26.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                text = "滑動選年 ▸",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { stage = PickerStage.MONTH_GRID }
                                                .padding(horizontal = 18.dp, vertical = 14.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = if (scopeMode == DateScopeMode.YEAR) "全部月份" else "${activeDate.month} 月",
                                                fontSize = 24.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (scopeMode == DateScopeMode.YEAR) {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                }
                                            )
                                            Text(
                                                text = "1~12月 ▸",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { stage = PickerStage.DAY_GRID }
                                                .padding(horizontal = 18.dp, vertical = 14.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = when (scopeMode) {
                                                    DateScopeMode.DAY -> "${activeDate.day} 日"
                                                    DateScopeMode.MONTH -> "整月（不限日）"
                                                    DateScopeMode.YEAR -> "不限日期"
                                                },
                                                fontSize = if (scopeMode == DateScopeMode.DAY) 22.sp else 18.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = if (scopeMode == DateScopeMode.DAY) {
                                                    MaterialTheme.colorScheme.onSurface
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                                                }
                                            )
                                            Text(
                                                text = "選日／整月 ▸",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }

                                // 粒度快捷鍵：整年 / 整月 / 單日
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    FilterChip(
                                        selected = scopeMode == DateScopeMode.YEAR,
                                        onClick = { scopeMode = DateScopeMode.YEAR },
                                        label = { Text("整年", maxLines = 1) },
                                        modifier = Modifier.weight(1f)
                                    )
                                    FilterChip(
                                        selected = scopeMode == DateScopeMode.MONTH,
                                        onClick = { scopeMode = DateScopeMode.MONTH },
                                        label = { Text("整月", maxLines = 1) },
                                        modifier = Modifier.weight(1f)
                                    )
                                    FilterChip(
                                        selected = scopeMode == DateScopeMode.DAY,
                                        onClick = { scopeMode = DateScopeMode.DAY },
                                        label = { Text("單日", maxLines = 1) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }

                        PickerStage.MONTH_GRID -> {
                            // 對應手繪圖中間方框：1~12 月排開
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    TextButton(
                                        onClick = { stage = PickerStage.OVERVIEW },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Text("← 返回")
                                    }
                                    Text(
                                        text = "${activeDate.year} 年 · 選擇月份",
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                                (1..12).chunked(3).forEach { rowMonths ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        rowMonths.forEach { m ->
                                            val isSelected = scopeMode != DateScopeMode.YEAR && m == activeDate.month
                                            if (isSelected) {
                                                FilledTonalButton(
                                                    onClick = {
                                                        updateActiveDate(activeDate.copy(month = m))
                                                        if (scopeMode == DateScopeMode.YEAR) scopeMode = DateScopeMode.MONTH
                                                        stage = PickerStage.OVERVIEW
                                                    },
                                                    colors = ButtonDefaults.filledTonalButtonColors(
                                                        containerColor = MaterialTheme.colorScheme.primary,
                                                        contentColor = MaterialTheme.colorScheme.onPrimary
                                                    ),
                                                    contentPadding = PaddingValues(vertical = 10.dp),
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Text("${m}月", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                                }
                                            } else {
                                                OutlinedButton(
                                                    onClick = {
                                                        updateActiveDate(activeDate.copy(month = m))
                                                        if (scopeMode == DateScopeMode.YEAR) scopeMode = DateScopeMode.MONTH
                                                        stage = PickerStage.OVERVIEW
                                                    },
                                                    contentPadding = PaddingValues(vertical = 10.dp),
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Text("${m}月", fontSize = 15.sp)
                                                }
                                            }
                                        }
                                    }
                                }
                                FilledTonalButton(
                                    onClick = {
                                        scopeMode = DateScopeMode.YEAR
                                        stage = PickerStage.OVERVIEW
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("不限月份（搜尋 ${activeDate.year} 整年）")
                                }
                            }
                        }

                        PickerStage.YEAR_WHEEL -> {
                            // 對應手繪圖右側方框：垂直卷軸年份滾輪＋右側可拖曳滑動軸
                            val initialIdx = years.indexOf(activeDate.year).coerceIn(0, years.lastIndex)
                            val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIdx)
                            val snapBehavior = rememberSnapFlingBehavior(lazyListState = listState)
                            val density = LocalDensity.current
                            val itemHeightDp = 44.dp
                            val wheelHeightDp = 220.dp
                            val thumbHeightDp = 38.dp
                            val trackHeightPx = remember(density) { with(density) { (wheelHeightDp - 16.dp).toPx() } }
                            val thumbHeightPx = remember(density) { with(density) { thumbHeightDp.toPx() } }
                            val usableTravelPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)

                            var pendingScrollIdx by remember { mutableStateOf<Int?>(null) }
                            var dragFraction by remember { mutableStateOf<Float?>(null) }

                            val centeredIndex by remember {
                                androidx.compose.runtime.derivedStateOf {
                                    listState.firstVisibleItemIndex.coerceIn(0, years.lastIndex)
                                }
                            }

                            LaunchedEffect(centeredIndex) {
                                val yearVal = years.getOrNull(centeredIndex) ?: return@LaunchedEffect
                                if (yearVal != activeDate.year) {
                                    updateActiveDate(activeDate.copy(year = yearVal))
                                }
                            }

                            LaunchedEffect(pendingScrollIdx) {
                                val target = pendingScrollIdx ?: return@LaunchedEffect
                                listState.scrollToItem(target.coerceIn(0, years.lastIndex))
                                pendingScrollIdx = null
                            }

                            val displayFraction = dragFraction
                                ?: (centeredIndex.toFloat() / years.lastIndex.coerceAtLeast(1).toFloat())

                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    TextButton(
                                        onClick = { stage = PickerStage.OVERVIEW },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Text("← 返回")
                                    }
                                    Text(
                                        text = "上下滑動選擇年份",
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(wheelHeightDp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                ) {
                                    // 中央選取高亮帶
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.Center)
                                            .fillMaxWidth()
                                            .padding(start = 16.dp, end = 44.dp)
                                            .height(itemHeightDp)
                                            .background(
                                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                                                RoundedCornerShape(12.dp)
                                            )
                                    )

                                    // 垂直卷軸列表
                                    LazyColumn(
                                        state = listState,
                                        flingBehavior = snapBehavior,
                                        contentPadding = PaddingValues(vertical = 88.dp),
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(end = 36.dp)
                                    ) {
                                        items(years.size, key = { years[it] }) { idx ->
                                            val year = years[idx]
                                            val dist = abs(idx - centeredIndex)
                                            val fontSize = when (dist) {
                                                0 -> 28.sp
                                                1 -> 20.sp
                                                else -> 15.sp
                                            }
                                            val alpha = when (dist) {
                                                0 -> 1f
                                                1 -> 0.72f
                                                else -> 0.40f
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(itemHeightDp)
                                                    .clickable {
                                                        updateActiveDate(activeDate.copy(year = year))
                                                        stage = PickerStage.OVERVIEW
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = year.toString(),
                                                    fontSize = fontSize,
                                                    fontWeight = if (dist == 0) FontWeight.Bold else FontWeight.Medium,
                                                    color = if (dist == 0) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)
                                                    }
                                                )
                                            }
                                        }
                                    }

                                    // 右側垂直滑動軌道與可拖曳滑塊（對應手繪圖右側拉桿）
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.CenterEnd)
                                            .padding(vertical = 8.dp, horizontal = 6.dp)
                                            .width(28.dp)
                                            .fillMaxHeight()
                                            .pointerInput(years.size) {
                                                detectTapGestures { offset ->
                                                    val f = ((offset.y - thumbHeightPx / 2f) / usableTravelPx).coerceIn(0f, 1f)
                                                    dragFraction = f
                                                    val idx = (f * years.lastIndex).roundToInt().coerceIn(0, years.lastIndex)
                                                    pendingScrollIdx = idx
                                                    dragFraction = null
                                                }
                                            }
                                            .pointerInput(years.size) {
                                                detectVerticalDragGestures(
                                                    onDragStart = { offset ->
                                                        val f = ((offset.y - thumbHeightPx / 2f) / usableTravelPx).coerceIn(0f, 1f)
                                                        dragFraction = f
                                                        pendingScrollIdx = (f * years.lastIndex).roundToInt().coerceIn(0, years.lastIndex)
                                                    },
                                                    onVerticalDrag = { change, _ ->
                                                        change.consume()
                                                        val f = ((change.position.y - thumbHeightPx / 2f) / usableTravelPx).coerceIn(0f, 1f)
                                                        dragFraction = f
                                                        pendingScrollIdx = (f * years.lastIndex).roundToInt().coerceIn(0, years.lastIndex)
                                                    },
                                                    onDragEnd = { dragFraction = null },
                                                    onDragCancel = { dragFraction = null }
                                                )
                                            }
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.Center)
                                                .width(3.dp)
                                                .fillMaxHeight()
                                                .background(
                                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f),
                                                    RoundedCornerShape(2.dp)
                                                )
                                        )
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopCenter)
                                                .offset { IntOffset(0, (usableTravelPx * displayFraction).roundToInt()) }
                                                .width(12.dp)
                                                .height(thumbHeightDp)
                                                .background(
                                                    MaterialTheme.colorScheme.primary,
                                                    RoundedCornerShape(6.dp)
                                                )
                                        )
                                    }
                                }

                                FilledTonalButton(
                                    onClick = { stage = PickerStage.OVERVIEW },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("確定（${activeDate.year} 年）")
                                }
                            }
                        }

                        PickerStage.DAY_GRID -> {
                            val maxDays = remember(activeDate.year, activeDate.month) {
                                maxDaysInMonth(activeDate.year, activeDate.month)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    TextButton(
                                        onClick = { stage = PickerStage.OVERVIEW },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Text("← 返回")
                                    }
                                    Text(
                                        text = "${activeDate.year} / ${activeDate.month} 月 · 選日",
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                                FilledTonalButton(
                                    onClick = {
                                        scopeMode = DateScopeMode.MONTH
                                        stage = PickerStage.OVERVIEW
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("不限日期（搜尋 ${activeDate.month} 月整月）")
                                }
                                (1..maxDays).chunked(7).forEach { weekDays ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        weekDays.forEach { d ->
                                            val isSelected = scopeMode == DateScopeMode.DAY && d == activeDate.day
                                            Surface(
                                                shape = CircleShape,
                                                color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .aspectRatio(1f)
                                                    .clip(CircleShape)
                                                    .clickable {
                                                        updateActiveDate(activeDate.copy(day = d))
                                                        scopeMode = DateScopeMode.DAY
                                                        stage = PickerStage.OVERVIEW
                                                    }
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text(
                                                        text = "$d",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                                        color = if (isSelected) {
                                                            MaterialTheme.colorScheme.onPrimary
                                                        } else {
                                                            MaterialTheme.colorScheme.onSurface
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                        repeat(7 - weekDays.size) {
                                            Spacer(modifier = Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 底部套用預覽
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "套用範圍：$previewLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    fun boundsFor(d: SimpleDateValue): Pair<Long, Long> = when (scopeMode) {
                        DateScopeMode.YEAR -> yearBoundsLocal(d.year)
                        DateScopeMode.MONTH -> monthBounds(d.year, d.month)
                        DateScopeMode.DAY -> dayBounds(d.year, d.month, d.day)
                    }
                    if (!isRangeMode) {
                        val (s, e) = boundsFor(startDate)
                        onApply(s, e)
                    } else {
                        val (s1, e1) = boundsFor(startDate)
                        val (s2, e2) = boundsFor(endDate)
                        onApply(minOf(s1, s2), maxOf(e1, e2))
                    }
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
    filter: SearchFilter,
    inferredChips: List<InferredChip> = emptyList()
): List<RefineSuggestion> {
    val suggestions = mutableListOf<RefineSuggestion>()
    if (!filter.onlyWithText) {
        val cnt = results.count { it.photo.ocrText.isNotBlank() }
        if (cnt in 1 until results.size) suggestions += RefineSuggestion.WithText(cnt)
    }
    val hasSourceFilter = filter.sourceType != null ||
        filter.onlyScreenshots ||
        inferredChips.any { it.key.startsWith("auto_source_") }
    if (!hasSourceFilter) {
        val cnt = results.count { it.photo.isScreenshot }
        if (cnt in 1 until results.size) suggestions += RefineSuggestion.Screenshots(cnt)
    }
    val hasLocationFilter = filter.cityName != null ||
        inferredChips.any { it.key.startsWith("auto_loc_") || it.key.contains("_venue_") }
    if (!hasLocationFilter) {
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
    val hasTimeFilter = filter.timeRange != TimeRangeFilter.ALL ||
        inferredChips.any { it.key.startsWith("event_date_") || it.key.startsWith("holiday_") }
    if (!hasTimeFilter) {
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
