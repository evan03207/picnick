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
    version = 4,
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

        fun getInstance(context: Context): PicnickDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PicnickDatabase::class.java,
                    "picnick.db"
                )
                    .addMigrations(MIGRATION_3_4)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
