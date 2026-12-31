package com.picnick.app.data.media

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/** 以座標取色的合成畫面，可精確產生同一畫面的縮放與裁切版本。 */
internal typealias Scene = (u: Double, v: Double) -> Int

internal object TestScenes {
    private class Patch(val u: Double, val v: Double, val halfWidth: Double, val halfHeight: Double, val color: Int) {
        fun contains(atU: Double, atV: Double) = abs(atU - u) <= halfWidth && abs(atV - v) <= halfHeight
    }

    /** 內容隨 [seed] 改變；畫面外也有內容，可模擬平移。 */
    fun scene(seed: Int): Scene {
        val random = Random(seed)
        val patches = List(60) {
            Patch(
                u = random.nextDouble(-0.2, 1.2),
                v = random.nextDouble(-0.2, 1.2),
                halfWidth = random.nextDouble(0.03, 0.15),
                halfHeight = random.nextDouble(0.03, 0.15),
                color = OPAQUE or random.nextInt(0x1000000)
            )
        }
        return { u, v -> patches.lastOrNull { it.contains(u, v) }?.color ?: gray(128) }
    }

    /** 行距與邊界固定、文字分布隨 [seed] 改變的白底文件。 */
    fun document(seed: Int): Scene {
        val random = Random(seed)
        val words = (0 until 14).flatMap { line ->
            val center = 0.08 + line * 0.065
            buildList {
                var start = 0.08 + random.nextDouble(0.0, 0.1)
                while (start < 0.85) {
                    val width = random.nextDouble(0.06, 0.2)
                    add(Patch(start + width / 2, center, width / 2, 0.018, gray(30)))
                    start += width + random.nextDouble(0.06, 0.15)
                }
            }
        }
        return { u, v -> words.firstOrNull { it.contains(u, v) }?.color ?: gray(255) }
    }

    fun withSubject(background: Scene, u: Double, v: Double): Scene {
        val subject = Patch(u, v, 0.04, 0.04, gray(230))
        return { atU, atV -> if (subject.contains(atU, atV)) subject.color else background(atU, atV) }
    }

    /** [fullWidth] 是未裁切畫面的寬度；裁切後的圖會跟著變小，與實際裁切相同。 */
    fun render(
        scene: Scene,
        fullWidth: Int = 240,
        fullHeight: Int = 180,
        left: Double = 0.0,
        top: Double = 0.0,
        right: Double = 1.0,
        bottom: Double = 1.0
    ): PhotoPixels {
        val width = (fullWidth * (right - left)).roundToInt()
        val height = (fullHeight * (bottom - top)).roundToInt()
        return PhotoPixels(
            width,
            height,
            IntArray(width * height) { index ->
                scene(
                    left + (right - left) * (index % width + 0.5) / width,
                    top + (bottom - top) * (index / width + 0.5) / height
                )
            }
        )
    }

    /** 模擬重新壓縮：色階變粗並加上固定的小雜訊。 */
    fun recompressed(pixels: PhotoPixels): PhotoPixels {
        val random = Random(99)
        return mapChannels(pixels) { it / 12 * 12 + random.nextInt(-6, 7) }
    }

    fun mapChannels(pixels: PhotoPixels, transform: (Int) -> Int) = mapColors(pixels) { r, g, b ->
        Triple(transform(r), transform(g), transform(b))
    }

    fun mapColors(pixels: PhotoPixels, transform: (Int, Int, Int) -> Triple<Int, Int, Int>) = PhotoPixels(
        pixels.width,
        pixels.height,
        IntArray(pixels.argb.size) { index ->
            val color = pixels.argb[index]
            val (r, g, b) = transform(color shr 16 and 0xFF, color shr 8 and 0xFF, color and 0xFF)
            OPAQUE or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
        }
    )

    fun gray(level: Int): Int = OPAQUE or (level shl 16) or (level shl 8) or level

    private const val OPAQUE = 0xFF000000.toInt()
}

/** 只記錄被要求了什麼，由測試自行決定何時執行。 */
internal class FakeScanLauncher : PhotoScanLauncher {
    @Volatile var enqueued = 0
    @Volatile var ensured = 0
    @Volatile var cancelled = 0

    override fun enqueue() {
        enqueued++
    }

    override fun ensureEnqueued() {
        ensured++
    }

    override fun cancel() {
        cancelled++
    }
}

/** 只存在記憶體的相簿；未指定檔案內容時，每張的大小都不同。 */
internal class FakeSimilarAlbum : DuplicatePhotoSource, PhotoPixelSource {
    class Photo(val stamp: PhotoFileStamp, val pixels: PhotoPixels, val content: String)

    val photos = ConcurrentHashMap<Long, Photo>()
    val loaded = CopyOnWriteArrayList<Long>()
    val opened = CopyOnWriteArrayList<Long>()
    @Volatile var level = MediaAccessLevel.FULL
    @Volatile var original = true
    @Volatile var filesReadable = true
    /** 縮圖失敗後，直接取樣解碼照片檔是否成功。 */
    @Volatile var sampledReadable = false
    val sampled = CopyOnWriteArrayList<Long>()
    @Volatile var listFailure: RuntimeException? = null
    @Volatile var beforeLoad: (Long) -> Unit = {}
    @Volatile var beforeOpen: (Long) -> Unit = {}

    fun add(id: Long, pixels: PhotoPixels, content: String = "x".repeat(id.toInt())) {
        photos[id] = Photo(PhotoFileStamp(id, content.length.toLong(), 100L, 1L), pixels, content)
    }

    /** 換掉檔案但保留相同 ID、大小與修改秒數。 */
    fun replace(id: Long) {
        val old = photos.getValue(id)
        photos[id] = Photo(old.stamp.copy(generationModified = old.stamp.generationModified + 1), old.pixels, old.content)
    }

    override fun access() = DuplicateScanAccess(level, original)

    override fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit) {
        photos.values.forEach { onStamp(it.stamp) }
        listFailure?.let { throw it }
    }

    override fun loadPhotos(mediaIds: List<Long>): List<DuplicatePhoto> = mediaIds.mapNotNull { id ->
        photos[id]?.let { DuplicatePhoto(it.stamp, "IMG_$id.jpg", "Camera", id) }
    }

    override fun openStream(mediaId: Long, originalBytes: Boolean): InputStream? {
        opened += mediaId
        beforeOpen(mediaId)
        return photos[mediaId]?.takeIf { filesReadable }?.let { ByteArrayInputStream(it.content.toByteArray()) }
    }

    override fun loadPixels(mediaId: Long): PhotoPixels {
        loaded += mediaId
        beforeLoad(mediaId)
        return photos.getValue(mediaId).pixels
    }

    override fun loadSampledPixels(mediaId: Long): PhotoPixels {
        sampled += mediaId
        if (!sampledReadable) throw IOException("cannot decode")
        return photos.getValue(mediaId).pixels
    }
}
