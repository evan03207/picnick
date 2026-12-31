package com.picnick.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.EventListener
import coil.ImageLoader
import coil.request.ImageRequest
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

/** 以正式詳情頁派送觸控：縮放期間不重新要求底圖；雙指後單指殘留滑動不翻頁、不關閉 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h914dp-420dpi")
class PhotoDetailGestureUiTest {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())
    private fun pump(times: Int) = repeat(times) { loop.idleFor(16, TimeUnit.MILLISECONDS); Thread.sleep(2) }

    @Test
    fun pinchThenLiftOneFingerNeitherFlipsPageNorDismisses() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val file = File(ctx.cacheDir, "g.jpg")
        file.outputStream().use {
            Bitmap.createBitmap(3000, 4000, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 80, it)
        }
        val flows = listOf(7L, 8L).associateWith { id ->
            val uri = Uri.parse("content://media/external/images/media/$id")
            Shadows.shadowOf(ctx.contentResolver).registerInputStreamSupplier(uri) { file.inputStream() }
            MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = id, contentUri = uri.toString(), displayName = "$id.jpg", bucketName = "Camera",
                    dateTakenMillis = 1, dateModifiedSeconds = 1, width = 3000, height = 4000,
                    isScreenshot = false, mediaInstanceId = 1, contentVersion = 1
                )
            )
        }
        val baseRequests = mutableListOf<String>()
        Coil.setImageLoader(
            ImageLoader.Builder(ctx).eventListener(object : EventListener {
                override fun onStart(request: ImageRequest) {
                    val key = request.memoryCacheKey?.key.orEmpty()
                    if (key.startsWith("detail_")) synchronized(baseRequests) { baseRequests += key }
                }
            }).build()
        )
        val stamped = mutableListOf<Long>()
        var backs = 0
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            PhotoDetailScreen(
                photoIds = listOf(7, 8), initialPhotoId = 7, loadPhoto = { flows.getValue(it) },
                onBack = { backs++ }, onToggleFavorite = {}, onDeletedConfirmed = {},
                loadStamp = { synchronized(stamped) { stamped += it }; PhotoVisibilityStamp(it, true, 1, 1) }
            )
        }
        try {
            pump(20)
            touch(controller.get(), MotionEvent.ACTION_DOWN, 5f to 5f)
            touch(controller.get(), MotionEvent.ACTION_CANCEL, 5f to 5f)
            pump(40)
            val before = synchronized(baseRequests) { baseRequests.toList() }
            assertTrue(before.isNotEmpty())

            val a = controller.get()
            // 雙指張開放大
            touch(a, MotionEvent.ACTION_DOWN, 500f to 1200f)
            touch(a, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 500f to 1200f, 600f to 1200f)
            for (i in 1..12) touch(a, MotionEvent.ACTION_MOVE, 500f - i * 15 to 1200f, 600f + i * 15 to 1200f)
            // 捏回原尺寸後放開一指，另一指大幅水平與垂直滑動
            for (i in 12 downTo 0) touch(a, MotionEvent.ACTION_MOVE, 500f - i * 15 to 1200f, 600f + i * 15 to 1200f)
            touch(a, MotionEvent.ACTION_MOVE, 540f to 1200f, 560f to 1200f)
            touch(a, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 540f to 1200f, 560f to 1200f)
            for (i in 1..12) touch(a, MotionEvent.ACTION_MOVE, 540f - i * 35 to 1200f + i * 60)
            touch(a, MotionEvent.ACTION_UP, 120f to 1920f)
            pump(40)

            assertEquals("不得觸發下滑關閉", 0, backs)
            assertEquals("縮放不得重新要求底圖", before, synchronized(baseRequests) { baseRequests.toList() })

            // 仍停在第一張：放大後只驗證第一張的身分
            synchronized(stamped) { stamped.clear() }
            repeat(2) {
                touch(a, MotionEvent.ACTION_DOWN, 500f to 1200f)
                touch(a, MotionEvent.ACTION_UP, 500f to 1200f)
                loop.idleFor(60, TimeUnit.MILLISECONDS)
            }
            pump(60)
            assertEquals(setOf(7L), synchronized(stamped) { stamped.toSet() })
        } finally {
            controller.pause().stop().destroy()
            // Compose 的主執行緒排程器為全程序共用；抽乾待處理的幀，避免影響同一 JVM 的後續測試
            repeat(20) { loop.idleFor(16, TimeUnit.MILLISECONDS) }
        }
    }

    private var downTime = 0L
    private fun touch(activity: ComponentActivity, action: Int, vararg points: Pair<Float, Float>) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        val props = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f }
        }
        val e = MotionEvent.obtain(downTime, now, action, points.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        activity.window.decorView.dispatchTouchEvent(e)
        e.recycle()
        loop.idleFor(16, TimeUnit.MILLISECONDS)
    }
}
