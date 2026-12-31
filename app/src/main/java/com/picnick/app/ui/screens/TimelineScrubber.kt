package com.picnick.app.ui.screens

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.roundToInt

/** 拖曳滑塊時網格跳轉的最短間隔；握把不受此限，仍逐次跟隨手指 */
internal const val SCRUB_APPLY_INTERVAL_MS = 48L

/** 每次請求以物件識別區分，相同比例的連續請求仍視為新請求 */
internal class ScrubRequest(val fraction: Float)

@Stable
internal class TimelineScrubberState(
    /** 滑塊淡入淡出的進度；isIdle 且 currentState 為 true 代表已完全顯示 */
    val thumbVisibility: MutableTransitionState<Boolean> = MutableTransitionState(false)
) {
    var isScrubbing by mutableStateOf(false)
    var fraction by mutableFloatStateOf(0f)
        private set
    var isShown by mutableStateOf(false)
    var interactionToken by mutableIntStateOf(0)

    /** 最新請求尚未套用到網格 */
    var pendingApply by mutableStateOf(false)
        private set
    var request by mutableStateOf<ScrubRequest?>(null)
        private set

    fun submit(newFraction: Float) {
        val clamped = newFraction.coerceIn(0f, 1f)
        fraction = clamped
        pendingApply = true
        request = ScrubRequest(clamped)
    }

    /** 只有最新請求套用完成才解除等待；期間已有新請求時維持等待 */
    fun onApplied(applied: ScrubRequest) {
        if (request === applied) pendingApply = false
    }
}

/** 計時到期後仍須連續這麼多幀沒有變化，才視為停住 */
private const val HOLD_STABLE_FRAMES = 3

/** 連續數幀 [isUnchanged] 皆成立才回傳 true；每幀都先處理輸入再回呼，卡頓時排隊的移動會在此現形 */
internal suspend fun awaitStableFrames(isUnchanged: () -> Boolean): Boolean {
    repeat(HOLD_STABLE_FRAMES) {
        withFrameNanos { }
        if (!isUnchanged()) return false
    }
    return true
}

/**
 * 等待手指在 [held] 落點停住滿 [holdMs]；回傳是否確實停住。
 *
 * 計時到期不等於手指停住：
 * - 開始拖曳時滑塊正在淡入並重建整屏，這段時間不計入，待滑塊完全顯示才起算。
 * - 主執行緒忙碌時計時器照走，而手指的移動還排在佇列裡；到期後再以輸入事件所用的時鐘核對，
 *   並連續數幀確認落點沒有更新過。
 */
internal suspend fun awaitScrubHold(
    scrubber: TimelineScrubberState,
    held: ScrubRequest?,
    holdMs: Long,
    uptimeMs: () -> Long = { SystemClock.uptimeMillis() }
): Boolean {
    snapshotFlow { scrubber.thumbVisibility.isIdle && scrubber.thumbVisibility.currentState }.first { it }
    val start = uptimeMs()
    var remaining = holdMs
    while (remaining > 0) {
        delay(remaining)
        remaining = holdMs - (uptimeMs() - start)
    }
    return awaitStableFrames {
        scrubber.isScrubbing && !scrubber.pendingApply && scrubber.request === held
    }
}

internal const val SCRUB_TRACK_TAG = "timeline_scrub_track"

/** 右側可拖曳的觸控範圍 */
internal val SCRUB_TRACK_WIDTH = 36.dp
internal const val SCRUB_THUMB_TAG = "timeline_scrub_thumb"
internal const val YEAR_MARKS_TAG = "timeline_year_marks"

internal fun scrubTargetIndex(fraction: Float, totalItems: Int, visibleItems: Int): Int? {
    if (totalItems <= 0) return null
    // 各區標題數不同，以目前可見項數推算的落點可能差幾列；拖到底時直接指定最後一項，由網格對齊底部
    if (fraction >= 1f) return totalItems - 1
    val maxFirstIndex = (totalItems - visibleItems).coerceAtLeast(1)
    return (fraction * maxFirstIndex).roundToInt().coerceIn(0, maxFirstIndex)
}

/** [targetOffsetY] 為目標項目目前的垂直位置，不可見時為 null；已到位（或已達底部）時不必再跳轉 */
internal fun isScrubTargetInPlace(targetOffsetY: Int?, canScrollForward: Boolean): Boolean =
    targetOffsetY != null && (targetOffsetY == 0 || (targetOffsetY > 0 && !canScrollForward))

/**
 * 右側日期滑塊、年份刻度與年月氣泡。獨立為一個重組範圍：捲動位置只在放置與繪製階段讀取，
 * 捲動或拖曳都不會連帶重組網格。年月一律取自網格實際頂端的照片，與畫面保持同步。
 */
@Composable
internal fun BoxScope.TimelineScrubberOverlay(
    scrubber: TimelineScrubberState,
    gridState: LazyGridState,
    entries: () -> TimelineGridEntries,
    onScrub: (Float) -> Unit
) {
    val label = remember(gridState) {
        derivedStateOf {
            val visible = gridState.layoutInfo.visibleItemsInfo
            val current = entries()
            val first = visible.firstOrNull { current.itemAt(it.index) is TimelineGridItem.Photo }
                ?: visible.firstOrNull { current.itemAt(it.index) != null }
            when (val item = first?.let { current.itemAt(it.index) }) {
                is TimelineGridItem.Photo -> "${item.year} 年 ${item.month} 月"
                is TimelineGridItem.Header -> "${item.year} 年 ${item.month} 月"
                null -> null
            }
        }
    }
    val hasLabel by remember(label) { derivedStateOf { label.value != null } }
    val canScroll by remember(gridState) {
        derivedStateOf { gridState.canScrollForward || gridState.canScrollBackward }
    }

    val topMargin = 16.dp
    val bottomReserve = 108.dp
    val thumbHeight = 42.dp
    var trackHeightPx by remember { mutableFloatStateOf(1f) }
    var bubbleHeightPx by remember { mutableIntStateOf(0) }

    fun travelPx(thumbPx: Float): Float = (trackHeightPx - thumbPx).coerceAtLeast(1f)
    fun fractionAt(y: Float, thumbPx: Float): Float =
        ((y - thumbPx / 2f) / travelPx(thumbPx)).coerceIn(0f, 1f)
    // 放手後最後一次落點套用前仍沿用手指位置，避免握把先跳回舊位置
    fun shownFraction(): Float =
        if (scrubber.isScrubbing || scrubber.pendingApply) {
            scrubber.fraction
        } else {
            // 直接讀取版面而不經 derivedStateOf：列內位移也須逐幀更新，且只重新放置握把
            gridScrollPosition(gridState.layoutInfo, entries())?.fraction ?: 0f
        }

    fun endScrub() {
        if (scrubber.isScrubbing) {
            scrubber.isScrubbing = false
            scrubber.interactionToken++
        }
    }

    // 握把、年份刻度與氣泡在進場排版後就建好，平常全透明，捲動時只改透明度。
    // 若等手指一滑才建立，三者會與捲動擠在同一幀，造成每次起滑都頓一下；淡出後拆掉也會在下次重演
    val shown = scrubber.isShown || scrubber.isScrubbing
    scrubber.thumbVisibility.targetState = shown
    val alpha = rememberTransition(scrubber.thumbVisibility, label = "scrubber").animateFloat(
        transitionSpec = { tween(if (targetState) 120 else 260) },
        label = "scrubberAlpha"
    ) { if (it) 1f else 0f }

    if (canScroll) TimelineYearMarks(
        entries = entries(),
        gridState = gridState,
        trackHeightPx = trackHeightPx,
        thumbHeight = thumbHeight,
        bubbleHeightPx = { bubbleHeightPx },
        thumbCenterPx = { thumbPx -> travelPx(thumbPx) * shownFraction() + thumbPx / 2f },
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(top = topMargin, bottom = bottomReserve)
            .fadeWith(shown) { alpha.value }
    )

    // 右側互動式垂直捲動軌道（避開右下角尺度膠囊）
    if (canScroll && hasLabel) {
        // 拖曳途中軌道被移除（例如照片變少而不需捲動）時手勢協程直接取消，不會回呼 onDragCancel；
        // 須自行結束拖曳，否則會一直停在拖曳狀態、預載不再恢復
        DisposableEffect(scrubber) {
            onDispose { endScrub() }
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = topMargin, bottom = bottomReserve)
                .width(SCRUB_TRACK_WIDTH)
                .fillMaxHeight()
                .testTag(SCRUB_TRACK_TAG)
                .onSizeChanged { trackHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                .pointerInput(Unit) {
                    try {
                        detectVerticalDragGestures(
                            onDragStart = { offset ->
                                scrubber.isScrubbing = true
                                scrubber.isShown = true
                                scrubber.interactionToken++
                                onScrub(fractionAt(offset.y, thumbHeight.toPx()))
                            },
                            onVerticalDrag = { change, _ ->
                                change.consume()
                                onScrub(fractionAt(change.position.y, thumbHeight.toPx()))
                            },
                            onDragEnd = { endScrub() },
                            onDragCancel = { endScrub() }
                        )
                    } finally {
                        // 手勢處理被重新啟動（例如顯示密度改變）時同樣不會回呼 onDragCancel；
                        // 殘留的拖曳狀態會讓握把停在最後的手指位置，不再跟隨捲動
                        endScrub()
                    }
                }
        ) {
            // 隱藏時點軌道不跳轉
            val jumpOnTap = if (shown) {
                Modifier.pointerInput(Unit) {
                    detectTapGestures { offset ->
                        scrubber.isShown = true
                        scrubber.interactionToken++
                        onScrub(fractionAt(offset.y, thumbHeight.toPx()))
                    }
                }
            } else {
                Modifier
            }
            Box(modifier = Modifier.fillMaxSize().fadeWith(shown) { alpha.value }.then(jumpOnTap)) {
                // 細軌道導引線
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 11.dp)
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(Color(0x33888888), RoundedCornerShape(1.dp))
                )

                // 可拖曳握把滑塊
                Surface(
                    color = if (scrubber.isScrubbing) MaterialTheme.colorScheme.primary else Color(0xD91E1E1E),
                    shape = RoundedCornerShape(14.dp),
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 4.dp)
                        .offset { IntOffset(0, (travelPx(thumbHeight.toPx()) * shownFraction()).roundToInt()) }
                        .testTag(SCRUB_THUMB_TAG)
                        .width(22.dp)
                        .height(thumbHeight)
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)
                    ) {
                        repeat(3) {
                            Box(
                                modifier = Modifier
                                    .width(10.dp)
                                    .height(2.dp)
                                    .background(Color.White.copy(alpha = 0.9f), RoundedCornerShape(1.dp))
                            )
                        }
                    }
                }
            }
        }
    }

    // 配對於滑塊左側同一垂直位置的年月氣泡
    if (canScroll) TimelineDateBubble(
        text = { label.value },
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(end = 44.dp)
            .onSizeChanged { bubbleHeightPx = it.height }
            .offset {
                val top = topMargin.toPx()
                val thumbPx = thumbHeight.toPx()
                val thumbCenterY = top + travelPx(thumbPx) * shownFraction() + thumbPx / 2f
                val maxBubbleTop = (top + trackHeightPx - bubbleHeightPx).coerceAtLeast(top)
                IntOffset(0, (thumbCenterY - bubbleHeightPx / 2f).coerceIn(top, maxBubbleTop).roundToInt())
            }
            .fadeWith(shown) { alpha.value }
            // 不用 Surface：它一律攔截觸控，看不見的氣泡會擋住底下照片的點擊
            .then(if (shown) Modifier.pointerInput(Unit) {} else Modifier)
    )
}

/** 獨立讀取年月，跨月時只更新這段文字，不連帶重組握把與刻度 */
@Composable
private fun TimelineDateBubble(text: () -> String?, modifier: Modifier) {
    val current = text() ?: return
    val shape = RoundedCornerShape(16.dp)
    Box(modifier = modifier.shadow(4.dp, shape, clip = false).background(Color(0xD91E1E1E), shape)) {
        Text(
            text = current,
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

/** 透明度只在繪製階段讀取，淡入淡出不重組；隱藏時不留在語意樹，朗讀工具不會念出看不見的內容 */
private fun Modifier.fadeWith(shown: Boolean, alpha: () -> Float): Modifier =
    graphicsLayer { this.alpha = alpha() }
        .then(if (shown) Modifier else Modifier.clearAndSetSemantics { })

/**
 * 軌道旁的年份與分界短刻度，與握把共用同一套位置換算。只有繪製、沒有手勢處理，觸控會穿過去。
 * 刻度只在清單、欄數或畫面尺寸改變時重算；捲動時只有年月氣泡蓋住或讓出某個年份才重畫這一層。
 */
@Composable
private fun TimelineYearMarks(
    entries: TimelineGridEntries,
    gridState: LazyGridState,
    trackHeightPx: Float,
    thumbHeight: Dp,
    bubbleHeightPx: () -> Int,
    thumbCenterPx: (thumbPx: Float) -> Float,
    modifier: Modifier
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelSmall.copy(color = Color.White)
    // 網格寬度與內容區高度；捲動不會改變，故不會逐幀重組
    val gridArea by remember(gridState) {
        derivedStateOf {
            val info = gridState.layoutInfo
            IntSize(info.viewportSize.width, info.viewportEndOffset - info.afterContentPadding)
        }
    }
    val marks = remember(entries, gridArea, trackHeightPx, thumbHeight, density, measurer, style) {
        with(density) {
            // 單欄高度隨照片比例而異，一屏僅一兩張，以正方形估算已足夠
            val lineHeight = gridCellWidthPx(gridArea.width, entries.columns) + gridSpacing(entries.columns).toPx()
            val labelHeight = measurer.measure("0000", style).size.height + YEAR_LABEL_PADDING_V.toPx() * 2
            placeYearMarks(
                years = entries.years,
                totalItems = entries.items.size,
                itemsOnScreen = entries.columns * gridArea.height / lineHeight,
                trackPx = trackHeightPx,
                thumbPx = thumbHeight.toPx(),
                labelGapPx = labelHeight + 4.dp.toPx(),
                tickGapPx = 4.dp.toPx()
            ).map { mark -> mark to if (mark.showLabel) measurer.measure("${mark.year}", style) else null }
        }
    }

    // 被年月氣泡蓋住的文字。氣泡逐幀移動，但只有這份清單改變時才需要重畫刻度與文字
    val covered by remember(marks, thumbCenterPx, bubbleHeightPx, thumbHeight, density) {
        derivedStateOf {
            with(density) {
                val bubbleCenter = thumbCenterPx(thumbHeight.toPx())
                val bubbleHalf = bubbleHeightPx() / 2f
                marks.indices.filter { i ->
                    val (mark, text) = marks[i]
                    text != null && abs(mark.y - bubbleCenter) <
                        bubbleHalf + (text.size.height + YEAR_LABEL_PADDING_V.toPx() * 2) / 2f
                }
            }
        }
    }

    if (marks.isEmpty()) return
    Box(modifier = modifier) {
        Canvas(modifier = Modifier.width(72.dp).fillMaxHeight().testTag(YEAR_MARKS_TAG)) {
            val padH = 5.dp.toPx()
            val padV = YEAR_LABEL_PADDING_V.toPx()
            // 軌道線左緣；文字再往左避開握把
            val trackX = size.width - 13.dp.toPx()
            val labelRight = size.width - 30.dp.toPx()
            for ((i, placed) in marks.withIndex()) {
                val (mark, text) = placed
                drawLine(
                    color = Color.White.copy(alpha = 0.9f),
                    start = Offset(trackX - 6.dp.toPx(), mark.y),
                    end = Offset(trackX, mark.y),
                    strokeWidth = 1.5.dp.toPx()
                )
                // 氣泡已顯示目前年月，不在其下方重複疊字
                if (text == null || i in covered) continue
                val box = Size(text.size.width + padH * 2, text.size.height + padV * 2)
                val topLeft = Offset(labelRight - box.width, mark.y - box.height / 2f)
                drawRoundRect(Color(0x991E1E1E), topLeft, box, CornerRadius(box.height / 2f))
                drawText(text, topLeft = topLeft + Offset(padH, padV))
            }
        }
    }
}

private val YEAR_LABEL_PADDING_V = 2.dp
