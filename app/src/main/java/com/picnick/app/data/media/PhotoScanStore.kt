package com.picnick.app.data.media

import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import androidx.core.database.sqlite.transaction
import java.io.File
import java.nio.ByteBuffer

/** 掃描結束的原因；只有 [COMPLETED] 會取代先前的完成紀錄。 */
enum class ScanEnd { COMPLETED, PERMISSION_DENIED, ACCESS_CHANGED, FAILED, CANCELLED }

/** 重複與相似掃描結果的共通部分。 */
interface PhotoScanResult {
    val end: ScanEnd
}

internal data class SavedPhoto(val stamp: PhotoFileStamp, val sha256: String?)

/**
 * 完成紀錄，刻意不含檔名、相簿名、路徑、拍攝日期、位置或縮圖。
 * 因此不能直接顯示，必須先向系統重新查詢並核對檔案狀態。
 */
internal data class SavedScan(
    val access: DuplicateScanAccess,
    val counts: Map<String, Int>,
    val groups: List<List<SavedPhoto>>,
    val completedAtMillis: Long
) {
    fun count(name: String): Int = counts[name] ?: 0
}

/** 一張已看過的照片；[grouped] 為 null 表示細節不足，不參與比對。 */
internal class PhotoFeatureRecord(val stamp: PhotoFileStamp, val grouped: GroupedPhoto?)

/** 掃描中途的進度，讓中斷後不必從頭計算。 */
internal interface PhotoScanCheckpoint {
    /** 這次掃描開始時的存取權；與目前不同時進度不可沿用。null 表示由掃描自行取得。 */
    val access: DuplicateScanAccess?

    /** 只回傳檔案狀態與 [current] 相同的雜湊，其餘舊紀錄一併清除。 */
    fun restoreHashes(current: Collection<PhotoFileStamp>): Map<Long, String>

    fun recordHash(stamp: PhotoFileStamp, sha256: String)

    /**
     * 只回傳檔案狀態與 [current] 相同的特徵，其餘舊紀錄一併清除。
     * 不清除的話，照片日後再次可見時會回到原組，但組內可能已有沒跟它比對過的新成員。
     */
    fun restoreFeatures(current: Collection<PhotoFileStamp>): List<PhotoFeatureRecord>

    fun recordFeature(record: PhotoFeatureRecord)

    /** 不留任何進度。 */
    object None : PhotoScanCheckpoint {
        override val access: DuplicateScanAccess? = null
        override fun restoreHashes(current: Collection<PhotoFileStamp>): Map<Long, String> = emptyMap()
        override fun recordHash(stamp: PhotoFileStamp, sha256: String) = Unit
        override fun restoreFeatures(current: Collection<PhotoFileStamp>): List<PhotoFeatureRecord> = emptyList()
        override fun recordFeature(record: PhotoFeatureRecord) = Unit
    }
}

/** 一次已要求、尚未結束的掃描。 */
internal class ScanRequest(
    val id: Long,
    val access: DuplicateScanAccess,
    /** 連續多次中斷都沒有新進度，可能有照片會讓程序當掉，不應再自動重跑。 */
    val stalled: Boolean
)

/**
 * 單一掃描種類的本機紀錄：進行中的要求、檢查點與最近一次完成紀錄。
 *
 * 獨立於 Room 索引，應放在不備份的私有目錄；只含照片 ID、檔案狀態、雜湊與小型特徵。
 * 每次寫入都核對要求編號，已取消或過期的背景工作無法再寫入任何內容。
 * 讀寫失敗時拋出 [SQLException]，由呼叫端當成掃描失敗處理。
 */
internal class PhotoScanStore(
    private val file: File,
    private val batchSize: Int = CHECKPOINT_BATCH_SIZE
) {
    /** 開始新的要求並回傳編號；已有進行中的要求時回傳 null。 */
    fun begin(access: DuplicateScanAccess): Long? = withDb { db ->
        if (activeRequest(db) != null) return@withDb null
        // 上次因讀取失敗而結束時會留下進度；存取權相同才接續
        if (readAccess(db, META_REQUEST_ACCESS) != access) clearProgress(db)
        val id = (readMeta(db, META_LAST_REQUEST)?.toLongOrNull() ?: 0L) + 1L
        writeMeta(db, META_LAST_REQUEST, id.toString())
        writeMeta(db, META_ACTIVE_REQUEST, id.toString())
        writeMeta(db, META_REQUEST_ACCESS, encodeAccess(access))
        writeMeta(db, META_STALLED_RUNS, "0")
        id
    }

    fun activeRequest(): Long? = withDb { db -> activeRequest(db) }

    fun lastEnd(): ScanEnd? = withDb { db ->
        val name = readMeta(db, META_LAST_END)
        ScanEnd.entries.firstOrNull { it.name == name }
    }

    /** 背景工作每次啟動時呼叫；沒有進行中的要求時回傳 null。 */
    fun startRun(): ScanRequest? = withDb { db ->
        val id = activeRequest(db) ?: return@withDb null
        val stalledRuns = readMeta(db, META_STALLED_RUNS)?.toIntOrNull() ?: 0
        writeMeta(db, META_STALLED_RUNS, (stalledRuns + 1).toString())
        ScanRequest(
            id = id,
            access = readAccess(db, META_REQUEST_ACCESS) ?: DuplicateScanAccess(MediaAccessLevel.NONE, false),
            stalled = stalledRuns >= MAX_STALLED_RUNS
        )
    }

    /** 結束要求；[saved] 有值時才取代完成紀錄。要求已取消或被取代時不做任何事並回傳 false。 */
    fun finish(requestId: Long, end: ScanEnd, saved: SavedScan? = null, keepProgress: Boolean = false): Boolean =
        withDb { db ->
            if (activeRequest(db) != requestId) return@withDb false
            if (saved != null) replaceSaved(db, saved)
            if (!keepProgress) clearProgress(db)
            endRequest(db, end)
            true
        }

    /** 清除進度但保留完成紀錄；沒有進行中的要求時回傳 false。 */
    fun cancel(): Boolean = withDb { db ->
        if (activeRequest(db) == null) return@withDb false
        clearProgress(db)
        endRequest(db, ScanEnd.CANCELLED)
        true
    }

    fun loadSaved(): SavedScan? = withDb { db ->
        val access = readAccess(db, META_SAVED_ACCESS) ?: return@withDb null
        val counts = HashMap<String, Int>()
        db.rawQuery("SELECT name, value FROM saved_counts", null).use { c ->
            while (c.moveToNext()) counts[c.getString(0)] = c.getInt(1)
        }
        val groups = LinkedHashMap<Int, MutableList<SavedPhoto>>()
        db.rawQuery(
            "SELECT media_id, size, modified, generation, group_no, sha256 FROM saved_photos ORDER BY position",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val photo = SavedPhoto(c.stamp(), if (c.isNull(5)) null else c.getString(5))
                groups.getOrPut(c.getInt(4)) { mutableListOf() }.add(photo)
            }
        }
        SavedScan(access, counts, groups.values.toList(), readMeta(db, META_SAVED_AT)?.toLongOrNull() ?: 0L)
    }

    fun checkpoint(request: ScanRequest): Checkpoint = Checkpoint(request)

    /** 分批寫入；程序突然結束時最多重算最後一批。只能由執行該要求的掃描依序使用。 */
    inner class Checkpoint(private val request: ScanRequest) : PhotoScanCheckpoint {
        private val hashes = ArrayList<SavedPhoto>()
        private val features = ArrayList<PhotoFeatureRecord>()

        override val access: DuplicateScanAccess = request.access

        override fun restoreHashes(current: Collection<PhotoFileStamp>): Map<Long, String> = withDb { db ->
            if (activeRequest(db) != request.id) return@withDb emptyMap()
            restore(db, "photo_hashes", "sha256", current) { c, stamp -> stamp.mediaId to c.getString(4) }.toMap()
        }

        override fun recordHash(stamp: PhotoFileStamp, sha256: String) {
            hashes.add(SavedPhoto(stamp, sha256))
            if (hashes.size >= batchSize) flush()
        }

        override fun restoreFeatures(current: Collection<PhotoFileStamp>): List<PhotoFeatureRecord> = withDb { db ->
            if (activeRequest(db) != request.id) return@withDb emptyList()
            restore(db, "photo_features", "group_key, limited, fingerprint", current) { c, stamp ->
                if (c.isNull(4)) {
                    PhotoFeatureRecord(stamp, null)
                } else {
                    decodeFingerprint(c.getBlob(6))?.let { fingerprint ->
                        PhotoFeatureRecord(stamp, GroupedPhoto(fingerprint, c.getLong(4), c.getInt(5) != 0))
                    }
                }
            }
        }

        override fun recordFeature(record: PhotoFeatureRecord) {
            features.add(record)
            if (features.size >= batchSize) flush()
        }

        fun flush() {
            if (hashes.isEmpty() && features.isEmpty()) return
            try {
                withDb { db ->
                    if (activeRequest(db) == request.id) {
                        insertHashes(db, hashes)
                        insertFeatures(db, features)
                        writeMeta(db, META_STALLED_RUNS, "0")
                    }
                }
            } catch (_: SQLException) {
                // 存不下進度只代表中斷後要重算這一批；無法保存最後結果時才算掃描失敗
            }
            hashes.clear()
            features.clear()
        }
    }

    private fun <T : Any> restore(
        db: SQLiteDatabase,
        table: String,
        columns: String,
        current: Collection<PhotoFileStamp>,
        read: (Cursor, PhotoFileStamp) -> T?
    ): List<T> {
        val currentById = current.associateBy { it.mediaId }
        val restored = ArrayList<T>()
        val stale = ArrayList<Long>()
        db.rawQuery("SELECT media_id, size, modified, generation, $columns FROM $table", null).use { c ->
            while (c.moveToNext()) {
                val stamp = c.stamp()
                val record = if (currentById[stamp.mediaId] == stamp) read(c, stamp) else null
                if (record != null) restored.add(record) else stale.add(stamp.mediaId)
            }
        }
        db.compileStatement("DELETE FROM $table WHERE media_id = ?").use { statement ->
            stale.forEach { mediaId ->
                statement.bindLong(1, mediaId)
                statement.executeUpdateDelete()
            }
        }
        return restored
    }

    private fun insertHashes(db: SQLiteDatabase, records: List<SavedPhoto>) {
        db.compileStatement(
            "INSERT OR REPLACE INTO photo_hashes (media_id, size, modified, generation, sha256) VALUES (?, ?, ?, ?, ?)"
        ).use { statement ->
            records.forEach { record ->
                statement.bindStamp(record.stamp)
                statement.bindTextOrNull(5, record.sha256)
                statement.executeInsert()
            }
        }
    }

    private fun insertFeatures(db: SQLiteDatabase, records: List<PhotoFeatureRecord>) {
        db.compileStatement(
            """
            INSERT OR REPLACE INTO photo_features
                (media_id, size, modified, generation, group_key, limited, fingerprint)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { statement ->
            records.forEach { record ->
                statement.bindStamp(record.stamp)
                val grouped = record.grouped
                if (grouped == null) {
                    statement.bindNull(5)
                    statement.bindLong(6, 0L)
                    statement.bindNull(7)
                } else {
                    statement.bindLong(5, grouped.groupKey)
                    statement.bindLong(6, if (grouped.limited) 1L else 0L)
                    statement.bindBlob(7, encodeFingerprint(grouped.fingerprint))
                }
                statement.executeInsert()
            }
        }
    }

    private fun replaceSaved(db: SQLiteDatabase, saved: SavedScan) {
        db.execSQL("DELETE FROM saved_photos")
        db.execSQL("DELETE FROM saved_counts")
        db.compileStatement(
            """
            INSERT INTO saved_photos (media_id, size, modified, generation, group_no, position, sha256)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { statement ->
            var position = 0L
            saved.groups.forEachIndexed { groupNumber, group ->
                group.forEach { photo ->
                    statement.bindStamp(photo.stamp)
                    statement.bindLong(5, groupNumber.toLong())
                    statement.bindLong(6, position++)
                    statement.bindTextOrNull(7, photo.sha256)
                    statement.executeInsert()
                }
            }
        }
        saved.counts.forEach { (name, value) ->
            db.execSQL("INSERT INTO saved_counts (name, value) VALUES (?, ?)", arrayOf<Any>(name, value))
        }
        writeMeta(db, META_SAVED_ACCESS, encodeAccess(saved.access))
        writeMeta(db, META_SAVED_AT, saved.completedAtMillis.toString())
    }

    private fun clearProgress(db: SQLiteDatabase) {
        db.execSQL("DELETE FROM photo_hashes")
        db.execSQL("DELETE FROM photo_features")
    }

    private fun endRequest(db: SQLiteDatabase, end: ScanEnd) {
        db.execSQL("DELETE FROM meta WHERE name = ?", arrayOf<Any>(META_ACTIVE_REQUEST))
        writeMeta(db, META_LAST_END, end.name)
    }

    private fun activeRequest(db: SQLiteDatabase): Long? = readMeta(db, META_ACTIVE_REQUEST)?.toLongOrNull()

    private fun readMeta(db: SQLiteDatabase, name: String): String? =
        db.rawQuery("SELECT value FROM meta WHERE name = ?", arrayOf(name)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun writeMeta(db: SQLiteDatabase, name: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO meta (name, value) VALUES (?, ?)", arrayOf<Any>(name, value))
    }

    private fun readAccess(db: SQLiteDatabase, name: String): DuplicateScanAccess? {
        val value = readMeta(db, name) ?: return null
        val level = MediaAccessLevel.entries.firstOrNull { it.name == value.substringBefore(':') } ?: return null
        return DuplicateScanAccess(level, readsOriginalBytes = value.substringAfter(':') == ORIGINAL)
    }

    private fun encodeAccess(access: DuplicateScanAccess): String =
        "${access.level.name}:${if (access.readsOriginalBytes) ORIGINAL else MASKED}"

    private fun encodeFingerprint(fingerprint: PhotoFingerprint): ByteArray {
        val buffer = ByteBuffer.allocate(FINGERPRINT_BYTES)
        buffer.putFloat(fingerprint.logAspect)
        buffer.putLong(fingerprint.fullHash)
        fingerprint.cropHashes.forEach { buffer.putLong(it) }
        return buffer.array()
    }

    /** 長度不符時回傳 null，該照片會重新讀取。 */
    private fun decodeFingerprint(bytes: ByteArray?): PhotoFingerprint? {
        if (bytes == null || bytes.size != FINGERPRINT_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes)
        return PhotoFingerprint(
            logAspect = buffer.getFloat(),
            fullHash = buffer.getLong(),
            cropHashes = LongArray(CROP_WINDOWS.size) { buffer.getLong() }
        )
    }

    private fun Cursor.stamp() = PhotoFileStamp(getLong(0), getLong(1), getLong(2), getLong(3))

    private fun SQLiteStatement.bindStamp(stamp: PhotoFileStamp) {
        bindLong(1, stamp.mediaId)
        bindLong(2, stamp.sizeBytes)
        bindLong(3, stamp.dateModifiedSeconds)
        bindLong(4, stamp.generationModified)
    }

    private fun SQLiteStatement.bindTextOrNull(index: Int, value: String?) {
        if (value == null) bindNull(index) else bindString(index, value)
    }

    /** 每次操作都在程序共用鎖內開檔、以單一交易執行後關檔，不長期持有連線。 */
    private fun <T> withDb(block: (SQLiteDatabase) -> T): T = synchronized(processLock) {
        open().use { db -> db.transaction { block(db) } }
    }

    private fun open(): SQLiteDatabase {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            if (db.version != FORMAT_VERSION) {
                db.transaction {
                    TABLES.forEach { (name, columns) ->
                        db.execSQL("DROP TABLE IF EXISTS $name")
                        db.execSQL("CREATE TABLE $name ($columns)")
                    }
                    db.version = FORMAT_VERSION
                }
            }
        } catch (e: SQLException) {
            db.close()
            throw e
        }
        return db
    }

    private companion object {
        /** 紀錄格式、特徵算法或相似規則改變時必須遞增，舊紀錄會整份清除。 */
        const val FORMAT_VERSION = 1

        const val CHECKPOINT_BATCH_SIZE = 20
        const val MAX_STALLED_RUNS = 5

        const val META_ACTIVE_REQUEST = "active_request"
        const val META_LAST_REQUEST = "last_request"
        const val META_REQUEST_ACCESS = "request_access"
        const val META_STALLED_RUNS = "stalled_runs"
        const val META_LAST_END = "last_end"
        const val META_SAVED_ACCESS = "saved_access"
        const val META_SAVED_AT = "saved_at"

        const val ORIGINAL = "original"
        const val MASKED = "masked"

        val FINGERPRINT_BYTES = Float.SIZE_BYTES + Long.SIZE_BYTES * (1 + CROP_WINDOWS.size)

        const val STAMP_COLUMNS = "size INTEGER NOT NULL, modified INTEGER NOT NULL, generation INTEGER NOT NULL"
        val TABLES = listOf(
            "meta" to "name TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL",
            "photo_hashes" to "media_id INTEGER NOT NULL PRIMARY KEY, $STAMP_COLUMNS, sha256 TEXT NOT NULL",
            "photo_features" to "media_id INTEGER NOT NULL PRIMARY KEY, $STAMP_COLUMNS, " +
                "group_key INTEGER, limited INTEGER NOT NULL, fingerprint BLOB",
            "saved_counts" to "name TEXT NOT NULL PRIMARY KEY, value INTEGER NOT NULL",
            "saved_photos" to "position INTEGER NOT NULL PRIMARY KEY, group_no INTEGER NOT NULL, " +
                "media_id INTEGER NOT NULL, $STAMP_COLUMNS, sha256 TEXT"
        )

        /** 畫面與背景工作可能各自開檔，須共用同一把鎖。 */
        val processLock = Any()
    }
}
