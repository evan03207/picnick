package com.picnick.app.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceQualityAnalyzerTest {

    @Test
    fun computeLaplacianBlurScore_returnsZeroForUniformBlurryFrameAndHighForSharpEdges() {
        val width = 32
        val height = 32

        val flat = FloatArray(width * height) { 128f }
        val flatScore = FaceQualityAnalyzer.computeLaplacianBlurScore(flat, width, height)
        assertEquals(0f, flatScore, 0.0001f)
        assertTrue(flatScore in 0f..0.12f)

        val gentleBlur = FloatArray(width * height) { idx ->
            val x = idx % width
            120f + (x % 4) * 2f
        }
        val gentleScore = FaceQualityAnalyzer.computeLaplacianBlurScore(gentleBlur, width, height)
        assertTrue("Expected blurry frame <= 0.12f, got $gentleScore", gentleScore in 0f..0.12f)

        val crispCheckerboard = FloatArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            if ((x + y) % 2 == 0) 240f else 15f
        }
        val sharpScore = FaceQualityAnalyzer.computeLaplacianBlurScore(crispCheckerboard, width, height)
        assertTrue("Expected crisp frame >= 0.8f, got $sharpScore", sharpScore >= 0.8f)
    }

    @Test
    fun computeLaplacianBlurScore_handlesTooSmallDimensionsSafely() {
        val tiny = FloatArray(9) { 100f }
        assertEquals(0.5f, FaceQualityAnalyzer.computeLaplacianBlurScore(tiny, 3, 3), 0.0001f)
    }

    @Test
    fun computeQualityScore_weightsBlurEyesAndSmileWhenFacesPresent() {
        val noFace = FaceQualityAnalyzer.computeQualityScore(
            blurScore = 0.72f,
            faceCount = 0,
            openEyesAvg = 1f,
            smileAvg = 1f
        )
        assertEquals(0.72f, noFace, 0.0001f)

        val greatPortrait = FaceQualityAnalyzer.computeQualityScore(
            blurScore = 0.80f,
            faceCount = 2,
            openEyesAvg = 0.95f,
            smileAvg = 0.90f
        )
        val closedEyesPortrait = FaceQualityAnalyzer.computeQualityScore(
            blurScore = 0.80f,
            faceCount = 2,
            openEyesAvg = 0.10f,
            smileAvg = 0.20f
        )
        assertTrue(greatPortrait > closedEyesPortrait)
        assertEquals(0.45f * 0.80f + 0.35f * 0.95f + 0.20f * 0.90f, greatPortrait, 0.0001f)
    }
}
