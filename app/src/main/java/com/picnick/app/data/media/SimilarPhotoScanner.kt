package com.picnick.app.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.CoroutineContext

/** 提供比對用的縮小圖；無法讀取時拋出例外，沒有存取權時必須是 [SecurityException]。 */
fun interface PhotoPixelSource {
    fun loadPixels(mediaId: Long): PhotoPixels

    /** [loadPixels] 失敗時的替代方式：直接從照片檔取樣解碼成小圖。 */
    fun loadSampledPixels(mediaId: Long): PhotoPixels = throw IOException("Sampled decoding is not supported")
}

data class SimilarPhoto(
    val photo: DuplicatePhoto,
    /** 只有同組中另有可讀內容相同的檔案時才有值。 */
    val sharedSha256: String?
)

data class SimilarGroup(val photos: List<SimilarPhoto>)

data class SimilarSkips(
    val unreadable: Int = 0,
    val lowDetail: Int = 0,
    val changed: Int = 0
) {
    val total: Int get() = unreadable + lowDetail + changed
}

sealed interface SimilarScanProgress {
    data object Listing : SimilarScanProgress
    data class Comparing(val done: Int, val total: Int, val groupsFound: Int) : SimilarScanProgress
    data class Retrying(val done: Int, val total: Int) : SimilarScanProgress
    data class CheckingFiles(val done: Int, val total: Int) : SimilarScanProgress
    data object Confirming : SimilarScanProgress
}

sealed interface SimilarScanResult : PhotoScanResult {
    data class Completed(
        val groups: List<SimilarGroup>,
        /** 這次實際納入掃描的照片數，含略過的照片。 */
        val scannedCount: Int,
        /** 超過單次上限而沒有納入的照片數。 */
        val beyondLimitCount: Int,
        /** 可能相似的對象太多，未能全部確認的照片數。 */
        val limitedCount: Int,
        /** 整組可讀內容都相同而不列出的組數；這些屬於重複照片功能。 */
        val identicalGroupCount: Int,
        val skips: SimilarSkips,
        val access: DuplicateScanAccess
    ) : SimilarScanResult {
        override val end: ScanEnd get() = ScanEnd.COMPLETED
    }

    data object PermissionDenied : SimilarScanResult {
        override val end: ScanEnd get() = ScanEnd.PERMISSION_DENIED
    }

    data object AccessChanged : SimilarScanResult {
        override val end: ScanEnd get() = ScanEnd.ACCESS_CHANGED
    }

    data object Failed : SimilarScanResult {
        override val end: ScanEnd get() = ScanEnd.FAILED
    }
}

sealed interface SimilarScanEvent {
    data class Progress(val progress: SimilarScanProgress) : SimilarScanEvent
    data class Finished(val result: SimilarScanResult) : SimilarScanEvent
}

/**
 * 找出畫面相似的照片（連拍、重壓縮、縮放、輕度裁切），只列出、不刪改，也不需要模型或索引。
 *
 * 一次只處理一張縮小圖；全部照片只保留小型特徵，細節只快取最近用到的部分。
 * 系統縮圖失敗時改為取樣解碼；仍讀不到的照片可能只是暫時失敗，留到其他照片掃完再重試。
 * 畫面相似不代表檔案相同，因此檔案是否相同一律交由 [DuplicatePhotoScanner] 讀完整檔判定。
 */
class SimilarPhotoScanner(
    private val source: DuplicatePhotoSource,
    private val pixelSource: PhotoPixelSource,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxPhotos: Int = MAX_PHOTOS,
    private val retryDelayMillis: Long = 1_000L
) {
    fun currentAccess(): DuplicateScanAccess = source.access()

    /** 停止收集即取消；進度可能合併，最後一筆一定是 [SimilarScanEvent.Finished]。 */
    fun scan(): Flow<SimilarScanEvent> = scan(PhotoScanCheckpoint.None)

    /** 與 [scan] 相同，但沿用 [checkpoint] 中檔案狀態未變的特徵與分組，並記下新完成的部分。 */
    internal fun scan(checkpoint: PhotoScanCheckpoint): Flow<SimilarScanEvent> = flow<SimilarScanEvent> {
        val result = runScan(checkpoint) { progress -> emit(SimilarScanEvent.Progress(progress)) }
        emit(SimilarScanEvent.Finished(result))
    }.flowOn(dispatcher).conflate()

    /** 由本機紀錄還原結果；只有系統目前仍查得到且檔案未變的照片才會列出。 */
    internal suspend fun restore(saved: SavedScan): SimilarScanResult = withContext(dispatcher) {
        accessProblem(saved.access) ?: confirm(
            matches = saved.groups.map { group -> group.map { Member(it.stamp, it.sha256) } },
            draft = SimilarScanResult.Completed(
                groups = emptyList(),
                scannedCount = saved.count(COUNT_SCANNED),
                beyondLimitCount = saved.count(COUNT_BEYOND_LIMIT),
                limitedCount = saved.count(COUNT_LIMITED),
                identicalGroupCount = saved.count(COUNT_IDENTICAL_GROUPS),
                skips = SimilarSkips(
                    unreadable = saved.count(COUNT_UNREADABLE),
                    lowDetail = saved.count(COUNT_LOW_DETAIL),
                    changed = saved.count(COUNT_CHANGED)
                ),
                access = saved.access
            )
        )
    }

    internal fun toSaved(result: SimilarScanResult.Completed) = SavedScan(
        access = result.access,
        counts = mapOf(
            COUNT_SCANNED to result.scannedCount,
            COUNT_BEYOND_LIMIT to result.beyondLimitCount,
            COUNT_LIMITED to result.limitedCount,
            COUNT_IDENTICAL_GROUPS to result.identicalGroupCount,
            COUNT_UNREADABLE to result.skips.unreadable,
            COUNT_LOW_DETAIL to result.skips.lowDetail,
            COUNT_CHANGED to result.skips.changed
        ),
        groups = result.groups.map { group -> group.photos.map { SavedPhoto(it.photo.stamp, it.sharedSha256) } },
        completedAtMillis = System.currentTimeMillis()
    )

    /** 重新核對先前結果：權限改變時整份作廢，已移除、修改或收回授權的照片會剔除。 */
    suspend fun recheck(previous: SimilarScanResult.Completed): SimilarScanResult = withContext(dispatcher) {
        accessProblem(previous.access) ?: confirm(
            matches = previous.groups.map { group ->
                group.photos.map { Member(it.photo.stamp, it.sharedSha256) }
            },
            draft = previous
        )
    }

    private class Member(val stamp: PhotoFileStamp, val sharedSha256: String?)

    private suspend fun runScan(
        checkpoint: PhotoScanCheckpoint,
        report: suspend (SimilarScanProgress) -> Unit
    ): SimilarScanResult {
        val access = checkpoint.access ?: source.access()
        accessProblem(access)?.let { return it }
        report(SimilarScanProgress.Listing)

        val context = currentCoroutineContext()
        val stampsById = HashMap<Long, PhotoFileStamp>()
        readList(access) {
            source.forEachStamp { stamp ->
                context.ensureActive()
                stampsById[stamp.mediaId] = stamp
            }
        }?.let { return it }

        // 由新到舊：超過上限時保留較新的照片，連拍也會相鄰而能重用快取
        val selected = stampsById.values
            .sortedWith(compareByDescending<PhotoFileStamp> { it.dateModifiedSeconds }.thenByDescending { it.mediaId })
            .take(maxPhotos)
        var skips = SimilarSkips()
        val details = DetailCache()
        val grouper = SimilarPhotoGrouper(selected.size) { mediaId ->
            context.ensureActive()
            details[mediaId] ?: (read(mediaId, access, context) as? Reading.Loaded)
                ?.sampler?.detail()
                ?.also { details[mediaId] = it }
        }
        val restored = checkpoint.restoreFeatures(selected)
        restored.forEach { record ->
            if (record.grouped == null) {
                skips = skips.copy(lowDetail = skips.lowDetail + 1)
            } else {
                grouper.restore(record.stamp.mediaId, record.grouped)
            }
        }
        val restoredIds = restored.mapTo(HashSet()) { it.stamp.mediaId }
        // 先前讀不到的照片沒有進度紀錄，恢復後會再試
        var pending = selected.filter { it.mediaId !in restoredIds }
        for (round in 0..MAX_RETRY_ROUNDS) {
            if (round > 0) {
                report(SimilarScanProgress.Retrying(0, pending.size))
                delay(retryDelayMillis)
            }
            val failed = mutableListOf<PhotoFileStamp>()
            pending.forEachIndexed { index, stamp ->
                context.ensureActive()
                accessProblem(access)?.let { return it }
                report(
                    if (round == 0) {
                        SimilarScanProgress.Comparing(restored.size + index, selected.size, grouper.groupCount)
                    } else {
                        SimilarScanProgress.Retrying(index, pending.size)
                    }
                )
                when (val reading = read(stamp.mediaId, access, context)) {
                    Reading.Denied -> skips = skips.copy(unreadable = skips.unreadable + 1)
                    Reading.Failed -> failed.add(stamp)
                    is Reading.Loaded -> {
                        val detail = reading.sampler.detail()
                        if (detail == null) {
                            skips = skips.copy(lowDetail = skips.lowDetail + 1)
                            checkpoint.recordFeature(PhotoFeatureRecord(stamp, null))
                        } else {
                            details[stamp.mediaId] = detail
                            val grouped = grouper.add(stamp.mediaId, reading.sampler.fingerprint(), detail)
                            checkpoint.recordFeature(PhotoFeatureRecord(stamp, grouped))
                        }
                    }
                }
            }
            // 重試後一張都沒救回，就視為真的無法讀取，不再等待
            val stalled = round > 0 && failed.size == pending.size
            pending = failed
            if (pending.isEmpty() || stalled) break
        }
        skips = skips.copy(unreadable = skips.unreadable + pending.size)

        val matches = grouper.groups().map { group -> group.map { id -> stampsById.getValue(id) } }
        val identical = when (val result = findIdenticalFiles(matches, checkpoint, report)) {
            is DuplicateScanResult.Completed -> result
            DuplicateScanResult.PermissionDenied -> return SimilarScanResult.PermissionDenied
            DuplicateScanResult.AccessChanged -> return SimilarScanResult.AccessChanged
            DuplicateScanResult.Failed -> return SimilarScanResult.Failed
        }
        val sha256ById = HashMap<Long, String>()
        identical.groups.forEach { group -> group.photos.forEach { sha256ById[it.mediaId] = group.sha256 } }

        report(SimilarScanProgress.Confirming)
        return accessProblem(access) ?: confirm(
            matches = matches.map { group -> group.map { Member(it, sha256ById[it.mediaId]) } },
            draft = SimilarScanResult.Completed(
                groups = emptyList(),
                scannedCount = selected.size,
                beyondLimitCount = stampsById.size - selected.size,
                limitedCount = grouper.limitedCount,
                identicalGroupCount = 0,
                skips = skips,
                access = access
            )
        )
    }

    private sealed interface Reading {
        class Loaded(val sampler: PhotoSampler) : Reading

        /** 沒有這張照片的存取權；不可換方式讀取，也不重試。 */
        data object Denied : Reading

        /** 可能是暫時失敗，也可能是檔案損毀。 */
        data object Failed : Reading
    }

    /** 先用系統縮圖，失敗才取樣解碼；兩者之間會再確認未取消且權限未變。 */
    private fun read(mediaId: Long, access: DuplicateScanAccess, context: CoroutineContext): Reading {
        val thumbnail = attempt { pixelSource.loadPixels(mediaId) }
        if (thumbnail !is Reading.Failed) return thumbnail
        context.ensureActive()
        if (accessProblem(access) != null) return Reading.Denied
        return attempt { pixelSource.loadSampledPixels(mediaId) }
    }

    private inline fun attempt(load: () -> PhotoPixels): Reading = try {
        Reading.Loaded(PhotoSampler(load()))
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        Reading.Denied
    } catch (_: IOException) {
        Reading.Failed
    } catch (_: RuntimeException) {
        Reading.Failed
    }

    /** 只有同組且大小相同的檔案才需要讀完整檔；沿用重複照片的 SHA-256 判定。 */
    private suspend fun findIdenticalFiles(
        matches: List<List<PhotoFileStamp>>,
        checkpoint: PhotoScanCheckpoint,
        report: suspend (SimilarScanProgress) -> Unit
    ): DuplicateScanResult {
        val sameSize = matches.flatMap { group ->
            group.groupBy { it.sizeBytes }.values.filter { it.size > 1 }.flatten()
        }
        val sameSizeSource = object : DuplicatePhotoSource by source {
            override fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit) = sameSize.forEach(onStamp)
        }
        var result: DuplicateScanResult = DuplicateScanResult.Failed
        DuplicatePhotoScanner(sameSizeSource, dispatcher).scan(checkpoint).collect { event ->
            when (event) {
                is DuplicateScanEvent.Finished -> result = event.result
                is DuplicateScanEvent.Progress -> {
                    val progress = event.progress
                    if (progress is DuplicateScanProgress.Hashing) {
                        report(SimilarScanProgress.CheckingFiles(progress.done, progress.total))
                    }
                }
            }
        }
        return result
    }

    /** 公布前再查一次系統清單，只留下狀態未變、目前仍可存取的照片，並排除整組檔案都相同的組。 */
    private suspend fun confirm(
        matches: List<List<Member>>,
        draft: SimilarScanResult.Completed
    ): SimilarScanResult {
        val context = currentCoroutineContext()
        val current = HashMap<Long, DuplicatePhoto>()
        readList(draft.access) {
            matches.flatMap { group -> group.map { it.stamp.mediaId } }.chunked(QUERY_BATCH_SIZE).forEach { ids ->
                context.ensureActive()
                source.loadPhotos(ids).forEach { current[it.mediaId] = it }
            }
        }?.let { return it }

        var changed = 0
        var identicalGroups = 0
        val groups = matches.mapNotNull { group ->
            val photos = group.mapNotNull { member ->
                current[member.stamp.mediaId]
                    ?.takeIf { it.stamp == member.stamp }
                    ?.let { SimilarPhoto(it, member.sharedSha256) }
            }
            changed += group.size - photos.size
            val firstSha256 = photos.firstOrNull()?.sharedSha256
            when {
                photos.size < 2 -> null
                firstSha256 != null && photos.all { it.sharedSha256 == firstSha256 } -> {
                    identicalGroups++
                    null
                }
                else -> SimilarGroup(
                    photos.sortedWith(compareBy({ it.photo.dateTakenMillis }, { it.photo.mediaId }))
                )
            }
        }.sortedByDescending { group -> group.photos.last().photo.dateTakenMillis }
        return draft.copy(
            groups = groups,
            identicalGroupCount = draft.identicalGroupCount + identicalGroups,
            skips = draft.skips.copy(changed = draft.skips.changed + changed)
        )
    }

    /** 讀取清單失敗或期間權限改變時回傳對應結果，避免把不完整的清單當成「沒有相似照片」。 */
    private inline fun readList(access: DuplicateScanAccess, block: () -> Unit): SimilarScanResult? {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            return accessProblem(access) ?: SimilarScanResult.Failed
        }
        return accessProblem(access)
    }

    private fun accessProblem(expected: DuplicateScanAccess): SimilarScanResult? {
        val now = source.access()
        return when {
            now.level == MediaAccessLevel.NONE -> SimilarScanResult.PermissionDenied
            now != expected -> SimilarScanResult.AccessChanged
            else -> null
        }
    }

    private class DetailCache : LinkedHashMap<Long, PhotoDetail>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, PhotoDetail>?): Boolean =
            size > MAX_CACHED_DETAILS
    }

    companion object {
        /** 單次掃描上限；粗篩需兩兩比對，數量再多時間會大幅增加。 */
        const val MAX_PHOTOS = 50_000

        /** 每筆約 7 KB，合計約 11 MB。 */
        private const val MAX_CACHED_DETAILS = 1_500
        private const val QUERY_BATCH_SIZE = 300
        private const val MAX_RETRY_ROUNDS = 2

        private const val COUNT_SCANNED = "scanned"
        private const val COUNT_BEYOND_LIMIT = "beyond_limit"
        private const val COUNT_LIMITED = "limited"
        private const val COUNT_IDENTICAL_GROUPS = "identical_groups"
        private const val COUNT_UNREADABLE = "unreadable"
        private const val COUNT_LOW_DETAIL = "low_detail"
        private const val COUNT_CHANGED = "changed"
    }
}

/** 優先使用系統縮圖，失敗時才取樣解碼照片檔；兩者都受系統權限控管，也不寫入本 App 的縮圖快取。 */
class MediaStorePhotoPixelSource(context: Context) : PhotoPixelSource {
    private val resolver = context.applicationContext.contentResolver

    override fun loadPixels(mediaId: Long): PhotoPixels {
        val uri = MediaStoreDuplicatePhotoSource.photoUri(mediaId)
        return toPixels(resolver.loadThumbnail(uri, Size(THUMBNAIL_PX, THUMBNAIL_PX), null))
    }

    /** 解碼時就縮小，不會產生全尺寸點陣圖；方向由 ImageDecoder 依 EXIF 轉正，與系統縮圖一致。 */
    override fun loadSampledPixels(mediaId: Long): PhotoPixels {
        val source = ImageDecoder.createSource(resolver, MediaStoreDuplicatePhotoSource.photoUri(mediaId))
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(sampleSizeFor(info.size.width, info.size.height))
        }
        return toPixels(bitmap)
    }

    private fun toPixels(bitmap: Bitmap): PhotoPixels {
        try {
            val argb = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return PhotoPixels(bitmap.width, bitmap.height, argb)
        } finally {
            bitmap.recycle()
        }
    }

    internal companion object {
        private const val THUMBNAIL_PX = 256

        /** 漸進式 JPEG 等格式即使縮小輸出，解碼過程仍需與原圖成比例的記憶體，因此限制原圖大小。 */
        private const val MAX_SOURCE_PIXELS = 110_000_000L

        /** 取 2 的次方，讓長邊落在 256 到 511 之間；原圖更小時不縮。 */
        fun sampleSizeFor(width: Int, height: Int): Int {
            require(width.toLong() * height <= MAX_SOURCE_PIXELS) { "Image is too large to sample" }
            var sampleSize = 1
            while (maxOf(width, height) / (sampleSize * 2) >= THUMBNAIL_PX) sampleSize *= 2
            return sampleSize
        }
    }
}
