package com.picnick.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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
            .addMigrations(PicnickDatabase.MIGRATION_7_8, PicnickDatabase.MIGRATION_8_9, PicnickDatabase.MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()

        try {
            val writableDb = roomDb.openHelper.writableDatabase
            assertEquals(10, writableDb.version)

            val expectedHash = loadSchema(10).getJSONObject("database").getString("identityHash")
            writableDb.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }

            assertEquals(extractPhotoIndexNames(loadSchema(10)), queryPhotoIndexNames(writableDb))

            val photo = roomDb.photoDao().getPhoto(1L)
            assertNotNull(photo)
            assertTrue(photo!!.isVisible)
            assertEquals(1L, photo.contentVersion)
            assertEquals(0L, photo.fileSizeBytes)
            assertNull(photo.manualCategoryKey)
            assertEquals(-1, photo.faceCount)
            assertEquals(0f, photo.qualityScore, 0.0001f)
            assertEquals(-1f, photo.blurScore, 0.0001f)
            assertTrue(photo.isFavorite)
            assertEquals("travel", photo.effectiveCategoryKey)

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
                PicnickDatabase.MIGRATION_9_10
            )
            .allowMainThreadQueries()
            .build()

        try {
            val writableDb = roomDb.openHelper.writableDatabase
            assertEquals(10, writableDb.version)

            val expectedHash = loadSchema(10).getJSONObject("database").getString("identityHash")
            writableDb.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }

            assertEquals(extractPhotoIndexNames(loadSchema(10)), queryPhotoIndexNames(writableDb))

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

    private fun loadSchema(version: Int): JSONObject {
        val relativePath = "com.picnick.app.data.local.PicnickDatabase/$version.json"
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
