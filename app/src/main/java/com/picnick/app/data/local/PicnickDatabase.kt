package com.picnick.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        PhotoEntity::class,
        PhotoFtsEntity::class,
        SmartAlbumEntity::class,
        RecentSearchEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class PicnickDatabase : RoomDatabase() {
    abstract fun photoDao(): PhotoDao
    abstract fun smartAlbumDao(): SmartAlbumDao
    abstract fun recentSearchDao(): RecentSearchDao

    companion object {
        @Volatile
        private var instance: PicnickDatabase? = null

        fun getInstance(context: Context): PicnickDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PicnickDatabase::class.java,
                    "picnick.db"
                ).fallbackToDestructiveMigration().build().also { instance = it }
            }
        }
    }
}
