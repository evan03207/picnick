package com.picnick.app.ai

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject

data class OcrLineBox(
    val text: String,
    /** 正規化座標（0f..1f）相對於圖片寬高 */
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class OcrResult(
    val fullText: String,
    val boxesJson: String
)

/**
 * 離線中英文 OCR 辨識引擎（基於 ML Kit Text Recognition v2 Chinese + Latin）。
 * 同步保留每一行文字的正規化座標框，供照片檢視頁播放螢光筆高亮動畫。
 */
class OcrEngine {
    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    suspend fun recognizeWithBoxes(bitmap: Bitmap): OcrResult {
        return try {
            val w = bitmap.width.toFloat().coerceAtLeast(1f)
            val h = bitmap.height.toFloat().coerceAtLeast(1f)
            val image = InputImage.fromBitmap(bitmap, 0)
            val visionText = recognizer.process(image).await()

            val arr = JSONArray()
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val lineText = line.text.trim()
                    if (lineText.isEmpty()) continue
                    val obj = JSONObject().apply {
                        put("t", lineText)
                        put("l", (box.left / w).coerceIn(0f, 1f).toDouble())
                        put("y", (box.top / h).coerceIn(0f, 1f).toDouble())
                        put("r", (box.right / w).coerceIn(0f, 1f).toDouble())
                        put("b", (box.bottom / h).coerceIn(0f, 1f).toDouble())
                    }
                    arr.put(obj)
                }
            }
            OcrResult(
                fullText = visionText.text.trim(),
                boxesJson = if (arr.length() > 0) arr.toString() else ""
            )
        } catch (_: Throwable) {
            OcrResult("", "")
        }
    }

    companion object {
        fun parseBoxes(boxesJson: String): List<OcrLineBox> {
            if (boxesJson.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(boxesJson)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            OcrLineBox(
                                text = obj.optString("t"),
                                left = obj.optDouble("l", 0.0).toFloat(),
                                top = obj.optDouble("y", 0.0).toFloat(),
                                right = obj.optDouble("r", 0.0).toFloat(),
                                bottom = obj.optDouble("b", 0.0).toFloat()
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}
