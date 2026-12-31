package com.picnick.app.ui

import android.app.Activity
import android.content.ContentUris
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.picnick.app.data.media.DuplicatePhoto
import com.picnick.app.data.media.DuplicatePhotoSource
import com.picnick.app.data.media.DuplicateScanAccess
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import com.picnick.app.data.media.PhotoFileStamp
import com.picnick.app.data.media.PhotoScans
import com.picnick.app.data.media.ScanActivity
import com.picnick.app.ui.screens.AlbumsScreen
import com.picnick.app.ui.screens.DuplicatePhotosScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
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
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class, qualifiers = "w411dp-h1600dp")
class DuplicatePhotosUiTest {

    private class FakeSource(vararg photos: Pair<Long, String>) : DuplicatePhotoSource {
        @Volatile var contents: Map<Long, String> = photos.toMap()
        @Volatile var level = MediaAccessLevel.FULL
        @Volatile var original = true
        @Volatile var gate: CountDownLatch? = null
        val opened = CopyOnWriteArrayList<Long>()

        private fun stamp(id: Long, content: String) = PhotoFileStamp(id, content.length.toLong(), 100L, 1L)

        override fun access() = DuplicateScanAccess(level, readsOriginalBytes = original)

        override fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit) =
            contents.forEach { (id, content) -> onStamp(stamp(id, content)) }

        override fun loadPhotos(mediaIds: List<Long>): List<DuplicatePhoto> = mediaIds.mapNotNull { id ->
            contents[id]?.let { DuplicatePhoto(stamp(id, it), "IMG_$id.jpg", "Camera", id) }
        }

        override fun openStream(mediaId: Long, originalBytes: Boolean): InputStream? {
            opened += mediaId
            gate?.await(10, TimeUnit.SECONDS)
            return contents[mediaId]?.toByteArray()?.let(::ByteArrayInputStream)
        }
    }

    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity: Activity get() = controller.get()
    private val gates = mutableListOf<CountDownLatch>()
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
        gates.forEach { it.countDown() }
        background.cancel()
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        resetComposeUiDispatcher()
    }

    private fun closedGate() = CountDownLatch(1).also { gates += it }

    private fun show(content: @Composable () -> Unit) {
        controller.get().setContent { PicnickTheme { content() } }
        pumpMain()
    }

    @Test
    fun albumsEntryOpensViewer_andBackReturnsToAlbums() {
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
        assertNoExactClaim()
        click("尋找重複照片")
        waitForText("開始比對")
        assertFalse(hasText("智慧主題分類"))

        controller.get().onBackPressedDispatcher.onBackPressed()
        waitForText("智慧主題分類")
        assertFalse(controller.get().isFinishing)
    }

    @Test
    fun scanStartsOnlyWhenAsked_andListsGroupsWithCounts() {
        val source = FakeSource(1L to "same", 2L to "same", 3L to "diff", 4L to "")
        show { DuplicatePhotosScreen(onBack = {}, source = source) }

        waitForText("開始比對")
        assertTrue(source.opened.isEmpty())

        click("開始比對")
        waitForText("找到 1 組，共 2 張完全相同的照片")
        click("條列檢視")
        waitForText("IMG_1.jpg")
        assertTrue(hasText("檔案完全相同"))
        assertFalse(hasText("疑似重複"))
        assertFalse(hasText("原檔未確認"))
        assertTrue(hasText("這次檢查了 4 張照片"))
        assertTrue(hasText("略過 1 張：空檔或大小不明 1 張"))
        assertTrue(hasText("IMG_1.jpg"))
        assertTrue(hasText("IMG_2.jpg"))
        assertFalse(hasText("IMG_3.jpg"))
        assertFalse(hasText("刪除"))
    }

    @Test
    fun noDuplicatesShowsEmptyResult() {
        show { DuplicatePhotosScreen(onBack = {}, source = FakeSource(1L to "a", 2L to "bb")) }

        click("開始比對")
        waitForText("沒有找到完全相同的照片")
        assertTrue(hasText("這次檢查了 2 張照片"))
        assertFalse(hasText("原檔未確認"))
    }

    @Test
    fun maskedLocation_marksMatchesAsSuspected_inEveryStateWithoutRequestingPermission() {
        val source = FakeSource(1L to "same", 2L to "same")
        source.original = false
        val gate = closedGate()
        source.gate = gate
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        waitForText("開始比對")
        assertNoExactClaim()

        click("開始比對")
        waitForText("已比對 0 / 2 張")
        assertNoExactClaim()

        gate.countDown()
        waitForText("找到 1 組，共 2 張疑似重複的照片")
        click("條列檢視")
        waitForText("IMG_1.jpg")
        assertTrue(hasText("可讀內容相同，原檔未確認。"))
        assertTrue(hasText("疑似重複：可讀內容相同，原檔未確認"))
        assertNoExactClaim()
        assertNull(Shadows.shadowOf(activity).lastRequestedPermission)
    }

    @Test
    fun maskedLocation_emptyResultDoesNotClaimOriginalsWereCompared() {
        val source = FakeSource(1L to "a", 2L to "bb")
        source.original = false
        show { DuplicatePhotosScreen(onBack = {}, source = source) }

        click("開始比對")
        waitForText("沒有找到疑似重複的照片")
        assertTrue(hasText("只比對了可讀內容，原檔未確認"))
        assertNoExactClaim()
        assertNull(Shadows.shadowOf(activity).lastRequestedPermission)
    }

    private fun assertNoExactClaim() {
        assertFalse(hasText("完全相同"))
        assertFalse(hasText("完全重複"))
    }

    @Test
    fun cancelShowsNoResult_evenAfterTheBlockedReadFinishes() {
        val source = FakeSource(1L to "same", 2L to "same")
        val gate = closedGate()
        source.gate = gate
        show { DuplicatePhotosScreen(onBack = {}, source = source) }

        click("開始比對")
        waitForText("已比對 0 / 2 張")
        waitUntil("first file opened") { source.opened.isNotEmpty() }
        click("取消")
        waitForText("要停止這次比對嗎")
        click("繼續比對")
        assertTrue(hasText("已比對 0 / 2 張"))
        click("取消")
        click("確定取消")
        waitForText("比對已停止")

        source.gate = null
        gate.countDown()
        pumpMain(20)
        assertTrue(hasText("比對已停止"))
        assertFalse(hasText("找到 1 組"))
        assertEquals(listOf(1L), source.opened.toList())

        click("重新開始")
        waitForText("找到 1 組，共 2 張")
    }

    /** 在頁面以外的範圍執行，與背景工作相同。 */
    private fun backgroundSession(source: DuplicatePhotoSource) =
        PhotoScans.localDuplicateSession(activity, source, background)

    @Test
    fun leavingTheScreenAndTheAppKeepsScanning_andTheResultIsThereOnReturn() {
        val source = FakeSource(1L to "same", 2L to "same")
        val gate = closedGate()
        source.gate = gate
        val session = backgroundSession(source)
        val visible = mutableStateOf(true)
        show { if (visible.value) DuplicatePhotosScreen(session, onBack = { visible.value = false }) }

        click("開始比對")
        waitUntil("first file opened") { source.opened.isNotEmpty() }
        click("返回相簿")
        assertFalse(hasText("已比對"))
        visible.value = true
        waitForText("已比對 0 / 2 張")

        click("返回相簿")
        controller.pause().stop()
        source.gate = null
        gate.countDown()
        waitUntil("scan finished in background") { session.activity.value is ScanActivity.Idle }
        assertEquals(listOf(1L, 2L), source.opened.toList())

        controller.restart().resume()
        visible.value = true
        waitForText("找到 1 組，共 2 張完全相同的照片")
        assertTrue(hasText("完成時間"))
    }

    @Test
    fun reopenedAppShowsTheSavedResultOnlyAfterCheckingAccessAgain() {
        val source = FakeSource(1L to "same", 2L to "same", 3L to "same")
        val visible = mutableStateOf(1)
        show {
            // 每個編號都是全新的 session，等同程序重新啟動
            key(visible.value) {
                DuplicatePhotosScreen(remember { backgroundSession(source) }, onBack = {})
            }
        }
        click("開始比對")
        waitForText("找到 1 組，共 3 張")

        source.contents = source.contents - 1L
        visible.value = 2
        waitForText("找到 1 組，共 2 張")
        assertFalse(hasText("IMG_1.jpg"))

        source.level = MediaAccessLevel.PARTIAL
        visible.value = 3
        waitForText("照片存取權已變更")
        assertFalse(hasText("IMG_2.jpg"))

        source.level = MediaAccessLevel.NONE
        visible.value = 4
        waitForText("沒有照片存取權")
        assertFalse(hasText("IMG_2.jpg"))
    }

    @Test
    fun cancelledRescanGoesBackToThePreviousResult() {
        val source = FakeSource(1L to "same", 2L to "same")
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組，共 2 張")

        source.gate = closedGate()
        click("重新比對")
        waitForText("已比對 0 / 2 張")
        click("取消")
        click("確定取消")

        waitForText("上次重新比對已取消，以下仍是先前的結果")
        click("條列檢視")
        waitForText("IMG_1.jpg")
        assertTrue(hasText("找到 1 組，共 2 張"))
        assertTrue(hasText("IMG_1.jpg"))
    }

    @Test
    fun resumeAfterPartialReselection_removesPhotosNoLongerAllowed() {
        val source = FakeSource(1L to "same", 2L to "same", 3L to "same")
        source.level = MediaAccessLevel.PARTIAL
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組，共 3 張")
        assertTrue(hasText("目前只允許存取部分照片"))

        controller.pause()
        source.contents = source.contents - 1L
        controller.resume()

        waitForText("找到 1 組，共 2 張")
        assertFalse(hasText("IMG_1.jpg"))
    }

    @Test
    fun resumeAfterAccessChange_clearsOldResults() {
        val source = FakeSource(1L to "same", 2L to "same")
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組，共 2 張")

        controller.pause()
        source.level = MediaAccessLevel.NONE
        controller.resume()

        waitForText("沒有照片存取權")
        assertFalse(hasText("IMG_1.jpg"))
    }

    /** 已要求載入大圖的照片，依要求順序。 */
    private val previewed = CopyOnWriteArrayList<Long>()

    /** 讓載圖成功；[beforePreview] 在大圖回傳前執行，可用來停住載入。 */
    private fun showImages(beforePreview: suspend (Long) -> Unit = {}) {
        val app = RuntimeEnvironment.getApplication()
        Coil.setImageLoader(
            ImageLoader.Builder(app).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                        if (chain.request.memoryCacheKey?.key?.startsWith("scan_preview_") == true) {
                            val id = ContentUris.parseId(Uri.parse(chain.request.data.toString()))
                            previewed += id
                            beforePreview(id)
                        }
                        return SuccessResult(
                            drawable = BitmapDrawable(app.resources, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)),
                            request = chain.request,
                            dataSource = DataSource.MEMORY_CACHE
                        )
                    }
                })
            }.build()
        )
    }

    private fun turnPage(forward: Boolean) {
        val key = if (forward) SemanticsActions.PageRight else SemanticsActions.PageLeft
        val action = allNodes().firstNotNullOf { it.config.getOrNull(key)?.action }
        action.invoke()
        pumpMain(20)
    }

    private fun pressBack() {
        controller.get().onBackPressedDispatcher.onBackPressed()
        pumpMain()
    }

    private fun replaceInForeground(source: FakeSource, id: Long) {
        source.contents = source.contents + (id to "replaced file")
        activity.contentResolver.notifyChange(MediaStoreDuplicatePhotoSource.photoUri(id), null)
    }

    @Test
    fun tappingAPhotoOpensItLarge_swipesWithinItsGroupOnly_andBackKeepsTheResult() {
        showImages()
        val source = FakeSource(1L to "same", 2L to "same", 3L to "same", 4L to "other pair", 5L to "other pair")
        var left = false
        show { DuplicatePhotosScreen(onBack = { left = true }, source = source) }
        click("開始比對")
        waitForText("找到 2 組，共 5 張")
        click("條列檢視")
        val reads = source.opened.size

        click("IMG_2.jpg")
        waitForText("大圖：IMG_2.jpg")
        assertEquals(2L, previewed.first())
        assertTrue(hasText("本組第 2 / 3 張"))
        assertTrue(hasText("檔案完全相同"))
        assertFalse(hasText("找到 2 組"))
        assertFalse(hasText("刪除"))

        turnPage(forward = true)
        waitForText("大圖：IMG_3.jpg")
        turnPage(forward = true)
        assertTrue(hasText("本組第 3 / 3 張"))
        turnPage(forward = false)
        waitForText("大圖：IMG_2.jpg")
        turnPage(forward = false)
        waitForText("大圖：IMG_1.jpg")
        turnPage(forward = false)
        assertTrue(hasText("本組第 1 / 3 張"))
        assertTrue("Loaded outside the group: $previewed", previewed.all { it in 1L..3L })

        pressBack()
        waitForText("找到 2 組，共 5 張")
        assertFalse(hasText("大圖："))
        assertFalse(left)
        assertEquals("Viewing must not scan again", reads, source.opened.size)

        pressBack()
        assertTrue(left)
    }

    @Test
    fun closingTheLargePhotoReturnsToTheSameListPosition() {
        showImages()
        val source = FakeSource(*Array(40) { (it + 1L) to "same" })
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組，共 40 張")
        click("條列檢視")
        waitForText("IMG_1.jpg")
        val scrollToIndex = allNodes().firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
        assertTrue(scrollToIndex.invoke(41))
        waitForText("IMG_40.jpg")
        assertFalse(hasText("IMG_1.jpg"))

        click("IMG_40.jpg")
        waitForText("大圖：IMG_40.jpg")
        assertTrue(hasText("本組第 40 / 40 張"))
        assertTrue("Only nearby photos may be loaded: $previewed", previewed.all { it >= 39L })

        click("返回結果")
        waitForText("IMG_40.jpg")
        assertFalse(hasText("大圖："))
        assertFalse(hasText("IMG_1.jpg"))
    }

    @Test
    fun maskedLocation_largePhotoKeepsTheUnconfirmedNote() {
        showImages()
        val source = FakeSource(1L to "same", 2L to "same")
        source.original = false
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組")
        click("條列檢視")

        click("IMG_1.jpg")
        waitForText("大圖：IMG_1.jpg")
        assertTrue(hasText("疑似重複：可讀內容相同，原檔未確認"))
        assertNoExactClaim()
    }

    @Test
    fun replacedPhoto_isNoLongerShownLarge() {
        showImages()
        val source = FakeSource(1L to "same", 2L to "same")
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組")
        click("條列檢視")
        click("IMG_1.jpg")
        waitForText("大圖：IMG_1.jpg")

        replaceInForeground(source, 1L)

        waitForText("這張照片已變更")
        assertFalse(hasText("大圖："))
    }

    @Test
    fun photoReplacedWhileLoading_isNeverShownLarge() {
        val source = FakeSource(1L to "same", 2L to "same")
        val replacementStarted = AtomicBoolean(false)
        val replacedWhileLoading = AtomicBoolean(false)
        val shownWhileLoading = AtomicBoolean(true)
        showImages { id ->
            if (id == 1L && replacementStarted.compareAndSet(false, true)) {
                shownWhileLoading.set(withContext(Dispatchers.Main.immediate) { hasText("大圖：") })
                source.contents = source.contents + (1L to "replaced file")
                replacedWhileLoading.set(true)
            }
        }
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組")
        click("條列檢視")
        click("IMG_1.jpg")

        waitUntil("large photo requested") { 1L in previewed && replacedWhileLoading.get() }
        assertFalse(shownWhileLoading.get())
        waitForText("這張照片已變更")
        assertFalse(hasText("大圖："))
    }

    @Test
    fun largePhotoReturnsAfterRecheck_butClosesOnceThePhotoIsNoLongerAllowed() {
        showImages()
        val source = FakeSource(1L to "same", 2L to "same", 3L to "same")
        source.level = MediaAccessLevel.PARTIAL
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組，共 3 張")
        click("條列檢視")
        click("IMG_2.jpg")
        waitForText("大圖：IMG_2.jpg")

        controller.pause()
        controller.resume()
        waitForText("大圖：IMG_2.jpg")

        controller.pause()
        source.contents = source.contents - 2L
        controller.resume()
        waitForText("找到 1 組，共 2 張")
        pumpMain(20)
        assertFalse(hasText("大圖："))
        assertFalse(hasText("IMG_2.jpg"))
    }

    @Test
    fun revokedAccess_closesTheLargePhotoForGood() {
        showImages()
        val source = FakeSource(1L to "same", 2L to "same")
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組")
        click("條列檢視")
        click("IMG_1.jpg")
        waitForText("大圖：IMG_1.jpg")

        controller.pause()
        source.level = MediaAccessLevel.NONE
        controller.resume()
        waitForText("沒有照片存取權")
        assertFalse(hasText("大圖："))
        assertFalse(hasText("IMG_1.jpg"))

        // Allowing access again brings back the result list, not the photo that was open
        controller.pause()
        source.level = MediaAccessLevel.FULL
        controller.resume()
        waitForText("找到 1 組，共 2 張")
        pumpMain(20)
        assertFalse(hasText("大圖："))
    }

    @Test
    fun photoTheLoaderRefuses_showsNoImage() {
        // setUp 的載圖器一律拒絕，等同索引判定不可見
        val source = FakeSource(1L to "same", 2L to "same")
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 1 組")
        click("條列檢視")

        click("IMG_1.jpg")
        waitForText("本組第 1 / 2 張")
        pumpMain(20)
        assertFalse(hasText("大圖："))
        click("返回結果")
        waitForText("找到 1 組，共 2 張")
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
