package com.picnick.app.ui

import android.app.Application
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.GroupingGranularity
import com.picnick.app.ui.screens.TimelineGridItem
import com.picnick.app.ui.screens.TimelineGroupCache
import com.picnick.app.ui.screens.prepareTimelineGrouping
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 分組快取帶著整列照片資料：任何欄位改變都不得給出舊資料，內容相同則須沿用 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TimelineGroupCacheTest {
    private val month = GroupingGranularity.MONTH
    private val base = TimelinePhotoRow(
        mediaId = 1L, contentUri = "content://media/external/images/media/1", displayName = "old.jpg",
        dateTakenMillis = 1_700_000_000_000L, isFavorite = false, width = 100, height = 100
    )

    @Before
    @After
    fun clearCache() = TimelineGroupCache.clear()

    /** 與進入時間軸前的準備相同（3 欄、依月分組） */
    private fun prepare(photos: List<TimelinePhotoRow>) = runBlocking { prepareTimelineGrouping(photos) }

    private fun rowsOf(items: List<TimelineGridItem>?): List<TimelinePhotoRow>? =
        items?.filterIsInstance<TimelineGridItem.Photo>()?.map { it.row }

    @Test
    fun renamedPhotoShowsItsNewName() {
        val old = listOf(base)
        val renamed = listOf(base.copy(displayName = "new.jpg"))
        prepare(old)
        assertNull("改名後不得命中舊資料", TimelineGroupCache.find(renamed, month))

        prepare(renamed)
        assertEquals(renamed, rowsOf(TimelineGroupCache.find(renamed, month)))
        assertEquals(renamed, rowsOf(TimelineGroupCache.get(TimelineGroupCache.key(renamed, month))))
        assertEquals("改回原名仍須是原名", old, rowsOf(TimelineGroupCache.find(old, month)))
    }

    @Test
    fun everyRowFieldInvalidatesTheCache() {
        val variants = listOf(
            base.copy(mediaId = 2L),
            base.copy(contentUri = "content://media/external/images/media/2"),
            base.copy(displayName = "new.jpg"),
            base.copy(dateTakenMillis = base.dateTakenMillis + 1),
            base.copy(isFavorite = true),
            base.copy(width = 200),
            base.copy(height = 200),
            base.copy(sourceType = base.sourceType + "_other"),
            base.copy(isScreenshot = true),
            base.copy(mediaInstanceId = 2L),
            base.copy(contentVersion = 2L)
        )
        for (variant in variants) {
            TimelineGroupCache.clear()
            prepare(listOf(base))
            val changed = listOf(variant)
            assertNotEquals("$variant", TimelineGroupCache.key(listOf(base), month), TimelineGroupCache.key(changed, month))
            assertNull("$variant", TimelineGroupCache.find(changed, month))
            prepare(changed)
            assertEquals(changed, rowsOf(TimelineGroupCache.find(changed, month)))
        }
    }

    /** "Aa" 與 "BB" 的字串雜湊相同，兩份清單的鍵也就相同；仍不得互相頂替 */
    @Test
    fun collidingKeysNeverServeAnotherList() {
        val first = listOf(base.copy(displayName = "Aa.jpg"))
        val second = listOf(base.copy(displayName = "BB.jpg"))
        assertEquals("前提：兩者的鍵確實碰撞", TimelineGroupCache.key(first, month), TimelineGroupCache.key(second, month))

        prepare(first)
        assertNull(TimelineGroupCache.find(second, month))
        prepare(second)
        assertEquals(second, rowsOf(TimelineGroupCache.find(second, month)))
        assertNull("已被覆蓋，須重建而非給出另一份", TimelineGroupCache.find(first, month))
    }

    @Test
    fun unchangedContentKeepsTheHotCache() {
        val photos = listOf(base, base.copy(mediaId = 2L, displayName = "2.jpg"))
        prepare(photos)
        val items = TimelineGroupCache.find(photos, month)
        assertNotNull(items)

        val copy = photos.map { it.copy() }
        prepare(copy)
        assertSame("內容相同的新清單須沿用，不重新分組", items, TimelineGroupCache.find(copy, month))
        assertSame(items, TimelineGroupCache.get(TimelineGroupCache.key(copy, month)))
        assertNull("其他尺度尚未建立", TimelineGroupCache.find(photos, GroupingGranularity.DAY))
    }

    /** 以鍵存取的原有方法仍可用；清除後不得殘留 */
    @Test
    fun keyedAccessStillWorksAndClearDropsEverything() {
        val photos = listOf(base)
        val key = TimelineGroupCache.key(photos, month)
        val items = listOf<TimelineGridItem>(TimelineGridItem.Photo("photo_1", base, 2023, 11))
        TimelineGroupCache.put(key, items)
        assertSame(items, TimelineGroupCache.get(key))

        prepare(photos)
        TimelineGroupCache.clear()
        assertNull(TimelineGroupCache.get(key))
        assertNull(TimelineGroupCache.find(photos, month))
    }
}
