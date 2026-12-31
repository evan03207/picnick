package com.picnick.app.data.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** 列出清單當下的檔案狀態；任一欄位不同就代表檔案已被更換或修改。 */
data class PhotoFileStamp(
    val mediaId: Long,
    val sizeBytes: Long,
    val dateModifiedSeconds: Long,
    /** Android 11 起由系統遞增，可分辨同一秒內的修改；較舊系統固定為 0。 */
    val generationModified: Long
)

data class DuplicatePhoto(
    val stamp: PhotoFileStamp,
    val displayName: String,
    val bucketName: String,
    val dateTakenMillis: Long
) {
    val mediaId: Long get() = stamp.mediaId
}

data class DuplicateScanAccess(
    val level: MediaAccessLevel,
    /** false 時系統會遮蔽照片內的 GPS，只有位置不同的檔案會讀到相同內容。 */
    val readsOriginalBytes: Boolean
)

/** 唯讀的照片來源，刻意不提供任何寫入或刪除操作。 */
interface DuplicatePhotoSource {
    fun access(): DuplicateScanAccess

    /** 逐筆回報目前可存取的照片；清單無法完整讀完時必須拋出例外，不可默默結束。 */
    fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit)

    fun loadPhotos(mediaIds: List<Long>): List<DuplicatePhoto>

    fun openStream(mediaId: Long, originalBytes: Boolean): InputStream?
}

data class DuplicateGroup(
    val sha256: String,
    val sizeBytes: Long,
    val photos: List<DuplicatePhoto>
)

data class DuplicateSkips(
    val emptyOrUnknownSize: Int = 0,
    val unreadable: Int = 0,
    val changed: Int = 0
) {
    val total: Int get() = emptyOrUnknownSize + unreadable + changed
}

sealed interface DuplicateScanProgress {
    data object Listing : DuplicateScanProgress
    data class Hashing(val done: Int, val total: Int, val groupsFound: Int) : DuplicateScanProgress
    data object Confirming : DuplicateScanProgress
}

sealed interface DuplicateScanResult : PhotoScanResult {
    data class Completed(
        val groups: List<DuplicateGroup>,
        val scannedCount: Int,
        val skips: DuplicateSkips,
        val access: DuplicateScanAccess
    ) : DuplicateScanResult {
        override val end: ScanEnd get() = ScanEnd.COMPLETED
    }

    data object PermissionDenied : DuplicateScanResult {
        override val end: ScanEnd get() = ScanEnd.PERMISSION_DENIED
    }

    data object AccessChanged : DuplicateScanResult {
        override val end: ScanEnd get() = ScanEnd.ACCESS_CHANGED
    }

    data object Failed : DuplicateScanResult {
        override val end: ScanEnd get() = ScanEnd.FAILED
    }
}

sealed interface DuplicateScanEvent {
    data class Progress(val progress: DuplicateScanProgress) : DuplicateScanEvent
    data class Finished(val result: DuplicateScanResult) : DuplicateScanEvent
}

/**
 * 找出可讀內容相同的照片（F-059 第一階段，只列出、不刪改）。
 * 只有 [DuplicateScanAccess.readsOriginalBytes] 為 true 時，才代表原始檔案完全相同。
 *
 * 先以檔案大小分組，只有大小相同的不同照片才逐一讀完整檔計算 SHA-256。
 * 一次只讀一個檔案並共用固定大小的緩衝區；不寫入照片索引也不連網。
 * 本身不保存任何內容，進度由呼叫端提供的 [PhotoScanCheckpoint] 記錄。
 */
class DuplicatePhotoScanner(
    private val source: DuplicatePhotoSource,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    fun currentAccess(): DuplicateScanAccess = source.access()

    /** 停止收集即取消；進度可能合併，最後一筆一定是 [DuplicateScanEvent.Finished]。 */
    fun scan(): Flow<DuplicateScanEvent> = scan(PhotoScanCheckpoint.None)

    /** 與 [scan] 相同，但略過 [checkpoint] 中檔案狀態未變的照片，並記下新完成的部分。 */
    internal fun scan(checkpoint: PhotoScanCheckpoint): Flow<DuplicateScanEvent> = flow<DuplicateScanEvent> {
        val result = runScan(checkpoint) { progress -> emit(DuplicateScanEvent.Progress(progress)) }
        emit(DuplicateScanEvent.Finished(result))
    }.flowOn(dispatcher).conflate()

    /** 由本機紀錄還原結果；只有系統目前仍查得到且檔案未變的照片才會列出。 */
    internal suspend fun restore(saved: SavedScan): DuplicateScanResult = withContext(dispatcher) {
        accessProblem(saved.access) ?: confirm(
            matches = saved.groups.mapNotNull { group ->
                group.firstOrNull()?.sha256?.let { sha256 -> Match(sha256, group.map { it.stamp }) }
            },
            scannedCount = saved.count(COUNT_SCANNED),
            skips = DuplicateSkips(
                emptyOrUnknownSize = saved.count(COUNT_EMPTY),
                unreadable = saved.count(COUNT_UNREADABLE),
                changed = saved.count(COUNT_CHANGED)
            ),
            access = saved.access
        )
    }

    internal fun toSaved(result: DuplicateScanResult.Completed) = SavedScan(
        access = result.access,
        counts = mapOf(
            COUNT_SCANNED to result.scannedCount,
            COUNT_EMPTY to result.skips.emptyOrUnknownSize,
            COUNT_UNREADABLE to result.skips.unreadable,
            COUNT_CHANGED to result.skips.changed
        ),
        groups = result.groups.map { group -> group.photos.map { SavedPhoto(it.stamp, group.sha256) } },
        completedAtMillis = System.currentTimeMillis()
    )

    /** 重新核對先前結果：權限改變時整份作廢，已移除、修改或收回授權的照片會剔除。 */
    suspend fun recheck(previous: DuplicateScanResult.Completed): DuplicateScanResult = withContext(dispatcher) {
        accessProblem(previous.access) ?: confirm(
            matches = previous.groups.map { group -> Match(group.sha256, group.photos.map { it.stamp }) },
            scannedCount = previous.scannedCount,
            skips = previous.skips,
            access = previous.access
        )
    }

    private class Match(val sha256: String, val stamps: List<PhotoFileStamp>)

    private suspend fun runScan(
        checkpoint: PhotoScanCheckpoint,
        report: suspend (DuplicateScanProgress) -> Unit
    ): DuplicateScanResult {
        val access = checkpoint.access ?: source.access()
        accessProblem(access)?.let { return it }
        report(DuplicateScanProgress.Listing)

        val context = currentCoroutineContext()
        val stampsById = LinkedHashMap<Long, PhotoFileStamp>()
        readList(access) {
            source.forEachStamp { stamp ->
                context.ensureActive()
                stampsById[stamp.mediaId] = stamp
            }
        }?.let { return it }

        val sized = stampsById.values.filter { it.sizeBytes > 0L }
        var skips = DuplicateSkips(emptyOrUnknownSize = stampsById.size - sized.size)
        val sameSizeSets = sized.groupBy { it.sizeBytes }.values.filter { it.size > 1 }
        val total = sameSizeSets.sumOf { it.size }

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(READ_BUFFER_BYTES)
        val matches = mutableListOf<Match>()
        val restoredHashes = checkpoint.restoreHashes(sameSizeSets.flatten())
        var done = restoredHashes.size
        if (total > 0) report(DuplicateScanProgress.Hashing(done, total, matches.size))
        for (sameSize in sameSizeSets) {
            val byHash = LinkedHashMap<String, MutableList<PhotoFileStamp>>()
            for (stamp in sameSize) {
                val restoredHash = restoredHashes[stamp.mediaId]
                if (restoredHash != null) {
                    byHash.getOrPut(restoredHash) { mutableListOf() }.add(stamp)
                    continue
                }
                accessProblem(access)?.let { return it }
                when (val outcome = hash(stamp, access.readsOriginalBytes, digest, buffer)) {
                    is HashOutcome.Hashed -> {
                        byHash.getOrPut(outcome.sha256) { mutableListOf() }.add(stamp)
                        checkpoint.recordHash(stamp, outcome.sha256)
                    }
                    HashOutcome.Unreadable -> skips = skips.copy(unreadable = skips.unreadable + 1)
                    HashOutcome.Changed -> skips = skips.copy(changed = skips.changed + 1)
                }
                done++
                report(DuplicateScanProgress.Hashing(done, total, matches.size))
            }
            byHash.forEach { (sha256, stamps) -> if (stamps.size > 1) matches += Match(sha256, stamps) }
        }

        if (matches.isNotEmpty()) report(DuplicateScanProgress.Confirming)
        return confirm(matches, stampsById.size, skips, access)
    }

    /** 公布前再查一次系統清單，只留下狀態與比對時相同、目前仍可存取的照片。 */
    private suspend fun confirm(
        matches: List<Match>,
        scannedCount: Int,
        skips: DuplicateSkips,
        access: DuplicateScanAccess
    ): DuplicateScanResult {
        val context = currentCoroutineContext()
        val current = HashMap<Long, DuplicatePhoto>()
        readList(access) {
            matches.flatMap { match -> match.stamps.map { it.mediaId } }.chunked(QUERY_BATCH_SIZE).forEach { ids ->
                context.ensureActive()
                source.loadPhotos(ids).forEach { current[it.mediaId] = it }
            }
        }?.let { return it }

        var changed = 0
        val groups = matches.mapNotNull { match ->
            val photos = match.stamps.mapNotNull { stamp -> current[stamp.mediaId]?.takeIf { it.stamp == stamp } }
            changed += match.stamps.size - photos.size
            if (photos.size < 2) {
                null
            } else {
                DuplicateGroup(
                    sha256 = match.sha256,
                    sizeBytes = photos.first().stamp.sizeBytes,
                    photos = photos.sortedWith(compareBy({ it.dateTakenMillis }, { it.mediaId }))
                )
            }
        }.sortedWith(compareByDescending<DuplicateGroup> { it.sizeBytes }.thenBy { it.sha256 })
        return DuplicateScanResult.Completed(
            groups = groups,
            scannedCount = scannedCount,
            skips = skips.copy(changed = skips.changed + changed),
            access = access
        )
    }

    private sealed interface HashOutcome {
        class Hashed(val sha256: String) : HashOutcome
        data object Unreadable : HashOutcome
        data object Changed : HashOutcome
    }

    private suspend fun hash(
        stamp: PhotoFileStamp,
        originalBytes: Boolean,
        digest: MessageDigest,
        buffer: ByteArray
    ): HashOutcome {
        val context = currentCoroutineContext()
        digest.reset()
        var total = 0L
        try {
            val stream = source.openStream(stamp.mediaId, originalBytes) ?: return HashOutcome.Unreadable
            stream.use { input ->
                while (true) {
                    context.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    // 比清單記載的還長：檔案已被換掉，不必讀完
                    if (total > stamp.sizeBytes) return HashOutcome.Changed
                    digest.update(buffer, 0, read)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return HashOutcome.Unreadable
        } catch (_: RuntimeException) {
            // 單張被收回授權或 provider 出錯；計入略過，整體權限由下一次檢查判斷
            return HashOutcome.Unreadable
        }
        if (total != stamp.sizeBytes) return HashOutcome.Changed
        return HashOutcome.Hashed(digest.digest().joinToString("") { "%02x".format(it) })
    }

    /** 讀取清單失敗或期間權限改變時回傳對應結果，避免把不完整的清單當成「沒有重複」。 */
    private inline fun readList(access: DuplicateScanAccess, block: () -> Unit): DuplicateScanResult? {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            return accessProblem(access) ?: DuplicateScanResult.Failed
        }
        return accessProblem(access)
    }

    private fun accessProblem(expected: DuplicateScanAccess): DuplicateScanResult? {
        val now = source.access()
        return when {
            now.level == MediaAccessLevel.NONE -> DuplicateScanResult.PermissionDenied
            now != expected -> DuplicateScanResult.AccessChanged
            else -> null
        }
    }

    private companion object {
        const val READ_BUFFER_BYTES = 64 * 1024
        const val QUERY_BATCH_SIZE = 300

        const val COUNT_SCANNED = "scanned"
        const val COUNT_EMPTY = "empty_or_unknown_size"
        const val COUNT_UNREADABLE = "unreadable"
        const val COUNT_CHANGED = "changed"
    }
}

/** 直接讀取系統相片庫，與索引相同排除 GIF；部分授權時系統只會回傳使用者允許的照片。 */
class MediaStoreDuplicatePhotoSource(context: Context) : DuplicatePhotoSource {
    private val appContext = context.applicationContext

    override fun access(): DuplicateScanAccess = DuplicateScanAccess(
        level = MediaStoreScanner.resolveMediaAccessLevel(appContext),
        readsOriginalBytes = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_MEDIA_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    )

    override fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit) {
        query(STAMP_COLUMNS, NOT_GIF).use { cursor ->
            val readStamp = stampReader(cursor)
            while (cursor.moveToNext()) onStamp(readStamp())
        }
    }

    override fun loadPhotos(mediaIds: List<Long>): List<DuplicatePhoto> {
        if (mediaIds.isEmpty()) return emptyList()
        val selection = "$NOT_GIF AND ${MediaStore.Images.Media._ID} IN (${mediaIds.joinToString(",")})"
        return query(STAMP_COLUMNS + DETAIL_COLUMNS, selection).use { cursor ->
            val readStamp = stampReader(cursor)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            buildList {
                while (cursor.moveToNext()) {
                    val stamp = readStamp()
                    val taken = cursor.getLong(takenCol)
                    add(
                        DuplicatePhoto(
                            stamp = stamp,
                            displayName = cursor.getString(nameCol) ?: "IMG_${stamp.mediaId}",
                            bucketName = cursor.getString(bucketCol) ?: "其他",
                            dateTakenMillis = if (taken > 0L) taken else cursor.getLong(addedCol) * 1000L
                        )
                    )
                }
            }
        }
    }

    override fun openStream(mediaId: Long, originalBytes: Boolean): InputStream? {
        val uri = photoUri(mediaId)
        return appContext.contentResolver.openInputStream(
            if (originalBytes) MediaStore.setRequireOriginal(uri) else uri
        )
    }

    private fun query(columns: Array<String>, selection: String): Cursor =
        appContext.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            columns,
            selection,
            arrayOf("image/gif"),
            null
        ) ?: throw IllegalStateException("MediaStore returned no cursor")

    private fun stampReader(cursor: Cursor): () -> PhotoFileStamp {
        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
        val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
        val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
        val generationCol = cursor.getColumnIndex(GENERATION_COLUMN)
        return {
            PhotoFileStamp(
                mediaId = cursor.getLong(idCol),
                sizeBytes = cursor.getLong(sizeCol),
                dateModifiedSeconds = cursor.getLong(modifiedCol),
                generationModified = if (generationCol >= 0) cursor.getLong(generationCol) else 0L
            )
        }
    }

    companion object {
        /** 等同 MediaStore.MediaColumns.GENERATION_MODIFIED（API 30 起才有此欄位）。 */
        private const val GENERATION_COLUMN = "generation_modified"
        private const val NOT_GIF = "${MediaStore.Images.Media.MIME_TYPE} != ?"

        private val STAMP_COLUMNS: Array<String> = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.SIZE)
            add(MediaStore.Images.Media.DATE_MODIFIED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(GENERATION_COLUMN)
        }.toTypedArray()

        private val DETAIL_COLUMNS = arrayOf(
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED
        )

        fun photoUri(mediaId: Long): Uri =
            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
    }
}
