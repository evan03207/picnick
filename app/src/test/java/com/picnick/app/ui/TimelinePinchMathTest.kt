package com.picnick.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.picnick.app.ui.screens.GridCell
import com.picnick.app.ui.screens.TimelinePinchMath
import com.picnick.app.ui.screens.TimelinePinchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class TimelinePinchMathTest {
    /** 一次完整手勢，逐事件送入縮放倍率；回傳所有非零的切換 */
    private fun gesture(p: TimelinePinchState, zooms: List<Float>): List<Int> {
        p.begin()
        return zooms.map { p.update(it) }.filter { it != 0 }.also { p.end() }
    }

    @Test
    fun columnsMoveOneStepWithinRange() {
        assertEquals(2, TimelinePinchMath.columnsAfter(3, -1))
        assertEquals(4, TimelinePinchMath.columnsAfter(3, 1))
        assertEquals(1, TimelinePinchMath.columnsAfter(1, -1))
        assertEquals(8, TimelinePinchMath.columnsAfter(8, 1))
    }

    @Test
    fun strongPinchStepsOnlyOnceUntilNextGesture() {
        val p = TimelinePinchState()
        assertEquals("強力張開", listOf(-1), gesture(p, List(20) { 1.3f }))
        assertEquals("放手後重設", listOf(1), gesture(p, List(20) { 0.7f }))
        assertEquals("單一事件大幅跳動", listOf(-1), gesture(p, listOf(9f)))
        assertEquals("同手勢反向不得再切", listOf(-1), gesture(p, List(5) { 1.3f } + List(20) { 0.7f }))
        assertEquals("手勢外的事件無效", 0, p.update(9f))
    }

    @Test
    fun slowPinchAccumulatesToThreshold() {
        val p = TimelinePinchState()
        assertEquals(listOf(-1), gesture(p, List(30) { 1.01f }))
        assertEquals(listOf(1), gesture(p, List(30) { 0.99f }))
        assertEquals("未達門檻的位移不得累積到下一次手勢", emptyList<Int>(), gesture(p, List(15) { 1.01f }))
        assertEquals(emptyList<Int>(), gesture(p, List(15) { 1.01f }))
    }

    /** 手指近乎靜止的抖動不得切欄 */
    @Test
    fun fingerJitterNeverSteps() {
        val rnd = Random(7)
        // 以實際指距抖動換算逐事件倍率，雙指相距 300 px、各次誤差 ±15 px
        var span = 300f
        val zooms = List(300) {
            val next = 300f + (rnd.nextFloat() - 0.5f) * 30f
            (next / span).also { span = next }
        }
        assertEquals(emptyList<Int>(), gesture(TimelinePinchState(), zooms))
    }

    /** 跟手縮放須同向、輕微且有上下限；切換後不再跟手，避免與換欄回饋相互拉扯 */
    @Test
    fun followScaleIsSubtleAndStopsAfterStep() {
        assertEquals(1f, TimelinePinchMath.followScale(1f), 0f)
        val scales = listOf(0.1f, 0.9f, 0.95f, 1f, 1.05f, 1.15f, 9f).map { TimelinePinchMath.followScale(it) }
        assertEquals("放大越多比例越大", scales.sorted(), scales)
        assertEquals(TimelinePinchMath.MIN_FOLLOW_SCALE, scales.first(), 0f)
        assertEquals(TimelinePinchMath.MAX_FOLLOW_SCALE, scales.last(), 0f)

        val p = TimelinePinchState()
        p.begin(Offset(500f, 1200f))
        assertEquals(0, p.update(1.1f))
        assertEquals("未達門檻即有回饋", 1.03f, p.scale, 0.001f)
        assertEquals(-1, p.update(1.2f))
        val atStep = p.scale
        p.update(0.5f)
        assertEquals("切換後不再跟手", atStep, p.scale, 0f)
    }

    /** 錨點以未縮放座標計算：畫面上的點換回版面後，再套用縮放須回到原處 */
    @Test
    fun anchorPointIgnoresFeedbackScale() {
        val p = TimelinePinchState()
        p.begin(Offset(500f, 1200f))
        p.update(1.15f)
        val screen = Offset(300f, 900f)
        val layout = p.toLayout(screen)
        assertEquals(screen.x, 500f + (layout.x - 500f) * p.scale, 0.01f)
        assertEquals(screen.y, 1200f + (layout.y - 1200f) * p.scale, 0.01f)
        assertEquals("支點不受縮放影響", Offset(500f, 1200f), p.toLayout(Offset(500f, 1200f)))
    }

    /** 前一次換欄較晚完成時，不得覆寫新手勢正在控制的比例 */
    @Test
    fun lateColumnCommitDoesNotOverrideNewGesture() {
        val p = TimelinePinchState()
        p.begin(Offset(500f, 1200f))
        p.update(1.1f)
        val held = p.scale
        p.onColumnsChanged(-1, Offset.Zero)
        assertEquals(held, p.scale, 0f)
        assertEquals(Offset(500f, 1200f), p.pivot)
        p.end()
        p.onColumnsChanged(-1, Offset(10f, 20f))
        assertEquals(TimelinePinchMath.switchScale(-1), p.scale, 0f)
        assertEquals(Offset(10f, 20f), p.pivot)
    }

    @Test
    fun anchorPrefersPhotoUnderFingerThenNearest() {
        val cells = listOf(
            GridCell("photo_1", Rect(0f, 100f, 100f, 200f)),
            GridCell("photo_2", Rect(110f, 100f, 210f, 200f))
        )
        val hit = TimelinePinchMath.anchorAt(Offset(150f, 125f), cells)!!
        assertEquals("photo_2", hit.key)
        assertEquals(0.25f, hit.fractionY, 0.001f)
        val nearest = TimelinePinchMath.anchorAt(Offset(20f, 60f), cells)!!
        assertEquals("photo_1", nearest.key)
        assertEquals(0f, nearest.fractionY, 0f)
        assertNull(TimelinePinchMath.anchorAt(Offset.Zero, emptyList()))
    }
}
