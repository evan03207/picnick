package com.picnick.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import android.util.Log
import android.util.LruCache
import coil.imageLoader
import coil.memory.MemoryCache
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.MediaStoreThumbFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val UNIFIED_THUMB_PX = 256
internal const val DETAIL_THUMB_PX = 800

internal enum class GroupingGranularity(val label: String) {
    DAY("日"),
    MONTH("月"),
    YEAR("年");

    companion object {
        fun fromColumns(columns: Int): GroupingGranularity = when {
            columns <= 2 -> DAY
            columns <= 5 -> MONTH
            else -> YEAR
        }
    }
}

internal sealed interface TimelineGridItem {
    val key: String
    data class Header(
        override val key: String,
        val title: String,
        val year: Int,
        val month: Int
    ) : TimelineGridItem
    data class Photo(
        override val key: String,
        val row: TimelinePhotoRow,
        val year: Int,
        val month: Int
    ) : TimelineGridItem
}

/** 欄數、分組與項目必須同一次更新；[photos] 為產生 [items] 的來源，null 代表尚未建立 */
@Immutable
private data class TimelineLayoutSpec(
    val columns: Int,
    val photos: List<TimelinePhotoRow>?,
    val items: List<TimelineGridItem>
) {
    val granularity: GroupingGranularity get() = GroupingGranularity.fromColumns(columns)

    /** 網格的惰性項目；LazyGrid 回報的索引須經它換算才是 [items] 的索引 */
    val entries = TimelineGridEntries(items, columns)
}

/**
 * 輕量 3 槽分組結果快取（日／月／年各留一份）。分組項目直接帶著整列照片資料，
 * 因此改名、來源等任何欄位不同都不得沿用；[find] 以產生它的清單核對，不只相信雜湊。
 */
internal object TimelineGroupCache {
    /** [source] 為產生 [items] 的清單；由 [put] 直接存入時不明，只能以鍵取回 */
    private class Entry(
        val items: List<TimelineGridItem>,
        val source: List<TimelinePhotoRow>? = null,
        val granularity: GroupingGranularity? = null
    )

    private val cache = LruCache<String, Entry>(3)

    /**
     * 同一份清單只比身分，不掃描內容，可在首幀於主執行緒呼叫；
     * 內容相等的新清單逐列比對後沿用，張數不同或遇到第一個差異即結束。
     */
    fun find(photos: List<TimelinePhotoRow>, granularity: GroupingGranularity): List<TimelineGridItem>? {
        // 比對在鎖外進行，不讓主執行緒等待背景的比對
        val candidates = synchronized(cache) { cache.snapshot() }.entries.filter { it.value.granularity == granularity }
        val hit = candidates.firstOrNull { it.value.source === photos }
            ?: candidates.firstOrNull { it.value.source?.size == photos.size && it.value.source == photos }
            ?: return null
        // 快照不更新最近使用順序，須另外讀取一次
        synchronized(cache) { cache.get(hit.key) }
        return hit.value.items
    }

    fun put(photos: List<TimelinePhotoRow>, granularity: GroupingGranularity, items: List<TimelineGridItem>) {
        val key = key(photos, granularity)
        synchronized(cache) { cache.put(key, Entry(items, photos, granularity)) }
    }

    fun key(photos: List<TimelinePhotoRow>, granularity: GroupingGranularity): String {
        var h = 1125899906842597L
        for (p in photos) {
            h = h * 31L + p.mediaId
            h = h * 31L + p.mediaInstanceId
            h = h * 31L + p.contentVersion
            h = h * 31L + p.dateTakenMillis
            h = h * 31L + (if (p.isFavorite) 1L else 0L)
            // 掃描補上原本不明的尺寸時不會改變 contentVersion；漏掉會沿用舊尺寸，
            // 單欄比例與是否需要提升清晰度都會判斷錯誤
            h = h * 31L + p.width
            h = h * 31L + p.height
            // 整列雜湊涵蓋檔名、位置、來源、截圖標記，以及日後新增的欄位
            h = h * 31L + p.hashCode()
        }
        return "${granularity.name}_${photos.size}_$h"
    }

    fun get(key: String): List<TimelineGridItem>? = synchronized(cache) { cache.get(key)?.items }

    fun put(key: String, items: List<TimelineGridItem>) {
        synchronized(cache) { cache.put(key, Entry(items)) }
    }

    fun clear() {
        synchronized(cache) { cache.evictAll() }
    }
}

@Composable
fun TimelineScreen(
    photos: List<TimelinePhotoRow>,
    jumpToMediaId: Long? = null,
    onJumpConsumed: () -> Unit = {},
    onPhotoClick: (mediaId: Long, orderedIds: List<Long>) -> Unit
) {
    if (photos.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("尚未掃描到照片", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    val context = LocalContext.current
    val density = LocalDensity.current
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()
    val pinch = remember { TimelinePinchState() }
    var columnJob by remember { mutableStateOf<Job?>(null) }
    var feedbackJob by remember { mutableStateOf<Job?>(null) }
    val gridState = rememberLazyGridState()
    val touch = remember { TimelineTouchState() }
    val gestureProbe = remember(gridState, touch) { TimelineGestureProbe(gridState, touch) }

    var layoutSpec by remember {
        val initial = TimelineLayoutSpec(columns = DEFAULT_COLUMNS, photos = null, items = emptyList())
        // 快取命中時首幀即可顯示；進場前備妥的是同一份清單，不必在主執行緒掃過全部照片
        val cached = TimelineGroupCache.find(photos, initial.granularity)
        // 必須以身分比較：清單變更後又還原時，內容相等的新清單若被視為未變更，
        // 下方重新分組的迴圈會永遠等不到 photos 更新而空轉
        mutableStateOf(
            if (cached != null) initial.copy(photos = photos, items = cached) else initial,
            referentialEqualityPolicy()
        )
    }
    val activeColumns = layoutSpec.columns
    val groupingGranularity = layoutSpec.granularity
    val gridItems = layoutSpec.items
    val gridEntries = layoutSpec.entries
    val latestPhotos by rememberUpdatedState(photos)

    // 只有點開照片才需要；在主執行緒建立與讀取，不需上鎖
    val orderedPhotoIds = remember(photos) { lazy(LazyThreadSafetyMode.NONE) { photos.map { it.mediaId } } }

    val prefetchController = remember { TimelinePrefetchController() }
    val prefetchGate = remember { PrefetchWindowGate() }

    fun cancelPrefetch() {
        prefetchController.disposeAll()
        prefetchGate.reset()
    }

    // 照片內容變更時於背景重新分組；期間若換了粒度則以新粒度重做
    LaunchedEffect(photos) {
        while (layoutSpec.photos !== photos) {
            val granularity = layoutSpec.granularity
            val items = loadGroupedItems(photos, granularity)
            if (layoutSpec.granularity == granularity) {
                cancelPrefetch()
                layoutSpec = layoutSpec.copy(photos = photos, items = items)
            }
        }
    }

    fun visiblePhotoCells(): List<GridCell> {
        val info = gridState.layoutInfo
        val entries = layoutSpec.entries
        val sidePadding = with(density) { gridSidePadding(entries.columns).toPx() }
        val cellWidth = with(density) { gridCellWidthPx(info.viewportSize.width, entries.columns) }
        val cellStep = cellWidth + with(density) { gridSpacing(entries.columns).toPx() }
        val cells = ArrayList<GridCell>()
        for (item in info.visibleItemsInfo) {
            val key = item.key as? String ?: continue
            if (!key.startsWith("photo_")) continue
            // LazyGrid 的 offset 不含內距
            val left = item.offset.x + sidePadding
            val top = (item.offset.y + info.beforeContentPadding).toFloat()
            // 版面若尚未更新成目前的項目，索引不可信；以整列代表其第一張照片（項目的鍵）
            if (entries.isDense && entries.itemAt(item.index)?.key == key) {
                val first = entries.firstItem(item.index)
                for (i in 0 until entries.itemCount(item.index)) {
                    val cellLeft = left + i * cellStep
                    cells += GridCell(
                        entries.items[first + i].key,
                        Rect(cellLeft, top, cellLeft + cellWidth, top + item.size.height)
                    )
                }
            } else {
                cells += GridCell(key, Rect(left, top, left + item.size.width, top + item.size.height))
            }
        }
        return cells
    }

    /** 畫面內惰性項目的鍵；密集列的各張縮圖都以所在列的鍵排隊，快滑時不必逐幀展開上百張 */
    fun visibleCellKeys(): Set<Any> =
        gridState.layoutInfo.visibleItemsInfo.mapTo(HashSet<Any>()) { it.key }

    /** 分組備妥後，欄數、項目與捲動位置於同一快照提交，[screenPoint] 下的照片維持原位 */
    suspend fun commitColumns(target: Int, screenPoint: Offset) {
        val granularity = GroupingGranularity.fromColumns(target)
        var source: List<TimelinePhotoRow>
        var items: List<TimelineGridItem>
        do {
            source = latestPhotos
            items = if (layoutSpec.photos === source && layoutSpec.granularity == granularity) {
                layoutSpec.items
            } else {
                loadGroupedItems(source, granularity)
            }
        } while (source !== latestPhotos)

        val columnDelta = target - layoutSpec.columns
        val anchor = TimelinePinchMath.anchorAt(pinch.toLayout(screenPoint), visiblePhotoCells())
        val newCell = with(density) { gridCellWidthPx(containerSize.width, target) }
        val index = anchor?.let { a -> items.indexOfFirst { it.key == a.key } } ?: -1
        // 原本的預載對象可能即將成為可見格；先取消，避免同一張同時有兩個請求
        cancelPrefetch()
        val next = TimelineLayoutSpec(target, source, items)
        Snapshot.withMutableSnapshot {
            layoutSpec = next
            if (anchor != null && index >= 0) {
                val row = (items[index] as TimelineGridItem.Photo).row
                val height = if (target == 1) newCell / singleColumnRatio(row) else newCell
                val top = screenPoint.y - anchor.fractionY * height
                val padding = gridState.layoutInfo.beforeContentPadding
                gridState.requestScrollToItem(next.entries.entryOf(index), -(top - padding).roundToInt())
            }
            pinch.onColumnsChanged(columnDelta, screenPoint)
        }
    }

    /** 比例平滑回到 1；下一次手勢已在跟手時不介入 */
    fun settlePinch() {
        if (pinch.isFollowing) return
        feedbackJob?.cancel()
        feedbackJob = scope.launch { pinch.settle() }
    }

    /** 依序套用換欄；前一次仍在分組時不取消，連續兩次手勢才會確實切兩欄 */
    fun changeColumns(screenPoint: Offset, nextColumns: (Int) -> Int) {
        val previous = columnJob
        columnJob = scope.launch {
            previous?.join()
            val target = nextColumns(layoutSpec.columns)
            if (target != layoutSpec.columns) commitColumns(target, screenPoint)
            // 換欄後的短回饋；已達 1 或 8 欄時則只是回穩
            settlePinch()
        }
    }
    val latestChangeColumns by rememberUpdatedState(::changeColumns)

    // 雙指按下時先在背景備妥相鄰欄數的日／月／年分組，達門檻即可換欄，不必停頓等待
    LaunchedEffect(pinch) {
        snapshotFlow { pinch.isActive }.collectLatest { active ->
            if (!active) return@collectLatest
            val spec = layoutSpec
            listOf(-1, 1)
                .map { GroupingGranularity.fromColumns(TimelinePinchMath.columnsAfter(spec.columns, it)) }
                .filter { it != spec.granularity }
                .forEach { loadGroupedItems(latestPhotos, it) }
        }
    }

    // T1：速度／拖曳狀態機、可見格限量載入與有界可取消預載器
    val imageLoader = remember(context) { context.imageLoader }
    val velocityMachine = remember { TimelineVelocityStateMachine() }
    val visibleLoads = remember { VisibleLoadTracker() }
    val limiter = remember { VisibleThumbLimiter() }
    limiter.configure(activeColumns)
    val cellHost = remember(context, imageLoader) {
        TimelineCellHost(context, imageLoader, limiter, visibleLoads, prefetchController)
    }
    // 拖曳狀態只在副作用與滑塊自己的重組範圍讀取；於此處讀取會讓整個網格逐幀重組
    val scrubber = remember { TimelineScrubberState() }

    DisposableEffect(Unit) {
        onDispose {
            prefetchController.disposeAll()
            velocityMachine.resetToSettled()
        }
    }

    /** 拖曳滑塊期間由拖曳流程自行決定，其餘依捲動速度 */
    fun syncVisibleLoads() {
        if (!scrubber.isScrubbing && !scrubber.pendingApply) limiter.allowed = velocityMachine.visibleLoadsAllowed
    }

    LaunchedEffect(limiter, gridState) {
        for (signal in limiter.wakeups) {
            while (limiter.canDrain) withFrameNanos {
                limiter.drain(visibleCellKeys())
            }
        }
    }

    // 密集列的逐格朗讀節點等停穩後才分幀建立；連續滑動之間的短暫停頓不算停穩，
    // 否則整屏節點剛建好又要隨下一次滑動丟棄
    LaunchedEffect(gridState, cellHost) {
        snapshotFlow { gridState.isScrollInProgress || scrubber.isScrubbing || scrubber.pendingApply }
            .collectLatest { busy ->
                if (busy) return@collectLatest
                if (cellHost.accessibilityActive) {
                    delay(DENSE_NODES_IDLE_MS)
                    cellHost.denseNodes.run()
                } else {
                    // 不急著用：每幀只補一列，正好遇上下一次滑動也不致掉幀
                    delay(DENSE_NODES_UNUSED_IDLE_MS)
                    cellHost.denseNodes.run(rowsPerFrame = 1)
                }
            }
    }

    // 低清縮圖都就緒並停穩後，才依實際方框分批換成清晰版本；再次捲動、拖曳、雙指或換欄時整批取消。
    // 手指剛按下時還不知道是點按或滑動：先不開始新的解碼，放手仍未捲動才接續，不必重新等待停穩
    LaunchedEffect(gridState, cellHost) {
        snapshotFlow {
            val moving = gridState.isScrollInProgress || scrubber.isScrubbing || scrubber.pendingApply || pinch.isActive
            if (moving || !visibleLoads.isIdle) null else layoutSpec.columns
        }.collectLatest { columns ->
            if (columns == null) return@collectLatest
            delay(THUMB_UPGRADE_IDLE_MS)
            cellHost.upgrades.run(isPaused = { touch.isDown || gridState.isScrollInProgress }) { thumb ->
                gridState.layoutInfo.visibleItemsInfo.any { it.key == thumb.key }
            }
        }
    }

    fun emitScrub(fraction: Float) {
        velocityMachine.onScrubbingChanged(isScrubbing = true, pendingScrubScrollApply = true)
        limiter.allowed = false
        cancelPrefetch()
        scrubber.submit(fraction)
    }

    LaunchedEffect(gridState) {
        // 一併觀察 request：點擊落點可能在同一快照內設定並完成，只看布林值會漏掉恢復載入
        snapshotFlow { Triple(scrubber.isScrubbing, scrubber.pendingApply, scrubber.request) }
            .collectLatest { (scrubbing, pending, request) ->
                val next = velocityMachine.onScrubbingChanged(scrubbing, pending)
                if (next.memoryOnlyVisible) cancelPrefetch()
                if (pending) return@collectLatest
                if (scrubbing) {
                    // 握住滑塊停在某處時補載該處；一有新落點 emitScrub 即關閉。
                    // 未確實停住時狀態必已改變，會再送出一次，不致漏掉恢復
                    if (awaitScrubHold(scrubber, request, velocityMachine.stallDelayMs)) limiter.allowed = true
                    return@collectLatest
                }
                syncVisibleLoads()
                if (velocityMachine.needsSettleDelay) {
                    delay(velocityMachine.settleDelayMs)
                    velocityMachine.onSettleDelayElapsed(
                        isScrollInProgress = gridState.isScrollInProgress,
                        isScrubbing = scrubber.isScrubbing || scrubber.pendingApply
                    )
                    syncVisibleLoads()
                }
            }
    }

    LaunchedEffect(gridState, gridItems, activeColumns) {
        prefetchGate.reset()
        val distance = ScrollDistanceTracker()
        val targetPx = if (activeColumns == 1) DETAIL_THUMB_PX else UNIFIED_THUMB_PX

        /**
         * 目前版面是否已依這份項目與欄數排出。項目剛備妥或剛換欄時，版面仍是空的或舊的，
         * 此時「沒有可見格在載入」只代表格子還沒建立，據此預載會搶先請求即將可見的照片。
         */
        fun isLayoutCurrent(): Boolean {
            // 以內容比較（同一份清單會立即返回）：內容相等的新清單不會重啟本效果，比身分會永久停用預載
            if (layoutSpec.columns != activeColumns || layoutSpec.items != gridItems) return false
            val info = gridState.layoutInfo
            val visible = info.visibleItemsInfo
            val first = visible.firstOrNull() ?: return false
            val last = visible.last()
            if (gridEntries.itemAt(first.index)?.key != first.key) return false
            if (gridEntries.itemAt(last.index)?.key != last.key) return false
            val photo = visible.firstOrNull { gridEntries.itemAt(it.index) is TimelineGridItem.Photo } ?: return true
            val expected = with(density) { gridCellWidthPx(info.viewportSize.width, activeColumns) }
            // 整列為一個項目時寬度固定為全寬，改以高度辨識（格子為正方形）
            val actual = if (gridEntries.isDense) photo.size.height else photo.size.width
            return abs(actual - expected) <= 2f
        }

        fun lastVisibleItem(): Int? =
            gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.let { gridEntries.firstItem(it.index + 1) - 1 }

        fun updatePrefetch(state: TimelineLoadState, firstIdx: Int, lastIdx: Int) {
            if (state.memoryOnlyVisible) {
                cancelPrefetch()
                return
            }
            // 排版完成後 layoutInfo 會再次送出，屆時才決定預載
            if (!isLayoutCurrent()) return
            // 仍有可見格在載入或排隊時不新增預載；手指按著但尚未捲動時也不新增，免得壓在起滑的頭幾幀
            val undecidedTouch = touch.isDown && !gridState.isScrollInProgress
            val visibleReady = prefetchGate.allowEnqueue(visibleLoads.isIdle && !limiter.hasWaiting, undecidedTouch)
            if (!prefetchGate.shouldUpdate(state, firstIdx, lastIdx, velocityMachine.lastDirection, visibleReady)) return
            prefetchController.updateWindow(
                state = state,
                items = gridItems,
                firstVisibleIndex = firstIdx,
                lastVisibleIndex = lastIdx,
                direction = velocityMachine.lastDirection,
                targetPx = targetPx,
                allowEnqueue = visibleReady,
                isInMemory = { key ->
                    val memoryKey = MediaStoreThumbFetcher.memoryKey(
                        key.targetPx, key.mediaId, key.mediaInstanceId, key.contentVersion
                    )
                    imageLoader.memoryCache?.get(MemoryCache.Key(memoryKey)) != null
                }
            ) { row, key, onResult ->
                imageLoader.enqueue(
                    cellHost.requestBuilder(row, key.targetPx, memoryOnly = false)
                        .listener(
                            onSuccess = { _, _ -> onResult(true) },
                            onError = { _, _ -> onResult(false) },
                            onCancel = { onResult(false) }
                        )
                        .build()
                )
            }
        }

        // 按住期間略過的預載，放手後仍未捲動才補上；已開始捲動則由下方依速度決定。
        // 不併入下方的狀態，避免按下與放開被當成捲動樣本。
        // 一般滑動放手到慣性啟動之間也會短暫不算捲動，沒有略過過預載就不處理，免得正好排在滑行開頭
        launch {
            snapshotFlow { touch.releases }.drop(1).collect {
                val lastIdx = lastVisibleItem()
                if (prefetchGate.isHeldBack && lastIdx != null && !gridState.isScrollInProgress) {
                    updatePrefetch(velocityMachine.state, gridEntries.firstItem(gridState.firstVisibleItemIndex), lastIdx)
                }
            }
        }

        snapshotFlow {
            Triple(gridState.layoutInfo, gridState.isScrollInProgress, visibleLoads.isIdle)
        }.collectLatest { (layoutInfo, scrolling, _) ->
            val visible = layoutInfo.visibleItemsInfo
            // 以下索引皆為 gridItems 的索引，與欄數及是否整列合併無關
            val firstIdx = gridEntries.firstItem(gridState.firstVisibleItemIndex)
            val lastIdx = lastVisibleItem() ?: 0
            val visibleCount = if (visible.isEmpty()) 0 else lastIdx - gridEntries.firstItem(visible.first().index) + 1
            // 同列位移相同，每列取一格即可
            val rowOffsets = HashMap<Any, Int>()
            for (item in visible) if (item.column == 0) rowOffsets[item.key] = item.offset.y
            val next = velocityMachine.onScrollSample(
                firstVisibleIndex = firstIdx,
                firstVisibleOffsetPx = gridState.firstVisibleItemScrollOffset,
                visibleItemCount = visibleCount,
                totalItemCount = gridItems.size,
                activeColumns = activeColumns,
                viewportHeightPx = containerSize.height,
                isScrollInProgress = scrolling,
                isScrubbing = scrubber.isScrubbing,
                pendingScrubScrollApply = scrubber.pendingApply,
                scrolledPx = distance.advance(rowOffsets)
            )
            syncVisibleLoads()
            updatePrefetch(next, firstIdx, lastIdx)

            if (scrolling && next == TimelineLoadState.FAST_SCROLL) {
                // 有新樣本即取消；手指按住不動時不會再有樣本，須主動恢復載入以免持續空白
                delay(velocityMachine.stallDelayMs)
                // 掉幀時計時可能先到期，而新的捲動樣本已產生、尚未送達；以新樣本為準
                if (!awaitStableFrames { gridState.layoutInfo === layoutInfo }) return@collectLatest
                val stalled = velocityMachine.onScrollStalled()
                syncVisibleLoads()
                updatePrefetch(stalled, firstIdx, lastIdx)
            } else if (!scrolling && !scrubber.isScrubbing && !scrubber.pendingApply && velocityMachine.needsSettleDelay) {
                delay(velocityMachine.settleDelayMs)
                val settled = velocityMachine.onSettleDelayElapsed(
                    isScrollInProgress = gridState.isScrollInProgress,
                    isScrubbing = scrubber.isScrubbing || scrubber.pendingApply
                )
                syncVisibleLoads()
                updatePrefetch(
                    settled,
                    gridEntries.firstItem(gridState.firstVisibleItemIndex),
                    lastVisibleItem() ?: lastIdx
                )
            }
        }
    }

    LaunchedEffect(gridState) {
        // 每次跳轉都要重建整屏格子，因此限制頻率；等待期間 snapshotFlow 只保留最新落點，
        // 過期落點直接略過，最後一次必定套用
        snapshotFlow { scrubber.request }.collect { request ->
            if (request == null) return@collect
            try {
                val info = gridState.layoutInfo
                val entries = layoutSpec.entries
                val total = entries.items.size
                // 與握把位置同一套換算，放手後握把才不會移位
                val onScreen = gridScrollPosition(info, entries)?.let { total - it.before - it.after } ?: 0f
                val target = scrubTargetIndex(request.fraction, total, onScreen.roundToInt())
                if (target != null) {
                    val entry = entries.entryOf(target)
                    val currentY = info.visibleItemsInfo.firstOrNull { it.index == entry }?.offset?.y
                    if (!isScrubTargetInPlace(currentY, gridState.canScrollForward)) gridState.scrollToItem(entry)
                }
            } catch (_: CancellationException) {
                // 使用者直接拖動網格會搶占跳轉；僅放棄這次落點，後續拖曳仍須有效
                currentCoroutineContext().ensureActive()
            }
            scrubber.onApplied(request)
            // 只在拖曳中限頻；放手立即結束等待並套用最後落點，單次點擊則不等待
            withTimeoutOrNull(SCRUB_APPLY_INTERVAL_MS) {
                snapshotFlow { scrubber.isScrubbing }.first { !it }
            }
        }
    }

    // 捲動或拖曳捲軸時顯示滑塊與年月氣泡，結束後保留 1200ms 才淡出
    LaunchedEffect(gridState) {
        snapshotFlow { Triple(gridState.isScrollInProgress, scrubber.isScrubbing, scrubber.interactionToken) }
            .collectLatest { (scrolling, scrubbing, _) ->
                if (scrolling || scrubbing) {
                    scrubber.isShown = true
                } else if (scrubber.isShown) {
                    delay(1200)
                    scrubber.isShown = false
                }
            }
    }

    // 從照片詳情頁「定位時間軸」跳轉至此
    LaunchedEffect(gridItems, jumpToMediaId) {
        val targetId = jumpToMediaId ?: return@LaunchedEffect
        if (gridItems.isEmpty()) return@LaunchedEffect
        val targetIdx = gridItems.indexOfFirst { it.key == "photo_$targetId" }
        if (targetIdx >= 0) {
            gridState.scrollToItem(index = gridEntries.entryOf(targetIdx))
        }
        onJumpConsumed()
    }

    // 排查誤觸用：adb shell setprop log.tag.PicnickGesture DEBUG；只記位移，不含照片資訊
    val lastGestureTravelPx = remember { floatArrayOf(0f) }
    fun openPhoto(mediaId: Long) {
        if (Log.isLoggable(GESTURE_LOG_TAG, Log.DEBUG)) {
            Log.d(GESTURE_LOG_TAG, "open photo, travel=${lastGestureTravelPx[0].roundToInt()}px")
        }
        onPhotoClick(mediaId, orderedPhotoIds.value)
    }
    SideEffect { cellHost.onOpen = { openPhoto(it) } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // 雙指回饋略微放大時不得畫到上下工具列
            .clipToBounds()
            .onSizeChanged { containerSize = it }
            .pointerInput(Unit) {
                // Initial pass：雙指事件優先於網格捲動、捲軸與點擊
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var pinched = false
                    var travel = 0f
                    touch.begin()
                    val sample = gestureProbe.begin(down.uptimeMillis)
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val movedBefore = travel
                            event.changes.firstOrNull { it.id == down.id }?.let {
                                travel = maxOf(travel, (it.position - down.position).getDistance())
                                sample?.onEvent(it.position - down.position, it.uptimeMillis, it.pressed)
                            }
                            lastGestureTravelPx[0] = travel
                            if (event.changes.count { it.pressed } >= 2) {
                                // 抬起一指再放下仍屬同一次手勢；全部手指離開才重設
                                if (!pinched) {
                                    pinched = true
                                    scope.launch { gridState.stopScroll() }
                                    feedbackJob?.cancel()
                                    // calculateCentroid 會略過剛按下的第二指，支點須自行取兩指中點
                                    val fingers = event.changes.filter { it.pressed }
                                    pinch.begin(
                                        fingers.fold(Offset.Zero) { sum, c -> sum + c.position } / fingers.size.toFloat()
                                    )
                                }
                                val step = pinch.update(event.calculateZoom())
                                if (step != 0) {
                                    latestChangeColumns(event.calculateCentroid(useCurrent = true)) { columns ->
                                        TimelinePinchMath.columnsAfter(columns, step)
                                    }
                                }
                                event.changes.forEach { it.consume() }
                            } else if (pinched) {
                                // 剩餘的一指不得接著捲動或開啟照片
                                event.changes.forEach { it.consume() }
                            } else if (movedBefore <= viewConfiguration.touchSlop &&
                                travel > viewConfiguration.touchSlop &&
                                event.changes.all { it.changedToUp() }
                            ) {
                                // 主執行緒繁忙時 MOVE 可能未送達，UP 才首次出現大幅位移；
                                // clickable 不檢查 UP 的位移，會把滑動誤判成點擊
                                event.changes.forEach { it.consume() }
                                // 仍是使用者的滑動，網格須跟著走，不能停在原處；滑塊軌道上的手勢不屬於網格
                                val moved = event.changes.firstOrNull { it.id == down.id }
                                    ?.let { it.position - down.position } ?: Offset.Zero
                                if (abs(moved.y) > abs(moved.x) &&
                                    down.position.x < size.width - SCRUB_TRACK_WIDTH.toPx()
                                ) {
                                    sample?.caughtUp = true
                                    scope.launch { gridState.animateScrollBy(-moved.y) }
                                }
                                if (Log.isLoggable(GESTURE_LOG_TAG, Log.DEBUG)) {
                                    Log.d(GESTURE_LOG_TAG, "tap rejected, travel=${travel.roundToInt()}px")
                                }
                            }
                        } while (event.changes.any { it.pressed })
                    } finally {
                        // 放手與系統取消手勢都會到這裡，比例不得殘留
                        pinch.end()
                        if (pinched) settlePinch()
                        touch.end()
                        if (sample != null) {
                            sample.pinched = pinched
                            sample.scrubbed = scrubber.isScrubbing
                            val slop = viewConfiguration.touchSlop
                            scope.launch { gestureProbe.report(sample, slop) }
                        }
                    }
                }
            }
    ) {
        TimelineGrid(spec = layoutSpec, gridState = gridState, pinch = pinch, host = cellHost)

        TimelineScrubberOverlay(
            scrubber = scrubber,
            gridState = gridState,
            entries = { layoutSpec.entries },
            onScrub = { emitScrub(it) }
        )

        // 右下角尺度指示膠囊：一律顯示網格目前實際欄數，亦可點擊依序循環切換
        Surface(
            color = Color(0xCC1E1E1E),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .clickable {
                    val nextCols = when (activeColumns) {
                        8 -> 4
                        6, 7 -> 4
                        4, 5 -> 3
                        3 -> 2
                        2 -> 1
                        else -> 8
                    }
                    if (pinch.isActive) return@clickable
                    changeColumns(Offset(containerSize.width / 2f, containerSize.height / 2f)) { nextCols }
                }
        ) {
            Text(
                text = "${groupingGranularity.label}檢視 · $activeColumns 欄",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
}

/**
 * 網格本體。參數身分只在欄數、分組或照片改變時更新，因此上層（例如索引進度更新）重組時整個略過；
 * 雙指回饋只在 graphicsLayer 讀取，不重組也不重排。
 */
@Composable
private fun TimelineGrid(
    spec: TimelineLayoutSpec,
    gridState: LazyGridState,
    pinch: TimelinePinchState,
    host: TimelineCellHost
) {
    val columns = spec.columns
    val gridItems = spec.items
    val spacing = gridSpacing(columns)
    val sidePadding = gridSidePadding(columns)
    val headerType = "header_${spec.granularity.name}"
    val headerStyle = when {
        columns <= 2 -> MaterialTheme.typography.titleMedium
        columns == 3 -> MaterialTheme.typography.titleSmall
        columns <= 5 -> MaterialTheme.typography.labelLarge
        else -> MaterialTheme.typography.titleLarge
    }
    val placeholder = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    val entries = spec.entries
    // 整列合併時網格只有一欄，不需自訂跨欄，換行計算也不必逐項查詢
    val span: (LazyGridItemSpanScope.(Int) -> GridItemSpan)? = if (entries.isDense) {
        null
    } else {
        { idx -> GridItemSpan(if (gridItems[idx] is TimelineGridItem.Header) maxLineSpan else 1) }
    }

    // 逐格與整列的格子不能互相重用；共用同一個網格時，換到密集欄數後先前最多 24×7 個離屏格子會一直留著。
    // 只在跨越 5／6 欄時換掉網格，捲動位置在 gridState，不受影響
    key(entries.isDense) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(if (entries.isDense) 1 else columns),
            contentPadding = PaddingValues(start = sidePadding, end = sidePadding, top = 3.dp, bottom = 72.dp),
            horizontalArrangement = Arrangement.spacedBy(spacing),
            verticalArrangement = Arrangement.spacedBy(if (columns == 1) 8.dp else spacing),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = pinch.scale
                    scaleY = pinch.scale
                    if (size.width > 0f && size.height > 0f) {
                        transformOrigin = TransformOrigin(pinch.pivot.x / size.width, pinch.pivot.y / size.height)
                    }
                }
        ) {
            items(
                count = entries.size,
                // 整列以第一張照片的鍵代表
                key = { idx -> gridItems[entries.firstItem(idx)].key },
                contentType = { idx ->
                    when {
                        gridItems[entries.firstItem(idx)] is TimelineGridItem.Header -> headerType
                        columns == 1 -> "photo_detail"
                        entries.isDense -> ROW_REUSE_TYPES[idx % ROW_REUSE_TYPES.size]
                        else -> PHOTO_REUSE_TYPES[idx % PHOTO_REUSE_TYPES.size]
                    }
                },
                span = span
            ) { idx ->
                when (val item = gridItems[entries.firstItem(idx)]) {
                    is TimelineGridItem.Header -> Text(
                        text = item.title,
                        style = headerStyle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                    is TimelineGridItem.Photo -> if (entries.isDense) {
                        DensePhotoRow(entries = entries, entry = idx, spacing = spacing, placeholder = placeholder, host = host)
                    } else {
                        TimelinePhotoCell(
                            photo = item.row,
                            singleColumn = columns == 1,
                            showFavorite = item.row.isFavorite && columns <= 3,
                            placeholder = placeholder,
                            host = host
                        )
                    }
                }
            }
        }
    }
}

/**
 * LazyGrid 每種 contentType 最多保留 7 個離屏格子供重用；全部同型時，拖曳滑塊每次換掉整屏，
 * 大半格子都得從頭建立。照片格結構其實相同，依序分成 24 型即可保留一整屏，
 * 連續項目平均分布，任一屏都能互相配對。
 */
private val PHOTO_REUSE_TYPES = Array(24) { "photo_grid_$it" }

/** 同上，用於整列合併的密集欄數；8 欄一屏約 18 列，3 型保留 21 列已足夠，再多只是占用記憶體 */
private val ROW_REUSE_TYPES = Array(3) { "photo_row_$it" }

private const val DENSE_NODES_IDLE_MS = 250L

/** 沒有無障礙服務時逐格節點無人使用；延後到真正停下，來回滑動之間不建立、也不必隨下一次滑動拆除 */
private const val DENSE_NODES_UNUSED_IDLE_MS = 1_200L
private const val DEFAULT_COLUMNS = 3

internal fun gridSpacing(columns: Int): Dp = if (columns >= 6) 1.dp else 2.dp
private fun gridSidePadding(columns: Int): Dp = if (columns == 1) 8.dp else 3.dp

internal fun Density.gridCellWidthPx(viewportWidth: Int, columns: Int): Float =
    TimelinePinchMath.cellWidth(viewportWidth, columns, gridSidePadding(columns).toPx(), gridSpacing(columns).toPx())

/**
 * 進入時間軸之前先備妥預設欄數的分組，首幀即有照片可捲。
 * 否則進場後要等背景分組，這段期間的滑動落在空網格上會整個落空。
 */
internal suspend fun prepareTimelineGrouping(photos: List<TimelinePhotoRow>) {
    if (photos.isNotEmpty()) loadGroupedItems(photos, GroupingGranularity.fromColumns(DEFAULT_COLUMNS))
}

/** 透過 3 槽快取取得分組；比對、雜湊與分組皆於背景執行 */
private suspend fun loadGroupedItems(
    photos: List<TimelinePhotoRow>,
    granularity: GroupingGranularity
): List<TimelineGridItem> = withContext(Dispatchers.Default) {
    TimelineGroupCache.find(photos, granularity)
        ?: buildGroupedItems(photos, granularity).also { TimelineGroupCache.put(photos, granularity, it) }
}

private fun buildGroupedItems(
    photos: List<TimelinePhotoRow>,
    granularity: GroupingGranularity
): List<TimelineGridItem> {
    if (photos.isEmpty()) return emptyList()
    val cal = Calendar.getInstance()
    val buckets = LinkedHashMap<Int, MutableList<Triple<TimelinePhotoRow, Int, Int>>>()

    for (p in photos) {
        cal.timeInMillis = p.dateTakenMillis
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val bucketKey = when (granularity) {
            GroupingGranularity.DAY -> year * 10000 + month * 100 + day
            GroupingGranularity.MONTH -> year * 100 + month
            GroupingGranularity.YEAR -> year
        }
        buckets.getOrPut(bucketKey) { mutableListOf() }.add(Triple(p, year, month))
    }

    val out = ArrayList<TimelineGridItem>(photos.size + buckets.size)
    for ((k, list) in buckets) {
        val sample = list.first()
        val title = when (granularity) {
            GroupingGranularity.DAY -> {
                val y = k / 10000
                val m = (k / 100) % 100
                val d = k % 100
                "$y 年 $m 月 $d 日（${list.size}）"
            }
            GroupingGranularity.MONTH -> {
                val y = k / 100
                val m = k % 100
                "$y 年 $m 月（${list.size}）"
            }
            GroupingGranularity.YEAR -> "$k 年（${list.size}）"
        }
        out.add(
            TimelineGridItem.Header(
                key = "header_${granularity.name}_$k",
                title = title,
                year = sample.second,
                month = sample.third
            )
        )
        for ((p, y, m) in list) {
            out.add(TimelineGridItem.Photo(key = "photo_${p.mediaId}", row = p, year = y, month = m))
        }
    }
    return out
}
