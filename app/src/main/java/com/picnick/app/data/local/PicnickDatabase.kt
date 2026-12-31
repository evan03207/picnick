package com.picnick.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        PhotoEntity::class,
        SmartAlbumEntity::class,
        RecentSearchEntity::class,
        EventLabelEntity::class,
        ClutterDismissalEntity::class,
        SyncMetadataEntity::class
    ],
    version = 12,
    exportSchema = true
)
abstract class PicnickDatabase : RoomDatabase() {
    abstract fun photoDao(): PhotoDao
    abstract fun smartAlbumDao(): SmartAlbumDao
    abstract fun recentSearchDao(): RecentSearchDao
    abstract fun eventLabelDao(): EventLabelDao
    abstract fun clutterDismissalDao(): ClutterDismissalDao

    companion object {
        @Volatile
        private var instance: PicnickDatabase? = null

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS photos_fts")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE smart_albums ADD COLUMN scopeName TEXT NOT NULL DEFAULT 'ALL'")
                db.execSQL("ALTER TABLE smart_albums ADD COLUMN bucketFilter TEXT")
            }
        }

        /** 新增離線事件膠囊自訂命名表，保留既有全部照片索引與收藏 */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS event_labels (
                        eventKey TEXT NOT NULL PRIMARY KEY,
                        customTitle TEXT NOT NULL,
                        startMillis INTEGER NOT NULL,
                        endMillis INTEGER NOT NULL,
                        updatedAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /** 新增照片來源分類（相機實拍 / 下載存圖 / 螢幕截圖）與智慧相簿來源篩選 */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN sourceType TEXT NOT NULL DEFAULT 'camera'")
                db.execSQL(
                    """
                    UPDATE photos SET sourceType = CASE
                        WHEN isScreenshot = 1 THEN 'screenshot'
                        WHEN lower(bucketName) IN ('download', 'downloads', 'chrome', 'line', 'telegram', 'whatsapp', 'messenger', 'facebook', 'instagram', 'wechat', 'twitter', 'pixiv', 'reddit', 'saved pictures', '下載')
                          OR lower(bucketName) LIKE '%download%'
                          OR lower(bucketName) LIKE '%line%'
                          OR lower(bucketName) LIKE '%telegram%'
                          OR lower(bucketName) LIKE '%whatsapp%'
                          OR lower(bucketName) LIKE '%instagram%'
                          OR lower(bucketName) LIKE '%facebook%'
                          OR lower(bucketName) LIKE '%wechat%'
                          OR lower(bucketName) LIKE '%chrome%'
                        THEN 'downloaded'
                        ELSE 'camera'
                    END
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_photos_sourceType ON photos (sourceType)")
                db.execSQL("ALTER TABLE smart_albums ADD COLUMN sourceFilter TEXT")
                db.execSQL("UPDATE smart_albums SET sourceFilter = 'screenshot' WHERE onlyScreenshots = 1")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN fileSizeBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE photos ADD COLUMN manualCategoryKey TEXT")
                db.execSQL("ALTER TABLE photos ADD COLUMN faceCount INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE photos ADD COLUMN qualityScore REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE photos ADD COLUMN blurScore REAL NOT NULL DEFAULT -1.0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_photos_isFavorite ON photos (isFavorite)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_photos_manualCategoryKey ON photos (manualCategoryKey)")
                db.execSQL("ALTER TABLE smart_albums ADD COLUMN onlyFavorites INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE smart_albums ADD COLUMN categoryFilter TEXT")
                db.execSQL("ALTER TABLE event_labels ADD COLUMN coverUri TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS clutter_dismissals (
                        mediaId INTEGER NOT NULL PRIMARY KEY,
                        reasonKey TEXT NOT NULL,
                        dismissedAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /** 新增授權可見性欄位 isVisible，確保縮小授權範圍時只隱藏而不刪除使用者的收藏與手動分類 */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN isVisible INTEGER NOT NULL DEFAULT 1")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_photos_isVisible ON photos (isVisible)")
            }
        }

        /** 新增內容版本號 contentVersion 與同步狀態表 sync_metadata，封住同秒覆寫與冷啟動未確認授權窗口 */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN contentVersion INTEGER NOT NULL DEFAULT 1")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS sync_metadata (
                        id INTEGER NOT NULL PRIMARY KEY,
                        lastConfirmedAccessLevel TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /** QA-38：新增跨刪除重建不重用的媒體實例身分 mediaInstanceId 與 sync_metadata.nextInstanceId */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN mediaInstanceId INTEGER NOT NULL DEFAULT 1")
                db.execSQL("UPDATE photos SET mediaInstanceId = (SELECT COUNT(*) FROM photos p2 WHERE p2.mediaId <= photos.mediaId)")
                db.execSQL("ALTER TABLE sync_metadata ADD COLUMN nextInstanceId INTEGER NOT NULL DEFAULT 1")
                db.execSQL("INSERT OR IGNORE INTO sync_metadata (id, lastConfirmedAccessLevel, nextInstanceId) VALUES (1, '', 1)")
                db.execSQL("UPDATE sync_metadata SET nextInstanceId = MAX(nextInstanceId, COALESCE((SELECT MAX(mediaInstanceId) FROM photos), 0) + 1) WHERE id = 1")
            }
        }

        /** F-078：新增可靠的本機來源 App 欄位，供螢幕截圖與下載／存圖虛擬相簿分組 */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN sourceApp TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_photos_sourceApp ON photos (sourceApp)")
            }
        }

        fun getInstance(context: Context): PicnickDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PicnickDatabase::class.java,
                    "picnick.db"
                )
                    .addMigrations(
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12
                    )
                    .build()
                    .also { instance = it }
            }
        }
    }
}
