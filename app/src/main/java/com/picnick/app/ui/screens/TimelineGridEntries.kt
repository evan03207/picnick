package com.picnick.app.ui.screens

import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.runtime.Immutable
import kotlin.math.abs

/** 從此欄數起，一整列照片合成一個惰性項目 */
internal const val DENSE_MIN_COLUMNS = 6

/**
 * 惰性網格項目（entry）與 [items] 索引的對應。
 *
 * 一屏的格數隨欄數平方成長，8 欄約為 3 欄的七倍；每格各自是惰性項目時，快滑每幀都要個別
 * 子組合、量測並放置上百個項目。密集欄數改以整列為一個項目，其餘欄數維持一對一。
 * 除了網格本身，捲動位置、年月、預載與跳轉一律以 [items] 的索引計算，不受此合併影響。
 */
@Immutable
internal class TimelineGridEntries(val items: List<TimelineGridItem>, val columns: Int) {
    val isDense: Boolean = columns >= DENSE_MIN_COLUMNS

    /** 各項目的第一個 [items] 索引；null 代表一對一 */
    private val starts: IntArray? = if (isDense) rowStarts(items, columns) else null

    val size: Int get() = starts?.size ?: items.size

    /** 各年份在 [items] 的起點；每份清單只掃描一次 */
    val years: List<YearMark> by lazy(LazyThreadSafetyMode.NONE) { yearMarks(items) }

    fun firstItem(entry: Int): Int {
        val rows = starts ?: return entry
        return if (entry in rows.indices) rows[entry] else items.size
    }

    fun itemCount(entry: Int): Int = firstItem(entry + 1) - firstItem(entry)

    /** 含有該照片或標題的項目 */
    fun entryOf(item: Int): Int {
        val rows = starts ?: return item
        val found = rows.binarySearch(item)
        return if (found >= 0) found else (-found - 2).coerceAtLeast(0)
    }

    /** 項目的第一個內容；超出範圍（版面尚未更新）時為 null */
    fun itemAt(entry: Int): TimelineGridItem? = items.getOrNull(firstItem(entry))

    private companion object {
        fun rowStarts(items: List<TimelineGridItem>, columns: Int): IntArray {
            val out = IntArray(items.size)
            var size = 0
            var inRow = 0
            for (i in items.indices) {
                if (items[i] is TimelineGridItem.Header) {
                    out[size++] = i
                    inRow = 0
                } else {
                    if (inRow == 0) out[size++] = i
                    inRow = (inRow + 1) % columns
                }
            }
            return out.copyOf(size)
        }
    }
}

/** 一列在版面中的位置；[firstItem] 與 [itemCount] 以 items 索引計，[top] 以內容區頂端為 0 */
internal class VisibleLine(val firstItem: Int, val itemCount: Int, val top: Int, val height: Int) {
    /** 位於 [y] 之上的部分折算成項目索引，列內位移也會連續反映 */
    fun itemsAbove(y: Int): Float {
        val passed = if (height > 0) ((y - top).toFloat() / height).coerceIn(0f, 1f) else 0f
        return firstItem + itemCount * passed
    }
}

/**
 * 已捲過頂端（[before]）與尚在底端之下（[after]）的項目數，皆含小數。
 * 往下捲時前者只增、後者只減，因此 [fraction] 必定單調；首尾恰為 0 與 1。
 */
internal class GridScrollPosition(val before: Float, val after: Float) {
    val fraction: Float
        get() = if (before + after > 0f) (before / (before + after)).coerceIn(0f, 1f) else 0f
}

internal fun gridScrollPosition(first: VisibleLine, last: VisibleLine, contentEnd: Int, totalItems: Int) =
    GridScrollPosition(
        before = first.itemsAbove(0),
        after = (totalItems - last.itemsAbove(contentEnd)).coerceAtLeast(0f)
    )

/** 只檢查可見範圍的首尾兩列，可在每幀的放置階段呼叫；尚未排版時為 null */
internal fun gridScrollPosition(info: LazyGridLayoutInfo, entries: TimelineGridEntries): GridScrollPosition? {
    val visible = info.visibleItemsInfo
    if (visible.isEmpty() || entries.items.isEmpty()) return null
    // 項目的 offset 以內容區頂端為 0，不含上下內距
    val contentEnd = info.viewportEndOffset - info.afterContentPadding
    val firstAt = visible.indexOfFirst { it.offset.y + it.size.height > 0 }.coerceAtLeast(0)
    val lastAt = visible.indexOfLast { it.offset.y < contentEnd }.coerceAtLeast(firstAt)

    fun lineAt(at: Int): VisibleLine {
        val top = visible[at].offset.y
        var from = at
        while (from > 0 && visible[from - 1].offset.y == top) from--
        var to = at
        while (to < visible.lastIndex && visible[to + 1].offset.y == top) to++
        val firstItem = entries.firstItem(visible[from].index)
        val itemCount = entries.firstItem(visible[to].index + 1) - firstItem
        return VisibleLine(firstItem, itemCount, top, visible[from].size.height)
    }
    return gridScrollPosition(lineAt(firstAt), lineAt(lastAt), contentEnd, entries.items.size)
}

/** [year] 的內容自 items 的 [item] 開始，共 [count] 項 */
internal data class YearMark(val year: Int, val item: Int, val count: Int)

internal fun yearMarks(items: List<TimelineGridItem>): List<YearMark> {
    val out = ArrayList<YearMark>()
    var start = 0
    var current: Int? = null
    for (i in items.indices) {
        val year = when (val item = items[i]) {
            is TimelineGridItem.Header -> item.year
            is TimelineGridItem.Photo -> item.year
        }
        if (year != current) {
            current?.let { out += YearMark(it, start, i - start) }
            current = year
            start = i
        }
    }
    current?.let { out += YearMark(it, start, items.size - start) }
    return out
}

/** 軌道上的年份刻度；[y] 為該年內容到達畫面頂端時握把中心的位置 */
internal data class PlacedYearMark(val year: Int, val y: Float, val showLabel: Boolean)

/**
 * 依實際分布排列年份刻度。文字會重疊時優先保留照片較多的年份，其餘只留短刻度；
 * 刻度本身也過密時再省略。只有一個年份時不顯示任何刻度。
 */
internal fun placeYearMarks(
    years: List<YearMark>,
    totalItems: Int,
    itemsOnScreen: Float,
    trackPx: Float,
    thumbPx: Float,
    labelGapPx: Float,
    tickGapPx: Float
): List<PlacedYearMark> {
    if (years.size < 2 || trackPx <= thumbPx) return emptyList()
    val scrollable = (totalItems - itemsOnScreen).coerceAtLeast(1f)
    val positions = years.map { thumbPx / 2f + (trackPx - thumbPx) * (it.item / scrollable).coerceIn(0f, 1f) }
    val byWeight = years.indices.sortedByDescending { years[it].count }

    val labels = ArrayList<Int>()
    for (i in byWeight) if (labels.all { abs(positions[it] - positions[i]) >= labelGapPx }) labels += i
    val ticks = ArrayList(labels)
    for (i in byWeight) {
        if (i !in labels && ticks.all { abs(positions[it] - positions[i]) >= tickGapPx }) ticks += i
    }
    return ticks.sorted().map { PlacedYearMark(years[it].year, positions[it], it in labels) }
}
