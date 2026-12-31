package com.picnick.app.ui.screens

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import coil.request.Disposable
import com.picnick.app.data.local.TimelinePhotoRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 2..8 欄一張縮圖的載入。名額、授權與版本驗證都與單欄的 [ThumbCellLease] 相同，差別在於不經
 * Compose 的圖片元件：每張圖不必各自建立 painter、協程範圍與重組範圍，圖片到達時只重畫所在的格或列。
 *
 * [load] 送出一次請求；參數為是否只取記憶體，以及恰好回呼一次的結果（取消時為 [CancellationException]）。
 */
internal class DenseThumb(
    /** 所在惰性項目的鍵，供 [VisibleThumbLimiter] 判斷是否在畫面內 */
    override val key: Any?,
    private val limiter: VisibleThumbLimiter,
    private val visibleLoads: VisibleLoadTracker,
    cached: Boolean,
    /** 停穩後提升清晰度用；原圖不比縮圖大時為 null */
    private val upgrades: ThumbUpgradeQueue? = null,
    private val loadSharp: (suspend (box: IntSize) -> Painter)? = null,
    private val maxUpscale: Float = THUMB_MAX_UPSCALE,
    private val load: (memoryOnly: Boolean, onResult: (Result<Painter>) -> Unit) -> Disposable
) : RememberObserver, ThumbWaiter {
    /** 只在繪製階段讀取；只會是通過驗證的請求結果。高清就緒時直接替換，之前一直是低清 */
    var image by mutableStateOf<Painter?>(null)
        private set

    /** 實際方框與低清圖的像素；兩者皆知且不夠清晰時才建立 [upgrade]，8 欄多數格子因此沒有額外工作 */
    private var box = Size.Zero
    private var shown = Size.Unspecified
    private var upgrade: ThumbUpgrade? = null

    /** 已獲准但尚未送出的請求種類（true 為只取記憶體）。組合可能中途放棄，套用後才送出 */
    private var granted: Boolean? = null
    private var remembered = false
    private var released = false
    private var attempt = 0
    private var request: Disposable? = null

    init {
        if (cached) limiter.enterCached(this) else limiter.enter(this)
    }

    override fun onVerify() = grant(memoryOnly = true)
    override fun onAdmit() = grant(memoryOnly = false)

    private fun grant(memoryOnly: Boolean) {
        granted = memoryOnly
        if (remembered) start()
    }

    private fun start() {
        val memoryOnly = granted ?: return
        granted = null
        val current = ++attempt
        if (!memoryOnly) visibleLoads.onStart(this)
        val started = load(memoryOnly) { onResult(memoryOnly, current, it) }
        // 結果可能同步送達並已改送下一個請求，不得蓋掉後者
        if (current == attempt) request = started
    }

    private fun onResult(memoryOnly: Boolean, from: Int, result: Result<Painter>) {
        if (released || from != attempt) return
        visibleLoads.onFinish(this)
        val error = result.exceptionOrNull()
        if (error == null) {
            val painter = result.getOrNull()
            image = painter
            limiter.finish(this)
            if (painter != null) {
                shown = painter.intrinsicSize
                upgradeIfBlurry()
            }
        } else if (memoryOnly && error !is SecurityException && error !is CancellationException) {
            // 查詢後、請求前快取剛好被淘汰：改排完整載入
            limiter.enter(this)
        } else {
            limiter.finish(this)
        }
    }

    /** 由繪製階段回報實際方框；不是 Compose 狀態，只供停穩後判斷清晰度是否足夠 */
    fun onDrawn(box: Size) {
        if (box == this.box) return
        this.box = box
        val current = upgrade
        if (current != null) current.box = box else upgradeIfBlurry()
    }

    private fun upgradeIfBlurry() {
        val queue = upgrades ?: return
        val load = loadSharp ?: return
        if (upgrade != null || thumbUpscale(shown, box, ContentScale.Crop) <= maxUpscale) return
        upgrade = ThumbUpgrade(
            key = key,
            queue = queue,
            contentScale = ContentScale.Crop,
            load = load,
            onReady = { image = it },
            onDenied = { image = null },
            maxUpscale = maxUpscale
        ).also {
            it.box = box
            it.onShown(shown)
        }
    }

    override fun onRemembered() {
        remembered = true
        start()
    }

    override fun onForgotten() = release()
    override fun onAbandoned() = release()

    private fun release() {
        released = true
        // 離屏後若又被重畫也不得再排隊
        shown = Size.Unspecified
        upgrade?.release()
        request?.dispose()
        request = null
        // 回收待用的列不得留住快取上限之外的點陣圖
        image = null
        limiter.finish(this)
        visibleLoads.onFinish(this)
    }
}

/**
 * 逐格節點只供朗讀服務辨識與點擊，畫面與觸控都由整列處理；8 欄一屏約 140 個，快滑時每列建立後
 * 很快又丟棄。因此新進入畫面的列先不建立，等捲動停穩後由 [run] 分幀補上。僅限主執行緒使用。
 */
internal class DenseNodeGate {
    private val waiting = LinkedHashSet<DenseRowNodes>()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    fun enter(row: DenseRowNodes) {
        waiting += row
        wakeups.trySend(Unit)
    }

    fun leave(row: DenseRowNodes) {
        waiting -= row
    }

    fun buildNext(rows: Int = ROWS_PER_FRAME) {
        repeat(rows) {
            val row = waiting.firstOrNull() ?: return
            waiting.remove(row)
            row.ready = true
        }
    }

    /** 停穩期間執行；再次捲動時由呼叫端取消，未補完的列留待下次 */
    suspend fun run(rowsPerFrame: Int = ROWS_PER_FRAME) {
        while (true) {
            while (waiting.isNotEmpty()) withFrameNanos { buildNext(rowsPerFrame) }
            wakeups.receive()
        }
    }

    companion object {
        const val ROWS_PER_FRAME = 4
    }
}

/** 一列的逐格節點狀態；離屏回收後重新開始 */
internal class DenseRowNodes(private val gate: DenseNodeGate) : RememberObserver {
    var ready by mutableStateOf(false)

    /**
     * 一旦用過鍵盤，這一列直到離屏回收前都維持逐格處理：手指碰到螢幕的當下系統就切回觸控模式，
     * 若立刻換掉處理器，正在進行的那一次點按會遺失。之後才進入畫面的列自然是整列處理。
     */
    var perCellInput = false

    override fun onRemembered() = gate.enter(this)
    override fun onForgotten() = gate.leave(this)
    override fun onAbandoned() = gate.leave(this)
}

/**
 * 密集欄數的一整列照片，作為單一惰性項目：底色、縮圖與按壓效果都畫在這一個節點上，
 * 觸控點按由單一手勢處理器依落點決定照片。
 *
 * 逐格節點只在需要時存在：
 * - 觸控：捲動停穩後補上（[DenseNodeGate]），只帶朗讀語意。
 * - 觸控探索（TalkBack）開啟時：立即建立，朗讀服務自動捲動後才找得到下一張。
 * - 鍵盤：立即建立，由每格的 clickable 處理焦點、按鍵與點按；整列的手勢處理器同時移除，兩者不並存。
 */
@Composable
internal fun DensePhotoRow(
    entries: TimelineGridEntries,
    entry: Int,
    spacing: Dp,
    placeholder: Color,
    host: TimelineCellHost
) {
    val columns = entries.columns
    val first = entries.firstItem(entry)
    val count = entries.itemCount(entry)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // 按住中的格子，只在繪製階段讀取；-1 代表沒有
    val pressed = remember { mutableIntStateOf(-1) }

    val nodes = remember { DenseRowNodes(host.denseNodes) }
    if (LocalInputModeManager.current.inputMode == InputMode.Keyboard) nodes.perCellInput = true
    val perCellInput = nodes.perCellInput
    val showCells = perCellInput || host.touchExploration || nodes.ready

    val thumbs = ArrayList<DenseThumb>(count)
    for (i in first until first + count) {
        val item = entries.items[i]
        if (item is TimelineGridItem.Photo) {
            val photo = item.row
            // 逐張比對身分：清單更新但照片未變時沿用已顯示的縮圖，不閃灰格
            thumbs += remember(photo.mediaId, photo.mediaInstanceId, photo.contentVersion, photo.contentUri) {
                host.denseThumb(photo, rowKey = entries.items[first].key, wholeRow = true)
            }
        }
    }

    Layout(
        modifier = Modifier
            .drawWithContent {
                val slots = DenseRowSlots(size.width.roundToInt(), columns, spacing.roundToPx())
                fun leftOf(i: Int): Float =
                    if (rtl) size.width - slots.leftOf(i) - slots.widthOf(i) else slots.leftOf(i).toFloat()

                for (i in thumbs.indices) {
                    val left = leftOf(i)
                    val cellSize = Size(slots.widthOf(i).toFloat(), slots.widthOf(i).toFloat())
                    drawRect(placeholder, Offset(left, 0f), cellSize)
                    thumbs[i].onDrawn(cellSize)
                    val image = thumbs[i].image
                    if (image != null) translate(left, 0f) { with(image) { draw(cellSize) } }
                }
                drawContent()
                val i = pressed.intValue
                if (i >= 0) {
                    drawRect(PressedOverlay, Offset(leftOf(i), 0f), Size(slots.widthOf(i).toFloat(), size.height))
                }
            }
            .then(
                if (perCellInput) Modifier else Modifier.pointerInput(entries, entry, spacing, rtl) {
                    /** 落點所在的格子；末列右側沒有照片處為 null */
                    fun cellAt(x: Float): Int? =
                        DenseRowSlots(size.width, columns, spacing.roundToPx())
                            .indexAt(if (rtl) size.width - x else x)
                            .takeIf { it < count }

                    coroutineScope {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            down.consume()
                            val cell = cellAt(down.position.x)
                            // 稍候才顯示按壓，開始捲動的觸碰不致閃一下
                            val feedback = launch {
                                delay(PRESS_FEEDBACK_DELAY_MS)
                                pressed.intValue = cell ?: -1
                            }
                            try {
                                // 捲動、雙指或移出整列時為 null
                                val up = waitForUpOrCancellation()
                                if (up != null) {
                                    up.consume()
                                    // 一律開啟按下的那一張；橫向滑到別格則與逐格點擊相同，不算點按
                                    val stayed = cellAt(up.position.x) == cell ||
                                        abs(up.position.x - down.position.x) <= viewConfiguration.touchSlop
                                    val item = if (cell != null && stayed) entries.items[first + cell] else null
                                    if (item is TimelineGridItem.Photo) host.onOpen(item.row.mediaId)
                                }
                            } finally {
                                feedback.cancel()
                                pressed.intValue = -1
                            }
                        }
                    }
                }
            ),
        content = {
            if (showCells) {
                for (i in first until first + count) {
                    val item = entries.items[i]
                    if (item is TimelineGridItem.Photo) DenseCell(item.row, perCellInput, host)
                }
            }
        },
        measurePolicy = remember(columns, spacing) { denseRowPolicy(columns, spacing) }
    )
}

/** 疊在整列圖片上的透明格；[handlesInput] 為 true 時自行處理焦點、按鍵與點按，否則只有朗讀語意 */
@Composable
internal fun DenseCell(photo: TimelinePhotoRow, handlesInput: Boolean, host: TimelineCellHost) {
    Spacer(
        if (handlesInput) {
            Modifier
                .clickable(interactionSource = null, indication = LocalIndication.current) { host.onOpen(photo.mediaId) }
                .semantics {
                    contentDescription = photo.displayName
                    role = Role.Image
                }
        } else {
            Modifier.semantics(mergeDescendants = true) {
                contentDescription = photo.displayName
                role = Role.Image
                onClick {
                    host.onOpen(photo.mediaId)
                    true
                }
            }
        }
    )
}

/** 一列中各格的水平位置，與 GridCells.Fixed 相同：除不盡的像素依序給前幾格。排版、繪製與點擊共用 */
internal class DenseRowSlots(width: Int, private val columns: Int, private val gap: Int) {
    private val available = (width - gap * (columns - 1)).coerceAtLeast(0)
    private val base = available / columns
    private val extra = available % columns

    fun widthOf(index: Int): Int = if (index < extra) base + 1 else base
    fun leftOf(index: Int): Int = index * (base + gap) + minOf(index, extra)

    /** 落在格線上時歸左側的格子 */
    fun indexAt(x: Float): Int = (1 until columns).firstOrNull { x < leftOf(it) }?.minus(1) ?: (columns - 1)
}

/** 高度只由寬度決定，有沒有逐格節點都不影響版面 */
private fun denseRowPolicy(columns: Int, spacing: Dp) = MeasurePolicy { measurables, constraints ->
    val slots = DenseRowSlots(constraints.maxWidth, columns, spacing.roundToPx())
    val cells = measurables.mapIndexed { i, cell ->
        cell.measure(Constraints.fixed(slots.widthOf(i), slots.widthOf(i)))
    }
    layout(constraints.maxWidth, slots.widthOf(0)) {
        cells.forEachIndexed { i, cell -> cell.placeRelative(slots.leftOf(i), 0) }
    }
}

private const val PRESS_FEEDBACK_DELAY_MS = 100L
private val PressedOverlay = Color(0x1F000000)
