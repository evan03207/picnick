package com.picnick.app.ui

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import com.picnick.app.ui.screens.ZoomState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomStateTest {
    private val view = IntSize(1000, 2000)
    private fun state(w: Int = 4000, h: Int = 3000) = ZoomState().apply { updateLayout(view, w, h) }

    /** 螢幕位置所對應、以視窗中心為原點的未縮放座標 */
    private fun ZoomState.contentAt(p: Offset) = (p - Offset(500f, 1000f) - offset) / scale

    private fun animate(block: suspend () -> Unit, eachFrame: () -> Unit = {}) = runBlocking {
        val clock = BroadcastFrameClock()
        val job = launch(clock, CoroutineStart.UNDISPATCHED) { block() }
        var t = 0L
        while (job.isActive && t < 10_000_000_000L) {
            t += 16_000_000L
            clock.sendFrame(t)
            yield()
            eachFrame()
        }
        assertTrue("動畫必須結束", job.isCompleted)
    }

    @Test
    fun pinchKeepsContentUnderFingers() {
        val z = state(3000, 6000) // 填滿視窗，兩方向皆可平移
        z.transformBy(Offset(500f, 1000f), Offset.Zero, 3f)
        val centroid = Offset(620f, 900f)
        val before = z.contentAt(centroid)
        z.transformBy(centroid, Offset(15f, -20f), 1.2f)
        val after = z.contentAt(centroid + Offset(15f, -20f))
        assertEquals(before.x, after.x, 0.05f)
        assertEquals(before.y, after.y, 0.05f)
    }

    @Test
    fun panStopsAtPhotoEdgesNotViewport() {
        val z = state() // Fit 後為 1000x750
        z.transformBy(Offset(500f, 1000f), Offset.Zero, 2f)
        z.panBy(Offset(9999f, 9999f))
        assertEquals(500f, z.offset.x, 0.5f)
        assertEquals("1500 高仍小於視窗，必須置中", 0f, z.offset.y, 0f)
        z.transformBy(Offset(500f, 1000f), Offset.Zero, 2f)
        z.panBy(Offset(-9999f, 9999f))
        assertEquals(-1500f, z.offset.x, 0.5f)
        assertEquals(500f, z.offset.y, 0.5f)
    }

    @Test
    fun scaleIsBoundedAndReturnsToExactFit() {
        val z = state(8160, 6120)
        repeat(30) { z.transformBy(Offset(100f, 900f), Offset.Zero, 1.5f) }
        assertEquals(8.16f, z.scale, 0.01f)
        repeat(30) { z.transformBy(Offset(900f, 1100f), Offset(30f, 30f), 0.5f) }
        assertEquals(1f, z.scale, 0f)
        assertEquals(Offset.Zero, z.offset)
    }

    @Test
    fun doubleTapAnimatesTowardTappedPointAndBack() {
        val z = state(3000, 6000)
        val tap = Offset(400f, 800f)
        val target = z.contentAt(tap)
        val scales = mutableListOf<Float>()
        animate({ z.toggle(tap) }) { scales += z.scale }
        assertEquals(2.5f, z.scale, 0.001f)
        assertTrue("必須有中間幀", scales.count { it > 1.01f && it < 2.49f } >= 5)
        assertEquals(target.x, z.contentAt(tap).x, 0.5f)
        assertEquals(target.y, z.contentAt(tap).y, 0.5f)
        animate({ z.toggle(tap) })
        assertEquals(1f, z.scale, 0f)
        assertEquals(Offset.Zero, z.offset)
    }

    @Test
    fun flingDeceleratesWithinBounds() {
        val z = state(3000, 6000)
        z.transformBy(Offset(500f, 1000f), Offset.Zero, 4f)
        animate({ z.fling(Velocity(600f, 0f)) })
        assertTrue(z.offset.x > 20f && z.offset.x < 1500f)
        animate({ z.fling(Velocity(50_000f, -50_000f)) })
        assertEquals(1500f, z.offset.x, 0.5f)
        assertEquals(-3000f, z.offset.y, 0.5f)
    }

    @Test
    fun alignmentLandsOnWholePixelsIsStableAndStaysInsideEdges() {
        for (scale in listOf(1.7f, 2.5f, 4f, 4.33f)) for (pan in listOf(0.37f, -13.61f, 9999f, -9999f)) {
            val z = state()
            z.transformBy(Offset(500f, 1000f), Offset.Zero, scale)
            z.panBy(Offset(pan, pan))
            val before = z.offset
            z.alignToPixels()
            val origin = (1000f - 1000f * z.scale) / 2f + z.offset.x
            assertEquals(Math.round(origin).toFloat(), origin, 0.02f)
            assertTrue((z.offset - before).getDistance() < 1.5f)
            assertTrue("左緣不得露出", origin <= 0.02f)
            assertTrue("右緣不得露出", origin + 1000f * z.scale >= 999.98f)
            val once = z.transform
            z.alignToPixels()
            assertEquals("重複對齊不得再移動", once, z.transform)
        }
    }

    @Test
    fun rotationReclampsOffset() {
        val z = state(3000, 6000)
        z.transformBy(Offset(500f, 1000f), Offset.Zero, 3f)
        z.panBy(Offset(9999f, 9999f))
        z.updateLayout(IntSize(2000, 1000), 3000, 6000) // Fit 後 500x1000
        assertEquals(0f, z.offset.x, 0f)
        assertTrue(z.offset.y <= 1000f)
    }
}
