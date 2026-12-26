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
    version = 6,
    exportSchema = false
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

        fun getInstance(context: Context): PicnickDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PicnickDatabase::class.java,
                    "picnick.db"
                )
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
