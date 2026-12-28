package com.picnick.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.memory.MemoryCache
import coil.request.Disposable
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.Parameters
import coil.request.SuccessResult
import coil.size.Size
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.TimelineGridItem
import com.picnick.app.ui.screens.TimelineLoadState
import com.picnick.app.ui.screens.TimelinePrefetchController
import com.picnick.app.ui.screens.TimelineVelocityStateMachine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimelineThumbSchedulerTest {

    private class FakeDisposable : Disposable {
        @Volatile
        override var isDisposed: Boolean = false
            private set
        override val job: Deferred<ImageResult> = CompletableDeferred()
        override fun dispose() {
            isDisposed = true
        }
    }

    private fun photoItems(count: Int, instanceId: Long = 1L, version: Long = 1L): List<TimelineGridItem> =
        (1..count).map { idx ->
            TimelineGridItem.Photo(
                key = "photo_$idx",
                row = TimelinePhotoRow(
                    mediaId = idx.toLong(),
                    contentUri = "content://media/external/images/media/$idx",
                    displayName = "IMG_$idx.jpg",
                    dateTakenMillis = 1_700_000_000_000L - idx * 1000L,
                    isFavorite = false,
                    width = 1000,
                    height = 1000,
                    mediaInstanceId = instanceId,
                    contentVersion = version
                ),
                year = 2026,
                month = 12
            )
        }

    @Test
    fun velocityStateMachineEnforcesPriorityHysteresisSettleAndInitialSettled() {
        var nowNs = 1_000_000_000L
        val sm = TimelineVelocityStateMachine(
            enterFastViewportsPerSec = 2.2f,
            exitFastViewportsPerSec = 0.8f,
            settleDelayMs = 110L,
            nanoTimeProvider = { nowNs }
        )

        // 初次進入直接為 SETTLED，不加停穩延遲
        assertEquals(TimelineLoadState.SETTLED, sm.state)
        assertFalse(sm.needsSettleDelay)

        // 首筆取樣 + 慢速瀏覽（0.5 viewports/sec）
        sm.onScrollSample(0, 0, 12, 300, 3, 1200, isScrollInProgress = true, isScrubbing = false)
        nowNs += 500_000_000L // +0.5s
        sm.onScrollSample(3, 0, 12, 300, 3, 1200, isScrollInProgress = true, isScrubbing = false)
        assertEquals(TimelineLoadState.SLOW_BROWSE, sm.state)

        // 高速滑動（6 viewports/sec >= 2.2）-> 進入 FAST_SCROLL
        nowNs += 200_000_000L // +0.2s
        sm.onScrollSample(18, 0, 12, 300, 3, 1200, isScrollInProgress = true, isScrubbing = false)
        assertEquals(TimelineLoadState.FAST_SCROLL, sm.state)
        assertTrue(sm.state.memoryOnlyVisible)
        assertEquals(0, sm.state.prefetchBudget)

        // 遲滯區間（1.5 viewports/sec，介於 0.8 與 2.2 之間）維持 FAST_SCROLL 不抖動
        nowNs += 500_000_000L
        sm.onScrollSample(27, 0, 12, 300, 3, 1200, isScrollInProgress = true, isScrubbing = false)
        assertEquals(TimelineLoadState.FAST_SCROLL, sm.state)

        // 停止滑動 -> 進入停穩等待，時間到才轉回 SETTLED
        nowNs += 100_000_000L
        sm.onScrollSample(27, 0, 12, 300, 3, 1200, isScrollInProgress = false, isScrubbing = false)
        assertTrue(sm.needsSettleDelay)
        sm.onSettleDelayElapsed(isScrollInProgress = false, isScrubbing = false)
        assertEquals(TimelineLoadState.SETTLED, sm.state)

        // 右側日期拖曳具最高優先，即使未捲動也保持 SCRUBBING
        sm.onScrubbingChanged(isScrubbing = true, pendingScrubScrollApply = true)
        assertEquals(TimelineLoadState.SCRUBBING, sm.state)
        sm.onScrubbingChanged(isScrubbing = false, pendingScrubScrollApply = true)
        assertEquals(TimelineLoadState.SCRUBBING, sm.state)
        sm.onScrubbingChanged(isScrubbing = false, pendingScrubScrollApply = false)
        assertTrue(sm.needsSettleDelay)
        sm.onSettleDelayElapsed(isScrollInProgress = false, isScrubbing = false)
        assertEquals(TimelineLoadState.SETTLED, sm.state)
    }

    @Test
    fun prefetchControllerCancelsOnFastScrollReverseColumnChangeAndRetriesAfterFailure() {
        val controller = TimelinePrefetchController()
        val items = photoItems(60)
        val disposables = mutableListOf<FakeDisposable>()
        val callbacks = mutableListOf<(Boolean) -> Unit>()

        // 1. SLOW_BROWSE 最多預載 8 張
        controller.updateWindow(
            state = TimelineLoadState.SLOW_BROWSE,
            items = items,
            firstVisibleIndex = 0,
            lastVisibleIndex = 11,
            direction = 1,
            targetPx = 256
        ) { _, _, onResult ->
            FakeDisposable().also {
                disposables += it
                callbacks += onResult
            }
        }
        assertEquals(8, controller.activeCount())
        assertEquals(8L, controller.metrics().prefetchEnqueued)

        // 2. 進入 FAST_SCROLL -> 立即取消全部在途預載，新增 0 張
        controller.updateWindow(
            state = TimelineLoadState.FAST_SCROLL,
            items = items,
            firstVisibleIndex = 20,
            lastVisibleIndex = 31,
            direction = 1,
            targetPx = 256
        ) { _, _, _ -> FakeDisposable() }
        assertEquals(0, controller.activeCount())
        assertTrue(disposables.all { it.isDisposed })
        assertEquals(8L, controller.metrics().prefetchCancelled)

        // 3. 切為單欄（800px）停穩 -> 只排 800px，不重複排 256px
        val enqueuedPx = mutableListOf<Int>()
        controller.updateWindow(
            state = TimelineLoadState.SETTLED,
            items = items,
            firstVisibleIndex = 10,
            lastVisibleIndex = 12,
            direction = 1,
            targetPx = 800
        ) { _, key, onResult ->
            enqueuedPx += key.targetPx
            onResult(false) // 模擬失敗，確認可重試
            FakeDisposable()
        }
        assertEquals(14, enqueuedPx.size)
        assertTrue(enqueuedPx.all { it == 800 })

        // 失敗的項目停穩後可重試
        val retryCount = AtomicInteger(0)
        controller.updateWindow(
            state = TimelineLoadState.SETTLED,
            items = items,
            firstVisibleIndex = 10,
            lastVisibleIndex = 12,
            direction = 1,
            targetPx = 800
        ) { _, _, onResult ->
            retryCount.incrementAndGet()
            onResult(true)
            FakeDisposable()
        }
        assertEquals(14, retryCount.get())
    }

    @Test
    fun visibilityGuardMemoryOnlyHitsValidMemorySkipsDiskAndRejectsRevokedOrStale() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder(context).maxSizeBytes(4 * 1024 * 1024).build() }
            .build()
        Coil.setImageLoader(loader)

        var currentStamp: PhotoVisibilityStamp? = PhotoVisibilityStamp(7L, isVisible = true, mediaInstanceId = 10L, contentVersion = 2L)
        val interceptor = VisibilityGuardInterceptor(
            context = context,
            isMediaVisible = { currentStamp?.isVisible == true },
            getMediaStamp = { currentStamp }
        )

        val memKey = MediaStoreThumbFetcher.memoryKey(256, 7L, 10L, 2L)
        val downstreamCalls = AtomicInteger(0)

        fun buildRequest(memoryOnly: Boolean) = ImageRequest.Builder(context)
            .data("content://media/external/images/media/7")
            .size(256)
            .memoryCacheKey(memKey)
            .parameters(
                Parameters.Builder()
                    .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, 10L)
                    .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, 2L)
                    .set(MediaStoreThumbFetcher.PARAM_MEMORY_ONLY, memoryOnly)
                    .build()
            )
            .build()

        fun fakeChain(req: ImageRequest): Interceptor.Chain = object : Interceptor.Chain {
            override val request: ImageRequest = req
            override val size: Size = Size(256, 256)
            override fun withRequest(request: ImageRequest): Interceptor.Chain = fakeChain(request)
            override fun withSize(size: Size): Interceptor.Chain = this
            override suspend fun proceed(request: ImageRequest): ImageResult {
                downstreamCalls.incrementAndGet()
                return SuccessResult(
                    drawable = BitmapDrawable(context.resources, Bitmap.createBitmap(4, 4, Bitmap.Config.RGB_565)),
                    request = request,
                    dataSource = DataSource.DISK
                )
            }
        }

        // 1. 記憶體未命中 + memoryOnly=true -> 直接回傳 MemoryOnlyCacheMissException，0 次下游磁碟/解碼呼叫
        val missRes = interceptor.intercept(fakeChain(buildRequest(memoryOnly = true)))
        assertTrue(missRes is ErrorResult && missRes.throwable is MemoryOnlyCacheMissException)
        assertEquals(0, downstreamCalls.get())

        // 2. 放入合法記憶體快取 + memoryOnly=true -> 直接命中 MEMORY_CACHE，0 次下游呼叫
        loader.memoryCache!![MemoryCache.Key(memKey)] =
            MemoryCache.Value(Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565))
        val hitRes = interceptor.intercept(fakeChain(buildRequest(memoryOnly = true)))
        assertTrue(hitRes is SuccessResult && hitRes.dataSource == DataSource.MEMORY_CACHE)
        assertEquals(0, downstreamCalls.get())

        // 3. 撤權或改版 -> 即使記憶體有圖也必須拒絕並驅逐
        currentStamp = PhotoVisibilityStamp(7L, isVisible = false, mediaInstanceId = 10L, contentVersion = 2L)
        val revokedRes = interceptor.intercept(fakeChain(buildRequest(memoryOnly = true)))
        assertTrue(revokedRes is ErrorResult && revokedRes.throwable is SecurityException)
        assertEquals(0, downstreamCalls.get())
    }
}
