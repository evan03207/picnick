package com.picnick.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.ui.screens.DetailPatch
import com.picnick.app.ui.screens.DetailPhotoIdentity
import com.picnick.app.ui.screens.DetailRegionLoader
import com.picnick.app.ui.screens.DetailRegionMath
import com.picnick.app.ui.screens.DetailResult
import com.picnick.app.ui.screens.OrientationMap
import com.picnick.app.ui.screens.PixelRect
import com.picnick.app.ui.screens.RegionSource
import com.picnick.app.ui.screens.ZoomState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class DetailRegionLoaderTest {
    /**
     * 同一程序曾顯示過 Compose 畫面時，改動 Compose 狀態會在主執行緒排入一次更新。
     * 若留到案例結束才被 Robolectric 清掉，Compose 會一直以為已排定，後續測試的畫面全部空白。
     */
    @After
    fun drainComposeUpdates() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private val uri = "content://media/external/images/media/7"
    private val identity = DetailPhotoIdentity(7L, 3L, 2L, uri)
    private val good = PhotoVisibilityStamp(7L, true, 3L, 2L)
    private val view = IntSize(400, 800)

    /** Coil 需要主執行緒迴圈，因此在背景執行測試本體並由主執行緒抽送，避免互等死結 */
    private fun offMain(block: suspend CoroutineScope.() -> Unit) {
        val job = CoroutineScope(Dispatchers.Default).async(block = block)
        val end = System.nanoTime() + 40_000_000_000L
        while (!job.isCompleted && System.nanoTime() < end) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
        }
        check(job.isCompleted) { "test body timed out" }
        runBlocking { job.await() }
    }

    private class FakeSource(val onDecode: () -> Unit = {}) : RegionSource {
        override val orientation = OrientationMap(4000, 3000)
        val decoded = mutableListOf<Bitmap>()
        var closed = 0
        override fun decode(rawRect: PixelRect, sampleSize: Int): Bitmap {
            onDecode()
            return Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).also { decoded += it }
        }
        override fun close() { closed++ }
    }

    /** Robolectric 沒有原生 BitmapRegionDecoder：以整張解碼後裁切，驗證真實的 raw 座標與方向換算 */
    private class SoftwareSource(file: File) : RegionSource {
        private val full = BitmapFactory.decodeFile(file.path)
        private val exif = ExifInterface(file)
        val sizes = mutableListOf<Pair<Int, Int>>()
        override val orientation = OrientationMap(full.width, full.height, exif.isFlipped, exif.rotationDegrees)
        override fun decode(rawRect: PixelRect, sampleSize: Int): Bitmap {
            val crop = Bitmap.createBitmap(full, rawRect.left, rawRect.top, rawRect.width, rawRect.height)
            val out = Bitmap.createScaledBitmap(crop, rawRect.width / sampleSize, rawRect.height / sampleSize, true)
            sizes += out.width to out.height
            return out
        }
        override fun close() = Unit
    }

    private suspend fun DetailRegionLoader.at(scale: Float, offset: Offset = Offset.Zero, current: DetailPatch? = null) =
        load(view, scale, offset, 4000, 3000, current)

    @Test
    fun rejectsBeforeOpeningWhenRevokedReplacedOrStale() = offMain {
        var opens = 0
        for (stamp in listOf(null, good.copy(isVisible = false), good.copy(mediaInstanceId = 4L), good.copy(contentVersion = 3L))) {
            val loader = DetailRegionLoader(ctx, identity, { stamp }) { _, _ -> opens++; FakeSource() }
            assertEquals(DetailResult.Rejected, loader.at(4f))
        }
        assertEquals(0, opens)
    }

    @Test
    fun discardsResultWhenRevokedOrReplacedDuringDecode() = offMain {
        for (after in listOf(good.copy(isVisible = false), good.copy(contentVersion = 3L), good.copy(mediaInstanceId = 9L))) {
            var stamp = good
            val loader = DetailRegionLoader(ctx, identity, { stamp }) { _, _ -> FakeSource(onDecode = { stamp = after }) }
            assertEquals(DetailResult.Rejected, loader.at(4f))
        }
    }

    @Test
    fun cancelledDecodeRecyclesBitmap() = offMain {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = FakeSource(onDecode = { started.countDown(); release.await(5, TimeUnit.SECONDS) })
        val loader = DetailRegionLoader(ctx, identity, { good }) { _, _ -> source }
        val job = async(Dispatchers.Default) { loader.at(4f) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.cancelAndJoin()
        assertTrue(source.decoded.single().isRecycled)
    }

    /** 平移後解碼新區塊時撤權：未交付的新區塊須立即回收；畫面仍可能在繪製的舊區塊不得由載入器回收 */
    @Test
    fun rejectedDecodeRecyclesOnlyTheUndeliveredBitmap() = offMain {
        var stamp = good
        var revokeOnDecode = false
        val source = FakeSource(onDecode = { if (revokeOnDecode) stamp = good.copy(isVisible = false) })
        val loader = DetailRegionLoader(ctx, identity, { stamp }) { _, _ -> source }
        val shown = (loader.at(6f) as DetailResult.Ready).patch
        assertFalse(shown.bitmap.isRecycled)

        revokeOnDecode = true
        assertEquals(DetailResult.Rejected, loader.at(6f, Offset(900f, 0f), shown))
        assertEquals(2, source.decoded.size)
        assertTrue(source.decoded.last().isRecycled)
        assertFalse(shown.bitmap.isRecycled)
        loader.close()
    }

    /** 解碼已完成、交付前重驗尚未返回時切張或再次平移：結果同樣不得殘留 */
    @Test
    fun cancelledDuringFinalCheckRecyclesBitmap() = offMain {
        val finalCheck = CompletableDeferred<Unit>()
        val source = FakeSource()
        val loader = DetailRegionLoader(ctx, identity, {
            if (source.decoded.isNotEmpty()) {
                finalCheck.complete(Unit)
                awaitCancellation()
            }
            good
        }) { _, _ -> source }
        val job = async(Dispatchers.Default) { loader.at(4f) }
        withTimeout(5_000) { finalCheck.await() }
        assertFalse(source.decoded.single().isRecycled)
        job.cancelAndJoin()
        assertTrue(source.decoded.single().isRecycled)
        loader.close()
    }

    @Test
    fun reusesCoveringPatchWithoutDecodingAgain() = offMain {
        val source = FakeSource()
        var opens = 0
        val loader = DetailRegionLoader(ctx, identity, { good }) { _, _ -> opens++; source }
        val first = (loader.at(6f) as DetailResult.Ready).patch
        val second = (loader.at(6f, Offset(10f, 0f), first) as DetailResult.Ready).patch
        assertSame(first, second)
        assertEquals(1, source.decoded.size)
        loader.at(6f, Offset(900f, 0f), first)
        assertEquals(2, source.decoded.size)
        assertEquals(1, opens)
        loader.close()
        assertEquals(1, source.closed)
    }

    private fun writePhoto(orientation: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG): File {
        // 四象限異色並帶 1px 細線，可同時驗證方向與細節
        val bmp = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint()
        fun quad(l: Float, t: Float, color: Int) { p.color = color; c.drawRect(l, t, l + 800, t + 600, p) }
        quad(0f, 0f, Color.RED); quad(800f, 0f, Color.GREEN); quad(0f, 600f, Color.BLUE); quad(800f, 600f, Color.WHITE)
        p.color = Color.BLACK
        for (x in 760 until 840 step 2) c.drawRect(x.toFloat(), 0f, x + 1f, 1200f, p)
        val f = File(ctx.cacheDir, "p$orientation.${format.name}")
        f.outputStream().use { bmp.compress(format, 100, it) }
        if (format == Bitmap.CompressFormat.JPEG) {
            ExifInterface(f).apply { setAttribute(ExifInterface.TAG_ORIENTATION, "$orientation"); saveAttributes() }
        }
        Shadows.shadowOf(ctx.contentResolver).registerInputStreamSupplier(Uri.parse(uri)) { f.inputStream() }
        return f
    }

    private fun near(a: Int, b: Int) =
        abs(Color.red(a) - Color.red(b)) < 60 && abs(Color.green(a) - Color.green(b)) < 60 && abs(Color.blue(a) - Color.blue(b)) < 60

    /** 八種 EXIF 方向：高清區塊疊上底圖後，各象限顏色與 Coil 底圖一致 */
    @Test
    fun patchAlignsWithCoilBaseForAllExifOrientations() = offMain {
        val il = ImageLoader.Builder(ctx).allowHardware(false).memoryCache(null).build()
        Coil.setImageLoader(il)
        for (orientation in 1..8) {
            val source = SoftwareSource(writePhoto(orientation))
            val swapped = orientation >= 5
            val w = if (swapped) 1200 else 1600
            val h = if (swapped) 1600 else 1200
            val base = ((il.execute(ImageRequest.Builder(ctx).data(uri).size(w, h).build()) as SuccessResult)
                .drawable as BitmapDrawable).bitmap
            assertEquals("base $orientation", w to h, base.width to base.height)
            val loader = DetailRegionLoader(ctx, identity, { good }) { _, _ -> source }
            val patch = (loader.load(view, 1.2f, Offset.Zero, w, h, null) as DetailResult.Ready).patch
            val out = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            Canvas(out).drawBitmap(patch.bitmap, patch.matrixFor(view), Paint(Paint.FILTER_BITMAP_FLAG))
            val fit = DetailRegionMath.fitScale(view, w, h)
            val left = (view.width - w * fit) / 2f
            val top = (view.height - h * fit) / 2f
            for (fx in listOf(0.3f, 0.7f)) for (fy in listOf(0.3f, 0.7f)) {
                val expected = base.getPixel((w * fx).toInt(), (h * fy).toInt())
                val actual = out.getPixel((left + w * fit * fx).toInt(), (top + h * fit * fy).toInt())
                assertTrue("exif=$orientation at $fx,$fy", near(expected, actual))
            }
            assertEquals("必須走分區而非整張退路", 1, source.sizes.size)
            loader.close()
        }
    }

    /** 1:1 時原檔 1px 細線必須仍可分辨，而 Fit 底圖做不到 */
    @Test
    fun oneToOnePatchPreservesSinglePixelLines() = offMain {
        val source = SoftwareSource(writePhoto(1, Bitmap.CompressFormat.PNG))
        val scale = 1f / DetailRegionMath.fitScale(view, 1600, 1200)
        val loader = DetailRegionLoader(ctx, identity, { good }) { _, _ -> source }
        val patch = (loader.load(view, scale, Offset.Zero, 1600, 1200, null) as DetailResult.Ready).patch
        assertEquals(1, patch.sampleSize)
        assertTrue("只解碼可視範圍", patch.region.width < 1600)
        assertEquals(1, source.sizes.size)
        assertEquals(Bitmap.Config.ARGB_8888, patch.bitmap.config)
        val y = 100 - patch.region.top
        for (x in 762 until 838) {
            val lum = Color.green(patch.bitmap.getPixel(x - patch.region.left, y)) + Color.red(patch.bitmap.getPixel(x - patch.region.left, y))
            if (x % 2 == 0) assertTrue("line $x", lum < 20) else assertTrue("gap $x", lum > 230)
        }
        loader.close()
    }

    /** 第十一輪：1:1 平移停在小數像素後對比下降；對齊後相鄰像素差須全部恢復 */
    @Test
    fun panningAtOneToOneKeepsSinglePixelContrastAfterAlignment() = offMain {
        val stripes = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
        val row = IntArray(1600) { if (it % 2 == 0) Color.BLACK else Color.WHITE }
        for (y in 0 until 1200) stripes.setPixels(row, 0, 1600, 0, y, 1600, 1)
        val file = File(ctx.cacheDir, "stripes.png")
        file.outputStream().use { stripes.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val loader = DetailRegionLoader(ctx, identity, { good }) { _, _ -> SoftwareSource(file) }
        val zoom = ZoomState().apply { updateLayout(view, 1600, 1200) }
        zoom.transformBy(Offset(200f, 400f), Offset.Zero, 4f)
        zoom.panBy(Offset(-37.46f, 11.5f))

        suspend fun sharpPairs(): Int {
            val patch = (loader.load(view, zoom.scale, zoom.offset, 1600, 1200, null) as DetailResult.Ready).patch
            val out = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            Canvas(out).apply {
                translate(view.width / 2f + zoom.offset.x, view.height / 2f + zoom.offset.y)
                scale(zoom.scale, zoom.scale)
                translate(-view.width / 2f, -view.height / 2f)
                // 軟體繪製不加反鋸齒會自動貼齊整數像素，無法反映裝置 GPU 的次像素取樣
                drawBitmap(patch.bitmap, patch.matrixFor(view), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            }
            val px = IntArray(view.width)
            out.getPixels(px, 0, view.width, 0, view.height / 2, view.width, 1)
            return (1 until px.size).count { abs(Color.green(px[it]) - Color.green(px[it - 1])) >= 100 }
        }
        val unaligned = sharpPairs()
        assertTrue("對照：小數位置會變糊，實得 $unaligned", unaligned < 300)
        zoom.alignToPixels()
        assertEquals(399, sharpPairs())
        loader.close()
    }

    @Test
    fun unreadableFileFailsAndUnsupportedRegionFallsBackToWholeImage() = offMain {
        Coil.setImageLoader(ImageLoader.Builder(ctx).allowHardware(false).build())
        Shadows.shadowOf(ctx.contentResolver).registerInputStreamSupplier(Uri.parse(uri)) { "broken".byteInputStream() }
        assertEquals(DetailResult.Failed, DetailRegionLoader(ctx, identity, { good }).load(view, 4f, Offset.Zero, 1600, 1200, null))

        writePhoto(6)
        val loader = DetailRegionLoader(ctx, identity, { good }) { _, _ -> null }
        val patch = (loader.load(view, 4f, Offset.Zero, 1200, 1600, null) as DetailResult.Ready).patch
        assertEquals(1200 to 1600, patch.bitmap.width to patch.bitmap.height)
        assertSame(patch, (loader.load(view, 5f, Offset(50f, 0f), 1200, 1600, patch) as DetailResult.Ready).patch)
    }

    /** 整張解碼可達 48 MB：畫面因記憶體壓力清掉後，載入器不得仍握著；之後再需要時重新解碼 */
    @Test
    fun wholeImageIsHeldOnlyByTheScreen() = offMain {
        Coil.setImageLoader(ImageLoader.Builder(ctx).allowHardware(false).build())
        writePhoto(1)
        val loader = DetailRegionLoader(ctx, identity, { good }) { _, _ -> null }
        val patch = (loader.load(view, 4f, Offset.Zero, 1600, 1200, null) as DetailResult.Ready).patch
        // 反覆平移都沿用同一張，不重新解碼
        repeat(20) { i ->
            val again = loader.load(view, 4f, Offset(i * 10f, -i * 5f), 1600, 1200, patch) as DetailResult.Ready
            assertSame(patch, again.patch)
        }
        val holders = DetailRegionLoader::class.java.declaredFields.filter { field ->
            field.isAccessible = true
            field.get(loader) === patch
        }
        assertTrue("載入器仍持有整張影像：$holders", holders.isEmpty())

        val reloaded = (loader.load(view, 4f, Offset.Zero, 1600, 1200, null) as DetailResult.Ready).patch
        assertNotSame(patch, reloaded)
        loader.close()
    }
}
