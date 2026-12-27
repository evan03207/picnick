package com.picnick.app.ai

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.tasks.await

data class FaceQualityResult(
    val faceCount: Int,
    val blurScore: Float,
    val qualityScore: Float
)

/**
 * 離線人臉偵測與影像品質分析器：
 * 1. 僅對暫存副本降採樣至 <= 256px 計算 Laplacian 清晰度（blurScore），絕不影響傳入的原圖。
 * 2. 使用內嵌離線 ML Kit Face Detection（16.1.7）於完整解析度影像偵測人臉數、張眼與微笑機率，
 *    並於截圖跳過人臉辨識以節省推論時間。
 */
class FaceQualityAnalyzer {
    private val detector: FaceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build()
        FaceDetection.getClient(options)
    }

    fun computeBlurScore(bitmap: Bitmap): Float {
        if (bitmap.width <= 0 || bitmap.height <= 0) return 0.5f
        val maxDim = maxOf(bitmap.width, bitmap.height)
        val scaled = if (maxDim > MAX_BLUR_DIM) {
            val scale = MAX_BLUR_DIM.toFloat() / maxDim.toFloat()
            val targetW = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val targetH = (bitmap.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }

        return try {
            val w = scaled.width
            val h = scaled.height
            val pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            val luma = FloatArray(w * h)
            for (i in pixels.indices) {
                val px = pixels[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                luma[i] = 0.299f * r + 0.587f * g + 0.114f * b
            }
            computeLaplacianBlurScore(luma, w, h)
        } finally {
            if (scaled !== bitmap) {
                scaled.recycle()
            }
        }
    }

    suspend fun analyze(bitmap: Bitmap, isScreenshot: Boolean): FaceQualityResult {
        val blurScore = computeBlurScore(bitmap)
        if (isScreenshot) {
            return FaceQualityResult(
                faceCount = 0,
                blurScore = blurScore,
                qualityScore = blurScore.coerceIn(0f, 1f)
            )
        }

        return runCatching {
            val image = InputImage.fromBitmap(bitmap, 0)
            val faces = detector.process(image).await()
            val faceCount = faces.size
            if (faceCount == 0) {
                FaceQualityResult(
                    faceCount = 0,
                    blurScore = blurScore,
                    qualityScore = blurScore.coerceIn(0f, 1f)
                )
            } else {
                val eyeProbs = faces.flatMap { face ->
                    listOfNotNull(face.leftEyeOpenProbability, face.rightEyeOpenProbability)
                        .filter { it >= 0f }
                }
                val openEyesAvg = if (eyeProbs.isNotEmpty()) {
                    eyeProbs.average().toFloat().coerceIn(0f, 1f)
                } else {
                    0.6f
                }

                val smileProbs = faces.mapNotNull { it.smilingProbability }
                    .filter { it >= 0f }
                val smileAvg = if (smileProbs.isNotEmpty()) {
                    smileProbs.average().toFloat().coerceIn(0f, 1f)
                } else {
                    0.5f
                }

                val quality = computeQualityScore(
                    blurScore = blurScore,
                    faceCount = faceCount,
                    openEyesAvg = openEyesAvg,
                    smileAvg = smileAvg
                )
                FaceQualityResult(
                    faceCount = faceCount,
                    blurScore = blurScore,
                    qualityScore = quality
                )
            }
        }.getOrElse {
            FaceQualityResult(
                faceCount = 0,
                blurScore = blurScore,
                qualityScore = blurScore.coerceIn(0f, 1f)
            )
        }
    }

    companion object {
        private const val MAX_BLUR_DIM = 256
        private const val LAPLACIAN_NORM_DENOM = 800f

        fun computeLaplacianBlurScore(luma: FloatArray, width: Int, height: Int): Float {
            if (width < 4 || height < 4 || luma.size < width * height) return 0.5f
            var sum = 0.0
            var sumSq = 0.0
            var count = 0
            for (y in 1 until height - 1) {
                val rowOffset = y * width
                for (x in 1 until width - 1) {
                    val idx = rowOffset + x
                    val lap = 4f * luma[idx] -
                        luma[idx - 1] -
                        luma[idx + 1] -
                        luma[idx - width] -
                        luma[idx + width]
                    sum += lap
                    sumSq += lap * lap
                    count++
                }
            }
            if (count <= 0) return 0.5f
            val mean = sum / count
            val variance = ((sumSq / count) - mean * mean).coerceAtLeast(0.0)
            return (variance.toFloat() / LAPLACIAN_NORM_DENOM).coerceIn(0f, 1f)
        }

        fun computeQualityScore(
            blurScore: Float,
            faceCount: Int,
            openEyesAvg: Float,
            smileAvg: Float
        ): Float {
            val clampedBlur = blurScore.coerceIn(0f, 1f)
            return if (faceCount > 0) {
                (0.45f * clampedBlur +
                    0.35f * openEyesAvg.coerceIn(0f, 1f) +
                    0.20f * smileAvg.coerceIn(0f, 1f)).coerceIn(0f, 1f)
            } else {
                clampedBlur
            }
        }
    }
}
