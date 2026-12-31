package com.picnick.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.CachePolicy
import coil.request.Disposable
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.SuccessResult
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.DENSE_THUMB_MAX_UPSCALE
import com.picnick.app.ui.screens.DenseThumb
import com.picnick.app.ui.screens.GroupingGranularity
import com.picnick.app.ui.screens.ThumbUpgrade
import com.picnick.app.ui.screens.ThumbUpgradeQueue
import com.picnick.app.ui.screens.TimelineGroupCache
import com.picnick.app.ui.screens.VisibleLoadTracker
import com.picnick.app.ui.screens.VisibleThumbLimiter
import com.picnick.app.ui.screens.loadUpgradedThumb
import com.picnick.app.ui.screens.upgradeDecodeSize
import com.picnick.app.ui.screens.visibleCrop
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** F-085：停穩後依實際方框提升縮圖清晰度的判斷、分批、取消與驗證 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ThumbUpgradeTest {
    /**
     * 同一程序曾顯示過 Compose 畫面時，改動 Compose 狀態會在主執行緒排入一次更新。
     * 若留到案例結束才被 Robolectric 清掉，Compose 會一直以為已排定，後續測試的畫面全部空白。
     */
    @After
    fun drainComposeUpdates() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private class SizedPainter(override val intrinsicSize: Size) : Painter() {
        override fun DrawScope.onDraw() = Unit
    }

    /** 低清圖為 [source]、畫在 [box] 方框的一張縮圖；載入由測試決定何時完成 */
    private class Thumb(queue: ThumbUpgradeQueue, key: Any, box: Size, source: Size) {
        val loads = mutableListOf<CompletableDeferred<Painter>>()
        val boxes = mutableListOf<IntSize>()
        var ready: Painter? = null
        var denied = 0
        val upgrade = ThumbUpgrade(
            key = key,
            queue = queue,
            contentScale = ContentScale.Crop,
            load = { size ->
                boxes += size
                CompletableDeferred<Painter>().also { loads += it }.await()
            },
            onReady = { ready = it },
            onDenied = { denied++ }
        )

        init {
            upgrade.box = box
            upgrade.onShown(source)
        }
    }

    private val queue = ThumbUpgradeQueue()
    private fun square(px: Float) = Size(px, px)
    private fun thumb(key: Any, box: Float, source: Float) = Thumb(queue, key, square(box), square(source))
    private fun settled() = CoroutineScope(Dispatchers.Unconfined + Job())

    @Test
    fun onlyVisibleBlurryThumbsAreUpgradedTwoAtATime() {
        // 3 欄方框約 356px、4:3 照片的 256px 縮圖裁切後有效 192px
        val blurry = List(4) { thumb("visible", 356f, 192f) }
        val dense = thumb("visible", 130f, 192f)
        val offscreen = thumb("offscreen", 356f, 192f)
        val scope = settled()
        fun next() = queue.startNext(scope) { it.key == "visible" }

        next()
        next()
        assertEquals("同時最多兩張", listOf(1, 1, 0, 0), blurry.map { it.loads.size })
        assertEquals("依實際方框像素載入", listOf(IntSize(356, 356)), blurry[0].boxes)
        assertNull("就緒前不得更動低清圖", blurry[0].ready)

        val sharp = SizedPainter(square(356f))
        blurry[0].loads.single().complete(sharp)
        assertSame(sharp, blurry[0].ready)
        next()
        assertEquals(listOf(1, 1, 1, 0), blurry.map { it.loads.size })
        blurry.take(3).drop(1).forEach { it.loads.single().complete(sharp) }
        next()
        blurry[3].loads.single().complete(sharp)
        next()
        assertEquals("已清晰的不得重複載入", listOf(1, 1, 1, 1), blurry.map { it.loads.size })
        assertEquals("8 欄縮圖已足夠清晰", 0, dense.loads.size)
        assertEquals("畫面外不得載入", 0, offscreen.loads.size)
        scope.cancel()
    }

    /** 直式縮圖長邊很大，但裁成寬方框後的有效寬度不足，仍須提升 */
    @Test
    fun decisionUsesCroppedSizeNotLongestEdge() {
        val portrait = Thumb(queue, "a", Size(250f, 150f), Size(144f, 256f))
        val landscape = Thumb(queue, "b", Size(250f, 150f), Size(256f, 192f))
        val scope = settled()
        queue.startNext(scope) { true }
        assertEquals(1, portrait.loads.size)
        assertEquals(0, landscape.loads.size)
        scope.cancel()
    }

    @Test
    fun scrollingAgainCancelsAndTheNextRestStartsOver() {
        val a = thumb("a", 356f, 192f)
        val first = settled()
        queue.startNext(first) { true }
        first.cancel()
        a.loads.single().complete(SizedPainter(square(356f)))
        assertNull("取消後才送達的結果不得顯示", a.ready)

        val second = settled()
        queue.startNext(second) { true }
        assertEquals("再次停穩須重新載入", 2, a.loads.size)
        a.loads.last().complete(SizedPainter(square(356f)))
        assertTrue(a.ready != null)

        // 離屏：不再載入，也不接受遲到的結果
        val b = thumb("b", 356f, 192f)
        queue.startNext(second) { true }
        b.upgrade.release()
        b.loads.single().complete(SizedPainter(square(356f)))
        queue.startNext(second) { true }
        assertNull(b.ready)
        assertEquals(1, b.loads.size)
        second.cancel()
    }

    /** QA-50：手指按著時不開始新的解碼；已開始的不取消、完成照樣換上，放手後立即接續其餘的 */
    @Test
    fun pausedQueueStartsNothingNewButKeepsWhatIsAlreadyDecoding() {
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R = onFrame(System.nanoTime())
        }
        val thumbs = List(4) { thumb("visible", 356f, 192f) }
        fun starts() = thumbs.map { it.loads.size }
        var paused by mutableStateOf(true)
        fun pause(value: Boolean) {
            paused = value
            Snapshot.sendApplyNotifications()
        }

        val scope = CoroutineScope(Dispatchers.Unconfined + Job() + clock)
        scope.launch { queue.run(isPaused = { paused }) { true } }
        assertEquals("按著時不得開始", listOf(0, 0, 0, 0), starts())
        pause(false)
        assertEquals("放手後接續", listOf(1, 1, 0, 0), starts())

        pause(true)
        val sharp = SizedPainter(square(356f))
        thumbs[0].loads.single().complete(sharp)
        assertSame("已開始的解碼不得白做", sharp, thumbs[0].ready)
        thumbs[1].loads.single().complete(sharp)
        assertEquals("空出名額也不得在按著時開始", listOf(1, 1, 0, 0), starts())
        pause(false)
        assertEquals(listOf(1, 1, 1, 1), starts())
        scope.cancel()
    }

    @Test
    fun failureKeepsLowResWhileDenialRemovesIt() {
        val failing = thumb("a", 356f, 192f)
        val denied = thumb("b", 356f, 192f)
        val scope = settled()
        queue.startNext(scope) { true }
        failing.loads.single().completeExceptionally(IllegalStateException("decode"))
        denied.loads.single().completeExceptionally(SecurityException("revoked"))
        queue.startNext(scope) { true }
        assertEquals("一般失敗保留低清", 0, failing.denied)
        assertNull(failing.ready)
        assertEquals("撤權或版本不符須移除已顯示的內容", 1, denied.denied)
        assertEquals("不得反覆重試", listOf(1, 1), listOf(failing, denied).map { it.loads.size })
        scope.cancel()
    }

    @Test
    fun largerBoxAfterColumnChangeUpgradesAgainButSmallOriginalDoesNotLoop() {
        val a = thumb("a", 356f, 192f)
        val scope = settled()
        queue.startNext(scope) { true }
        a.loads.last().complete(SizedPainter(square(356f)))

        a.upgrade.box = square(530f)
        queue.startNext(scope) { true }
        assertEquals("換成 2 欄後方框變大", IntSize(530, 530), a.boxes.last())
        val sharp = a.ready
        // 原圖只有 300px：不得換成更差的圖，也不得一再重試
        a.loads.last().complete(SizedPainter(square(300f)))
        assertSame(sharp, a.ready)
        queue.startNext(scope) { true }
        assertEquals(2, a.loads.size)
        a.upgrade.box = square(130f)
        queue.startNext(scope) { true }
        assertEquals("欄數變多不必重新載入", 2, a.loads.size)
        scope.cancel()
    }

    /** 排隊的只有確實需要的：已足夠、已完成、已失敗、撤權、離屏的都不得留在佇列；取消的留待下次 */
    @Test
    fun onlyThumbsThatStillNeedUpgradingStayQueued() {
        val clear = thumb("clear", 130f, 192f)
        assertEquals("已足夠清晰的不排隊", 0, queue.size)

        val a = thumb("a", 356f, 192f)
        val b = thumb("b", 356f, 192f)
        assertEquals(2, queue.size)
        val first = settled()
        queue.startNext(first) { true }
        first.cancel()
        assertEquals("取消的仍需提升", 2, queue.size)

        val scope = settled()
        queue.startNext(scope) { true }
        a.loads.last().complete(SizedPainter(square(356f)))
        b.loads.last().completeExceptionally(IllegalStateException("decode"))
        assertEquals("完成或失敗後不再排隊", 0, queue.size)

        clear.upgrade.box = square(356f)
        assertEquals("方框變大後才需要", 1, queue.size)
        queue.startNext(scope) { true }
        clear.loads.single().completeExceptionally(SecurityException("revoked"))
        clear.upgrade.box = square(530f)
        assertEquals("撤權後不得再排隊", 0, queue.size)

        a.upgrade.box = square(530f)
        assertEquals(1, queue.size)
        a.upgrade.release()
        a.upgrade.box = square(800f)
        assertEquals("離屏後不得再排隊", 0, queue.size)
        scope.cancel()
    }

    /** 掃描補上尺寸時 contentVersion 不變；分組快取不得沿用舊尺寸，否則會誤判原圖太小而一直不提升 */
    @Test
    fun groupCacheKeyChangesWithPhotoDimensions() {
        fun key(width: Int, height: Int) = TimelineGroupCache.key(
            listOf(TimelinePhotoRow(1L, "content://x/1", "1", 0L, false, width, height)), GroupingGranularity.MONTH
        )
        assertEquals(4, setOf(key(0, 0), key(100, 100), key(4000, 3000), key(3000, 4000)).size)
        assertEquals("內容相同仍須命中快取", key(4000, 3000), key(4000, 3000))
    }

    private object Sent : Disposable {
        override val job: Deferred<ImageResult> = CompletableDeferred()
        override val isDisposed = false
        override fun dispose() = Unit
    }

    /** 6..8 欄整列中的一格，低清圖裁切後邊長 [source]，送出請求時立即顯示 */
    private fun denseThumb(source: Float, sharp: MutableList<IntSize>) = DenseThumb(
        "row", VisibleThumbLimiter { 1L }, VisibleLoadTracker(), false, queue,
        loadSharp = { box ->
            sharp += box
            SizedPainter(Size(box.width.toFloat(), box.height.toFloat()))
        },
        maxUpscale = DENSE_THUMB_MAX_UPSCALE
    ) { _, onResult ->
        onResult(Result.success(SizedPainter(square(source))))
        Sent
    }

    /** QA-50：8 欄（方框約 131px）連長截圖的縮圖都夠用，不得排入任何高清工作；換成 6 欄才需要 */
    @Test
    fun eightColumnThumbsNeverQueueButLargerBoxesStillSharpen() {
        val sharp = mutableListOf<IntSize>()
        val normal = denseThumb(192f, sharp)
        val screenshot = denseThumb(115f, sharp)
        for (thumb in listOf(normal, screenshot)) {
            thumb.onDrawn(square(131f))
            thumb.onRemembered()
            repeat(3) { thumb.onDrawn(square(131f)) }
            assertTrue(thumb.image != null)
        }
        assertEquals("8 欄不得排隊", 0, queue.size)

        val scope = settled()
        for (thumb in listOf(normal, screenshot)) repeat(2) { thumb.onDrawn(square(175f)) }
        assertEquals("6 欄時只有長截圖不夠清晰", 1, queue.size)
        queue.startNext(scope) { true }
        assertEquals(listOf(IntSize(175, 175)), sharp)
        assertEquals(square(175f), screenshot.image?.intrinsicSize)
        assertEquals(0, queue.size)

        for (thumb in listOf(normal, screenshot)) {
            thumb.onForgotten()
            thumb.onDrawn(square(356f))
        }
        assertEquals("離屏後不得再排隊", 0, queue.size)
        scope.cancel()
    }

    @Test
    fun decodeSizeCoversTheBoxAndNeverFallsBackToTheSmallThumbnail() {
        assertEquals(IntSize(356, 356), upgradeDecodeSize(IntSize(356, 356)))
        val small = upgradeDecodeSize(IntSize(252, 200))
        assertTrue("$small", maxOf(small.width, small.height) > 320 && small.width >= 252 && small.height >= 200)
        assertEquals("比例不變", 252f / 200f, small.width.toFloat() / small.height, 0.01f)

        // 全景照片只留方框可見的中央部分
        assertEquals(Rect(4500, 0, 5500, 1000), visibleCrop(10_000, 1_000, IntSize(356, 356)))
        assertEquals(Rect(0, 500, 3000, 3500), visibleCrop(3000, 4000, IntSize(400, 400)))
        assertEquals(Rect(0, 0, 400, 200), visibleCrop(400, 200, IntSize(800, 400)))
    }

    /** 解碼期間 [duringDecode] 可改變授權；回傳結果或例外 */
    private fun load(stamp: () -> PhotoVisibilityStamp, duringDecode: () -> Unit): Pair<Result<Any>, List<ImageRequest>> {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val decoded = mutableListOf<ImageRequest>()
        val decoder = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                decoded += chain.request
                duringDecode()
                val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.RGB_565)
                return SuccessResult(BitmapDrawable(context.resources, bitmap), chain.request, DataSource.DISK)
            }
        }
        val images = ImageLoader.Builder(context).components {
            add(VisibilityGuardInterceptor(context, { stamp().isVisible }, { stamp() }))
            add(decoder)
        }.build()
        Coil.setImageLoader(images)
        try {
            val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
            val job = scope.async {
                runCatching<Any> {
                    loadUpgradedThumb(context, images, "content://media/external/images/media/7", IntSize(356, 356), crop = true)
                }
            }
            repeat(100) {
                if (!job.isCompleted) {
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                    Thread.sleep(5)
                }
            }
            assertTrue("載入應完成", job.isCompleted)
            return runBlocking { job.await() } to decoded
        } finally {
            Coil.setImageLoader(ImageLoader(context))
        }
    }

    @Test
    fun upgradedThumbIsVerifiedAgainAfterDecodingAndNeverCached() {
        val valid = PhotoVisibilityStamp(7L, true, 1L, 1L)
        val (ok, requests) = load({ valid }) {}
        assertTrue("$ok", ok.isSuccess)
        val request = requests.single()
        assertEquals("高清圖不得擠掉快滑用的小縮圖", CachePolicy.DISABLED, request.memoryCachePolicy)
        assertEquals("不得新增磁碟快取", CachePolicy.DISABLED, request.diskCachePolicy)

        for (changed in listOf(valid.copy(isVisible = false), valid.copy(contentVersion = 2L), valid.copy(mediaInstanceId = 2L))) {
            var now = valid
            val (result, _) = load({ now }) { now = changed }
            assertTrue("解碼期間變成 $changed：$result", result.exceptionOrNull() is SecurityException)
        }
    }
}
