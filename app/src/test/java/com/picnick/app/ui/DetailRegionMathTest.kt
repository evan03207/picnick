package com.picnick.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.picnick.app.ui.screens.DetailRegionMath
import com.picnick.app.ui.screens.OrientationMap
import com.picnick.app.ui.screens.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailRegionMathTest {
    private val phone = IntSize(1220, 2712)

    @Test
    fun maxZoomReachesOneToOneForLargePhotos() {
        for ((w, h) in listOf(3072 to 4096, 4096 to 3072, 8160 to 6120, 16320 to 12240)) {
            val zoom = DetailRegionMath.maxZoom(phone, w, h)
            assertTrue("$w x $h", DetailRegionMath.fitScale(phone, w, h) * zoom >= 0.9999f)
            assertTrue(zoom >= 5f)
        }
        assertEquals(5f, DetailRegionMath.maxZoom(phone, 0, 0), 0f)
    }

    @Test
    fun noDetailDecodeAtFitOrForSmallImages() {
        assertNull(DetailRegionMath.plan(phone, 4000, 3000, 1f, Offset.Zero))
        assertNull(DetailRegionMath.plan(phone, 800, 600, 4f, Offset.Zero))
    }

    @Test
    fun oneToOneAlwaysUsesFullDensityWithinBudget() {
        for ((w, h) in listOf(3000 to 4000, 4000 to 3000, 8160 to 6120, 16320 to 12240)) {
            val scale = 1f / DetailRegionMath.fitScale(phone, w, h)
            val plan = DetailRegionMath.plan(phone, w, h, scale, Offset.Zero)!!
            assertEquals("$w x $h", 1, plan.sampleSize)
            assertTrue(plan.region.contains(plan.visible))
            assertTrue(plan.region.width.toLong() * plan.region.height <= DetailRegionMath.MAX_REGION_PIXELS)
        }
    }

    @Test
    fun everyZoomLevelStaysWithinBudgetAndReasonableDensity() {
        var scale = 1.1f
        while (scale < 14f) {
            for ((w, h) in listOf(3000 to 4000, 8160 to 6120, 12240 to 16320, 1080 to 20000)) {
                val p = DetailRegionMath.plan(phone, w, h, scale, Offset(300f, -200f)) ?: continue
                val pixels = (p.region.width / p.sampleSize).toLong() * (p.region.height / p.sampleSize)
                assertTrue(pixels <= DetailRegionMath.MAX_REGION_PIXELS)
                val screenPerPixel = DetailRegionMath.fitScale(phone, w, h) * scale
                val density = 1f / (screenPerPixel * p.sampleSize)
                assertTrue("$w x $h @$scale density=$density", density >= 0.75f || p.sampleSize == 1)
            }
            scale += 0.1f
        }
    }

    @Test
    fun panMovesVisibleRegionTowardExpectedEdge() {
        val fit = DetailRegionMath.fitScale(phone, 4000, 3000)
        val scale = 1f / fit
        // 內容往右移代表看到左側
        val maxX = phone.width * (scale - 1f) / 2f
        val left = DetailRegionMath.plan(phone, 4000, 3000, scale, Offset(maxX, 0f))!!
        val right = DetailRegionMath.plan(phone, 4000, 3000, scale, Offset(-maxX, 0f))!!
        assertTrue(left.visible.left <= 1)
        assertTrue(right.visible.right >= 3999)
        assertEquals(1220f, left.visible.width.toFloat(), 2f)
    }

    @Test
    fun allEightExifOrientationsRoundTrip() {
        val rect = PixelRect(10, 20, 40, 90)
        for (flipped in listOf(false, true)) for (deg in listOf(0, 90, 180, 270)) {
            val map = OrientationMap(400, 300, flipped, deg)
            val raw = map.toRaw(rect)
            assertTrue(raw.left >= 0 && raw.top >= 0 && raw.right <= 400 && raw.bottom <= 300)
            val a = map.toOriented(raw.left.toFloat(), raw.top.toFloat())
            val b = map.toOriented(raw.right.toFloat(), raw.bottom.toFloat())
            assertEquals("flip=$flipped deg=$deg", rect, PixelRect(
                minOf(a.x, b.x).toInt(), minOf(a.y, b.y).toInt(), maxOf(a.x, b.x).toInt(), maxOf(a.y, b.y).toInt()
            ))
        }
    }
}
