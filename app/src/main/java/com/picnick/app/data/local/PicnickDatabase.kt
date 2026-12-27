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
        EventLabelEntity::class
    ],
    version = 7,
    exportSchema = true
)
abstract class PicnickDatabase : RoomDatabase() {
    abstract fun photoDao(): PhotoDao
    abstract fun smartAlbumDao(): SmartAlbumDao
    abstract fun recentSearchDao(): RecentSearchDao
    abstract fun eventLabelDao(): EventLabelDao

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

        fun getInstance(context: Context): PicnickDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PicnickDatabase::class.java,
                    "picnick.db"
                )
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
