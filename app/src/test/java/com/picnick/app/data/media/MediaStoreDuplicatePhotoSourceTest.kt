package com.picnick.app.data.media

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaStoreDuplicatePhotoSourceTest {

    private class FakeMediaProvider : ContentProvider() {
        val files = LinkedHashMap<Long, File>()
        val writes = AtomicInteger(0)
        val openedUris = mutableListOf<Uri>()
        val openModes = mutableSetOf<String>()
        @Volatile var returnNullCursor = false

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? {
            if (returnNullCursor) return null
            val columns = requireNotNull(projection)
            val wanted = selection?.substringAfter(" IN (", "")?.substringBefore(")")
                ?.takeIf { it.isNotEmpty() }?.split(",")?.map { it.toLong() }
            val cursor = MatrixCursor(columns)
            files.filterKeys { wanted == null || it in wanted }.forEach { (id, file) ->
                cursor.addRow(
                    columns.map<String, Any?> { column ->
                        when (column) {
                            MediaStore.Images.Media._ID -> id
                            MediaStore.Images.Media.SIZE -> file.length()
                            MediaStore.Images.Media.DATE_MODIFIED -> 200L
                            "generation_modified" -> 7L
                            MediaStore.Images.Media.DISPLAY_NAME -> "IMG_$id.jpg"
                            MediaStore.Images.Media.BUCKET_DISPLAY_NAME -> "Camera"
                            MediaStore.Images.Media.DATE_TAKEN -> 0L
                            MediaStore.Images.Media.DATE_ADDED -> 1_700_000_000L + id
                            else -> error("Unexpected column $column")
                        }
                    }.toTypedArray()
                )
            }
            return cursor
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            openedUris += uri
            openModes += mode
            return ParcelFileDescriptor.open(
                files.getValue(ContentUris.parseId(uri)),
                ParcelFileDescriptor.MODE_READ_ONLY
            )
        }

        override fun getType(uri: Uri): String = "image/jpeg"

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            writes.incrementAndGet()
            return null
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            writes.incrementAndGet()
            return 0
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            writes.incrementAndGet()
            return 0
        }
    }

    private lateinit var app: Application
    private lateinit var provider: FakeMediaProvider

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(info).get()
        Shadows.shadowOf(app).denyPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.ACCESS_MEDIA_LOCATION
        )
        mapOf(1L to "same", 2L to "diff", 3L to "same").forEach { (id, content) ->
            provider.files[id] = File(app.cacheDir, "duplicate_source_$id.jpg").apply { writeText(content) }
        }
    }

    private fun scan(): DuplicateScanResult = runBlocking {
        val scanner = DuplicatePhotoScanner(MediaStoreDuplicatePhotoSource(app))
        (scanner.scan().toList().last() as DuplicateScanEvent.Finished).result
    }

    @Test
    fun scansMediaStoreReadOnly_withoutAskingForMaskedLocation() {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val before = provider.files.mapValues { it.value.readText() }

        val result = scan() as DuplicateScanResult.Completed

        val group = result.groups.single()
        assertEquals(listOf(1L, 3L), group.photos.map { it.mediaId })
        assertEquals("IMG_1.jpg", group.photos.first().displayName)
        assertEquals(1_700_000_001_000L, group.photos.first().dateTakenMillis)
        assertEquals(DuplicateScanAccess(MediaAccessLevel.FULL, readsOriginalBytes = false), result.access)
        assertTrue(provider.openedUris.none { MediaStore.getRequireOriginal(it) })
        assertEquals(setOf("r"), provider.openModes)
        assertEquals(0, provider.writes.get())
        assertEquals(before, provider.files.mapValues { it.value.readText() })
    }

    @Test
    fun readsOriginalBytesOnlyWhenLocationAccessWasAlreadyGranted() {
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.ACCESS_MEDIA_LOCATION
        )

        val result = scan() as DuplicateScanResult.Completed

        assertEquals(DuplicateScanAccess(MediaAccessLevel.PARTIAL, readsOriginalBytes = true), result.access)
        assertTrue(provider.openedUris.isNotEmpty())
        assertTrue(provider.openedUris.all { MediaStore.getRequireOriginal(it) })
    }

    @Test
    fun deniedPermissionAndMissingCursorAreNotReportedAsNoDuplicates() {
        assertEquals(DuplicateScanResult.PermissionDenied, scan())

        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        provider.returnNullCursor = true
        assertEquals(DuplicateScanResult.Failed, scan())
        assertTrue(provider.openedUris.isEmpty())
    }
}
