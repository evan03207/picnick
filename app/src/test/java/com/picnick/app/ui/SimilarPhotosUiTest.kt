package com.picnick.app.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.SuccessResult
import com.picnick.app.PicnickApp
import com.picnick.app.data.media.FakeSimilarAlbum
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import com.picnick.app.data.media.PhotoScans
import com.picnick.app.data.media.ScanActivity
import com.picnick.app.data.media.TestScenes
import com.picnick.app.ui.screens.AlbumsScreen
import com.picnick.app.ui.screens.SimilarPhotosScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class, qualifiers = "w411dp-h1600dp")
class SimilarPhotosUiTest {

    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity: Activity get() = controller.get()
    private val album = FakeSimilarAlbum()
    private val gate = CountDownLatch(1)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
        val app = RuntimeEnvironment.getApplication()
        Coil.setImageLoader(
            ImageLoader.Builder(app).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        ErrorResult(null, chain.request, IllegalStateException("no image in test"))
                })
            }.build()
        )
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    }

    @After
    fun tearDown() {
        gate.countDown()
        background.cancel()
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        resetComposeUiDispatcher()
    }

    private fun addSimilarPhotos(count: Int) {
        val pixels = TestScenes.render(TestScenes.scene(40))
        for (id in 1L..count) album.add(id, pixels)
    }

    private fun blockReads() {
        album.beforeLoad = { gate.await(10, TimeUnit.SECONDS) }
    }

    private fun show(content: @Composable () -> Unit) {
        controller.get().setContent { PicnickTheme { content() } }
        pumpMain()
    }

    private fun showScreen() = show { SimilarPhotosScreen(onBack = {}, source = album, pixelSource = album) }

    @Test
    fun albumsHasASeparateEntry_andBackReturnsToAlbums() {
        show {
            AlbumsScreen(
                eventCapsules = emptyList(),
                categories = emptyList(),
                smartAlbums = emptyList(),
                buckets = emptyList(),
                onEventCapsuleClick = {},
                onRenameEventCapsule = { _, _ -> },
                onCategoryClick = { _, _ -> },
                onSmartAlbumClick = {},
                onSaveSmartAlbum = { _, _, _, _, _, _, _, _, _ -> },
                onDeleteSmartAlbum = {},
                onBucketClick = {}
            )
        }

        waitForText("尋找重複照片")
        click("尋找相似照片")
        waitForText("開始掃描")
        assertFalse(hasText("智慧主題分類"))

        controller.get().onBackPressedDispatcher.onBackPressed()
        waitForText("智慧主題分類")
        assertFalse(activity.isFinishing)
    }

    @Test
    fun scanStartsOnlyWhenAsked_andListsGroupsWithoutClaimingDuplicates() {
        addSimilarPhotos(2)
        album.add(3, TestScenes.render(TestScenes.scene(41)))
        album.add(4, TestScenes.render({ _, _ -> TestScenes.gray(255) }))
        showScreen()
        waitForText("開始掃描")
        assertTrue(album.loaded.isEmpty())

        click("開始掃描")
        waitForText("找到 1 組，共 2 張相似的照片")
        click("條列檢視")
        waitForText("IMG_1.jpg")

        assertTrue(hasText("只代表畫面相似"))
        assertTrue(hasText("這次檢查了 4 張照片"))
        assertTrue(hasText("略過 1 張：畫面太單純或太小 1 張"))
        assertTrue(hasText("IMG_1.jpg"))
        assertTrue(hasText("IMG_2.jpg"))
        assertFalse(hasText("IMG_3.jpg"))
        assertFalse(hasText("完全相同"))
        assertNull(Shadows.shadowOf(activity).lastRequestedPermission)
    }

    @Test
    fun noSimilarPhotosShowsEmptyResult() {
        album.add(1, TestScenes.render(TestScenes.scene(42)))
        album.add(2, TestScenes.render(TestScenes.scene(43)))
        showScreen()

        click("開始掃描")
        waitForText("沒有找到相似的照片")
        assertTrue(hasText("這次檢查了 2 張照片"))
    }

    @Test
    fun identicalFilesArePointedToTheDuplicateFeature_withWordingByAccess() {
        val pixels = TestScenes.render(TestScenes.scene(44))
        album.add(1, pixels, content = "same file")
        album.add(2, pixels, content = "same file")
        album.original = false
        showScreen()

        click("開始掃描")
        waitForText("沒有找到相似的照片")
        assertTrue(hasText("另有 1 組照片可讀內容相同（原檔未確認）"))
        assertFalse(hasText("完全相同"))
        assertFalse(hasText("IMG_1.jpg"))

        album.original = true
        click("重新掃描")
        waitForText("另有 1 組照片檔案完全相同")
    }

    @Test
    fun temporaryReadFailureShowsRetry_andIsNotReportedAsSkipped() {
        addSimilarPhotos(2)
        album.beforeLoad = { id ->
            // 第一次讀取失敗，重試時才成功；重試前先停住，讓畫面可被檢查
            if (id == 1L) {
                if (album.loaded.count { it == 1L } == 1) throw IOException("temporarily unavailable")
                gate.await(10, TimeUnit.SECONDS)
            }
        }
        showScreen()

        click("開始掃描")
        waitForText("正在重試先前讀不到的照片 0 / 1")
        gate.countDown()

        waitForText("找到 1 組，共 2 張")
        assertFalse(hasText("略過"))
    }

    @Test
    fun cancelShowsNoResult_andCanStartAgain() {
        addSimilarPhotos(2)
        blockReads()
        showScreen()

        click("開始掃描")
        waitForText("已掃描 0 / 2 張照片")
        waitUntil("first photo read") { album.loaded.isNotEmpty() }
        click("取消")
        waitForText("要停止這次掃描嗎")
        click("繼續掃描")
        assertTrue(hasText("已掃描 0 / 2 張照片"))
        click("取消")
        click("確定取消")
        waitForText("掃描已停止")

        gate.countDown()
        pumpMain(20)
        assertTrue(hasText("掃描已停止"))
        assertEquals(listOf(2L), album.loaded.toList())

        click("重新開始")
        waitForText("找到 1 組，共 2 張")
    }

    @Test
    fun leavingTheScreenAndTheAppKeepsScanning_andTheResultIsThereOnReturn() {
        addSimilarPhotos(2)
        blockReads()
        // 在頁面以外的範圍執行，與背景工作相同
        val session = PhotoScans.localSimilarSession(activity, album, album, background)
        val visible = mutableStateOf(true)
        show { if (visible.value) SimilarPhotosScreen(session, onBack = { visible.value = false }) }

        click("開始掃描")
        waitUntil("first photo read") { album.loaded.isNotEmpty() }
        click("返回相簿")
        controller.pause().stop()
        gate.countDown()
        waitUntil("scan finished in background") { session.activity.value is ScanActivity.Idle }
        assertEquals(listOf(2L, 1L), album.loaded.toList())

        controller.restart().resume()
        visible.value = true
        waitForText("找到 1 組，共 2 張相似的照片")
        assertTrue(hasText("完成時間"))
    }

    @Test
    fun failedRescanGoesBackToThePreviousResult_withoutRemovedPhotos() {
        addSimilarPhotos(3)
        showScreen()
        click("開始掃描")
        waitForText("找到 1 組，共 3 張")

        album.photos.remove(1L)
        album.listFailure = IllegalStateException("cursor closed")
        click("重新掃描")

        waitForText("上次重新掃描沒有完成，以下仍是先前的結果")
        assertTrue(hasText("找到 1 組，共 2 張"))
        assertFalse(hasText("IMG_1.jpg"))
    }

    @Test
    fun resumeAfterPartialReselection_removesPhotosNoLongerAllowed() {
        addSimilarPhotos(3)
        album.level = MediaAccessLevel.PARTIAL
        showScreen()
        click("開始掃描")
        waitForText("找到 1 組，共 3 張")
        assertTrue(hasText("目前只允許存取部分照片"))

        controller.pause()
        album.photos.remove(1L)
        controller.resume()

        waitForText("找到 1 組，共 2 張")
        assertFalse(hasText("IMG_1.jpg"))
    }

    @Test
    fun resumeAfterAccessRevoked_clearsOldResults() {
        addSimilarPhotos(2)
        showScreen()
        click("開始掃描")
        waitForText("找到 1 組，共 2 張")

        controller.pause()
        album.level = MediaAccessLevel.NONE
        controller.resume()

        waitForText("沒有照片存取權")
        assertFalse(hasText("IMG_1.jpg"))
    }

    private fun showImages() {
        val app = RuntimeEnvironment.getApplication()
        Coil.setImageLoader(
            ImageLoader.Builder(app).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult = SuccessResult(
                        drawable = BitmapDrawable(app.resources, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)),
                        request = chain.request,
                        dataSource = DataSource.MEMORY_CACHE
                    )
                })
            }.build()
        )
    }

    @Test
    fun tappingAPhotoOpensItLarge_withTheSimilarityNote_andBackDoesNotRescan() {
        showImages()
        addSimilarPhotos(3)
        var left = false
        show { SimilarPhotosScreen(onBack = { left = true }, source = album, pixelSource = album) }
        click("開始掃描")
        waitForText("找到 1 組，共 3 張")
        click("條列檢視")
        val loads = album.loaded.size

        click("IMG_2.jpg")
        waitForText("大圖：IMG_2.jpg")
        assertTrue(hasText("/ 3 張"))
        assertTrue(hasText("只代表畫面相似"))
        assertFalse(hasText("完全相同"))
        assertFalse(hasText("刪除"))

        controller.get().onBackPressedDispatcher.onBackPressed()
        waitForText("找到 1 組，共 3 張")
        assertFalse(hasText("大圖："))
        assertFalse(left)
        assertEquals(loads, album.loaded.size)
    }

    @Test
    fun replacedPhoto_isNoLongerShownLarge_evenWithTheSameSizeAndTime() {
        showImages()
        addSimilarPhotos(2)
        showScreen()
        click("開始掃描")
        waitForText("找到 1 組，共 2 張")
        click("條列檢視")
        click("IMG_1.jpg")
        waitForText("大圖：IMG_1.jpg")

        album.replace(1L)
        activity.contentResolver.notifyChange(MediaStoreDuplicatePhotoSource.photoUri(1L), null)

        waitForText("這張照片已變更")
        assertFalse(hasText("大圖："))
    }

    private fun pumpMain(iterations: Int = 10) {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        repeat(iterations) {
            Snapshot.sendApplyNotifications()
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
    }

    private fun allNodes(): List<SemanticsNode> {
        val nodes = mutableListOf<SemanticsNode>()
        fun walkNode(node: SemanticsNode) {
            nodes.add(node)
            for (child in node.children) walkNode(child)
        }
        fun walkView(view: View) {
            if (view is ViewRootForTest) walkNode(view.semanticsOwner.rootSemanticsNode)
            if (view is ViewGroup) for (i in 0 until view.childCount) walkView(view.getChildAt(i))
        }
        walkView(activity.window.decorView)
        return nodes
    }

    private fun strings(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty() +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun hasText(needle: String): Boolean =
        allNodes().any { node -> strings(node).any { it.contains(needle) } }

    /** Robolectric 狀態更新後需一次立即取消的觸控喚醒 Compose 重新排版，不觸發任何手勢。 */
    private fun nudgeComposeLayout() {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 2f, 2f, 0)
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 2f, 2f, 0)
        try {
            activity.window.decorView.dispatchTouchEvent(down)
            activity.window.decorView.dispatchTouchEvent(cancel)
        } finally {
            down.recycle()
            cancel.recycle()
        }
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            pumpMain(5)
            if (condition()) return
            nudgeComposeLayout()
        }
        throw AssertionError("Timed out waiting for $description. Visible texts=${allNodes().flatMap(::strings)}")
    }

    private fun waitForText(needle: String) = waitUntil("'$needle'") { hasText(needle) }

    private fun click(needle: String) {
        waitForText(needle)
        val action = allNodes().firstNotNullOfOrNull { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.action
                ?.takeIf { strings(node).any { it.contains(needle) } }
        } ?: throw AssertionError("No clickable node for '$needle'")
        assertTrue(action.invoke())
        pumpMain()
    }

    private fun resetComposeUiDispatcher() {
        runCatching {
            val clazz = androidx.compose.ui.platform.AndroidUiDispatcher::class.java
            val mainField = clazz.getDeclaredField("Main\$delegate").apply { isAccessible = true }
            val lazy = mainField.get(null) as? Lazy<*>
            if (lazy != null && lazy.isInitialized()) {
                val mainCtx = lazy.value as? kotlin.coroutines.CoroutineContext
                val dispatcher = mainCtx?.get(kotlin.coroutines.ContinuationInterceptor)
                if (dispatcher != null && clazz.isInstance(dispatcher)) {
                    val lock = clazz.getDeclaredField("lock").apply { isAccessible = true }.get(dispatcher)!!
                    synchronized(lock) {
                        clazz.getDeclaredField("choreographer").apply { isAccessible = true }
                            .set(dispatcher, android.view.Choreographer.getInstance())
                        clazz.getDeclaredField("handler").apply { isAccessible = true }
                            .set(dispatcher, android.os.Handler(Looper.getMainLooper()))
                        clazz.getDeclaredField("scheduledTrampolineDispatch").apply { isAccessible = true }
                            .setBoolean(dispatcher, false)
                        clazz.getDeclaredField("scheduledFrameDispatch").apply { isAccessible = true }
                            .setBoolean(dispatcher, false)
                        (clazz.getDeclaredField("toRunTrampolined").apply { isAccessible = true }.get(dispatcher) as? MutableCollection<*>)?.clear()
                        (clazz.getDeclaredField("toRunOnFrame").apply { isAccessible = true }.get(dispatcher) as? MutableList<*>)?.clear()
                        (clazz.getDeclaredField("spareToRunOnFrame").apply { isAccessible = true }.get(dispatcher) as? MutableList<*>)?.clear()
                    }
                }
            }
            val currentThreadField = clazz.getDeclaredField("currentThread").apply { isAccessible = true }
            (currentThreadField.get(null) as? ThreadLocal<*>)?.remove()
        }
    }
}
