package com.picnick.app.data.geo

import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoGpsRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** 一張照片的確切內容身分：ID 重用會換 mediaInstanceId，內容改寫會遞增 contentVersion。 */
data class PhotoIdentity(
    val mediaId: Long,
    val mediaInstanceId: Long,
    val contentVersion: Long
)

internal fun PhotoGpsRow.identity() = PhotoIdentity(mediaId, mediaInstanceId, contentVersion)

/** 排除超出範圍，以及相機未定位時寫入的 0,0。 */
internal fun PhotoGpsRow.hasValidGps(): Boolean =
    latitude in -90.0..90.0 && longitude in -180.0..180.0 && !(latitude == 0.0 && longitude == 0.0)

/** 目前可見且具有效 GPS 的照片身分。 */
internal suspend fun PhotoDao.getVisibleValidGpsIdentities(): Set<PhotoIdentity> =
    getPhotosWithGpsLite().filter { it.hasValidGps() }.mapTo(HashSet()) { it.identity() }

/** 首次啟用本紀錄時，對既有照片的處理狀態。 */
enum class OldPhotosState(internal val code: Long) {
    /** 沒有舊照片（全新安裝，或舊索引沒有任何有效 GPS）。 */
    NONE(0L),

    /** 有舊照片，使用者尚未回答。 */
    UNANSWERED(1L),

    /** 使用者表示舊照片已處理：只免提示，不算解析成功。 */
    DECLARED_HANDLED(2L),

    /** 使用者已同意送出包含舊照片的批次，未成功者照一般待處理計算。 */
    RECHECKED(3L);

    internal companion object {
        fun fromCode(code: Long?): OldPhotosState = entries.firstOrNull { it.code == code } ?: NONE
    }
}

data class PlaceResolutionRecords(
    val succeeded: Set<PhotoIdentity>,
    val snoozed: Set<PhotoIdentity>,
    val oldPhotos: Set<PhotoIdentity>,
    val oldPhotosState: OldPhotosState,
    /** 曾啟動過解析批次，或使用者表示舊照片已處理。 */
    val hasHistory: Boolean
)

/**
 * 逐張記錄精準地點解析的進度，獨立於 Room 索引，存放在不備份的私有目錄。
 *
 * 只寫入照片身分與狀態，不含座標、地名、檔名或路徑。
 * 讀寫失敗時一律回報「沒有紀錄」，不會被當成解析成功，也不影響照片索引。
 */
class PlaceResolutionStore(
    private val context: Context,
    private val photoDao: PhotoDao
) {
    /**
     * 首次使用時記下當時可見的有效 GPS 舊照片。必須在相片同步之前呼叫，否則新照片會混入舊集合。
     * 前景與背景可同時呼叫：後到者會等先到者寫完才開始同步。
     *
     * 寫入失敗時回傳 false，呼叫端仍可照常同步；之後重試只會寫入首次嘗試時的舊集合，
     * 不會把這段期間新增的照片算進去。
     */
    suspend fun ensureInitialized(): Boolean = withContext(Dispatchers.IO) {
        processLock.withLock {
            val saved = try {
                open().use { db -> initializeIfNeeded(db) }
                true
            } catch (_: SQLException) {
                // 可能連開檔都失敗；呼叫端接著就會同步，必須現在記下舊集合
                captureOldPhotos()
                false
            }
            markFirstAttempt()
            saved
        }
    }

    private suspend fun initializeIfNeeded(db: SQLiteDatabase) {
        if (readMeta(db, META_INITIALIZED) != 1L) {
            val oldPhotos = captureOldPhotos()
            db.inTransaction {
                // 讀取舊照片期間可能已由其他連線完成初始化，不可再覆寫
                if (readMeta(db, META_INITIALIZED) != 1L) {
                    insertAll(db, oldPhotos, KIND_OLD)
                    val state = if (oldPhotos.isEmpty()) OldPhotosState.NONE else OldPhotosState.UNANSWERED
                    writeMeta(db, META_OLD_PHOTOS_STATE, state.code)
                    writeMeta(db, META_INITIALIZED, 1L)
                }
            }
        }
        unsavedOldPhotos = null
    }

    /**
     * 首次嘗試時的舊照片。已嘗試過但程序重啟後找不到當時的集合時，無從分辨新舊，
     * 一律不當舊照片：寧可照一般待處理再詢問，也不讓「已處理」略過使用者沒看過的新照片。
     */
    private suspend fun captureOldPhotos(): Set<PhotoIdentity> {
        unsavedOldPhotos?.let { return it }
        val oldPhotos = if (firstAttemptMarker().exists()) {
            emptySet()
        } else {
            try {
                photoDao.getVisibleValidGpsIdentities()
            } catch (_: SQLException) {
                emptySet()
            }
        }
        unsavedOldPhotos = oldPhotos
        return oldPhotos
    }

    /** 空檔標記，不含任何照片資訊；資料庫寫入失敗、損毀或被重建時仍能得知已不是首次。 */
    private fun markFirstAttempt() {
        try {
            firstAttemptMarker().createNewFile()
        } catch (_: IOException) {
            // 建立不了時，本次程序仍有 unsavedOldPhotos；下次呼叫會再試
        }
    }

    private fun firstAttemptMarker() = File(context.noBackupFilesDir, FIRST_ATTEMPT_MARKER)

    /** 尚未初始化或無法讀取時為 null。 */
    suspend fun read(): PlaceResolutionRecords? = withDb(fallback = null) { db ->
        if (readMeta(db, META_INITIALIZED) != 1L) return@withDb null
        val byKind = HashMap<Int, HashSet<PhotoIdentity>>()
        db.rawQuery("SELECT media_id, instance_id, content_version, kind FROM photo_records", null).use { c ->
            while (c.moveToNext()) {
                byKind.getOrPut(c.getInt(3)) { HashSet() }
                    .add(PhotoIdentity(c.getLong(0), c.getLong(1), c.getLong(2)))
            }
        }
        PlaceResolutionRecords(
            succeeded = byKind[KIND_SUCCEEDED].orEmpty(),
            snoozed = byKind[KIND_SNOOZED].orEmpty(),
            oldPhotos = byKind[KIND_OLD].orEmpty(),
            oldPhotosState = OldPhotosState.fromCode(readMeta(db, META_OLD_PHOTOS_STATE)),
            hasHistory = readMeta(db, META_HAS_HISTORY) == 1L
        )
    }

    suspend fun hasSnoozed(): Boolean = withDb(fallback = false) { db ->
        db.rawQuery("SELECT 1 FROM photo_records WHERE kind = $KIND_SNOOZED LIMIT 1", null).use { it.moveToFirst() }
    }

    /** 批次開始：使用者已對這批照片採取行動，先前的「稍後」不再適用，失敗或取消的剩餘照片可再提醒。 */
    suspend fun beginBatch(photos: Collection<PhotoIdentity>, includesOldPhotos: Boolean) =
        withDb(fallback = Unit) { db ->
            // 先前初始化失敗時在此補上，否則「重新核對」的回答無處可記，之後會重複詢問
            initializeIfNeeded(db)
            db.inTransaction {
                writeMeta(db, META_HAS_HISTORY, 1L)
                if (includesOldPhotos &&
                    readMeta(db, META_OLD_PHOTOS_STATE) == OldPhotosState.UNANSWERED.code
                ) {
                    writeMeta(db, META_OLD_PHOTOS_STATE, OldPhotosState.RECHECKED.code)
                }
                photos.forEach { photo ->
                    db.execSQL(
                        "DELETE FROM photo_records WHERE media_id = ? AND instance_id = ? AND content_version = ? AND kind = $KIND_SNOOZED",
                        photo.bindArgs()
                    )
                }
            }
        }

    /** 逐張立即寫入，批次中斷時已成功的不會遺失；同時清掉這個 ID 已失效的舊身分。 */
    suspend fun recordSuccess(photo: PhotoIdentity) = withDb(fallback = Unit) { db ->
        db.inTransaction {
            db.execSQL(
                """
                DELETE FROM photo_records
                WHERE media_id = ?
                  AND (kind = $KIND_SNOOZED OR NOT (instance_id = ? AND content_version = ?))
                """.trimIndent(),
                photo.bindArgs()
            )
            insertAll(db, listOf(photo), KIND_SUCCEEDED)
        }
    }

    /** 記下使用者按「稍後」時實際看到的那批照片。 */
    suspend fun snooze(photos: Collection<PhotoIdentity>) = withDb(fallback = Unit) { db ->
        db.inTransaction { insertAll(db, photos, KIND_SNOOZED) }
    }

    suspend fun clearSnoozed() = withDb(fallback = Unit) { db ->
        db.execSQL("DELETE FROM photo_records WHERE kind = $KIND_SNOOZED")
    }

    suspend fun declareOldPhotosHandled() = withDb(fallback = Unit) { db ->
        db.inTransaction {
            if (readMeta(db, META_OLD_PHOTOS_STATE) == OldPhotosState.UNANSWERED.code) {
                writeMeta(db, META_OLD_PHOTOS_STATE, OldPhotosState.DECLARED_HANDLED.code)
                writeMeta(db, META_HAS_HISTORY, 1L)
            }
        }
    }

    /** 每次操作都在程序共用鎖內開檔並於結束、失敗或取消時關檔，不長期持有連線。 */
    private suspend fun <T> withDb(fallback: T, block: suspend (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) {
            processLock.withLock {
                try {
                    open().use { db -> block(db) }
                } catch (_: SQLException) {
                    fallback
                }
            }
        }

    private fun open(): SQLiteDatabase {
        val db = SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, FILE_NAME), null)
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS meta (name TEXT NOT NULL PRIMARY KEY, value INTEGER NOT NULL)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS photo_records (
                    media_id INTEGER NOT NULL,
                    instance_id INTEGER NOT NULL,
                    content_version INTEGER NOT NULL,
                    kind INTEGER NOT NULL,
                    PRIMARY KEY (media_id, instance_id, content_version, kind)
                ) WITHOUT ROWID
                """.trimIndent()
            )
        } catch (e: SQLException) {
            db.close()
            throw e
        }
        return db
    }

    private fun insertAll(db: SQLiteDatabase, photos: Collection<PhotoIdentity>, kind: Int) {
        db.compileStatement(
            "INSERT OR IGNORE INTO photo_records (media_id, instance_id, content_version, kind) VALUES (?, ?, ?, $kind)"
        ).use { statement ->
            photos.forEach { photo ->
                statement.bindLong(1, photo.mediaId)
                statement.bindLong(2, photo.mediaInstanceId)
                statement.bindLong(3, photo.contentVersion)
                statement.executeInsert()
            }
        }
    }

    private fun readMeta(db: SQLiteDatabase, name: String): Long? =
        db.rawQuery("SELECT value FROM meta WHERE name = ?", arrayOf(name)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else null
        }

    private fun writeMeta(db: SQLiteDatabase, name: String, value: Long) {
        db.execSQL("INSERT OR REPLACE INTO meta (name, value) VALUES (?, ?)", arrayOf<Any>(name, value))
    }

    private fun PhotoIdentity.bindArgs(): Array<Any> = arrayOf(mediaId, mediaInstanceId, contentVersion)

    private inline fun SQLiteDatabase.inTransaction(body: () -> Unit) {
        beginTransaction()
        try {
            body()
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }

    internal companion object {
        const val FILE_NAME = "place_resolution.db"
        const val FIRST_ATTEMPT_MARKER = "place_resolution.attempted"

        /** ViewModel 與背景 Worker 各自建立實例，須共用同一把鎖。 */
        private val processLock = Mutex()

        /** 首次嘗試時讀到、尚未成功寫入的舊照片；由 [processLock] 保護，寫入後清空。 */
        private var unsavedOldPhotos: Set<PhotoIdentity>? = null

        private const val KIND_SUCCEEDED = 1
        private const val KIND_SNOOZED = 2
        private const val KIND_OLD = 3
        private const val META_INITIALIZED = "initialized"
        private const val META_OLD_PHOTOS_STATE = "old_photos_state"
        private const val META_HAS_HISTORY = "has_history"
    }
}
