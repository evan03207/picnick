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
        RecentSearchEntity::class
    ],
    version = 5,
    exportSchema = false
)
abstract class PicnickDatabase : RoomDatabase() {
    abstract fun photoDao(): PhotoDao
    abstract fun smartAlbumDao(): SmartAlbumDao
    abstract fun recentSearchDao(): RecentSearchDao

    companion object {
        @Volatile
        private var instance: PicnickDatabase? = null

        /** 移除未使用的 photos_fts 虛擬表，保留使用者所有照片索引、向量、收藏與智慧相簿 */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS photos_fts")
            }
        }

        /** 動態智慧相簿補齊 scopeName 與 bucketFilter 欄位，無損升級保留既有資料 */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE smart_albums ADD COLUMN scopeName TEXT NOT NULL DEFAULT 'ALL'")
                db.execSQL("ALTER TABLE smart_albums ADD COLUMN bucketFilter TEXT")
            }
        }

        fun getInstance(context: Context): PicnickDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PicnickDatabase::class.java,
                    "picnick.db"
                )
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
