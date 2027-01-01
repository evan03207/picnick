package com.picnick.app.data.media

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 以新的 session 物件讀同一份紀錄檔，代表 App 程序結束後重新開啟。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhotoScanSessionTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val album = FakeSimilarAlbum()
    private val launcher = FakeScanLauncher()

    private fun duplicates(using: PhotoScanLauncher = launcher) = PhotoScans.duplicateSession(app, album, using)

    private fun similar(using: PhotoScanLauncher = launcher) = PhotoScans.similarSession(app, album, album, using)

    private fun store(kind: PhotoScanKind) = PhotoScanStore(PhotoScans.recordFile(app, kind))

    private fun PhotoScanSession<*, *>.startNow() = runBlocking { start().join() }

    private fun PhotoScanSession<*, *>.cancelNow() = runBlocking { cancel().join() }

    private fun PhotoScanSession<*, *>.refreshNow() = runBlocking { refresh().join() }

    private fun PhotoScanSession<*, *>.runNow() = runBlocking { withTimeout(20_000) { runPending() } }

    /** 系統停止背景工作：取消執行，但要求仍然有效。 */
    private fun runInterrupted(session: PhotoScanSession<*, *>, prepare: (stop: () -> Unit) -> Unit) = runBlocking {
        val job = launch(Dispatchers.Default, CoroutineStart.LAZY) { session.runPending() }
        prepare { job.cancel() }
        withTimeout(20_000) { job.join() }
        assertTrue(job.isCancelled)
    }

    private fun DuplicateScanSession.savedIds(): List<List<Long>>? = runBlocking { loadSaved() }?.let { verified ->
        (verified.result as DuplicateScanResult.Completed).groups.map { group -> group.photos.map { it.mediaId } }
    }

    private fun SimilarScanSession.savedSimilarIds(): List<List<Long>>? = runBlocking { loadSaved() }?.let { verified ->
        (verified.result as SimilarScanResult.Completed).groups.map { group -> group.photos.map { it.photo.mediaId } }
    }

    private fun PhotoScanSession<*, *>.end(): ScanEnd? = (activity.value as ScanActivity.Idle).end

    private fun addSameFiles(count: Int) {
        val pixels = TestScenes.render(TestScenes.scene(50))
        for (id in 1L..count) album.add(id, pixels, content = "same file")
    }

    private fun addSimilarPhotos(count: Int) {
        val pixels = TestScenes.render(TestScenes.scene(51))
        for (id in 1L..count) album.add(id, pixels)
    }

    // 恢復

    @Test
    fun duplicateScanContinuesAfterInterruption_withoutReadingFinishedFilesAgain() {
        addSameFiles(5)
        val first = duplicates()
        first.startNow()
        runInterrupted(first) { stop -> album.beforeOpen = { if (album.opened.size == 3) stop() } }
        assertEquals(ScanActivity.Waiting, first.activity.value)
        val finished = album.opened.take(2)

        album.beforeOpen = {}
        album.opened.clear()
        val restarted = duplicates()
        restarted.refreshNow()
        assertEquals(ScanActivity.Waiting, restarted.activity.value)
        assertEquals(1, launcher.ensured)
        restarted.runNow()

        assertEquals(3, album.opened.size)
        assertTrue(album.opened.none { it in finished })
        assertEquals(listOf(listOf(1L, 2L, 3L, 4L, 5L)), restarted.savedIds())
        assertEquals(ScanEnd.COMPLETED, restarted.end())
    }

    @Test
    fun suddenProcessDeathLosesAtMostTheUnsavedBatch() {
        addSameFiles(5)
        val file = File(app.noBackupFilesDir, "sudden_death.db")
        val access = album.access()
        val dying = PhotoScanStore(file, batchSize = 2)
        dying.begin(access)
        val checkpoint = dying.checkpoint(requireNotNull(dying.startRun()))
        // 寫滿一批後再記一筆就結束，沒有機會收尾
        (1L..3L).forEach { checkpoint.recordHash(album.photos.getValue(it).stamp, "hash") }

        val restarted = PhotoScanStore(file)
        val restored = restarted.checkpoint(requireNotNull(restarted.startRun()))
            .restoreHashes(album.photos.values.map { it.stamp })

        assertEquals(setOf(1L, 2L), restored.keys)
    }

    @Test
    fun similarScanContinuesAfterInterruption_keepingGroupsAndLowDetailPhotos() {
        addSimilarPhotos(4)
        album.add(5, TestScenes.render(TestScenes.scene(52)))
        album.add(6, TestScenes.render({ _, _ -> TestScenes.gray(255) }))
        val first = similar()
        first.startNow()
        // 由大到小讀取：6 細節不足、5 不相似、4 與 3 同組，讀到 2 時中斷
        runInterrupted(first) { stop -> album.beforeLoad = { id -> if (id == 2L) stop() } }

        album.loaded.clear()
        // 只有要與新照片比對的 4 和 3 需要重讀細節，6 和 5 已有結論
        album.beforeLoad = { id -> assertTrue("photo $id", id <= 4L) }
        val restarted = similar()
        restarted.runNow()

        assertTrue(album.loaded.containsAll(listOf(2L, 1L)))
        val result = runBlocking { restarted.loadSaved() }?.result as SimilarScanResult.Completed
        assertEquals(listOf(listOf(1L, 2L, 3L, 4L)), result.groups.map { g -> g.photos.map { it.photo.mediaId } })
        assertEquals(6, result.scannedCount)
        assertEquals(SimilarSkips(lowDetail = 1), result.skips)
    }

    @Test
    fun similarScanInterruptedWhileCheckingFilesDoesNotDecodePhotosAgain() {
        addSameFiles(3)
        val first = similar()
        first.startNow()
        runInterrupted(first) { stop -> album.beforeOpen = { if (album.opened.size == 2) stop() } }

        album.beforeOpen = {}
        album.loaded.clear()
        album.opened.clear()
        val restarted = similar()
        restarted.runNow()

        assertTrue(album.loaded.isEmpty())
        assertEquals(2, album.opened.size)
        val result = runBlocking { restarted.loadSaved() }?.result as SimilarScanResult.Completed
        assertEquals(1, result.identicalGroupCount)
    }

    @Test
    fun photosThatFailedBeforeTheInterruptionAreTriedAgain() {
        addSimilarPhotos(3)
        val first = similar()
        first.startNow()
        runInterrupted(first) { stop ->
            album.beforeLoad = { id ->
                if (id == 3L) throw java.io.FileNotFoundException("temporarily unavailable")
                if (id == 1L) stop()
            }
        }

        album.beforeLoad = {}
        val restarted = similar()
        restarted.runNow()

        assertEquals(listOf(listOf(1L, 2L, 3L)), restarted.savedSimilarIds())
    }

    @Test
    fun repeatedCrashesWithoutProgressStopTheAutomaticRetry() {
        addSameFiles(2)
        val session = duplicates()
        session.startNow()
        val crashing = store(PhotoScanKind.DUPLICATES)
        // 只登記啟動、沒有任何進度就消失，等同程序當掉
        repeat(5) { assertFalse(requireNotNull(crashing.startRun()).stalled) }

        val restarted = duplicates()
        restarted.runNow()
        assertEquals(ScanEnd.FAILED, restarted.end())
        assertTrue(album.opened.isEmpty())

        restarted.startNow()
        restarted.runNow()
        assertEquals(listOf(listOf(1L, 2L)), restarted.savedIds())
    }

    // 換檔、刪除與權限

    @Test
    fun photosReplacedOrDeletedDuringTheInterruptionAreNotTakenFromTheCheckpoint() {
        addSameFiles(5)
        val first = duplicates()
        first.startNow()
        runInterrupted(first) { stop -> album.beforeOpen = { if (album.opened.size == 4) stop() } }
        val (replaced, deleted, kept) = album.opened.take(3)

        album.replace(replaced)
        album.photos.remove(deleted)
        album.beforeOpen = {}
        album.opened.clear()
        val restarted = duplicates()
        restarted.runNow()

        assertTrue(replaced in album.opened)
        assertFalse(kept in album.opened)
        assertEquals(listOf((1L..5L).filter { it != deleted }), restarted.savedIds())
    }

    @Test
    fun photoHiddenDuringOneRunIsComparedAgainWhenItReturns() {
        val store = store(PhotoScanKind.SIMILAR)
        store.begin(album.access())
        val stamps = (1L..2L).map { PhotoFileStamp(it, 10L, 100L, 1L) }
        val fingerprint = PhotoFingerprint(0.25f, 42L, LongArray(CROP_WINDOWS.size) { it.toLong() })
        val run = requireNotNull(store.startRun())
        store.checkpoint(run).apply {
            stamps.forEach { recordFeature(PhotoFeatureRecord(it, GroupedPhoto(fingerprint, 7L, limited = true))) }
            flush()
        }

        val withoutFirst = store.checkpoint(run).restoreFeatures(stamps.drop(1)).single()
        assertEquals(stamps[1], withoutFirst.stamp)
        val grouped = requireNotNull(withoutFirst.grouped)
        assertEquals(7L, grouped.groupKey)
        assertTrue(grouped.limited)
        assertEquals(0.25f, grouped.fingerprint.logAspect)
        assertEquals(42L, grouped.fingerprint.fullHash)
        assertTrue(fingerprint.cropHashes.contentEquals(grouped.fingerprint.cropHashes))

        // 第一張重新可見時，不可直接回到原組
        assertEquals(listOf(stamps[1]), store.checkpoint(run).restoreFeatures(stamps).map { it.stamp })
    }

    @Test
    fun accessChangedDuringTheInterruptionReadsNothingAndDropsTheProgress() {
        addSameFiles(4)
        for ((level, end) in listOf(
            MediaAccessLevel.PARTIAL to ScanEnd.ACCESS_CHANGED,
            MediaAccessLevel.NONE to ScanEnd.PERMISSION_DENIED
        )) {
            album.level = MediaAccessLevel.FULL
            album.opened.clear()
            val first = duplicates()
            first.startNow()
            runInterrupted(first) { stop -> album.beforeOpen = { if (album.opened.size == 3) stop() } }

            album.level = level
            album.beforeOpen = {}
            album.opened.clear()
            val restarted = duplicates()
            restarted.runNow()

            assertEquals(end, restarted.end())
            assertTrue(album.opened.isEmpty())
            assertNull(restarted.savedIds())

            album.level = MediaAccessLevel.FULL
            restarted.startNow()
            restarted.runNow()
            assertEquals("從頭讀取", 4, album.opened.size)
            assertTrue(SQLiteDatabase.deleteDatabase(PhotoScans.recordFile(app, PhotoScanKind.DUPLICATES)))
        }
    }

    @Test
    fun savedResultIsVerifiedAgainBeforeUse() {
        addSameFiles(4)
        duplicates().apply { startNow(); runNow() }

        album.replace(1L)
        album.photos.remove(2L)
        assertEquals(listOf(listOf(3L, 4L)), duplicates().savedIds())

        album.level = MediaAccessLevel.PARTIAL
        assertEquals(
            DuplicateScanResult.AccessChanged,
            runBlocking { duplicates().loadSaved() }?.result
        )
        album.level = MediaAccessLevel.NONE
        assertEquals(
            DuplicateScanResult.PermissionDenied,
            runBlocking { duplicates().loadSaved() }?.result
        )
        // 權限恢復後，未變動的照片仍可使用先前的結果
        album.level = MediaAccessLevel.FULL
        assertEquals(listOf(listOf(3L, 4L)), duplicates().savedIds())
    }

    /** F-064：部分授權整批改選時層級不變，舊群組仍須全部剔除；新照片在重新比對後成組 */
    @Test
    fun partialReselectionDropsEveryOldGroup_andRescanFindsTheNewOnes() {
        album.level = MediaAccessLevel.PARTIAL
        addSameFiles(2)
        duplicates().apply { startNow(); runNow() }
        assertEquals(listOf(listOf(1L, 2L)), duplicates().savedIds())

        val pixels = TestScenes.render(TestScenes.scene(54))
        for (id in 1L..2L) album.photos.remove(id)
        for (id in 3L..4L) album.add(id, pixels, content = "new selection")

        val reopened = duplicates()
        assertEquals(emptyList<List<Long>>(), reopened.savedIds())
        reopened.startNow()
        reopened.runNow()
        assertEquals(listOf(listOf(3L, 4L)), reopened.savedIds())
    }

    @Test
    fun recordsContainNoNamesOrAlbums() {
        addSameFiles(2)
        addSimilarPhotosFrom(10L)
        duplicates().apply { startNow(); runNow() }
        similar().apply { startNow(); runNow() }

        val files = requireNotNull(app.noBackupFilesDir.listFiles()).filter { it.name.contains("_scan.db") }
        assertTrue(files.size >= 2)
        files.forEach { file ->
            val text = String(file.readBytes(), Charsets.ISO_8859_1)
            assertFalse(file.name, text.contains("IMG_"))
            assertFalse(file.name, text.contains("Camera"))
        }
    }

    private fun addSimilarPhotosFrom(firstId: Long) {
        val pixels = TestScenes.render(TestScenes.scene(53))
        for (id in firstId..firstId + 1) album.add(id, pixels)
    }

    // 完成紀錄、取消與失敗

    @Test
    fun cancelledRescanKeepsThePreviousResultAndDropsItsProgress() {
        addSameFiles(3)
        val session = duplicates()
        session.startNow()
        session.runNow()

        session.startNow()
        runInterrupted(session) { stop -> album.beforeOpen = { if (album.opened.size == 5) stop() } }
        session.cancelNow()
        assertEquals(ScanEnd.CANCELLED, session.end())
        assertEquals(1, launcher.cancelled)
        assertEquals(listOf(listOf(1L, 2L, 3L)), session.savedIds())

        // 已取消的要求不會再執行，重新開始也不沿用進度
        album.beforeOpen = {}
        album.opened.clear()
        session.runNow()
        assertTrue(album.opened.isEmpty())
        session.startNow()
        session.runNow()
        assertEquals(3, album.opened.size)
    }

    @Test
    fun failedRescanKeepsThePreviousResultUntilARescanSucceeds() {
        addSimilarPhotos(3)
        val session = similar()
        session.startNow()
        session.runNow()

        album.photos.remove(3L)
        album.listFailure = IllegalStateException("cursor closed")
        session.startNow()
        session.runNow()
        assertEquals(ScanEnd.FAILED, session.end())
        assertEquals(listOf(listOf(1L, 2L)), session.savedSimilarIds())
        val kept = requireNotNull(store(PhotoScanKind.SIMILAR).loadSaved())
        assertEquals("完成紀錄未被失敗的重掃改寫", 3, kept.count("scanned"))

        album.listFailure = null
        session.startNow()
        session.runNow()
        assertEquals(ScanEnd.COMPLETED, session.end())
        assertEquals(2, requireNotNull(store(PhotoScanKind.SIMILAR).loadSaved()).count("scanned"))
    }

    @Test
    fun workThatEndsAfterCancellationCannotWriteAnything() {
        addSameFiles(2)
        val store = store(PhotoScanKind.DUPLICATES)
        val cancelled = requireNotNull(store.begin(album.access()))
        val lateCheckpoint = store.checkpoint(requireNotNull(store.startRun()))
        assertTrue(store.cancel())
        val current = requireNotNull(store.begin(album.access()))

        lateCheckpoint.recordHash(album.photos.getValue(1L).stamp, "late")
        lateCheckpoint.flush()
        assertFalse(store.finish(cancelled, ScanEnd.COMPLETED, SavedScan(album.access(), emptyMap(), emptyList(), 1L)))

        assertEquals(current, store.activeRequest())
        assertNull(store.loadSaved())
        val restored = store.checkpoint(requireNotNull(store.startRun()))
            .restoreHashes(album.photos.values.map { it.stamp })
        assertTrue(restored.isEmpty())
    }

    // 重複作業與兩種掃描分離

    @Test
    fun startingTwiceQueuesOneScan_andTheSecondRunHasNothingToDo() {
        addSameFiles(3)
        val session = duplicates()
        session.startNow()
        session.startNow()
        assertEquals(1, launcher.enqueued)

        runBlocking {
            withTimeout(20_000) {
                listOf(1, 2).map { launch(Dispatchers.Default) { session.runPending() } }.forEach { it.join() }
            }
        }
        assertEquals(3, album.opened.size)
    }

    @Test
    fun newScanWaitsUntilTheCancelledOneReleasesItsFile() = runBlocking {
        addSameFiles(2)
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        album.beforeOpen = {
            opened.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        val session = duplicates()
        session.start().join()
        val old = launch(Dispatchers.Default) { session.runPending() }
        assertTrue(opened.await(10, TimeUnit.SECONDS))

        session.cancel().join()
        old.cancel()
        session.start().join()
        val new = launch(Dispatchers.Default) { session.runPending() }
        Thread.sleep(100)
        assertEquals("同時只讀一個檔案", 1, album.opened.size)

        release.countDown()
        withTimeout(20_000) {
            old.join()
            new.join()
        }
        assertEquals(3, album.opened.size)
        assertEquals(ScanEnd.COMPLETED, session.end())
    }

    @Test
    fun theTwoScansKeepSeparateRequestsAndRecords() {
        addSimilarPhotos(3)
        val similarLauncher = FakeScanLauncher()
        val duplicateScan = duplicates()
        val similarScan = similar(similarLauncher)
        duplicateScan.startNow()
        similarScan.startNow()

        duplicateScan.cancelNow()
        assertEquals(0, similarLauncher.cancelled)
        assertNull(store(PhotoScanKind.DUPLICATES).activeRequest())
        assertNotNull(store(PhotoScanKind.SIMILAR).activeRequest())

        similarScan.runNow()
        assertEquals(listOf(listOf(1L, 2L, 3L)), similarScan.savedSimilarIds())
        assertNull(duplicateScan.savedIds())
        assertEquals(ScanEnd.CANCELLED, duplicateScan.end())
    }
}
