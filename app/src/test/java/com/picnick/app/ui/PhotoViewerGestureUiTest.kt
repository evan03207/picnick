package com.picnick.app.ui

import android.app.Application
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.EventListener
import coil.ImageLoader
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.ui.screens.PhotoDetailScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.Collections

/** QA-46：詳情頁各種手勢之間的切換與狀態復位（720×1280、320 dpi，與獨立 QA 相同） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-320dpi")
class PhotoViewerGestureUiTest {
    private var backs = 0
    private val favorites = mutableListOf<Long>()
    private lateinit var flows: Map<Long, MutableStateFlow<PhotoEntity?>>

    /** 每次底圖請求的記憶體鍵；縮放與平移不得增加 */
    private val baseRequests = Collections.synchronizedList(mutableListOf<String>())

    /** [load] 可延後某張照片的資料；[images] 可替換圖片載入 */
    private fun viewer(
        load: (Long, Flow<PhotoEntity?>) -> Flow<PhotoEntity?> = { _, source -> source },
        images: ImageLoader.Builder.() -> Unit = {},
        block: ViewerTouchDriver.() -> Unit
    ) {
        backs = 0
        val context = ApplicationProvider.getApplicationContext<Application>()
        registerTestPhotos(context, 1L..10L)
        Coil.setImageLoader(
            ImageLoader.Builder(context).eventListener(object : EventListener {
                override fun onStart(request: ImageRequest) {
                    request.memoryCacheKey?.key?.takeIf { it.startsWith("detail_") }?.let { baseRequests += it }
                }
            }).apply(images).build()
        )
        flows = (1L..10L).associateWith { id ->
            MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "$id.jpg",
                    bucketName = "Camera", dateTakenMillis = 1, dateModifiedSeconds = 1, width = 3000, height = 4000,
                    isScreenshot = false, mediaInstanceId = 1, contentVersion = 1
                )
            )
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val driver = ViewerTouchDriver(controller.get())
        val loadPhoto = { id: Long -> load(id, flows.getValue(id)) }
        controller.get().setContent {
            PhotoDetailScreen(
                photoIds = (1L..10L).toList(), initialPhotoId = 5, loadPhoto = loadPhoto,
                onBack = { backs++ }, onToggleFavorite = { favorites += it.mediaId }, onDeletedConfirmed = {}
            )
        }
        try {
            driver.wake()
            assertEquals(5, driver.page())
            driver.block()
        } finally {
            controller.pause().stop().destroy()
            driver.pump(20)
        }
    }

    /** 目前照片必須完整歸位，不得停在兩頁之間 */
    private fun ViewerTouchDriver.assertSettledOn(page: Int) {
        assertEquals(page, page())
        val lefts = boundsOf("$page.jpg").map { it.left }
        assertTrue("第 $page 頁未歸位：$lefts", lefts.any { it == 0f })
    }

    @Test
    fun everySwipeSpeedTurnsExactlyOnePage() = viewer {
        for (px in listOf(4f, 8f, 11f, 17f, 35f, 62f)) {
            swipeLeft(px); assertSettledOn(6)
            swipeLeft(px); assertSettledOn(7)
            swipeRight(px); assertSettledOn(6)
            swipeRight(px); assertSettledOn(5)
        }
        assertEquals(0, backs)
    }

    @Test
    fun zoomedPanStaysOnPageThenPagingReturnsAfterZoomOut() = viewer {
        // 雙擊放大與還原
        doubleTap(360f, 640f)
        repeat(3) { swipeLeft(); swipeRight() }
        swipeLeft(); swipeLeft()
        assertStillOn(5)
        doubleTap(360f, 640f)
        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)

        // 雙指放大與縮回
        pinch(360f, 640f, from = 60f, to = 200f)
        swipeLeft(); swipeLeft()
        assertStillOn(5)
        pinch(360f, 640f, from = 300f, to = 40f)
        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)
        assertEquals(0, backs)
    }

    /** 放大時只驗頁碼，因為照片邊界本來就超出畫面 */
    private fun ViewerTouchDriver.assertStillOn(page: Int) = assertEquals(page, page())

    @Test
    fun interruptedMultiTouchLeavesPagingUsable() = viewer {
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        // 切圖途中第二指落下再全部離開
        send(MotionEvent.ACTION_DOWN, 600f to 640f)
        for (i in 1..20) send(MotionEvent.ACTION_MOVE, 600f - i * 8 to 640f)
        send(MotionEvent.ACTION_POINTER_DOWN or second, 440f to 640f, 600f to 700f)
        send(MotionEvent.ACTION_MOVE, 438f to 640f, 602f to 700f)
        send(MotionEvent.ACTION_POINTER_UP or second, 438f to 640f, 602f to 700f)
        send(MotionEvent.ACTION_UP, 438f to 640f)
        settleTap()
        assertNotNull("落在相鄰頁的第二指不得切換工具列", page())
        assertSettledOn(page()!!)
        if (page() == 6) swipeRight()
        assertSettledOn(5)

        // 系統取消雙指手勢
        send(MotionEvent.ACTION_DOWN, 300f to 640f)
        send(MotionEvent.ACTION_POINTER_DOWN or second, 300f to 640f, 420f to 640f)
        send(MotionEvent.ACTION_MOVE, 290f to 640f, 430f to 640f)
        send(MotionEvent.ACTION_CANCEL, 290f to 640f, 430f to 640f)
        settleTap()
        pinch(360f, 640f, from = 300f, to = 40f)
        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)
        assertEquals(0, backs)
    }

    @Test
    fun verticalGesturesStillOpenInfoAndDismiss() = viewer {
        // 短距離下滑歸位後仍可切圖
        swipe(360f to 600f, 360f to 700f)
        assertEquals(0, backs)
        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)
        // 上滑資訊頁關閉後仍可切圖
        openAndCloseInfo()
        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)
        // 斜向切圖不得啟動關閉
        swipe(610f to 500f, 110f to 760f); assertSettledOn(6)
        assertEquals(0, backs)
        swipeRight(); assertSettledOn(5)
        // 下滑退出只觸發一次
        swipe(360f to 500f, 360f to 1000f)
        assertEquals(1, backs)
    }

    @Test
    fun slightlyMovingTapStillTogglesChrome() = viewer {
        send(MotionEvent.ACTION_DOWN, 360f to 640f)
        send(MotionEvent.ACTION_MOVE, 363f to 642f)
        send(MotionEvent.ACTION_MOVE, 365f to 643f)
        send(MotionEvent.ACTION_UP, 365f to 643f)
        settleTap()
        assertNull("工具列應隱藏", page())
    }

    /** 放大 → 平移 → 還原 → 往返切頁，連續 20 輪：每輪都須確實發生，且狀態不得逐輪累積偏差 */
    @Test
    fun twentyRoundsOfPinchPanResetAndPagingStayConsistent() = viewer {
        fun kept() = baseRequests.filter { it.startsWith("detail_5_") || it.startsWith("detail_6_") }
        waitUntil("第 5、6 張應已要求底圖") { kept().size >= 2 }
        val before = kept()
        repeat(20) { round ->
            val step = "第 ${round + 1} 輪"
            pinch(360f, 640f, from = 60f, to = 200f)
            val (zoomedAt, scale) = imageFrame("5.jpg")
            assertEquals("$step 放大", 200f / 60f, scale, 0.1f)

            swipe(500f to 700f, 260f to 560f)
            val (pannedTo, pannedScale) = imageFrame("5.jpg")
            assertTrue("$step 須跟手向左平移：$zoomedAt → $pannedTo", pannedTo.x < zoomedAt.x - 150f)
            assertTrue("$step 須跟手向上平移：$zoomedAt → $pannedTo", pannedTo.y < zoomedAt.y - 60f)
            assertEquals("$step 平移不得改變倍率", scale, pannedScale, 0.001f)
            assertStillOn(5)

            if (round % 2 == 0) doubleTap(360f, 640f) else pinch(360f, 640f, from = 300f, to = 40f)
            val (restoredAt, restoredScale) = imageFrame("5.jpg")
            assertEquals("$step 還原倍率", 1f, restoredScale, 0.001f)
            assertEquals("$step 還原位置", 0f, restoredAt.getDistance(), 0.5f)

            swipeLeft(35f); assertSettledOn(6)
            assertEquals("$step 相鄰頁不得沿用縮放", 1f, imageFrame("6.jpg").second, 0.001f)
            swipeRight(35f); assertSettledOn(5)
        }
        assertEquals("縮放、平移與往返不得重新要求底圖", before, kept())
        assertEquals(0, backs)
    }

    /** 甩動有慣性；平移後按住不動再放手，照片須停在手指放開的位置 */
    @Test
    fun panCoastsOnlyWhenReleasedWhileMoving() = viewer {
        fun pan(holdFrames: Int): Pair<Float, Float> {
            send(MotionEvent.ACTION_DOWN, 500f to 640f)
            for (i in 1..15) send(MotionEvent.ACTION_MOVE, 500f - 12f * i to 640f)
            pump(holdFrames)
            val held = imageFrame("5.jpg").first.x
            send(MotionEvent.ACTION_UP, 320f to 640f)
            pump(60)
            return held to imageFrame("5.jpg").first.x
        }
        doubleTap(360f, 640f)
        val (movingAt, coastedTo) = pan(holdFrames = 0)
        assertTrue("對照：移動中放手應繼續滑行，$movingAt → $coastedTo", coastedTo < movingAt - 20f)

        doubleTap(360f, 640f)
        doubleTap(360f, 640f)
        val start = imageFrame("5.jpg").first.x
        val (heldAt, restedAt) = pan(holdFrames = 20)
        assertTrue("應確實平移，$start → $heldAt", heldAt < start - 100f)
        assertEquals("停住後放手不得再滑動", heldAt, restedAt, 1f)
        assertStillOn(5)
    }

    /** 系統接手（導覽手勢、來電）會取消拖曳，那不是使用者放手：照片須歸位，不得關閉或開資訊頁 */
    @Test
    fun systemCancelledVerticalDragReturnsPhotoInsteadOfActing() = viewer {
        send(MotionEvent.ACTION_DOWN, 360f to 400f)
        for (i in 1..20) send(MotionEvent.ACTION_MOVE, 360f to 400f + 20f * i)
        assertTrue("應確實拖過關閉門檻", imageFrame("5.jpg").first.y > 240f)
        send(MotionEvent.ACTION_CANCEL, 360f to 800f)
        pump(60)
        relayout()
        assertEquals("取消的下滑不得關閉", 0, backs)
        assertEquals("須歸位", 0f, imageFrame("5.jpg").first.getDistance(), 0.5f)

        send(MotionEvent.ACTION_DOWN, 360f to 800f)
        for (i in 1..20) send(MotionEvent.ACTION_MOVE, 360f to 800f - 20f * i)
        assertTrue("應確實拖過開啟門檻", imageFrame("5.jpg").first.y < -180f)
        send(MotionEvent.ACTION_CANCEL, 360f to 400f)
        pump(60)
        assertTrue("取消的上滑不得開資訊頁", ShadowDialog.getLatestDialog()?.isShowing != true)

        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)
        assertEquals(0, backs)
    }

    /** 取消後的下一次慢速切圖只看自己的距離：過半就翻頁、未過半就彈回，不受被取消那次的起點影響 */
    @Test
    fun slowSwipeAfterSystemCancelIsJudgedByItsOwnDistance() = viewer {
        fun cancelVerticalDrag(x: Float) {
            send(MotionEvent.ACTION_DOWN, x to 400f)
            for (i in 1..10) send(MotionEvent.ACTION_MOVE, x to 400f + 20f * i)
            assertTrue("應確實啟動垂直拖曳", imageFrame("5.jpg").first.y > 100f)
            send(MotionEvent.ACTION_CANCEL, x to 600f)
            pump(60)
        }
        // 若沿用被取消的起點，以下兩次的距離都會被算成不到半頁
        cancelVerticalDrag(360f)
        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)
        cancelVerticalDrag(360f)
        swipeRight(); assertSettledOn(4)
        swipeLeft(); assertSettledOn(5)

        // 反過來，很短的滑動會被算成超過半頁
        cancelVerticalDrag(700f)
        swipe(400f to 640f, 320f to 640f, pxPerMove = 8f); assertSettledOn(5)
        cancelVerticalDrag(20f)
        swipe(320f to 640f, 400f to 640f, pxPerMove = 8f); assertSettledOn(5)

        // 之後恢復正常
        swipeLeft(); assertSettledOn(6)
        swipeRight(); assertSettledOn(5)
        assertEquals(0, backs)
    }

    /** 翻頁後新照片的資料晚到：此時按收藏不得改到上一張；資料到齊後作用在目前這張 */
    @Test
    fun toolbarNeverActsOnThePreviousPhotoAfterPaging() {
        val arrived = CompletableDeferred<Unit>()
        viewer(load = { id, source ->
            if (id == 6L) flow { arrived.await(); emitAll(source) } else source
        }) {
            click("收藏")
            assertEquals("對照：未翻頁時正常作用", listOf(5L), favorites)
            favorites.clear()

            swipeLeft()
            assertEquals(6, page())
            click("收藏")
            assertEquals("不得改到上一張", emptyList<Long>(), favorites)

            arrived.complete(Unit)
            waitUntil("標題與大圖都換成第 6 張") { boundsOf("6.jpg").size >= 2 }
            click("收藏")
            assertEquals(listOf(6L), favorites)
        }
    }

    /** 快速翻過的頁面須取消載入；照片換版後只留新版的請求，舊版晚回覆也無處可顯示 */
    @Test
    fun leavingPagesAndReplacedPhotosCancelTheirLoads() {
        val active = Collections.synchronizedList(mutableListOf<String>())
        val neverFinishes = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                val request = chain.request
                val key = request.memoryCacheKey?.key.orEmpty()
                if (!key.startsWith("detail_")) return ErrorResult(null, request, IllegalStateException("沒有縮圖"))
                active += key
                try {
                    awaitCancellation()
                } finally {
                    active -= key
                }
            }
        }
        viewer(images = { components { add(neverFinishes) } }) {
            fun loading(page: Int, version: Int = 1) = "detail_${page}_i1_v$version" in active.toList()
            waitUntil("目前頁與左右鄰頁開始載入") { (4..6).all { loading(it) } }
            for (page in 6..8) {
                swipeLeft(62f)
                assertSettledOn(page)
            }
            // 分頁元件可能再往前預備一頁，因此不限制第 10 張；已離開的頁面則一張都不得留下
            waitUntil("目前頁與左右鄰頁載入中，已離開的都取消") {
                (7..9).all { loading(it) } && (4..6).none { loading(it) }
            }

            val current = flows.getValue(8L)
            current.value = current.value!!.copy(contentVersion = 2)
            waitUntil("換版後須取消舊版並改載新版") { loading(8, version = 2) && !loading(8, version = 1) }
            assertStillOn(8)
            swipeRight(); assertSettledOn(7)
            assertEquals(0, backs)
        }
    }
}
