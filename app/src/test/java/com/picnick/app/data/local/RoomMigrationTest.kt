package com.picnick.app.data.local

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomMigrationTest {

    private lateinit var context: Context
    private val createdDbNames = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        for (name in createdDbNames) {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migration6To7_directMigratePreservesIndexesMatchesSchema7AndBackfillsRows() {
        val dbName = "picnick_direct_6to7_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        val helper = createV6Helper(dbName)
        try {
            val db = helper.writableDatabase
            seedV6Rows(db)

            PicnickDatabase.MIGRATION_6_7.migrate(db)

            val expectedIndexNames = extractPhotoIndexNames(loadSchema(7))
            assertEquals(7, expectedIndexNames.size)

            val actualIndexNames = queryPhotoIndexNames(db)
            assertEquals(expectedIndexNames, actualIndexNames)

            val photoSources = queryPhotoSourceTypes(db)
            assertEquals("camera", photoSources[1L])
            assertEquals("downloaded", photoSources[2L])
            assertEquals("downloaded", photoSources[3L])
            assertEquals("screenshot", photoSources[4L])

            val albumFilters = queryAlbumSourceFilters(db)
            assertEquals("screenshot", albumFilters[10L])
            assertNull(albumFilters[11L])
            assertTrue(albumFilters.containsKey(11L))
        } finally {
            helper.close()
        }
    }

    @Test
    fun migration7To8_directMigratePreservesAll9IndexesAndDefaults() {
        val dbName = "picnick_direct_7to8_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        val helper = createV7Helper(dbName)
        try {
            val db = helper.writableDatabase
            seedV7Rows(db)

            PicnickDatabase.MIGRATION_7_8.migrate(db)

            val expectedIndexNames = extractPhotoIndexNames(loadSchema(8))
            assertEquals(9, expectedIndexNames.size)
            assertEquals(
                setOf(
                    "index_photos_dateTakenMillis",
                    "index_photos_bucketName",
                    "index_photos_categoryKey",
                    "index_photos_indexedAtMillis",
                    "index_photos_embeddingVersion",
                    "index_photos_cityName",
                    "index_photos_sourceType",
                    "index_photos_isFavorite",
                    "index_photos_manualCategoryKey"
                ),
                expectedIndexNames
            )

            val actualIndexNames = queryPhotoIndexNames(db)
            assertEquals(expectedIndexNames, actualIndexNames)

            db.query(
                "SELECT fileSizeBytes, manualCategoryKey, faceCount, qualityScore, blurScore FROM photos WHERE mediaId = 1"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0L, cursor.getLong(0))
                assertTrue(cursor.isNull(1))
                assertEquals(-1, cursor.getInt(2))
                assertEquals(0f, cursor.getFloat(3), 0.0001f)
                assertEquals(-1f, cursor.getFloat(4), 0.0001f)
            }

            db.query("SELECT onlyFavorites, categoryFilter FROM smart_albums WHERE id = 10").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
                assertTrue(cursor.isNull(1))
            }

            db.query("SELECT coverUri FROM event_labels WHERE eventKey = 'ev_1'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.isNull(0))
            }

            db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'clutter_dismissals'").use { cursor ->
                assertTrue(cursor.moveToFirst())
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun migration7To8_roomV8ValidationPassesAgainstSchema8() = runTest {
        val dbName = "picnick_room_7to8_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        val helper = createV7Helper(dbName)
        seedV7Rows(helper.writableDatabase)
        helper.close()

        val roomDb = Room.databaseBuilder(context, PicnickDatabase::class.java, dbName)
            .addMigrations(
                PicnickDatabase.MIGRATION_7_8,
                PicnickDatabase.MIGRATION_8_9,
                PicnickDatabase.MIGRATION_9_10,
                PicnickDatabase.MIGRATION_10_11,
                PicnickDatabase.MIGRATION_11_12
            )
            .allowMainThreadQueries()
            .build()

        try {
            val writableDb = roomDb.openHelper.writableDatabase
            assertEquals(12, writableDb.version)

            val expectedHash = loadSchema(12).getJSONObject("database").getString("identityHash")
            writableDb.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }

            assertEquals(extractPhotoIndexNames(loadSchema(12)), queryPhotoIndexNames(writableDb))

            val photo = roomDb.photoDao().getPhoto(1L)
            assertNotNull(photo)
            assertTrue(photo!!.isVisible)
            assertEquals(1L, photo.contentVersion)
            assertEquals(1L, photo.mediaInstanceId)
            assertNull(photo.sourceApp)
            assertEquals(0L, photo.fileSizeBytes)
            assertNull(photo.manualCategoryKey)
            assertEquals(-1, photo.faceCount)
            assertEquals(0f, photo.qualityScore, 0.0001f)
            assertEquals(-1f, photo.blurScore, 0.0001f)
            assertTrue(photo.isFavorite)
            assertEquals("travel", photo.effectiveCategoryKey)
            val syncMeta = roomDb.photoDao().getSyncMetadata()
            assertNotNull(syncMeta)
            assertTrue(syncMeta!!.nextInstanceId > (roomDb.photoDao().getMaxMediaInstanceId() ?: 0L))

            val album = roomDb.smartAlbumDao().getById(10L)
            assertNotNull(album)
            assertFalse(album!!.onlyFavorites)
            assertNull(album.categoryFilter)

            val eventLabel = roomDb.eventLabelDao().getByKey("ev_1")
            assertNotNull(eventLabel)
            assertNull(eventLabel!!.coverUri)

            // Verify clutter_dismissals DAO read/write
            roomDb.clutterDismissalDao().dismissAll(
                listOf(ClutterDismissalEntity(mediaId = 2L, reasonKey = "blurry", dismissedAtMillis = 1700000999000L))
            )
            assertEquals(listOf(2L), roomDb.clutterDismissalDao().getAllDismissedIds())
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun migration6To8_chainedMigrationPassesAgainstSchema8() = runTest {
        val dbName = "picnick_room_6to8_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        val helper = createV6Helper(dbName)
        seedV6Rows(helper.writableDatabase)
        helper.close()

        val roomDb = Room.databaseBuilder(context, PicnickDatabase::class.java, dbName)
            .addMigrations(
                PicnickDatabase.MIGRATION_6_7,
                PicnickDatabase.MIGRATION_7_8,
                PicnickDatabase.MIGRATION_8_9,
                PicnickDatabase.MIGRATION_9_10,
                PicnickDatabase.MIGRATION_10_11,
                PicnickDatabase.MIGRATION_11_12
            )
            .allowMainThreadQueries()
            .build()

        try {
            val writableDb = roomDb.openHelper.writableDatabase
            assertEquals(12, writableDb.version)

            val expectedHash = loadSchema(12).getJSONObject("database").getString("identityHash")
            writableDb.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }

            assertEquals(extractPhotoIndexNames(loadSchema(12)), queryPhotoIndexNames(writableDb))

            val camera = roomDb.photoDao().getPhoto(1L)
            val line = roomDb.photoDao().getPhoto(2L)
            val download = roomDb.photoDao().getPhoto(3L)
            val screenshot = roomDb.photoDao().getPhoto(4L)

            assertNotNull(camera)
            assertNotNull(line)
            assertNotNull(download)
            assertNotNull(screenshot)
            assertTrue(camera!!.isVisible)
            assertEquals(1L, camera.contentVersion)
            assertTrue(line!!.isVisible)
            assertTrue(download!!.isVisible)
            assertTrue(screenshot!!.isVisible)
            assertEquals(setOf(1L, 2L, 3L, 4L), setOf(camera.mediaInstanceId, line.mediaInstanceId, download.mediaInstanceId, screenshot.mediaInstanceId))
            val syncMeta = roomDb.photoDao().getSyncMetadata()
            assertNotNull(syncMeta)
            assertEquals(5L, syncMeta!!.nextInstanceId)
            assertEquals(PhotoSourceType.CAMERA.key, camera.sourceType)
            assertEquals(PhotoSourceType.DOWNLOADED.key, line.sourceType)
            assertEquals(PhotoSourceType.DOWNLOADED.key, download.sourceType)
            assertEquals(PhotoSourceType.SCREENSHOT.key, screenshot.sourceType)
            assertEquals(-1, camera.faceCount)
            assertEquals(-1f, camera.blurScore, 0.0001f)
            assertEquals(0L, camera.fileSizeBytes)

            val albums = roomDb.smartAlbumDao().observeAll().first().associateBy { it.id }
            assertEquals(PhotoSourceType.SCREENSHOT.key, albums[10L]?.sourceFilter)
            assertNull(albums[11L]?.sourceFilter)
            assertEquals(false, albums[10L]?.onlyFavorites)
            assertNull(albums[10L]?.categoryFilter)

            val event = roomDb.eventLabelDao().getByKey("ev_1")
            assertNotNull(event)
            assertEquals("越南行", event!!.customTitle)
            assertNull(event.coverUri)
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun migration8To9_directMigratePreservesAll10IndexesAndSetsVisibleDefault() {
        val dbName = "picnick_direct_8to9_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        val helper = createV7Helper(dbName)
        try {
            val db = helper.writableDatabase
            seedV7Rows(db)
            PicnickDatabase.MIGRATION_7_8.migrate(db)
            PicnickDatabase.MIGRATION_8_9.migrate(db)

            val expectedIndexNames = extractPhotoIndexNames(loadSchema(9))
            assertEquals(10, expectedIndexNames.size)
            assertTrue("index_photos_isVisible" in expectedIndexNames)
            assertEquals(expectedIndexNames, queryPhotoIndexNames(db))

            db.query("SELECT mediaId, isVisible, isFavorite FROM photos ORDER BY mediaId ASC").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1L, cursor.getLong(0))
                assertEquals(1, cursor.getInt(1))
                assertEquals(1, cursor.getInt(2))
                assertTrue(cursor.moveToNext())
                assertEquals(2L, cursor.getLong(0))
                assertEquals(1, cursor.getInt(1))
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun migration9To10_directMigrateAddsContentVersionAndSyncMetadata() {
        val dbName = "picnick_direct_9to10_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        val helper = createV7Helper(dbName)
        try {
            val db = helper.writableDatabase
            seedV7Rows(db)
            PicnickDatabase.MIGRATION_7_8.migrate(db)
            PicnickDatabase.MIGRATION_8_9.migrate(db)
            PicnickDatabase.MIGRATION_9_10.migrate(db)

            val expectedIndexNames = extractPhotoIndexNames(loadSchema(10))
            assertEquals(10, expectedIndexNames.size)
            assertEquals(expectedIndexNames, queryPhotoIndexNames(db))

            db.query("SELECT mediaId, isVisible, contentVersion, isFavorite FROM photos ORDER BY mediaId ASC").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1L, cursor.getLong(0))
                assertEquals(1, cursor.getInt(1))
                assertEquals(1L, cursor.getLong(2))
                assertEquals(1, cursor.getInt(3))
            }

            db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'sync_metadata'").use { cursor ->
                assertTrue(cursor.moveToFirst())
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun migration10To11_directMigratePreservesDataAndAssignsUniqueIdentities() = runTest {
        val directDbName = "picnick_direct_10to11_test.db"
        val roomDbName = "picnick_room_10to11_test.db"
        createdDbNames += directDbName
        createdDbNames += roomDbName
        context.deleteDatabase(directDbName)
        context.deleteDatabase(roomDbName)

        val directHelper = createV10Helper(directDbName)
        try {
            val db = directHelper.writableDatabase
            seedV10Rows(db)

            PicnickDatabase.MIGRATION_10_11.migrate(db)

            val expectedIndexNames = extractPhotoIndexNames(loadSchema(11))
            assertEquals(expectedIndexNames, queryPhotoIndexNames(db))

            val assignedIds = mutableListOf<Long>()
            db.query("SELECT mediaId, mediaInstanceId FROM photos ORDER BY mediaId ASC").use { cursor ->
                while (cursor.moveToNext()) {
                    assignedIds += cursor.getLong(1)
                }
            }
            assertEquals(3, assignedIds.size)
            assertEquals(3, assignedIds.toSet().size)
            assertTrue(assignedIds.all { it >= 1L })

            db.query("SELECT lastConfirmedAccessLevel, nextInstanceId FROM sync_metadata WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("FULL", cursor.getString(0))
                val nextId = cursor.getLong(1)
                assertTrue(nextId > assignedIds.max())
            }
        } finally {
            directHelper.close()
        }

        // Seed a fresh v10 DB and let Room execute MIGRATION_10_11 + MIGRATION_11_12 + schema 12 validation
        val roomSeedHelper = createV10Helper(roomDbName)
        seedV10Rows(roomSeedHelper.writableDatabase)
        roomSeedHelper.close()

        val roomDb = Room.databaseBuilder(context, PicnickDatabase::class.java, roomDbName)
            .addMigrations(
                PicnickDatabase.MIGRATION_10_11,
                PicnickDatabase.MIGRATION_11_12
            )
            .allowMainThreadQueries()
            .build()
        try {
            val writableDb = roomDb.openHelper.writableDatabase
            assertEquals(12, writableDb.version)
            val expectedHash = loadSchema(12).getJSONObject("database").getString("identityHash")
            writableDb.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }
            assertEquals(extractPhotoIndexNames(loadSchema(12)), queryPhotoIndexNames(writableDb))

            val p1 = roomDb.photoDao().getPhoto(1L)!!
            val p5 = roomDb.photoDao().getPhoto(5L)!!
            val p12 = roomDb.photoDao().getPhotoAnyVisibility(12L)!!
            assertEquals(setOf(p1.mediaInstanceId, p5.mediaInstanceId, p12.mediaInstanceId).size, 3)

            assertTrue(p1.isFavorite)
            assertEquals("food", p1.manualCategoryKey)
            assertEquals("發票明細", p1.ocrText)
            assertEquals(2, p1.embeddingVersion)
            assertNotNull(p1.embedding)
            val decodedVec = EmbeddingCodec.decode(p1.embedding!!)
            assertEquals(4, decodedVec.size)
            assertTrue(decodedVec[0] > 0.9f)

            assertEquals("travel", p5.manualCategoryKey)
            assertEquals(3L, p5.contentVersion)
            assertFalse(p12.isVisible)
            assertTrue(p12.isFavorite)

            val album = roomDb.smartAlbumDao().getById(20L)!!
            assertEquals("美食相簿", album.title)
            assertTrue(album.onlyFavorites)
            assertEquals("food", album.categoryFilter)

            val event = roomDb.eventLabelDao().getByKey("ev_keep")!!
            assertEquals("宜蘭行", event.customTitle)
            assertEquals("content://media/5", event.coverUri)

            val syncMeta = roomDb.photoDao().getSyncMetadata()!!
            assertEquals("FULL", syncMeta.lastConfirmedAccessLevel)
            assertTrue(syncMeta.nextInstanceId > maxOf(p1.mediaInstanceId, p5.mediaInstanceId, p12.mediaInstanceId))
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun migration3To11_chainedMigrationPreservesDataAndMatchesSchema11() = runTest {
        val dbName = "picnick_room_3to11_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `photos` (
                            `mediaId` INTEGER NOT NULL,
                            `contentUri` TEXT NOT NULL,
                            `displayName` TEXT NOT NULL,
                            `bucketName` TEXT NOT NULL,
                            `dateTakenMillis` INTEGER NOT NULL,
                            `dateModifiedSeconds` INTEGER NOT NULL,
                            `width` INTEGER NOT NULL,
                            `height` INTEGER NOT NULL,
                            `isScreenshot` INTEGER NOT NULL,
                            `isFavorite` INTEGER NOT NULL,
                            `latitude` REAL,
                            `longitude` REAL,
                            `cityName` TEXT,
                            `countryName` TEXT,
                            `ocrText` TEXT NOT NULL,
                            `ocrSearchTokens` TEXT NOT NULL,
                            `ocrBoxesJson` TEXT NOT NULL,
                            `categoryKey` TEXT,
                            `categoryScore` REAL NOT NULL,
                            `embedding` BLOB,
                            `embeddingVersion` INTEGER NOT NULL,
                            `indexedAtMillis` INTEGER NOT NULL,
                            `indexErrorCount` INTEGER NOT NULL,
                            PRIMARY KEY(`mediaId`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `photos_fts` USING FTS4(ocrText)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_dateTakenMillis` ON `photos` (`dateTakenMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_bucketName` ON `photos` (`bucketName`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_categoryKey` ON `photos` (`categoryKey`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_indexedAtMillis` ON `photos` (`indexedAtMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_embeddingVersion` ON `photos` (`embeddingVersion`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_cityName` ON `photos` (`cityName`)")
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `smart_albums` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `queryText` TEXT NOT NULL,
                            `onlyScreenshots` INTEGER NOT NULL,
                            `onlyWithText` INTEGER NOT NULL,
                            `cityFilter` TEXT,
                            `minSimilarity` REAL NOT NULL,
                            `createdAtMillis` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `recent_searches` (
                            `query` TEXT NOT NULL,
                            `updatedAtMillis` INTEGER NOT NULL,
                            PRIMARY KEY(`query`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        INSERT INTO photos (
                            mediaId, contentUri, displayName, bucketName, dateTakenMillis, dateModifiedSeconds,
                            width, height, isScreenshot, isFavorite, latitude, longitude, cityName, countryName,
                            ocrText, ocrSearchTokens, ocrBoxesJson, categoryKey, categoryScore, embedding,
                            embeddingVersion, indexedAtMillis, indexErrorCount
                        ) VALUES
                        (10, 'content://media/10', 'IMG_10.jpg', 'Camera', 1700000001000, 200, 4000, 3000, 0, 1, NULL, NULL, '台北', '台灣', '發票', '發票', '', 'food', 0.9, NULL, 1, 1000, 0)
                        """.trimIndent()
                    )
                    db.execSQL("INSERT INTO smart_albums (id, title, queryText, onlyScreenshots, onlyWithText, cityFilter, minSimilarity, createdAtMillis) VALUES (1, 'V3Album', '發票', 1, 1, NULL, 0.28, 1000)")
                    db.execSQL("INSERT INTO recent_searches (query, updatedAtMillis) VALUES ('台北', 1000)")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        helper.writableDatabase
        helper.close()

        val roomDb = Room.databaseBuilder(context, PicnickDatabase::class.java, dbName)
            .addMigrations(
                PicnickDatabase.MIGRATION_3_4,
                PicnickDatabase.MIGRATION_4_5,
                PicnickDatabase.MIGRATION_5_6,
                PicnickDatabase.MIGRATION_6_7,
                PicnickDatabase.MIGRATION_7_8,
                PicnickDatabase.MIGRATION_8_9,
                PicnickDatabase.MIGRATION_9_10,
                PicnickDatabase.MIGRATION_10_11,
                PicnickDatabase.MIGRATION_11_12
            )
            .allowMainThreadQueries()
            .build()
        try {
            val writableDb = roomDb.openHelper.writableDatabase
            assertEquals(12, writableDb.version)
            val expectedHash = loadSchema(12).getJSONObject("database").getString("identityHash")
            writableDb.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }
            assertEquals(extractPhotoIndexNames(loadSchema(12)), queryPhotoIndexNames(writableDb))

            val p10 = roomDb.photoDao().getPhoto(10L)!!
            assertTrue(p10.isFavorite)
            assertTrue(p10.isVisible)
            assertNull(p10.sourceApp)
            assertEquals(1L, p10.mediaInstanceId)
            assertEquals(1L, p10.contentVersion)
            assertEquals("V3Album", roomDb.smartAlbumDao().getById(1L)?.title)
            val syncMeta = roomDb.photoDao().getSyncMetadata()!!
            assertEquals(2L, syncMeta.nextInstanceId)
        } finally {
            roomDb.close()
        }
    }

    private class FakeBackfillMediaProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val cols = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.WIDTH,
                MediaStore.Images.Media.HEIGHT,
                MediaStore.Images.Media.ORIENTATION,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.SIZE,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME
            )
            return MatrixCursor(cols).apply {
                addRow(
                    arrayOf<Any?>(
                        1L,
                        "Screenshot_20250101_120000_LINE.jpg",
                        "Screenshots",
                        1700000001000L,
                        1700000001L,
                        200L,
                        1080,
                        1920,
                        0,
                        "image/jpeg",
                        "Pictures/Screenshots/",
                        120000L,
                        "com.android.systemui"
                    )
                )
                addRow(
                    arrayOf<Any?>(
                        2L,
                        "cat.jpg",
                        "Download",
                        1700000005000L,
                        1700000005L,
                        205L,
                        800,
                        600,
                        0,
                        "image/jpeg",
                        "Download/",
                        98000L,
                        "com.android.chrome"
                    )
                )
            }
        }
        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @Test
    fun migration11To12_preservesPhotosFavoritesOcrDefaultsSourceAppNull_andSyncBackfillsSourceApp() = runTest {
        val dbName = "picnick_room_11to12_test.db"
        createdDbNames += dbName
        context.deleteDatabase(dbName)

        // 先建立 v10 再以 MIGRATION_10_11 升至 v11，填入截圖與下載舊圖
        val v10Helper = createV10Helper(dbName)
        val rawDb = v10Helper.writableDatabase
        rawDb.execSQL(
            """
            INSERT INTO photos (
                mediaId, contentUri, displayName, bucketName, dateTakenMillis, dateModifiedSeconds,
                width, height, isScreenshot, isFavorite, latitude, longitude, cityName, countryName,
                ocrText, ocrSearchTokens, ocrBoxesJson, categoryKey, categoryScore, embedding,
                embeddingVersion, indexedAtMillis, indexErrorCount, sourceType, fileSizeBytes,
                manualCategoryKey, faceCount, qualityScore, blurScore, isVisible, contentVersion
            ) VALUES
            (1, 'content://media/external/images/media/1', 'Screenshot_20250101_120000_LINE.jpg', 'Screenshots', 1700000001000, 200, 1080, 1920, 1, 1, NULL, NULL, NULL, NULL, '發票明細', '發票明細', '[]', 'screenshot', 1.0, NULL, 0, 1700000100000, 0, 'screenshot', 120000, 'receipt', 0, 0.8, 0.8, 1, 1),
            (2, 'content://media/external/images/media/2', 'cat.jpg', 'Download', 1700000005000, 205, 800, 600, 0, 1, NULL, NULL, NULL, NULL, '貓咪照片', '貓咪照片', '[]', 'pet', 0.9, NULL, 0, 1700000105000, 0, 'downloaded', 98000, NULL, 0, 0.7, 0.7, 1, 1)
            """.trimIndent()
        )
        rawDb.execSQL("INSERT INTO sync_metadata (id, lastConfirmedAccessLevel) VALUES (1, 'FULL')")
        PicnickDatabase.MIGRATION_10_11.migrate(rawDb)
        rawDb.version = 11
        v10Helper.close()

        val roomDb = Room.databaseBuilder(context, PicnickDatabase::class.java, dbName)
            .addMigrations(PicnickDatabase.MIGRATION_11_12)
            .allowMainThreadQueries()
            .build()
        try {
            val writableDb = roomDb.openHelper.writableDatabase
            assertEquals(12, writableDb.version)
            val expectedHash = loadSchema(12).getJSONObject("database").getString("identityHash")
            writableDb.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }
            assertEquals(extractPhotoIndexNames(loadSchema(12)), queryPhotoIndexNames(writableDb))
            assertTrue("index_photos_sourceApp" in queryPhotoIndexNames(writableDb))

            val before1 = roomDb.photoDao().getPhoto(1L)!!
            val before2 = roomDb.photoDao().getPhoto(2L)!!
            assertTrue(before1.isFavorite)
            assertEquals("發票明細", before1.ocrText)
            assertNull(before1.sourceApp)
            assertTrue(before2.isFavorite)
            assertEquals("貓咪照片", before2.ocrText)
            assertNull(before2.sourceApp)

            // 舊圖同步後自動補回可靠來源 App，且保留原有收藏與 OCR
            val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
            Robolectric.buildContentProvider(FakeBackfillMediaProvider::class.java).create(info)
            val scanner = MediaStoreScanner(
                context = context,
                photoDao = roomDb.photoDao(),
                database = roomDb,
                accessLevelProvider = { MediaAccessLevel.FULL }
            )
            scanner.syncMediaStoreWithResult()

            val after1 = roomDb.photoDao().getPhoto(1L)!!
            val after2 = roomDb.photoDao().getPhoto(2L)!!
            assertEquals("LINE", after1.sourceApp)
            assertTrue(after1.isFavorite)
            assertEquals("發票明細", after1.ocrText)
            assertEquals("Chrome", after2.sourceApp)
            assertTrue(after2.isFavorite)
            assertEquals("貓咪照片", after2.ocrText)
        } finally {
            roomDb.close()
        }
    }

    /** 走正式的 getInstance 與 picnick.db，確認實際註冊的遷移不遺失舊資料，關閉再開啟後仍在。 */
    @Test
    @Config(application = Application::class)
    fun productionDatabase_upgradesPopulatedV6_andKeepsUserDataAfterReopening() = runTest {
        val vector = EmbeddingCodec.encode(floatArrayOf(0f, 1f, 0f, 0f))
        val boxes = """[{"t":"收據","x":0.1}]"""
        seedProductionDatabase(createV6Helper(PRODUCTION_DB)) { db ->
            seedV6Rows(db)
            db.execSQL(
                """
                UPDATE photos SET latitude = 10.77, longitude = 106.7, ocrText = '收據 120',
                    ocrSearchTokens = '收據 收 據 120', ocrBoxesJson = ?, embedding = ?
                WHERE mediaId = 1
                """.trimIndent(),
                arrayOf<Any?>(boxes, vector)
            )
            db.execSQL("UPDATE photos SET indexErrorCount = 2 WHERE mediaId = 3")
        }

        verifyProductionDatabaseTwice { db ->
            val dao = db.photoDao()
            assertEquals(setOf(1L, 2L, 3L, 4L), dao.getAllMediaIds().toSet())

            val indexed = dao.getPhoto(1L)!!
            assertEquals("content://media/1", indexed.contentUri)
            assertEquals(1700000001000L, indexed.dateTakenMillis)
            assertTrue(indexed.isFavorite)
            assertEquals(10.77, indexed.latitude!!, 0.000001)
            assertEquals(106.7, indexed.longitude!!, 0.000001)
            assertEquals("胡志明市", indexed.cityName)
            assertEquals("越南", indexed.countryName)
            assertEquals("收據 120", indexed.ocrText)
            assertEquals("收據 收 據 120", indexed.ocrSearchTokens)
            assertEquals(boxes, indexed.ocrBoxesJson)
            assertEquals("travel", indexed.categoryKey)
            assertEquals(0.85f, indexed.categoryScore, 0.0001f)
            assertEquals(1700000100000L, indexed.indexedAtMillis)
            assertEquals(2, indexed.embeddingVersion)
            assertArrayEquals(vector, indexed.embedding)
            assertEquals(listOf(1L), dao.getEmbeddingsByVersion(2).map { it.mediaId })

            // 未收藏與未索引的照片也維持原狀，不會被誤標
            assertFalse(dao.getPhoto(2L)!!.isFavorite)
            val unindexed = dao.getPhoto(3L)!!
            assertEquals(0L, unindexed.indexedAtMillis)
            assertEquals(2, unindexed.indexErrorCount)
            assertNull(unindexed.embedding)

            assertEquals(
                setOf(
                    SmartAlbumEntity(
                        id = 10L, title = "舊版截圖相簿", queryText = "發票", onlyScreenshots = true,
                        onlyWithText = true, scopeName = "TEXT", createdAtMillis = 1700000000000L,
                        sourceFilter = "screenshot"
                    ),
                    SmartAlbumEntity(
                        id = 11L, title = "旅遊相簿", queryText = "海邊", cityFilter = "峴港",
                        createdAtMillis = 1700000005000L
                    )
                ),
                db.smartAlbumDao().observeAll().first().toSet()
            )
            assertEquals(
                listOf(RecentSearchEntity("胡志明市", 1700000000000L)),
                db.recentSearchDao().observeRecent().first()
            )
            assertEquals(
                listOf(EventLabelEntity("ev_1", "越南行", 1700000000000L, 1700086400000L, 1700000000000L)),
                db.eventLabelDao().getAll()
            )
        }
    }

    /** v8 之後才有的手動分類、隱藏照片與「不再提示」紀錄，同樣以正式路徑升級後讀回。 */
    @Test
    @Config(application = Application::class)
    fun productionDatabase_upgradesPopulatedV10_andKeepsManualChoicesAfterReopening() = runTest {
        seedProductionDatabase(createV10Helper(PRODUCTION_DB)) { db ->
            seedV10Rows(db)
            db.execSQL("INSERT INTO clutter_dismissals (mediaId, reasonKey, dismissedAtMillis) VALUES (5, 'blurry', 1700000200000)")
            db.execSQL("INSERT INTO recent_searches (query, updatedAtMillis) VALUES ('拉麵', 1700000300000)")
        }

        verifyProductionDatabaseTwice { db ->
            val dao = db.photoDao()
            val photo = dao.getPhoto(1L)!!
            assertTrue(photo.isFavorite)
            assertEquals("food", photo.manualCategoryKey)
            assertEquals(25.03, photo.latitude!!, 0.000001)
            assertEquals(121.56, photo.longitude!!, 0.000001)
            assertEquals("發票明細", photo.ocrText)
            assertEquals(1700000100000L, photo.indexedAtMillis)
            assertEquals(120000L, photo.fileSizeBytes)
            assertEquals(1, photo.faceCount)
            assertEquals(0.85f, photo.qualityScore, 0.0001f)
            assertEquals(0.8f, photo.blurScore, 0.0001f)
            assertArrayEquals(EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)), photo.embedding)
            assertEquals("travel", dao.getPhoto(5L)!!.manualCategoryKey)

            assertNull("Hidden photos must not reappear", dao.getPhoto(12L))
            val hidden = dao.getPhotoAnyVisibility(12L)!!
            assertTrue(hidden.isFavorite)
            assertEquals("隱藏截圖", hidden.ocrText)

            assertEquals(listOf(5L), db.clutterDismissalDao().getAllDismissedIds())
            assertEquals(
                listOf(RecentSearchEntity("拉麵", 1700000300000L)),
                db.recentSearchDao().observeRecent().first()
            )
            assertEquals(
                SmartAlbumEntity(
                    id = 20L, title = "美食相簿", queryText = "拉麵", cityFilter = "台北市",
                    bucketFilter = "Camera", createdAtMillis = 1700000000000L, sourceFilter = "camera",
                    onlyFavorites = true, categoryFilter = "food"
                ),
                db.smartAlbumDao().getById(20L)
            )
            assertEquals("content://media/5", db.eventLabelDao().getByKey("ev_keep")!!.coverUri)
        }
    }

    private fun seedProductionDatabase(helper: SupportSQLiteOpenHelper, seed: (SupportSQLiteDatabase) -> Unit) {
        createdDbNames += PRODUCTION_DB
        try {
            seed(helper.writableDatabase)
        } finally {
            helper.close()
        }
    }

    /** 第一次開啟執行遷移；第二次重新開檔，確認資料確實寫入而非只存在於同一連線。 */
    private suspend fun verifyProductionDatabaseTwice(verify: suspend (PicnickDatabase) -> Unit) {
        repeat(2) {
            ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
            val db = PicnickDatabase.getInstance(context)
            try {
                assertEquals(12, db.openHelper.writableDatabase.version)
                verify(db)
            } finally {
                db.close()
                ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
            }
        }
    }

    private companion object {
        /** 與 PicnickDatabase.getInstance 使用的檔名相同；測試環境內的暫存檔，不是裝置資料。 */
        const val PRODUCTION_DB = "picnick.db"
    }

    private fun createV6Helper(dbName: String): SupportSQLiteOpenHelper {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `photos` (
                            `mediaId` INTEGER NOT NULL,
                            `contentUri` TEXT NOT NULL,
                            `displayName` TEXT NOT NULL,
                            `bucketName` TEXT NOT NULL,
                            `dateTakenMillis` INTEGER NOT NULL,
                            `dateModifiedSeconds` INTEGER NOT NULL,
                            `width` INTEGER NOT NULL,
                            `height` INTEGER NOT NULL,
                            `isScreenshot` INTEGER NOT NULL,
                            `isFavorite` INTEGER NOT NULL,
                            `latitude` REAL,
                            `longitude` REAL,
                            `cityName` TEXT,
                            `countryName` TEXT,
                            `ocrText` TEXT NOT NULL,
                            `ocrSearchTokens` TEXT NOT NULL,
                            `ocrBoxesJson` TEXT NOT NULL,
                            `categoryKey` TEXT,
                            `categoryScore` REAL NOT NULL,
                            `embedding` BLOB,
                            `embeddingVersion` INTEGER NOT NULL,
                            `indexedAtMillis` INTEGER NOT NULL,
                            `indexErrorCount` INTEGER NOT NULL,
                            PRIMARY KEY(`mediaId`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_dateTakenMillis` ON `photos` (`dateTakenMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_bucketName` ON `photos` (`bucketName`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_categoryKey` ON `photos` (`categoryKey`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_indexedAtMillis` ON `photos` (`indexedAtMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_embeddingVersion` ON `photos` (`embeddingVersion`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_cityName` ON `photos` (`cityName`)")

                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `smart_albums` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `queryText` TEXT NOT NULL,
                            `onlyScreenshots` INTEGER NOT NULL,
                            `onlyWithText` INTEGER NOT NULL,
                            `cityFilter` TEXT,
                            `scopeName` TEXT NOT NULL,
                            `bucketFilter` TEXT,
                            `minSimilarity` REAL NOT NULL,
                            `createdAtMillis` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `recent_searches` (
                            `query` TEXT NOT NULL,
                            `updatedAtMillis` INTEGER NOT NULL,
                            PRIMARY KEY(`query`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `event_labels` (
                            `eventKey` TEXT NOT NULL,
                            `customTitle` TEXT NOT NULL,
                            `startMillis` INTEGER NOT NULL,
                            `endMillis` INTEGER NOT NULL,
                            `updatedAtMillis` INTEGER NOT NULL,
                            PRIMARY KEY(`eventKey`)
                        )
                        """.trimIndent()
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config)
    }

    private fun createV7Helper(dbName: String): SupportSQLiteOpenHelper {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `photos` (
                            `mediaId` INTEGER NOT NULL,
                            `contentUri` TEXT NOT NULL,
                            `displayName` TEXT NOT NULL,
                            `bucketName` TEXT NOT NULL,
                            `dateTakenMillis` INTEGER NOT NULL,
                            `dateModifiedSeconds` INTEGER NOT NULL,
                            `width` INTEGER NOT NULL,
                            `height` INTEGER NOT NULL,
                            `isScreenshot` INTEGER NOT NULL,
                            `isFavorite` INTEGER NOT NULL,
                            `latitude` REAL,
                            `longitude` REAL,
                            `cityName` TEXT,
                            `countryName` TEXT,
                            `ocrText` TEXT NOT NULL,
                            `ocrSearchTokens` TEXT NOT NULL,
                            `ocrBoxesJson` TEXT NOT NULL,
                            `categoryKey` TEXT,
                            `categoryScore` REAL NOT NULL,
                            `embedding` BLOB,
                            `embeddingVersion` INTEGER NOT NULL,
                            `indexedAtMillis` INTEGER NOT NULL,
                            `indexErrorCount` INTEGER NOT NULL,
                            `sourceType` TEXT NOT NULL,
                            PRIMARY KEY(`mediaId`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_dateTakenMillis` ON `photos` (`dateTakenMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_bucketName` ON `photos` (`bucketName`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_categoryKey` ON `photos` (`categoryKey`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_indexedAtMillis` ON `photos` (`indexedAtMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_embeddingVersion` ON `photos` (`embeddingVersion`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_cityName` ON `photos` (`cityName`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_sourceType` ON `photos` (`sourceType`)")

                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `smart_albums` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `queryText` TEXT NOT NULL,
                            `onlyScreenshots` INTEGER NOT NULL,
                            `onlyWithText` INTEGER NOT NULL,
                            `cityFilter` TEXT,
                            `scopeName` TEXT NOT NULL,
                            `bucketFilter` TEXT,
                            `minSimilarity` REAL NOT NULL,
                            `createdAtMillis` INTEGER NOT NULL,
                            `sourceFilter` TEXT
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `recent_searches` (
                            `query` TEXT NOT NULL,
                            `updatedAtMillis` INTEGER NOT NULL,
                            PRIMARY KEY(`query`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `event_labels` (
                            `eventKey` TEXT NOT NULL,
                            `customTitle` TEXT NOT NULL,
                            `startMillis` INTEGER NOT NULL,
                            `endMillis` INTEGER NOT NULL,
                            `updatedAtMillis` INTEGER NOT NULL,
                            PRIMARY KEY(`eventKey`)
                        )
                        """.trimIndent()
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config)
    }

    private fun seedV6Rows(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            INSERT INTO photos (
                mediaId, contentUri, displayName, bucketName, dateTakenMillis, dateModifiedSeconds,
                width, height, isScreenshot, isFavorite, latitude, longitude, cityName, countryName,
                ocrText, ocrSearchTokens, ocrBoxesJson, categoryKey, categoryScore, embedding,
                embeddingVersion, indexedAtMillis, indexErrorCount
            ) VALUES
            (1, 'content://media/1', 'IMG_001.jpg', 'Camera', 1700000001000, 1700000001, 4000, 3000, 0, 1, NULL, NULL, '胡志明市', '越南', '', '', '', 'travel', 0.85, NULL, 2, 1700000100000, 0),
            (2, 'content://media/2', 'line_002.jpg', 'LINE', 1700000002000, 1700000002, 1080, 1920, 0, 0, NULL, NULL, NULL, NULL, '聚餐', '聚餐', '', 'food', 0.72, NULL, 2, 1700000100000, 0),
            (3, 'content://media/3', 'dl_003.png', 'Download', 1700000003000, 1700000003, 1200, 900, 0, 0, NULL, NULL, NULL, NULL, '', '', '', NULL, 0.0, NULL, 0, 0, 0),
            (4, 'content://media/4', 'Screenshot_004.png', 'Screenshots', 1700000004000, 1700000004, 1220, 2712, 1, 0, NULL, NULL, NULL, NULL, '訂單編號', '訂單編號', '', 'screenshot', 0.90, NULL, 2, 1700000100000, 0)
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO smart_albums (
                id, title, queryText, onlyScreenshots, onlyWithText, cityFilter,
                scopeName, bucketFilter, minSimilarity, createdAtMillis
            ) VALUES
            (10, '舊版截圖相簿', '發票', 1, 1, NULL, 'TEXT', NULL, 0.28, 1700000000000),
            (11, '旅遊相簿', '海邊', 0, 0, '峴港', 'ALL', NULL, 0.28, 1700000005000)
            """.trimIndent()
        )
        db.execSQL("INSERT INTO recent_searches (query, updatedAtMillis) VALUES ('胡志明市', 1700000000000)")
        db.execSQL("INSERT INTO event_labels (eventKey, customTitle, startMillis, endMillis, updatedAtMillis) VALUES ('ev_1', '越南行', 1700000000000, 1700086400000, 1700000000000)")
    }

    private fun seedV7Rows(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            INSERT INTO photos (
                mediaId, contentUri, displayName, bucketName, dateTakenMillis, dateModifiedSeconds,
                width, height, isScreenshot, isFavorite, latitude, longitude, cityName, countryName,
                ocrText, ocrSearchTokens, ocrBoxesJson, categoryKey, categoryScore, embedding,
                embeddingVersion, indexedAtMillis, indexErrorCount, sourceType
            ) VALUES
            (1, 'content://media/1', 'IMG_001.jpg', 'Camera', 1700000001000, 1700000001, 4000, 3000, 0, 1, NULL, NULL, '台北市', '台灣', '', '', '', 'travel', 0.85, NULL, 2, 1700000100000, 0, 'camera'),
            (2, 'content://media/2', 'Screenshot_002.png', 'Screenshots', 1700000002000, 1700000002, 1080, 1920, 1, 0, NULL, NULL, NULL, NULL, '發票', '发票', '', 'screenshot', 0.90, NULL, 2, 1700000100000, 0, 'screenshot')
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO smart_albums (
                id, title, queryText, onlyScreenshots, onlyWithText, cityFilter,
                scopeName, bucketFilter, minSimilarity, createdAtMillis, sourceFilter
            ) VALUES
            (10, '截圖相簿', '發票', 1, 1, NULL, 'TEXT', NULL, 0.28, 1700000000000, 'screenshot')
            """.trimIndent()
        )
        db.execSQL("INSERT INTO recent_searches (query, updatedAtMillis) VALUES ('台北市', 1700000000000)")
        db.execSQL("INSERT INTO event_labels (eventKey, customTitle, startMillis, endMillis, updatedAtMillis) VALUES ('ev_1', '台北漫遊', 1700000000000, 1700086400000, 1700000000000)")
    }

    private fun extractPhotoIndexNames(schema: JSONObject): Set<String> {
        val entities = schema.getJSONObject("database").getJSONArray("entities")
        val photoEntity = (0 until entities.length())
            .map { entities.getJSONObject(it) }
            .first { it.getString("tableName") == "photos" }
        val idxArr = photoEntity.getJSONArray("indices")
        return (0 until idxArr.length()).map { idxArr.getJSONObject(it).getString("name") }.toSet()
    }

    private fun queryPhotoIndexNames(db: SupportSQLiteDatabase): Set<String> = buildSet {
        db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'photos'").use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)
                if (!name.startsWith("sqlite_autoindex_")) {
                    add(name)
                }
            }
        }
    }

    private fun queryPhotoSourceTypes(db: SupportSQLiteDatabase): Map<Long, String> = buildMap {
        db.query("SELECT mediaId, sourceType FROM photos").use { cursor ->
            while (cursor.moveToNext()) {
                put(cursor.getLong(0), cursor.getString(1))
            }
        }
    }

    private fun queryAlbumSourceFilters(db: SupportSQLiteDatabase): Map<Long, String?> = buildMap {
        db.query("SELECT id, sourceFilter FROM smart_albums").use { cursor ->
            while (cursor.moveToNext()) {
                val value = if (cursor.isNull(1)) null else cursor.getString(1)
                put(cursor.getLong(0), value)
            }
        }
    }

    private fun createV10Helper(dbName: String): SupportSQLiteOpenHelper {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `photos` (
                            `mediaId` INTEGER NOT NULL,
                            `contentUri` TEXT NOT NULL,
                            `displayName` TEXT NOT NULL,
                            `bucketName` TEXT NOT NULL,
                            `dateTakenMillis` INTEGER NOT NULL,
                            `dateModifiedSeconds` INTEGER NOT NULL,
                            `width` INTEGER NOT NULL,
                            `height` INTEGER NOT NULL,
                            `isScreenshot` INTEGER NOT NULL,
                            `isFavorite` INTEGER NOT NULL,
                            `latitude` REAL,
                            `longitude` REAL,
                            `cityName` TEXT,
                            `countryName` TEXT,
                            `ocrText` TEXT NOT NULL,
                            `ocrSearchTokens` TEXT NOT NULL,
                            `ocrBoxesJson` TEXT NOT NULL,
                            `categoryKey` TEXT,
                            `categoryScore` REAL NOT NULL,
                            `embedding` BLOB,
                            `embeddingVersion` INTEGER NOT NULL,
                            `indexedAtMillis` INTEGER NOT NULL,
                            `indexErrorCount` INTEGER NOT NULL,
                            `sourceType` TEXT NOT NULL,
                            `fileSizeBytes` INTEGER NOT NULL,
                            `manualCategoryKey` TEXT,
                            `faceCount` INTEGER NOT NULL,
                            `qualityScore` REAL NOT NULL,
                            `blurScore` REAL NOT NULL,
                            `isVisible` INTEGER NOT NULL,
                            `contentVersion` INTEGER NOT NULL,
                            PRIMARY KEY(`mediaId`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_dateTakenMillis` ON `photos` (`dateTakenMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_bucketName` ON `photos` (`bucketName`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_categoryKey` ON `photos` (`categoryKey`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_indexedAtMillis` ON `photos` (`indexedAtMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_embeddingVersion` ON `photos` (`embeddingVersion`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_cityName` ON `photos` (`cityName`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_sourceType` ON `photos` (`sourceType`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_isFavorite` ON `photos` (`isFavorite`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_manualCategoryKey` ON `photos` (`manualCategoryKey`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_photos_isVisible` ON `photos` (`isVisible`)")

                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `smart_albums` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `queryText` TEXT NOT NULL,
                            `onlyScreenshots` INTEGER NOT NULL,
                            `onlyWithText` INTEGER NOT NULL,
                            `cityFilter` TEXT,
                            `scopeName` TEXT NOT NULL,
                            `bucketFilter` TEXT,
                            `minSimilarity` REAL NOT NULL,
                            `createdAtMillis` INTEGER NOT NULL,
                            `sourceFilter` TEXT,
                            `onlyFavorites` INTEGER NOT NULL,
                            `categoryFilter` TEXT
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `recent_searches` (
                            `query` TEXT NOT NULL,
                            `updatedAtMillis` INTEGER NOT NULL,
                            PRIMARY KEY(`query`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `event_labels` (
                            `eventKey` TEXT NOT NULL,
                            `customTitle` TEXT NOT NULL,
                            `startMillis` INTEGER NOT NULL,
                            `endMillis` INTEGER NOT NULL,
                            `updatedAtMillis` INTEGER NOT NULL,
                            `coverUri` TEXT,
                            PRIMARY KEY(`eventKey`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `clutter_dismissals` (
                            `mediaId` INTEGER NOT NULL,
                            `reasonKey` TEXT NOT NULL,
                            `dismissedAtMillis` INTEGER NOT NULL,
                            PRIMARY KEY(`mediaId`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `sync_metadata` (
                            `id` INTEGER NOT NULL,
                            `lastConfirmedAccessLevel` TEXT NOT NULL,
                            PRIMARY KEY(`id`)
                        )
                        """.trimIndent()
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config)
    }

    private fun seedV10Rows(db: SupportSQLiteDatabase) {
        val vecBlob = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f))
        db.execSQL(
            """
            INSERT INTO photos (
                mediaId, contentUri, displayName, bucketName, dateTakenMillis, dateModifiedSeconds,
                width, height, isScreenshot, isFavorite, latitude, longitude, cityName, countryName,
                ocrText, ocrSearchTokens, ocrBoxesJson, categoryKey, categoryScore, embedding,
                embeddingVersion, indexedAtMillis, indexErrorCount, sourceType, fileSizeBytes,
                manualCategoryKey, faceCount, qualityScore, blurScore, isVisible, contentVersion
            ) VALUES
            (1, 'content://media/1', 'IMG_1.jpg', 'Camera', 1700000001000, 200, 4000, 3000, 0, 1, 25.03, 121.56, '台北市', '台灣', '發票明細', '發票明細', '[]', 'food', 0.9, ?, 2, 1700000100000, 0, 'camera', 120000, 'food', 1, 0.85, 0.8, 1, 1),
            (5, 'content://media/5', 'IMG_5.jpg', 'Camera', 1700000005000, 205, 3000, 4000, 0, 0, NULL, NULL, '宜蘭縣', '台灣', '', '', '', 'travel', 0.8, NULL, 0, 1700000105000, 0, 'camera', 98000, 'travel', 0, 0.7, 0.7, 1, 3),
            (12, 'content://media/12', 'IMG_12.jpg', 'Screenshots', 1700000012000, 210, 1080, 1920, 1, 1, NULL, NULL, NULL, NULL, '隱藏截圖', '隱藏截圖', '', 'screenshot', 1.0, NULL, 0, 1700000112000, 0, 'screenshot', 54000, NULL, -1, 0.0, -1.0, 0, 2)
            """.trimIndent(),
            arrayOf(vecBlob)
        )
        db.execSQL(
            """
            INSERT INTO smart_albums (
                id, title, queryText, onlyScreenshots, onlyWithText, cityFilter,
                scopeName, bucketFilter, minSimilarity, createdAtMillis, sourceFilter, onlyFavorites, categoryFilter
            ) VALUES
            (20, '美食相簿', '拉麵', 0, 0, '台北市', 'ALL', 'Camera', 0.28, 1700000000000, 'camera', 1, 'food')
            """.trimIndent()
        )
        db.execSQL(
            "INSERT INTO event_labels (eventKey, customTitle, startMillis, endMillis, updatedAtMillis, coverUri) VALUES ('ev_keep', '宜蘭行', 1700000000000, 1700086400000, 1700000000000, 'content://media/5')"
        )
        db.execSQL("INSERT INTO sync_metadata (id, lastConfirmedAccessLevel) VALUES (1, 'FULL')")
    }

    private fun loadSchema(version: Int): JSONObject {
        val relativePath = "${PicnickDatabase::class.java.canonicalName}/$version.json"
        val schemaFile = listOf(
            File("schemas/$relativePath"),
            File("app/schemas/$relativePath")
        ).firstOrNull { it.isFile }

        val jsonText = when {
            schemaFile != null -> schemaFile.readText()
            else -> runCatching {
                context.assets.open(relativePath).bufferedReader().use { it.readText() }
            }.getOrElse {
                throw FileNotFoundException("Unable to locate Room schema $relativePath in schemas/, app/schemas/, or assets")
            }
        }
        return JSONObject(jsonText)
    }
}
