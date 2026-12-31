package com.picnick.app.data.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DuplicatePhotoScannerTest {

    private class FakeSource : DuplicatePhotoSource {
        val contents = LinkedHashMap<Long, ByteArray>()
        val listed = mutableListOf<PhotoFileStamp>()
        val current = LinkedHashMap<Long, PhotoFileStamp>()
        val opened = mutableListOf<Long>()
        val originalFlags = mutableSetOf<Boolean>()
        @Volatile var level = MediaAccessLevel.FULL
        @Volatile var original = true
        var listFailure: RuntimeException? = null
        var afterList: () -> Unit = {}
        var openOverride: (Long) -> InputStream? = { id -> contents[id]?.let(::ByteArrayInputStream) }

        fun add(id: Long, content: String, listedSize: Long = content.length.toLong()) {
            contents[id] = content.toByteArray()
            val stamp = PhotoFileStamp(id, listedSize, 100L, 1L)
            listed += stamp
            current[id] = stamp
        }

        override fun access() = DuplicateScanAccess(level, original)

        override fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit) {
            listed.forEach(onStamp)
            listFailure?.let { throw it }
            afterList()
        }

        override fun loadPhotos(mediaIds: List<Long>): List<DuplicatePhoto> =
            mediaIds.mapNotNull { current[it] }.map { DuplicatePhoto(it, "IMG_${it.mediaId}.jpg", "Camera", it.mediaId) }

        override fun openStream(mediaId: Long, originalBytes: Boolean): InputStream? {
            opened += mediaId
            originalFlags += originalBytes
            return openOverride(mediaId)
        }
    }

    private val source = FakeSource()
    private val scanner = DuplicatePhotoScanner(source)

    private fun scan(): DuplicateScanResult = runBlocking {
        (scanner.scan().toList().last() as DuplicateScanEvent.Finished).result
    }

    private fun scanCompleted() = scan() as DuplicateScanResult.Completed

    private fun DuplicateScanResult.Completed.groupIds() = groups.map { group -> group.photos.map { it.mediaId } }

    @Test
    fun onlySameSizeAndSameContentAreGrouped_andUniqueSizesAreNeverRead() {
        source.add(1, "same-bytes")
        source.add(2, "other-byte")
        source.add(3, "same-bytes")
        source.add(4, "unique size content")

        val result = scanCompleted()

        assertEquals(listOf(listOf(1L, 3L)), result.groupIds())
        assertEquals(listOf(1L, 2L, 3L), source.opened)
        assertEquals(4, result.scannedCount)
        assertEquals(0, result.skips.total)
    }

    @Test
    fun largerGroupsComeFirst_andSameSizeGroupsStaySeparate() {
        source.add(1, "aa")
        source.add(2, "bb")
        source.add(3, "aa")
        source.add(4, "bb")
        source.add(5, "larger")
        source.add(6, "larger")

        val ids = scanCompleted().groupIds()

        assertEquals(listOf(5L, 6L), ids.first())
        assertEquals(setOf(listOf(1L, 3L), listOf(2L, 4L)), ids.drop(1).toSet())
    }

    @Test
    fun repeatedMediaIdIsNotItsOwnDuplicate() {
        source.add(1, "photo")
        source.add(1, "photo")

        val result = scanCompleted()

        assertTrue(result.groups.isEmpty())
        assertEquals(1, result.scannedCount)
        assertTrue(source.opened.isEmpty())
    }

    @Test
    fun emptyFilesAreSkippedInsteadOfMatchingEachOther() {
        source.add(1, "")
        source.add(2, "")

        val result = scanCompleted()

        assertTrue(result.groups.isEmpty())
        assertEquals(DuplicateSkips(emptyOrUnknownSize = 2), result.skips)
        assertTrue(source.opened.isEmpty())
    }

    @Test
    fun shortAndLongReadsAreSkippedEvenWhenBytesMatch() {
        source.add(1, "cut", listedSize = 10)
        source.add(2, "cut", listedSize = 10)
        source.add(3, "much longer than listed", listedSize = 10)

        val result = scanCompleted()

        assertTrue(result.groups.isEmpty())
        assertEquals(DuplicateSkips(changed = 3), result.skips)
    }

    @Test
    fun unreadablePhotosAreSkippedAndTheRestStillCompared() {
        (1L..5L).forEach { source.add(it, "photo") }
        source.openOverride = { id ->
            when (id) {
                1L -> null
                2L -> throw FileNotFoundException("gone")
                3L -> throw SecurityException("not selected")
                else -> ByteArrayInputStream(source.contents.getValue(id))
            }
        }

        val result = scanCompleted()

        assertEquals(listOf(listOf(4L, 5L)), result.groupIds())
        assertEquals(DuplicateSkips(unreadable = 3), result.skips)
    }

    @Test
    fun photoReplacedOrRemovedDuringScanIsDroppedBeforePublishing() {
        (1L..4L).forEach { source.add(it, "photo") }
        source.openOverride = { id ->
            // 大小與修改秒數都沒變，只有系統世代遞增
            if (id == 1L) source.current[1L] = source.current.getValue(1L).copy(generationModified = 2L)
            if (id == 2L) source.current.remove(2L)
            ByteArrayInputStream(source.contents.getValue(id))
        }

        val result = scanCompleted()

        assertEquals(listOf(listOf(3L, 4L)), result.groupIds())
        assertEquals(DuplicateSkips(changed = 2), result.skips)
    }

    @Test
    fun deniedAccessReadsNothing() {
        source.add(1, "photo")
        source.level = MediaAccessLevel.NONE

        assertEquals(DuplicateScanResult.PermissionDenied, scan())
        assertTrue(source.opened.isEmpty())
    }

    @Test
    fun accessRevokedOrNarrowedDuringScanPublishesNoResult() {
        source.add(1, "photo")
        source.add(2, "photo")

        source.afterList = { source.level = MediaAccessLevel.NONE }
        assertEquals(DuplicateScanResult.PermissionDenied, scan())
        assertTrue(source.opened.isEmpty())

        source.afterList = {}
        source.level = MediaAccessLevel.FULL
        source.openOverride = { id ->
            source.level = MediaAccessLevel.PARTIAL
            ByteArrayInputStream(source.contents.getValue(id))
        }
        assertEquals(DuplicateScanResult.AccessChanged, scan())
        assertEquals(listOf(1L), source.opened)
    }

    @Test
    fun incompleteListIsAFailureRatherThanAnEmptyResult() {
        source.add(1, "photo")
        source.listFailure = IllegalStateException("cursor closed")

        assertEquals(DuplicateScanResult.Failed, scan())
    }

    @Test
    fun partialAccessAndMaskedLocationAreReportedWithTheResult() {
        source.add(1, "photo")
        source.add(2, "photo")
        source.level = MediaAccessLevel.PARTIAL
        source.original = false

        val result = scanCompleted()

        assertEquals(DuplicateScanAccess(MediaAccessLevel.PARTIAL, readsOriginalBytes = false), result.access)
        assertEquals(setOf(false), source.originalFlags)
        assertEquals(listOf(listOf(1L, 2L)), result.groupIds())
    }

    @Test
    fun cancellingStopsReadingAndClosesTheFile() = runBlocking {
        val reading = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        listOf(1L, 2L).forEach { source.add(it, "x", listedSize = Long.MAX_VALUE) }
        source.openOverride = {
            object : InputStream() {
                override fun read(): Int = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reading.countDown()
                    return len
                }
                override fun close() = closed.set(true)
            }
        }

        val job = launch(Dispatchers.Default) { scanner.scan().collect {} }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        assertFalse(closed.get())
        withTimeout(5_000) {
            job.cancel()
            job.join()
        }

        assertTrue(closed.get())
        assertEquals(listOf(1L), source.opened)
    }

    @Test
    fun recheckDropsStalePhotosAndRejectsChangedAccess() {
        (1L..3L).forEach { source.add(it, "photo") }
        val first = scanCompleted()

        source.current.remove(1L)
        val second = runBlocking { scanner.recheck(first) } as DuplicateScanResult.Completed
        assertEquals(listOf(listOf(2L, 3L)), second.groupIds())

        source.current[2L] = source.current.getValue(2L).copy(dateModifiedSeconds = 101L)
        val third = runBlocking { scanner.recheck(second) } as DuplicateScanResult.Completed
        assertTrue(third.groups.isEmpty())

        source.level = MediaAccessLevel.PARTIAL
        assertEquals(DuplicateScanResult.AccessChanged, runBlocking { scanner.recheck(first) })
        source.level = MediaAccessLevel.NONE
        assertEquals(DuplicateScanResult.PermissionDenied, runBlocking { scanner.recheck(first) })
    }
}
