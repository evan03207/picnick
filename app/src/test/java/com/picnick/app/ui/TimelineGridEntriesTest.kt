package com.picnick.app.ui

import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.DenseRowSlots
import com.picnick.app.ui.screens.GridScrollPosition
import com.picnick.app.ui.screens.PlacedYearMark
import com.picnick.app.ui.screens.TimelineGridEntries
import com.picnick.app.ui.screens.TimelineGridItem
import com.picnick.app.ui.screens.VisibleLine
import com.picnick.app.ui.screens.YearMark
import com.picnick.app.ui.screens.gridScrollPosition
import com.picnick.app.ui.screens.placeYearMarks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** 惰性項目對應、握把位置與年份刻度的純計算 */
class TimelineGridEntriesTest {
    /** 每個年份一個標題，其後為 [photosPerYear] 張照片 */
    private fun items(vararg photosPerYear: Pair<Int, Int>): List<TimelineGridItem> {
        var id = 0L
        return photosPerYear.flatMap { (year, count) ->
            listOf(TimelineGridItem.Header("header_$year", "$year", year, 12)) + List(count) {
                id++
                TimelineGridItem.Photo("photo_$id", TimelinePhotoRow(id, "content://x/$id", "$id", 0L, false, 1, 1), year, 12)
            }
        }
    }

    @Test
    fun denseColumnsMergeWholeRowsAndKeepEveryItemReachable() {
        val list = items(2024 to 19, 2023 to 8, 2022 to 1)
        val entries = TimelineGridEntries(list, 8)
        assertTrue(entries.isDense)
        // 標題、8+8+3、標題、8、標題、1
        assertEquals(listOf(1, 8, 8, 3, 1, 8, 1, 1), (0 until entries.size).map(entries::itemCount))
        for (entry in 0 until entries.size) {
            val first = entries.firstItem(entry)
            for (i in first until first + entries.itemCount(entry)) assertEquals("項目 $i", entry, entries.entryOf(i))
        }
        assertEquals(list.size, entries.firstItem(entries.size))
        assertEquals("超出範圍不得當機", null, entries.itemAt(entries.size + 3))
    }

    @Test
    fun ordinaryColumnsStayOneToOne() {
        val list = items(2024 to 19, 2023 to 8)
        for (columns in 1..5) {
            val entries = TimelineGridEntries(list, columns)
            assertEquals(list.size, entries.size)
            assertTrue(list.indices.all { entries.firstItem(it) == it && entries.entryOf(it) == it && entries.itemCount(it) == 1 })
        }
    }

    /** 整列點擊依落點找照片：每個像素都須對應到排版在該處的格子，格線歸左側，列外不越界 */
    @Test
    fun denseRowSlotsMapEveryPixelToTheCellDrawnThere() {
        val gap = 3
        for (columns in 6..8) for (width in 1058..1066) {
            val slots = DenseRowSlots(width, columns, gap)
            assertEquals("$columns 欄須排滿 $width", width, slots.leftOf(columns - 1) + slots.widthOf(columns - 1))
            for (i in 0 until columns) {
                val left = slots.leftOf(i)
                if (i > 0) assertEquals(left, slots.leftOf(i - 1) + slots.widthOf(i - 1) + gap)
                val end = if (i == columns - 1) width else slots.leftOf(i + 1)
                for (x in left until end) assertEquals("$columns 欄寬 $width 的 x=$x", i, slots.indexAt(x + 0.5f))
            }
            assertEquals(0, slots.indexAt(-5f))
            assertEquals(columns - 1, slots.indexAt(width + 5f))
        }
    }

    private val viewport = 2000

    /** 依欄數排出整份清單：標題高 100、格子為正方形、列距 2 */
    private fun lines(entries: TimelineGridEntries): List<VisibleLine> {
        val rows = TimelineGridEntries(entries.items, 8).takeIf { entries.columns == 8 }
        val cell = 1080 / entries.columns
        val out = mutableListOf<VisibleLine>()
        var top = 0
        var i = 0
        while (i < entries.items.size) {
            val header = entries.items[i] is TimelineGridItem.Header
            var count = 1
            if (!header) {
                while (count < entries.columns && entries.items.getOrNull(i + count) is TimelineGridItem.Photo) count++
            }
            if (rows != null) assertEquals("與實際項目分列一致", count, rows.itemCount(rows.entryOf(i)))
            val height = if (header) 100 else cell
            out += VisibleLine(i, count, top, height)
            top += height + 2
            i += count
        }
        return out
    }

    private fun positionAt(lines: List<VisibleLine>, scroll: Int, total: Int): GridScrollPosition {
        val shifted = lines.map { VisibleLine(it.firstItem, it.itemCount, it.top - scroll, it.height) }
        return gridScrollPosition(
            shifted.first { it.top + it.height > 0 }, shifted.last { it.top < viewport }, viewport, total
        )
    }

    /** 每 1px 捲動握把都不倒退；一列之內的位移也持續反映；首尾精確 */
    @Test
    fun thumbPositionIsContinuousMonotonicAndExactAtBothEnds() {
        val list = items(2024 to 200, 2023 to 7, 2022 to 150)
        for (columns in listOf(3, 8)) {
            val lines = lines(TimelineGridEntries(list, columns))
            val maxScroll = lines.last().let { it.top + it.height } - viewport
            val fractions = (0..maxScroll).map { positionAt(lines, it, list.size).fraction }

            assertEquals("$columns 欄頂端", 0f, fractions.first(), 0f)
            assertEquals("$columns 欄底端", 1f, fractions.last(), 0f)
            for (i in 1 until fractions.size) {
                val step = fractions[i] - fractions[i - 1]
                assertTrue("$columns 欄捲到 $i 時倒退 $step", step >= 0f)
                assertTrue("$columns 欄捲到 $i 時跳動 $step", step < 0.01f)
            }
            // 列距 2px 之外不得停滯：任何連續 10px 都要有位移
            for (i in 10 until fractions.size) {
                assertTrue("$columns 欄捲到 $i 時停滯", fractions[i] > fractions[i - 10])
            }
        }
    }

    private fun place(
        years: List<YearMark>,
        total: Int,
        onScreen: Float = 20f,
        track: Float = 1000f
    ): List<PlacedYearMark> = placeYearMarks(years, total, onScreen, track, 100f, labelGapPx = 40f, tickGapPx = 8f)

    @Test
    fun yearMarksFollowActualDistribution() {
        val entries = TimelineGridEntries(items(2024 to 599, 2023 to 299, 2020 to 99), 3)
        assertEquals(
            listOf(YearMark(2024, 0, 600), YearMark(2023, 600, 300), YearMark(2020, 900, 100)),
            entries.years
        )
        val marks = place(entries.years, 1000)
        assertEquals("沒有照片的年份不出現", listOf(2024, 2023, 2020), marks.map { it.year })
        assertTrue(marks.all { it.showLabel })
        // 握把中心行程 50..950，可捲動 980 項
        assertEquals(50f, marks[0].y, 0.01f)
        assertEquals(50f + 900f * 600 / 980, marks[1].y, 0.01f)
        assertEquals(50f + 900f * 900 / 980, marks[2].y, 0.01f)
    }

    /** 刻度須對準握把：該年標題捲到頂端時，握把中心即在刻度上；換欄後重算仍成立 */
    @Test
    fun yearMarksStayAlignedWithThumbAfterColumnChange() {
        val list = items(2024 to 2000, 2023 to 1500, 2022 to 1000)
        val placed = listOf(3, 8).map { columns ->
            val entries = TimelineGridEntries(list, columns)
            val lines = lines(entries)
            val onScreen = columns * viewport / (1080f / columns + 2)
            val marks = place(entries.years, list.size, onScreen, track = 1700f)
            for ((mark, year) in marks.zip(entries.years)) {
                val scroll = lines.first { it.firstItem == year.item }.top
                val thumb = 50f + 1600f * positionAt(lines, scroll, list.size).fraction
                assertTrue("$columns 欄 ${mark.year}：刻度 ${mark.y}、握把 $thumb", abs(mark.y - thumb) <= 6f)
            }
            marks.map { it.y }
        }
        assertTrue("一屏項目數不同，刻度須重新校準：$placed", placed[1][1] - placed[0][1] > 5f)
    }

    @Test
    fun crowdedYearsKeepLargerOnesAndNeverOverlap() {
        // 30 年擠在一起，其中兩年照片特別多
        val counts = (0 until 30).map { if (it == 7 || it == 20) 400 else 10 }
        var start = 0
        val years = counts.mapIndexed { i, count -> YearMark(2030 - i, start, count).also { start += count } }
        val marks = place(years, start)
        val labels = marks.filter { it.showLabel }
        assertTrue("照片多的年份優先標示：$labels", labels.map { it.year }.containsAll(listOf(2023, 2010)))
        assertTrue("文字不得重疊：$labels", labels.zipWithNext().all { (a, b) -> b.y - a.y >= 40f })
        assertTrue("刻度不得擠在一起：$marks", marks.zipWithNext().all { (a, b) -> b.y - a.y >= 8f })
        assertTrue("放不下文字的年份仍留短刻度", marks.any { !it.showLabel })
        assertTrue(marks.all { it.y in 50f..950f })
    }

    @Test
    fun singleYearOrEmptyTimelineShowsNoMarks() {
        assertTrue(place(TimelineGridEntries(items(2024 to 500), 3).years, 501).isEmpty())
        assertTrue(TimelineGridEntries(emptyList(), 3).years.isEmpty())
        assertTrue(place(emptyList(), 0).isEmpty())
        val two = TimelineGridEntries(items(2024 to 50, 2023 to 50), 3).years
        assertTrue("軌道尚未量測", place(two, 102, track = 1f).isEmpty())
    }
}
