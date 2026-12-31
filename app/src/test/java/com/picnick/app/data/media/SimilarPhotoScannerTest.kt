package com.picnick.app.data.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SimilarPhotoScannerTest {

    private val album = FakeSimilarAlbum()
    private val scanner = SimilarPhotoScanner(album, album)

    private fun scan(using: SimilarPhotoScanner = scanner): SimilarScanResult = runBlocking {
        (using.scan().toList().last() as SimilarScanEvent.Finished).result
    }

    private fun scanCompleted() = scan() as SimilarScanResult.Completed

    private fun SimilarScanResult.Completed.groupIds() = groups.map { group -> group.photos.map { it.photo.mediaId } }

    private fun detail(pixels: PhotoPixels): PhotoDetail = requireNotNull(PhotoSampler(pixels).detail())

    private fun similar(a: PhotoPixels, b: PhotoPixels) = SimilarPhotoMatcher.isSimilar(detail(a), detail(b))

    // 比對規則：正例

    @Test
    fun lightCropsInAnyPositionMatchInBothDirections() {
        val scene = TestScenes.scene(1)
        val full = TestScenes.render(scene)
        val crops = listOf(
            TestScenes.render(scene, left = 0.08),
            TestScenes.render(scene, right = 0.95, bottom = 0.97),
            TestScenes.render(scene, left = 0.05, top = 0.03),
            TestScenes.render(scene, left = 0.04, top = 0.04, right = 0.96, bottom = 0.96)
        )

        crops.forEachIndexed { index, crop ->
            assertTrue("crop $index", similar(full, crop))
            assertTrue("crop $index reversed", similar(crop, full))
        }
    }

    @Test
    fun exposureChangeStillMatches() {
        val full = TestScenes.render(TestScenes.scene(2))

        assertTrue(similar(full, TestScenes.mapChannels(full) { (it * 0.85).toInt() + 12 }))
    }

    // 比對規則：反例

    @Test
    fun heavyCropDoesNotMatch() {
        val scene = TestScenes.scene(3)

        assertFalse(
            similar(
                TestScenes.render(scene),
                TestScenes.render(scene, left = 0.25, top = 0.25)
            )
        )
    }

    @Test
    fun sameShapesInDifferentColorsDoNotMatch() {
        val full = TestScenes.render(TestScenes.scene(4))

        assertFalse(similar(full, TestScenes.mapColors(full) { r, g, b -> Triple(b, g, r) }))
    }

    @Test
    fun documentsSharingALayoutDoNotMatch() {
        val first = TestScenes.render(TestScenes.document(1))

        assertTrue(similar(first, TestScenes.recompressed(first)))
        assertFalse(similar(first, TestScenes.render(TestScenes.document(2))))
    }

    @Test
    fun imagesWithoutEnoughDetailAreNotJudged() {
        val solid = TestScenes.render({ _, _ -> TestScenes.gray(90) })
        val gradient = TestScenes.render({ u, v -> TestScenes.gray(((u + v) / 2 * 255).toInt()) })
        val tiny = TestScenes.render(TestScenes.scene(5), fullWidth = 24, fullHeight = 24)

        assertNull(PhotoSampler(solid).detail())
        assertNull(PhotoSampler(gradient).detail())
        assertNull(PhotoSampler(tiny).detail())
        assertNotNull(PhotoSampler(TestScenes.render(TestScenes.scene(5))).detail())
    }

    // 分組

    @Test
    fun resizedRecompressedAndCroppedCopiesAreGrouped_andOthersAreNot() {
        val scene = TestScenes.scene(10)
        val full = TestScenes.render(scene)
        album.add(1, full)
        album.add(2, TestScenes.render(scene, fullWidth = 160, fullHeight = 120))
        album.add(3, TestScenes.recompressed(full))
        album.add(4, TestScenes.render(scene, left = 0.08))
        album.add(5, TestScenes.render(TestScenes.scene(11)))
        album.add(6, TestScenes.render(TestScenes.scene(12)))

        val result = scanCompleted()

        assertEquals(listOf(listOf(1L, 2L, 3L, 4L)), result.groupIds())
        assertEquals(6, result.scannedCount)
        assertEquals(SimilarSkips(), result.skips)
        assertTrue("大小都不同時不必讀原檔", album.opened.isEmpty())
    }

    @Test
    fun burstWithSmallMovementIsGrouped() {
        val background = TestScenes.scene(13)
        repeat(3) { shot ->
            val shift = shot * 0.015
            album.add(
                shot + 1L,
                TestScenes.render(
                    TestScenes.withSubject(background, u = 0.4 + shot * 0.03, v = 0.5),
                    left = shift,
                    right = 1.0 + shift
                )
            )
        }

        assertEquals(listOf(listOf(1L, 2L, 3L)), scanCompleted().groupIds())
    }

    @Test
    fun chainOfCropsNeverPutsDissimilarEndsTogether() {
        val scene = TestScenes.scene(14)
        val first = TestScenes.render(scene, fullWidth = 320, fullHeight = 240)
        val middle = TestScenes.render(scene, fullWidth = 320, fullHeight = 240, left = 0.08)
        val last = TestScenes.render(scene, fullWidth = 320, fullHeight = 240, left = 0.16)

        fun groupsOf(vararg pixels: PhotoPixels): List<List<Long>> {
            album.photos.clear()
            pixels.forEachIndexed { index, photo -> album.add(index + 1L, photo) }
            return scanCompleted().groupIds()
        }

        // 相鄰的兩張確實相似，頭尾不相似
        assertEquals(1, groupsOf(first, middle).size)
        assertEquals(1, groupsOf(middle, last).size)
        assertEquals(0, groupsOf(first, last).size)

        listOf(
            groupsOf(first, middle, last),
            groupsOf(middle, first, last),
            groupsOf(first, last, middle)
        ).forEach { groups -> assertEquals(listOf(2), groups.map { it.size }) }
    }

    @Test
    fun fullGroupStopsGrowing() = runBlocking {
        val sampler = PhotoSampler(TestScenes.render(TestScenes.scene(15)))
        val detail = requireNotNull(sampler.detail())
        val fingerprint = sampler.fingerprint()
        val count = SimilarPhotoGrouper.MAX_GROUP_SIZE + 2
        val grouper = SimilarPhotoGrouper(count) { detail }

        repeat(count) { grouper.add(it.toLong(), fingerprint, detail) }

        assertEquals(listOf(SimilarPhotoGrouper.MAX_GROUP_SIZE, 2), grouper.groups().map { it.size })
        assertEquals(2, grouper.groupCount)
    }

    // 與完全重複的分界

    @Test
    fun groupOfIdenticalFilesIsLeftToTheDuplicateFeature() {
        val pixels = TestScenes.render(TestScenes.scene(20))
        album.add(1, pixels, content = "same file")
        album.add(2, pixels, content = "same file")

        val result = scanCompleted()

        assertTrue(result.groups.isEmpty())
        assertEquals(1, result.identicalGroupCount)
        assertEquals(setOf(1L, 2L), album.opened.toSet())
    }

    @Test
    fun sameSizeAndSameLookWithDifferentBytesIsNotCalledIdentical() {
        val pixels = TestScenes.render(TestScenes.scene(21))
        album.add(1, pixels, content = "file A")
        album.add(2, pixels, content = "file B")

        val result = scanCompleted()

        assertEquals(listOf(listOf(1L, 2L)), result.groupIds())
        assertEquals(0, result.identicalGroupCount)
        assertTrue(result.groups.single().photos.all { it.sharedSha256 == null })
    }

    @Test
    fun filesThatCannotBeVerifiedStayInTheSimilarResult() {
        val pixels = TestScenes.render(TestScenes.scene(22))
        album.add(1, pixels, content = "same file")
        album.add(2, pixels, content = "same file")
        album.filesReadable = false

        val result = scanCompleted()

        assertEquals(listOf(listOf(1L, 2L)), result.groupIds())
        assertEquals(0, result.identicalGroupCount)
    }

    @Test
    fun mixedGroupIsKeptUntilOnlyIdenticalFilesRemain() {
        val pixels = TestScenes.render(TestScenes.scene(23))
        album.add(1, pixels, content = "same file")
        album.add(2, pixels, content = "same file")
        album.add(3, TestScenes.recompressed(pixels), content = "a different size")

        val first = scanCompleted()
        assertEquals(listOf(listOf(1L, 2L, 3L)), first.groupIds())
        assertEquals(setOf(1L, 2L), album.opened.toSet())

        album.photos.remove(3L)
        val second = runBlocking { scanner.recheck(first) } as SimilarScanResult.Completed
        assertTrue(second.groups.isEmpty())
        assertEquals(1, second.identicalGroupCount)
    }

    // 略過、權限與生命週期

    private fun addSimilarPhotos(count: Int) {
        val pixels = TestScenes.render(TestScenes.scene(30))
        for (id in 1L..count) album.add(id, pixels)
    }

    @Test
    fun unreadableAndPlainPhotosAreCountedAndTheRestStillCompared() {
        addSimilarPhotos(4)
        album.add(5, TestScenes.render({ _, _ -> TestScenes.gray(255) }))
        album.beforeLoad = { id ->
            if (id == 1L) throw FileNotFoundException("gone")
            if (id == 2L) throw SecurityException("not selected")
        }

        val result = scanCompleted()

        assertEquals(listOf(listOf(3L, 4L)), result.groupIds())
        assertEquals(SimilarSkips(unreadable = 2, lowDetail = 1), result.skips)
        assertEquals(5, result.scannedCount)
    }

    @Test
    fun photosReplacedOrRemovedDuringScanAreDropped() {
        addSimilarPhotos(4)
        album.beforeLoad = { id ->
            // 由大到小讀取；讀到 1 時，3 已比對過
            if (id == 1L) {
                album.replace(3L)
                album.photos.remove(4L)
            }
        }

        val result = scanCompleted()

        assertEquals(listOf(listOf(1L, 2L)), result.groupIds())
        assertEquals(SimilarSkips(changed = 2), result.skips)
    }

    @Test
    fun deniedAccessReadsNothing() {
        addSimilarPhotos(2)
        album.level = MediaAccessLevel.NONE

        assertEquals(SimilarScanResult.PermissionDenied, scan())
        assertTrue(album.loaded.isEmpty())
    }

    @Test
    fun accessRevokedOrNarrowedDuringScanPublishesNoResult() {
        addSimilarPhotos(3)

        album.beforeLoad = { album.level = MediaAccessLevel.NONE }
        assertEquals(SimilarScanResult.PermissionDenied, scan())
        assertEquals(listOf(3L), album.loaded.toList())

        album.level = MediaAccessLevel.FULL
        album.beforeLoad = { album.level = MediaAccessLevel.PARTIAL }
        assertEquals(SimilarScanResult.AccessChanged, scan())
        assertEquals(listOf(3L, 3L), album.loaded.toList())
    }

    @Test
    fun incompleteListIsAFailureRatherThanAnEmptyResult() {
        addSimilarPhotos(2)
        album.listFailure = IllegalStateException("cursor closed")

        assertEquals(SimilarScanResult.Failed, scan())
        assertTrue(album.loaded.isEmpty())
    }

    @Test
    fun emptyAlbumCompletesWithoutGroups() {
        val result = scanCompleted()

        assertTrue(result.groups.isEmpty())
        assertEquals(0, result.scannedCount)
    }

    @Test
    fun photosBeyondTheLimitAreReported() {
        addSimilarPhotos(3)

        val result = scan(SimilarPhotoScanner(album, album, maxPhotos = 2)) as SimilarScanResult.Completed

        assertEquals(listOf(listOf(2L, 3L)), result.groupIds())
        assertEquals(2, result.scannedCount)
        assertEquals(1, result.beyondLimitCount)
        assertEquals(listOf(3L, 2L), album.loaded.toList())
    }

    @Test
    fun cancellingStopsBeforeTheNextPhoto() = runBlocking {
        addSimilarPhotos(3)
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        album.beforeLoad = {
            reading.countDown()
            release.await(5, TimeUnit.SECONDS)
        }

        val job = launch(Dispatchers.Default) { scanner.scan().collect {} }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        withTimeout(5_000) { job.join() }

        assertEquals(listOf(3L), album.loaded.toList())
    }

    // 縮圖失敗的回退與重試

    private val quickRetryScanner = SimilarPhotoScanner(album, album, retryDelayMillis = 0L)

    @Test
    fun thumbnailFailureFallsBackToSampledDecoding() {
        addSimilarPhotos(3)
        album.sampledReadable = true
        album.beforeLoad = { id -> if (id == 2L) throw FileNotFoundException("no thumbnail") }

        val result = scanCompleted()

        assertEquals(listOf(listOf(1L, 2L, 3L)), result.groupIds())
        assertEquals(SimilarSkips(), result.skips)
        assertEquals(listOf(3L, 2L, 1L), album.loaded.toList())
        assertEquals(listOf(2L), album.sampled.toList())
    }

    @Test
    fun consecutiveTemporaryFailuresAreRetriedAfterTheOtherPhotos() {
        addSimilarPhotos(6)
        val failing = mutableSetOf(2L, 3L, 4L)
        album.beforeLoad = { id -> if (failing.remove(id)) throw FileNotFoundException("temporarily unavailable") }

        val result = scan(quickRetryScanner) as SimilarScanResult.Completed

        assertEquals(listOf((1L..6L).toList()), result.groupIds())
        assertEquals(SimilarSkips(), result.skips)
        assertEquals(6, result.scannedCount)
        assertEquals(listOf(6L, 5L, 4L, 3L, 2L, 1L, 4L, 3L, 2L), album.loaded.toList())
    }

    @Test
    fun permanentFailureIsCountedOnceAndNotRetriedForever() {
        addSimilarPhotos(3)
        album.beforeLoad = { id -> if (id == 1L) throw FileNotFoundException("broken") }

        val result = scan(quickRetryScanner) as SimilarScanResult.Completed

        assertEquals(listOf(listOf(2L, 3L)), result.groupIds())
        assertEquals(SimilarSkips(unreadable = 1), result.skips)
        assertEquals(listOf(3L, 2L, 1L, 1L), album.loaded.toList())
        assertEquals(listOf(1L, 1L), album.sampled.toList())
    }

    @Test
    fun photoWithoutAccessIsNeitherReadAnotherWayNorRetried() {
        addSimilarPhotos(3)
        album.sampledReadable = true
        album.beforeLoad = { id -> if (id == 1L) throw SecurityException("not selected") }

        val result = scan(quickRetryScanner) as SimilarScanResult.Completed

        assertEquals(listOf(listOf(2L, 3L)), result.groupIds())
        assertEquals(SimilarSkips(unreadable = 1), result.skips)
        assertEquals(listOf(3L, 2L, 1L), album.loaded.toList())
        assertTrue(album.sampled.isEmpty())
    }

    @Test
    fun accessRevokedWithTheThumbnailFailureDoesNotTouchTheFile() {
        addSimilarPhotos(2)
        album.sampledReadable = true
        album.beforeLoad = {
            album.level = MediaAccessLevel.NONE
            throw FileNotFoundException("gone")
        }

        assertEquals(SimilarScanResult.PermissionDenied, scan(quickRetryScanner))
        assertEquals(listOf(2L), album.loaded.toList())
        assertTrue(album.sampled.isEmpty())
    }

    @Test
    fun accessRevokedBeforeRetryStopsTheScan() {
        addSimilarPhotos(2)
        album.beforeLoad = { id ->
            if (id == 1L) album.level = MediaAccessLevel.PARTIAL
            throw FileNotFoundException("unavailable")
        }

        assertEquals(SimilarScanResult.AccessChanged, scan(quickRetryScanner))
        assertEquals(listOf(2L, 1L), album.loaded.toList())
    }

    @Test
    fun cancellingWhileWaitingToRetryStopsAtOnce() = runBlocking {
        addSimilarPhotos(2)
        album.beforeLoad = { throw FileNotFoundException("unavailable") }
        val waiting = CountDownLatch(1)
        val slowRetryScanner = SimilarPhotoScanner(album, album, retryDelayMillis = 60_000L)

        val job = launch(Dispatchers.Default) {
            slowRetryScanner.scan().collect { event ->
                if ((event as? SimilarScanEvent.Progress)?.progress is SimilarScanProgress.Retrying) waiting.countDown()
            }
        }
        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        job.cancel()
        withTimeout(5_000) { job.join() }

        assertEquals(listOf(2L, 1L), album.loaded.toList())
    }

    @Test
    fun identicalFilesReadThroughTheFallbackStillBelongToTheDuplicateFeature() {
        val pixels = TestScenes.render(TestScenes.scene(31))
        album.add(1, pixels, content = "same file")
        album.add(2, pixels, content = "same file")
        album.sampledReadable = true
        album.beforeLoad = { throw FileNotFoundException("no thumbnail") }

        val result = scanCompleted()

        assertTrue(result.groups.isEmpty())
        assertEquals(1, result.identicalGroupCount)
        assertEquals(SimilarSkips(), result.skips)
    }

    @Test
    fun sampleSizeKeepsTheDecodedImageSmall_andRejectsHugeSources() {
        val sampleSizeFor = MediaStorePhotoPixelSource.Companion::sampleSizeFor

        assertEquals(1, sampleSizeFor(200, 100))
        assertEquals(1, sampleSizeFor(511, 300))
        assertEquals(2, sampleSizeFor(512, 300))
        assertEquals(8, sampleSizeFor(4000, 3000))
        assertEquals(8, sampleSizeFor(3000, 4000))
        assertEquals(32, sampleSizeFor(12000, 9000))
        assertThrows(IllegalArgumentException::class.java) { sampleSizeFor(16320, 12240) }
    }

    @Test
    fun recheckDropsStalePhotosAndRejectsChangedAccess() {
        addSimilarPhotos(3)
        val first = scanCompleted()

        album.photos.remove(1L)
        val second = runBlocking { scanner.recheck(first) } as SimilarScanResult.Completed
        assertEquals(listOf(listOf(2L, 3L)), second.groupIds())

        album.replace(2L)
        val third = runBlocking { scanner.recheck(second) } as SimilarScanResult.Completed
        assertTrue(third.groups.isEmpty())

        album.level = MediaAccessLevel.PARTIAL
        assertEquals(SimilarScanResult.AccessChanged, runBlocking { scanner.recheck(first) })
        album.level = MediaAccessLevel.NONE
        assertEquals(SimilarScanResult.PermissionDenied, runBlocking { scanner.recheck(first) })
    }
}
