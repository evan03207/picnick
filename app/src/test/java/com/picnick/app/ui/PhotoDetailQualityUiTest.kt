package com.picnick.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.memory.MemoryCache
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.ui.screens.PhotoDetailScreen
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 以正式詳情頁驗證：旋轉直拍底圖為全彩；雙擊放大停穩後才重讀原檔；撤權後不再讀取 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h914dp-420dpi")
class PhotoDetailQualityUiTest {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())

    private fun pumpUntil(timeoutMs: Long = 8000, done: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!done() && System.nanoTime() < end) {
            loop.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(3)
        }
    }

    @Test
    fun rotatedBaseIsFullColourAndZoomReadsOriginalOnlyWhileAuthorised() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val file = File(ctx.cacheDir, "ui.jpg")
        Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888).also { b ->
            Canvas(b).drawColor(Color.rgb(90, 140, 200))
            file.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            b.recycle()
        }
        ExifInterface(file).apply { setAttribute(ExifInterface.TAG_ORIENTATION, "6"); saveAttributes() }
        val uri = Uri.parse("content://media/external/images/media/7")
        val opens = AtomicInteger()
        Shadows.shadowOf(ctx.contentResolver).registerInputStreamSupplier(uri) { opens.incrementAndGet(); file.inputStream() }
        var stamp = PhotoVisibilityStamp(7, true, 1, 1)
        val images = ImageLoader.Builder(ctx).allowRgb565(true)
            .components { add(VisibilityGuardInterceptor(ctx, { true }, { stamp })) }
            .memoryCache { MemoryCache.Builder(ctx).maxSizeBytes(64 * 1024 * 1024).build() }.build()
        Coil.setImageLoader(images)

        val photo = PhotoEntity(
            mediaId = 7, contentUri = uri.toString(), displayName = "a.jpg", bucketName = "Camera",
            dateTakenMillis = 1, dateModifiedSeconds = 1, width = 3000, height = 4000,
            isScreenshot = false, mediaInstanceId = 1, contentVersion = 1
        )
        val stampCalls = AtomicInteger()
        val flow = MutableStateFlow<PhotoEntity?>(photo)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            PhotoDetailScreen(
                photoIds = listOf(7), initialPhotoId = 7, loadPhoto = { flow }, onBack = {},
                onToggleFavorite = {}, onDeletedConfirmed = {}, loadStamp = { stampCalls.incrementAndGet(); stamp }
            )
        }
        try {
            nudge(controller.get())
            val key = MemoryCache.Key(MediaStoreThumbFetcher.detailMemoryKey(7, 1, 1))
            pumpUntil { images.memoryCache!![key] != null }
            val base = images.memoryCache!![key]!!.bitmap
            assertEquals(Bitmap.Config.ARGB_8888, base.config)
            val opensAtFit = opens.get()
            assertEquals("1x 不得讀取高清", 0, stampCalls.get())

            doubleTap(controller.get())
            // 開檔前與交付前各驗一次
            pumpUntil { stampCalls.get() >= 2 }
            assertTrue("放大停穩後應重讀原檔", opens.get() > opensAtFit)

            doubleTap(controller.get()) // 還原
            pumpUntil(600) { false }
            stamp = stamp.copy(isVisible = false)
            val opensBeforeRevokedZoom = opens.get()
            val callsBefore = stampCalls.get()
            doubleTap(controller.get())
            pumpUntil { stampCalls.get() > callsBefore }
            pumpUntil(300) { false }
            assertEquals("撤權後不得再開啟原檔", opensBeforeRevokedZoom, opens.get())
        } finally {
            controller.pause().stop().destroy()
            // Compose 的主執行緒排程器為全程序共用；抽乾待處理的幀，避免影響同一 JVM 的後續測試
            repeat(20) { loop.idleFor(16, TimeUnit.MILLISECONDS) }
        }
    }

    /** 放大後停在小數像素：對齊造成的位移不得讓舊位置先載入一次。一次完整載入恰好核對身分兩次 */
    @Test
    fun settlingOffThePixelGridLoadsTheOriginalOnlyOnce() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        // 此長寬比在 2.5x 時，垂直原點必為小數，停穩後一定需要對齊
        val width = 3001
        val height = 3997
        val file = File(ctx.cacheDir, "settle.jpg")
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { b ->
            file.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            b.recycle()
        }
        val uri = Uri.parse("content://media/external/images/media/9")
        val opens = AtomicInteger()
        Shadows.shadowOf(ctx.contentResolver).registerInputStreamSupplier(uri) { opens.incrementAndGet(); file.inputStream() }
        val images = ImageLoader.Builder(ctx)
            .memoryCache { MemoryCache.Builder(ctx).maxSizeBytes(64 * 1024 * 1024).build() }.build()
        Coil.setImageLoader(images)
        val flow = MutableStateFlow<PhotoEntity?>(
            PhotoEntity(
                mediaId = 9, contentUri = uri.toString(), displayName = "s.jpg", bucketName = "Camera",
                dateTakenMillis = 1, dateModifiedSeconds = 1, width = width, height = height,
                isScreenshot = false, mediaInstanceId = 1, contentVersion = 1
            )
        )
        val stampCalls = AtomicInteger()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            PhotoDetailScreen(
                photoIds = listOf(9), initialPhotoId = 9, loadPhoto = { flow }, onBack = {},
                onToggleFavorite = {}, onDeletedConfirmed = {},
                loadStamp = { stampCalls.incrementAndGet(); PhotoVisibilityStamp(9, true, 1, 1) }
            )
        }
        try {
            nudge(controller.get())
            val key = MemoryCache.Key(MediaStoreThumbFetcher.detailMemoryKey(9, 1, 1))
            pumpUntil { images.memoryCache!![key] != null }
            val opensAtFit = opens.get()

            doubleTap(controller.get())
            pumpUntil { stampCalls.get() >= 2 }
            pumpUntil(600) { false }

            assertTrue("停穩後仍須讀取原檔", opens.get() > opensAtFit)
            assertEquals("開檔前與交付前各一次，不得有被放棄的載入", 2, stampCalls.get())

            // 還原後再放大到相同位置：只略過對齊自己的通知，使用者的操作仍須重新載入
            doubleTap(controller.get())
            pumpUntil(600) { false }
            assertEquals("還原不得讀取原檔", 2, stampCalls.get())
            doubleTap(controller.get())
            pumpUntil { stampCalls.get() >= 4 }
            pumpUntil(600) { false }
            assertEquals("再次放大須完整載入一次", 4, stampCalls.get())
        } finally {
            controller.pause().stop().destroy()
            repeat(20) { loop.idleFor(16, TimeUnit.MILLISECONDS) }
        }
    }

    /** Robolectric 在 setContent 後要有一次輸入才會完成首次排版；以立即取消的觸控喚醒 */
    private fun nudge(activity: ComponentActivity) {
        loop.idleFor(300, TimeUnit.MILLISECONDS)
        val t = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)) {
            activity.window.decorView.dispatchTouchEvent(MotionEvent.obtain(t, t, action, 5f, 5f, 0))
        }
    }

    private fun doubleTap(activity: ComponentActivity) {
        val view = activity.window.decorView
        val x = view.width / 2f
        val y = view.height / 2f
        repeat(2) {
            val t = SystemClock.uptimeMillis()
            view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
            loop.idleFor(20, TimeUnit.MILLISECONDS)
            view.dispatchTouchEvent(MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0))
            loop.idleFor(70, TimeUnit.MILLISECONDS)
        }
    }
}
