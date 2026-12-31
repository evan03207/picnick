package com.picnick.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.ui.screens.MAX_COVER_DECODE_PIXELS
import com.picnick.app.ui.screens.coverDecodeBox
import com.picnick.app.ui.screens.loadUpgradedThumb
import com.picnick.app.ui.screens.visibleCrop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.floor

/** F-085：以真實 JPEG 走正式的驗證與載入路徑，確認封面裁切後的有效解析度與色彩 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class CoverDecodeTest {
    private val uri = "content://media/external/images/media/7"

    /** 1600×1200，每 [stripe] px 黑白交替的直條，最左邊為黑 */
    private fun stripes(stripe: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val black = Paint().apply { color = Color.BLACK }
        for (x in 0 until 1600 step stripe * 2) canvas.drawRect(Rect(x, 0, x + stripe, 1200), black)
        return bitmap
    }

    /**
     * 中央一列中對應到原圖條紋中段的像素：原圖該處是否為黑，以及實際亮度。
     * [shift] 為輸出像素的水平位移，用來對齊裁切取整造成的不足一像素偏差。
     */
    private fun stripeSamples(image: Bitmap, stripe: Int, shift: Float = 0f): List<Pair<Boolean, Int>> {
        val scale = maxOf(image.width / 1600f, image.height / 1200f)
        return (0 until image.width).mapNotNull { x ->
            val at = (800f + (x + 0.5f + shift - image.width / 2f) / scale) / stripe
            val index = floor(at).toInt()
            if (abs(at - index - 0.5f) >= 1f / 6f) null
            else (index % 2 == 0) to Color.green(image.getPixel(x, image.height / 2))
        }
    }

    /** 落在條紋中段卻不夠黑或不夠白的像素數 */
    private fun blurredPixels(image: Bitmap, stripe: Int): Int =
        stripeSamples(image, stripe).count { (black, green) -> if (black) green > 70 else green < 185 }

    /** 與原圖對齊後，明暗與原圖一致的比例；條紋遺失或混疊時約為亂猜的程度 */
    private fun matchRate(image: Bitmap, stripe: Int): Float = (-3..3).maxOf { quarter ->
        val samples = stripeSamples(image, stripe, shift = quarter * 0.25f)
        assertTrue("取樣數不足：${samples.size}", samples.size > 100)
        samples.count { (black, green) -> black == (green < 128) } / samples.size.toFloat()
    }

    private fun load(box: IntSize, fullColor: Boolean, stripe: Int = COARSE_STRIPE): Bitmap {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val jpeg = ByteArrayOutputStream()
            .also { stripes(stripe).compress(Bitmap.CompressFormat.JPEG, 100, it) }.toByteArray()
        Shadows.shadowOf(context.contentResolver).registerInputStreamSupplier(Uri.parse(uri)) { jpeg.inputStream() }
        val stamp: suspend (Long) -> PhotoVisibilityStamp? = { PhotoVisibilityStamp(it, true, 1L, 1L) }
        // 與正式 App 相同：全域允許 RGB_565，且小縮圖由 MediaStoreThumbFetcher 接手
        val images = ImageLoader.Builder(context).allowRgb565(true).components {
            add(VisibilityGuardInterceptor(context, { true }, stamp))
            add(MediaStoreThumbFetcher.Factory(context, { true }, stamp))
        }.build()
        Coil.setImageLoader(images)
        try {
            val job = CoroutineScope(Dispatchers.Main.immediate + Job()).async {
                runCatching { loadUpgradedThumb(context, images, uri, box, crop = true, fullColor = fullColor) }
            }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!job.isCompleted && System.nanoTime() < end) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                Thread.sleep(2)
            }
            assertTrue("載入應完成", job.isCompleted)
            return (runBlocking { job.await() }.getOrThrow() as BitmapDrawable).bitmap
        } finally {
            Coil.setImageLoader(ImageLoader(context))
        }
    }

    /** 411dp、420dpi 下的資料夾、主題、來源與活動拼貼大小格：每種方框都須逐像素填滿 */
    @Test
    fun everyCoverBoxGetsItsOwnPixelsInFullColour() {
        for (box in listOf(IntSize(482, 482), IntSize(357, 357), IntSize(314, 314), IntSize(300, 304), IntSize(188, 150))) {
            val cover = load(box, fullColor = true)
            assertTrue(
                "$box 實得 ${cover.width}x${cover.height}",
                abs(cover.width - box.width) <= 1 && abs(cover.height - box.height) <= 1
            )
            assertEquals("$box 不得有色帶", Bitmap.Config.ARGB_8888, cover.config)
        }
    }

    @Test
    fun folderCoverKeepsDetailThatTheSmallThumbnailLoses() {
        val box = IntSize(482, 482)
        // 對照：256px 縮圖裁切後只剩 192px，放大到同一方框
        val thumb = Bitmap.createScaledBitmap(stripes(FINE_STRIPE), 256, 192, true)
        val enlarged = Bitmap.createBitmap(box.width, box.height, Bitmap.Config.ARGB_8888)
        Canvas(enlarged).drawBitmap(
            thumb, visibleCrop(thumb.width, thumb.height, box), Rect(0, 0, box.width, box.height),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        val before = blurredPixels(enlarged, FINE_STRIPE)
        assertTrue("對照：小縮圖應看不清條紋，實得 $before", before > 10)
        val lowMatch = matchRate(enlarged, FINE_STRIPE)
        assertTrue("對照：小縮圖的明暗應與原圖不符，實得 $lowMatch", lowMatch < 0.8f)

        val coverMatch = matchRate(load(box, fullColor = true, stripe = FINE_STRIPE), FINE_STRIPE)
        assertTrue("封面須還原原圖細紋，實得 $coverMatch（小縮圖 $lowMatch）", coverMatch >= 0.95f)
        assertEquals("封面須保留條紋", 0, blurredPixels(load(box, fullColor = true), COARSE_STRIPE))
    }

    /** 全彩只供封面；時間軸沿用預設值，記憶體用量不變 */
    @Test
    fun otherThumbnailsKeepTheCompactFormatByDefault() {
        assertEquals(Bitmap.Config.RGB_565, load(IntSize(356, 356), fullColor = false).config)
    }

    @Test
    fun extremeAspectRatiosAreBoundedWhileOrdinaryPhotosAreNot() {
        val box = IntSize(482, 482)
        for (ordinary in listOf(Size(256f, 192f), Size(192f, 256f), Size(115f, 256f), Size(256f, 64f), Size.Unspecified)) {
            assertEquals("$ordinary", box, coverDecodeBox(box, ordinary))
        }
        for (extreme in listOf(Size(4f, 256f), Size(256f, 4f))) {
            val bounded = coverDecodeBox(box, extreme)
            val pixels = bounded.width.toFloat() * bounded.height * 64f
            assertTrue("$extreme → $bounded", pixels <= MAX_COVER_DECODE_PIXELS && pixels > MAX_COVER_DECODE_PIXELS * 0.9f)
        }
    }

    private companion object {
        /** 482px 方框中每條約 4.8px，用來檢查黑白是否乾淨 */
        const val COARSE_STRIPE = 12

        /**
         * 週期 8px：256px 小縮圖每像素涵蓋 6.25px，至少要 12.5px 的週期才記錄得下來，必定遺失；
         * 482px 方框每像素約 2.5px，仍可分辨。
         */
        const val FINE_STRIPE = 4
    }
}
