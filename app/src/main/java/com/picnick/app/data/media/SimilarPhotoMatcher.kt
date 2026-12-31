package com.picnick.app.data.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/** 已轉正的縮小圖，每個像素為 ARGB。 */
class PhotoPixels(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width > 0 && height > 0 && argb.size >= width * height)
    }
}

/** 粗篩用的小型特徵，全部照片都會留在記憶體。 */
internal class PhotoFingerprint(
    val logAspect: Float,
    val fullHash: Long,
    /** 依 [CROP_WINDOWS] 順序，各裁切範圍的雜湊。 */
    val cropHashes: LongArray
)

/** 一張照片的特徵與分組結果，足以在中斷後還原 [SimilarPhotoGrouper]。 */
internal class GroupedPhoto(
    val fingerprint: PhotoFingerprint,
    /** 同組照片相同；只在同一次掃描內有意義。 */
    val groupKey: Long,
    /** 可能相似的對象太多，未能全部確認。 */
    val limited: Boolean
)

/** 確認用的細節，約 7 KB；只保留最近用到的照片，也不寫入檢查點，因為等同縮圖。 */
internal class PhotoDetail(
    val fineLuma: ByteArray,
    val coarseLuma: ByteArray,
    val blueChroma: ByteArray,
    val redChroma: ByteArray
)

/** 兩張照片的對位：甲圖的 0..1 對應乙圖的 [left]..[right] 與 [top]..[bottom]，超出 0..1 表示乙圖沒有該部分。 */
internal data class Alignment(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun inverse(): Alignment {
        val width = right - left
        val height = bottom - top
        return Alignment(-left / width, -top / height, (1f - left) / width, (1f - top) / height)
    }

    fun isLightCrop(): Boolean =
        abs(left) <= MAX_EDGE_SHIFT && abs(top) <= MAX_EDGE_SHIFT &&
            abs(right - 1f) <= MAX_EDGE_SHIFT && abs(bottom - 1f) <= MAX_EDGE_SHIFT &&
            (right - left) in MIN_ALIGNED_SIZE..MAX_ALIGNED_SIZE &&
            (bottom - top) in MIN_ALIGNED_SIZE..MAX_ALIGNED_SIZE

    private companion object {
        const val MAX_EDGE_SHIFT = 0.14f
        const val MIN_ALIGNED_SIZE = 0.87f
        const val MAX_ALIGNED_SIZE = 1.15f
    }
}

private val FULL_FRAME = Alignment(0f, 0f, 1f, 1f)

/** 粗篩時預先試的輕度裁切：每個方向保留 92%，分別靠左（上）、置中、靠右（下）或不裁。 */
internal val CROP_WINDOWS: List<Alignment> = run {
    val spans = listOf(0f to 1f, 0f to 0.92f, 0.04f to 0.96f, 0.08f to 1f)
    spans.flatMap { (left, right) -> spans.map { (top, bottom) -> Alignment(left, top, right, bottom) } } - FULL_FRAME
}

private const val FINE_SIZE = 64
private const val COARSE_SIZE = 32

/** 從一張縮小圖取出特徵。 */
internal class PhotoSampler(private val pixels: PhotoPixels) {
    private val luma: SummedArea
    private val blue: SummedArea
    private val red: SummedArea

    init {
        val count = pixels.width * pixels.height
        val lumaValues = IntArray(count)
        val blueValues = IntArray(count)
        val redValues = IntArray(count)
        for (i in 0 until count) {
            val color = pixels.argb[i]
            val alpha = color ushr 24
            // 透明處視為白底，否則透明圖會全部變成黑色
            val r = ((color shr 16 and 0xFF) * alpha + 255 * (255 - alpha)) / 255
            val g = ((color shr 8 and 0xFF) * alpha + 255 * (255 - alpha)) / 255
            val b = ((color and 0xFF) * alpha + 255 * (255 - alpha)) / 255
            lumaValues[i] = (77 * r + 150 * g + 29 * b) shr 8
            blueValues[i] = 128 + ((-43 * r - 85 * g + 128 * b) shr 8)
            redValues[i] = 128 + ((128 * r - 107 * g - 21 * b) shr 8)
        }
        luma = SummedArea(pixels.width, pixels.height, lumaValues)
        blue = SummedArea(pixels.width, pixels.height, blueValues)
        red = SummedArea(pixels.width, pixels.height, redValues)
    }

    /** 純色、漸層或太小的圖沒有足夠細節可判斷，回傳 null。 */
    fun detail(): PhotoDetail? {
        if (min(pixels.width, pixels.height) < MIN_SIDE_PX) return null
        val fine = luma.grid(FINE_SIZE, FULL_FRAME).toBytes()
        if (SimilarPhotoMatcher.texturedBlockCount(fine) < MIN_TEXTURED_BLOCKS) return null
        return PhotoDetail(
            fineLuma = fine,
            coarseLuma = luma.grid(COARSE_SIZE, FULL_FRAME).toBytes(),
            blueChroma = blue.grid(COARSE_SIZE, FULL_FRAME).toBytes(),
            redChroma = red.grid(COARSE_SIZE, FULL_FRAME).toBytes()
        )
    }

    fun fingerprint(): PhotoFingerprint = PhotoFingerprint(
        logAspect = ln(pixels.width.toFloat() / pixels.height),
        fullHash = perceptualHash(luma.grid(COARSE_SIZE, FULL_FRAME)),
        cropHashes = LongArray(CROP_WINDOWS.size) { perceptualHash(luma.grid(COARSE_SIZE, CROP_WINDOWS[it])) }
    )

    private fun FloatArray.toBytes() = ByteArray(size) { (this[it] + 0.5f).toInt().coerceIn(0, 255).toByte() }

    private companion object {
        const val MIN_SIDE_PX = 32
        const val MIN_TEXTURED_BLOCKS = 6
    }
}

/** 累加表，可取任意範圍的精確平均，讓不同解析度的縮圖得到一致的格子。 */
private class SummedArea(private val width: Int, private val height: Int, values: IntArray) {
    private val stride = width + 1
    private val sums = IntArray(stride * (height + 1))

    init {
        for (y in 0 until height) {
            var rowSum = 0
            for (x in 0 until width) {
                rowSum += values[y * width + x]
                sums[(y + 1) * stride + x + 1] = sums[y * stride + x + 1] + rowSum
            }
        }
    }

    fun grid(size: Int, window: Alignment): FloatArray {
        val cellWidth = (window.right - window.left).toDouble() * width / size
        val cellHeight = (window.bottom - window.top).toDouble() * height / size
        val originX = window.left.toDouble() * width
        val originY = window.top.toDouble() * height
        return FloatArray(size * size) { index ->
            val x = originX + (index % size) * cellWidth
            val y = originY + (index / size) * cellHeight
            val sum = sumTo(x + cellWidth, y + cellHeight) - sumTo(x, y + cellHeight) -
                sumTo(x + cellWidth, y) + sumTo(x, y)
            (sum / (cellWidth * cellHeight)).toFloat()
        }
    }

    private fun sumTo(x: Double, y: Double): Double {
        val column = x.toInt().coerceIn(0, width - 1)
        val row = y.toInt().coerceIn(0, height - 1)
        val at = row * stride + column
        val fractionX = x - column
        val upper = sums[at] + (sums[at + 1] - sums[at]) * fractionX
        val lower = sums[at + stride] + (sums[at + stride + 1] - sums[at + stride]) * fractionX
        return upper + (lower - upper) * (y - row)
    }
}

private const val HASH_FREQUENCIES = 8

private val COSINES = Array(HASH_FREQUENCIES) { frequency ->
    FloatArray(COARSE_SIZE) { cos(PI * (2 * it + 1) * frequency / (2.0 * COARSE_SIZE)).toFloat() }
}

/** DCT 感知雜湊：只看低頻結構，重壓縮與縮放後幾乎不變。整體亮度（第 0 位）不列入。 */
private fun perceptualHash(grid: FloatArray): Long {
    val rows = FloatArray(COARSE_SIZE * HASH_FREQUENCIES)
    for (y in 0 until COARSE_SIZE) {
        for (u in 0 until HASH_FREQUENCIES) {
            var sum = 0f
            for (x in 0 until COARSE_SIZE) sum += grid[y * COARSE_SIZE + x] * COSINES[u][x]
            rows[y * HASH_FREQUENCIES + u] = sum
        }
    }
    val coefficients = FloatArray(HASH_FREQUENCIES * HASH_FREQUENCIES) { index ->
        val u = index % HASH_FREQUENCIES
        val v = index / HASH_FREQUENCIES
        var sum = 0f
        for (y in 0 until COARSE_SIZE) sum += rows[y * HASH_FREQUENCIES + u] * COSINES[v][y]
        sum
    }
    val median = coefficients.copyOfRange(1, coefficients.size).apply { sort() }[(coefficients.size - 1) / 2]
    var hash = 0L
    for (i in 1 until coefficients.size) {
        if (coefficients[i] > median) hash = hash or (1L shl i)
    }
    return hash
}

/** 對齊兩張照片後，同時核對整體結構、各區塊細節與顏色；三項都通過才算相似。 */
internal object SimilarPhotoMatcher {
    private const val MIN_START_CORRELATION = 0.6f
    private const val MIN_CORRELATION = 0.90f
    private const val MIN_OVERLAP = 0.72f

    private const val BLOCK_SIZE = 8
    private const val BLOCK_CELLS = BLOCK_SIZE * BLOCK_SIZE
    private const val MIN_BLOCK_DEVIATION = 5f
    private const val MIN_BLOCK_ENERGY = MIN_BLOCK_DEVIATION * MIN_BLOCK_DEVIATION * BLOCK_CELLS
    private const val MIN_BLOCK_CORRELATION = 0.7f
    private const val MIN_COMPARED_BLOCKS = 4
    private const val MIN_MATCHED_BLOCK_RATIO = 0.75f
    private val BLOCK_ORIGINS = (0 until FINE_SIZE step BLOCK_SIZE).flatMap { top ->
        (0 until FINE_SIZE step BLOCK_SIZE).map { left -> top * FINE_SIZE + left }
    }

    private const val COLOR_BLOCK_SIZE = 4
    private const val MAX_COLOR_DISTANCE = 20f
    private const val MAX_DIFFERENT_COLOR_RATIO = 0.2f

    private val STARTS = listOf(FULL_FRAME) + CROP_WINDOWS + CROP_WINDOWS.map { it.inverse() }
    private val SEARCH_STEPS = floatArrayOf(0.04f, 0.02f, 0.01f, 0.005f)
    private const val MAX_ROUNDS_PER_STEP = 4

    /** 移動左右（上下）其中一邊，或兩邊一起平移。 */
    private val MOVES = listOf(
        Alignment(1f, 0f, 0f, 0f), Alignment(0f, 0f, 1f, 0f), Alignment(1f, 0f, 1f, 0f),
        Alignment(0f, 1f, 0f, 0f), Alignment(0f, 0f, 0f, 1f), Alignment(0f, 1f, 0f, 1f)
    ).flatMap { listOf(it, Alignment(-it.left, -it.top, -it.right, -it.bottom)) }

    fun isSimilar(a: PhotoDetail, b: PhotoDetail): Boolean {
        val alignment = align(a, b) ?: return false
        val fine = FloatArray(FINE_SIZE * FINE_SIZE)
        resample(b.fineLuma, FINE_SIZE, alignment, fine)
        return correlation(a.fineLuma, fine) >= MIN_CORRELATION &&
            blocksMatch(a.fineLuma, fine) &&
            colorsMatch(a, b, alignment)
    }

    fun texturedBlockCount(fineLuma: ByteArray): Int {
        val residuals = FloatArray(BLOCK_CELLS)
        return BLOCK_ORIGINS.count { origin ->
            blockResiduals(residuals) { fineLuma.level(origin + it) } >= MIN_BLOCK_ENERGY
        }
    }

    private fun align(a: PhotoDetail, b: PhotoDetail): Alignment? {
        val sampled = FloatArray(COARSE_SIZE * COARSE_SIZE)
        fun correlationAt(alignment: Alignment): Float {
            resample(b.coarseLuma, COARSE_SIZE, alignment, sampled)
            return correlation(a.coarseLuma, sampled)
        }

        var best = FULL_FRAME
        var bestScore = -1f
        for (start in STARTS) {
            val score = correlationAt(start)
            if (score > bestScore) {
                best = start
                bestScore = score
            }
        }
        if (bestScore < MIN_START_CORRELATION) return null

        for (step in SEARCH_STEPS) {
            var rounds = 0
            do {
                val before = bestScore
                for (move in MOVES) {
                    val candidate = Alignment(
                        left = best.left + move.left * step,
                        top = best.top + move.top * step,
                        right = best.right + move.right * step,
                        bottom = best.bottom + move.bottom * step
                    )
                    if (!candidate.isLightCrop()) continue
                    val score = correlationAt(candidate)
                    if (score > bestScore) {
                        best = candidate
                        bestScore = score
                    }
                }
                rounds++
            } while (bestScore > before && rounds < MAX_ROUNDS_PER_STEP)
        }
        return best
    }

    /** 把乙圖依對位重新取樣成甲圖的格子；乙圖沒有的部分填 NaN。 */
    private fun resample(source: ByteArray, size: Int, alignment: Alignment, out: FloatArray) {
        val columns = IntArray(size)
        val columnFractions = FloatArray(size)
        val rows = IntArray(size)
        val rowFractions = FloatArray(size)
        mapAxis(alignment.left, alignment.right, columns, columnFractions)
        mapAxis(alignment.top, alignment.bottom, rows, rowFractions)
        for (y in 0 until size) {
            for (x in 0 until size) {
                out[y * size + x] = if (rows[y] < 0 || columns[x] < 0) {
                    Float.NaN
                } else {
                    val at = rows[y] * size + columns[x]
                    val upper = mix(source.level(at), source.level(at + 1), columnFractions[x])
                    val lower = mix(source.level(at + size), source.level(at + size + 1), columnFractions[x])
                    mix(upper, lower, rowFractions[y])
                }
            }
        }
    }

    private fun mapAxis(from: Float, to: Float, cells: IntArray, fractions: FloatArray) {
        val size = cells.size
        for (i in 0 until size) {
            val position = from + (to - from) * (i + 0.5f) / size
            if (position < 0f || position > 1f) {
                cells[i] = -1
            } else {
                val cell = (position * size - 0.5f).coerceIn(0f, size - 1f)
                cells[i] = min(cell.toInt(), size - 2)
                fractions[i] = cell - cells[i]
            }
        }
    }

    private fun mix(from: Float, to: Float, fraction: Float) = from + (to - from) * fraction

    private fun ByteArray.level(index: Int): Float = (this[index].toInt() and 0xFF).toFloat()

    /** 相關係數不受整體明暗與對比影響；重疊太少或沒有變化時回傳 -1。 */
    private fun correlation(a: ByteArray, sampled: FloatArray): Float {
        var count = 0
        var sumA = 0.0
        var sumB = 0.0
        var sumAA = 0.0
        var sumBB = 0.0
        var sumAB = 0.0
        for (i in sampled.indices) {
            val valueB = sampled[i]
            if (valueB.isNaN()) continue
            val valueA = a.level(i)
            count++
            sumA += valueA
            sumB += valueB
            sumAA += valueA * valueA
            sumBB += valueB * valueB
            sumAB += valueA * valueB
        }
        if (count < MIN_OVERLAP * sampled.size) return -1f
        val varianceA = sumAA - sumA * sumA / count
        val varianceB = sumBB - sumB * sumB / count
        if (varianceA < count || varianceB < count) return -1f
        return ((sumAB - sumA * sumB / count) / sqrt(varianceA * varianceB)).toFloat()
    }

    /** 逐區塊比對，避免版面相同但內容不同的畫面只因整體明暗分布接近就被當成相似。 */
    private fun blocksMatch(a: ByteArray, sampledB: FloatArray): Boolean {
        val residualsA = FloatArray(BLOCK_CELLS)
        val residualsB = FloatArray(BLOCK_CELLS)
        var compared = 0
        var matched = 0
        for (origin in BLOCK_ORIGINS) {
            val energyB = blockResiduals(residualsB) { sampledB[origin + it] }
            if (energyB.isNaN()) continue
            val energyA = blockResiduals(residualsA) { a.level(origin + it) }
            if (maxOf(energyA, energyB) < MIN_BLOCK_ENERGY) continue
            compared++
            var product = 0f
            for (i in 0 until BLOCK_CELLS) product += residualsA[i] * residualsB[i]
            if (product > 0f && product >= MIN_BLOCK_CORRELATION * sqrt(energyA * energyB)) matched++
        }
        return compared >= MIN_COMPARED_BLOCKS && matched >= compared * MIN_MATCHED_BLOCK_RATIO
    }

    /** 去除區塊內的平均與線性漸層，只留下紋理；回傳平方和，區塊不完整時為 NaN。 */
    private inline fun blockResiduals(out: FloatArray, value: (Int) -> Float): Float {
        val center = (BLOCK_SIZE - 1) / 2f
        var sum = 0f
        var slopeX = 0f
        var slopeY = 0f
        var spread = 0f
        for (y in 0 until BLOCK_SIZE) {
            for (x in 0 until BLOCK_SIZE) {
                val level = value(y * FINE_SIZE + x)
                out[y * BLOCK_SIZE + x] = level
                sum += level
                slopeX += level * (x - center)
                slopeY += level * (y - center)
                spread += (x - center) * (x - center)
            }
        }
        val mean = sum / BLOCK_CELLS
        slopeX /= spread
        slopeY /= spread
        var energy = 0f
        for (y in 0 until BLOCK_SIZE) {
            for (x in 0 until BLOCK_SIZE) {
                val residual = out[y * BLOCK_SIZE + x] - mean - slopeX * (x - center) - slopeY * (y - center)
                out[y * BLOCK_SIZE + x] = residual
                energy += residual * residual
            }
        }
        return energy
    }

    private fun colorsMatch(a: PhotoDetail, b: PhotoDetail, alignment: Alignment): Boolean {
        val blue = FloatArray(COARSE_SIZE * COARSE_SIZE)
        val red = FloatArray(COARSE_SIZE * COARSE_SIZE)
        resample(b.blueChroma, COARSE_SIZE, alignment, blue)
        resample(b.redChroma, COARSE_SIZE, alignment, red)
        var compared = 0
        var different = 0
        for (top in 0 until COARSE_SIZE step COLOR_BLOCK_SIZE) {
            for (left in 0 until COARSE_SIZE step COLOR_BLOCK_SIZE) {
                var blueDifference = 0f
                var redDifference = 0f
                for (y in top until top + COLOR_BLOCK_SIZE) {
                    for (x in left until left + COLOR_BLOCK_SIZE) {
                        val i = y * COARSE_SIZE + x
                        blueDifference += a.blueChroma.level(i) - blue[i]
                        redDifference += a.redChroma.level(i) - red[i]
                    }
                }
                val distance = hypot(blueDifference, redDifference) / (COLOR_BLOCK_SIZE * COLOR_BLOCK_SIZE)
                if (distance.isNaN()) continue
                compared++
                if (distance > MAX_COLOR_DISTANCE) different++
            }
        }
        return compared > 0 && different <= compared * MAX_DIFFERENT_COLOR_RATIO
    }
}

/**
 * 逐張加入並分組。新照片必須與組內每一張都直接相似才會加入，
 * 因此「甲像乙、乙像丙」不會讓不相似的甲與丙落在同一組。
 */
internal class SimilarPhotoGrouper(
    capacity: Int,
    /** 取得先前照片的細節；已無法讀取時回傳 null，視為不相似。 */
    private val detailOf: suspend (Long) -> PhotoDetail?
) {
    private val mediaIds = LongArray(capacity)
    private val aspects = FloatArray(capacity)
    private val fullHashes = LongArray(capacity)
    private val cropHashes = LongArray(capacity * CROP_WINDOWS.size)
    private val groupOf = IntArray(capacity)
    private val members = ArrayList<MutableList<Int>>()
    private val groupKeys = ArrayList<Long>()
    private val groupByKey = HashMap<Long, Int>()
    private var nextGroupKey = 0L
    private val closeMembers = IntArray(capacity)
    private val closestDistance = IntArray(capacity)
    private var size = 0

    /** 目前有兩張以上照片的組數。 */
    var groupCount = 0
        private set

    /** 可能相似的對象太多，未能全部確認的照片數。 */
    var limitedCount = 0
        private set

    fun groups(): List<List<Long>> = members.filter { it.size > 1 }.map { group -> group.map { mediaIds[it] } }

    suspend fun add(mediaId: Long, fingerprint: PhotoFingerprint, detail: PhotoDetail): GroupedPhoto {
        val candidates = findCandidateGroups(fingerprint)
        val target = candidates.take(MAX_CANDIDATE_GROUPS).firstOrNull { group ->
            members[group].all { member ->
                detailOf(mediaIds[member])?.let { SimilarPhotoMatcher.isSimilar(detail, it) } == true
            }
        }
        val limited = target == null && candidates.size > MAX_CANDIDATE_GROUPS
        if (limited) limitedCount++
        val group = target ?: createGroup(nextGroupKey)
        place(mediaId, fingerprint, group)
        return GroupedPhoto(fingerprint, groupKeys[group], limited)
    }

    /**
     * 直接放回先前的分組，不重新比對。同組照片當時都已兩兩確認，
     * 因此即使部分成員已不存在，留下的成員仍可維持同組。
     */
    fun restore(mediaId: Long, photo: GroupedPhoto) {
        if (photo.limited) limitedCount++
        place(mediaId, photo.fingerprint, groupByKey[photo.groupKey] ?: createGroup(photo.groupKey))
    }

    private fun createGroup(key: Long): Int {
        val group = members.size
        members.add(mutableListOf())
        groupKeys.add(key)
        groupByKey[key] = group
        nextGroupKey = maxOf(nextGroupKey, key + 1)
        return group
    }

    private fun place(mediaId: Long, fingerprint: PhotoFingerprint, group: Int) {
        val index = size++
        mediaIds[index] = mediaId
        aspects[index] = fingerprint.logAspect
        fullHashes[index] = fingerprint.fullHash
        fingerprint.cropHashes.copyInto(cropHashes, index * CROP_WINDOWS.size)
        groupOf[index] = group
        members[group].add(index)
        if (members[group].size == 2) groupCount++
    }

    /** 只留下全體成員都通過粗篩且未滿的組，最接近的在前。 */
    private fun findCandidateGroups(fingerprint: PhotoFingerprint): List<Int> {
        val touched = mutableListOf<Int>()
        for (other in 0 until size) {
            val distance = roughDistance(fingerprint, other)
            if (distance > MAX_ROUGH_DISTANCE) continue
            val group = groupOf[other]
            if (closeMembers[group] == 0) {
                touched += group
                closestDistance[group] = distance
            } else {
                closestDistance[group] = min(closestDistance[group], distance)
            }
            closeMembers[group]++
        }
        val candidates = touched
            .filter { closeMembers[it] == members[it].size && members[it].size < MAX_GROUP_SIZE }
            .sortedBy { closestDistance[it] }
        touched.forEach { closeMembers[it] = 0 }
        return candidates
    }

    private fun roughDistance(fingerprint: PhotoFingerprint, other: Int): Int {
        if (abs(fingerprint.logAspect - aspects[other]) > MAX_LOG_ASPECT_DIFFERENCE) return Int.MAX_VALUE
        val otherFull = fullHashes[other]
        var distance = (fingerprint.fullHash xor otherFull).countOneBits()
        if (distance > MAX_FULL_FRAME_DISTANCE) return Int.MAX_VALUE
        val firstCrop = other * CROP_WINDOWS.size
        for (crop in fingerprint.cropHashes.indices) {
            distance = min(distance, (fingerprint.fullHash xor cropHashes[firstCrop + crop]).countOneBits())
            distance = min(distance, (otherFull xor fingerprint.cropHashes[crop]).countOneBits())
        }
        return distance
    }

    companion object {
        const val MAX_GROUP_SIZE = 50
        private const val MAX_CANDIDATE_GROUPS = 12

        /** 63 個有效位元中最多相差的數量；不相關的照片平均約差一半。 */
        private const val MAX_ROUGH_DISTANCE = 16

        /** 整張畫面差距已接近不相關時，不必再試各種裁切。 */
        private const val MAX_FULL_FRAME_DISTANCE = 28

        /** 約 ln(1.15)：輕度裁切能造成的長寬比變化。 */
        private const val MAX_LOG_ASPECT_DIFFERENCE = 0.14f
    }
}
