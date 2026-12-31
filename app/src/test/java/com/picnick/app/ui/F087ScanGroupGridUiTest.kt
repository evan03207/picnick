package com.picnick.app.ui

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentSender
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ImageResult
import coil.request.SuccessResult
import com.picnick.app.PicnickApp
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.media.DuplicatePhoto
import com.picnick.app.data.media.DuplicatePhotoSource
import com.picnick.app.data.media.DuplicateScanAccess
import com.picnick.app.data.media.FakeSimilarAlbum
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.PhotoFileStamp
import com.picnick.app.data.media.TestScenes
import com.picnick.app.ui.screens.DuplicatePhotosScreen
import com.picnick.app.ui.screens.LocalScanContentWindowInsets
import com.picnick.app.ui.screens.LocalScanPreviewActions
import com.picnick.app.ui.screens.LocalScanPreviewFullscreenDialog
import com.picnick.app.ui.screens.PlatformDeleteOutcome
import com.picnick.app.ui.screens.ScanPreviewActions
import com.picnick.app.ui.screens.SimilarPhotosScreen
import com.picnick.app.ui.screens.SinglePhotoDeletePlatform
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * F-087 / QA28 回歸測試：
 * 重複／相似照片結果的日期分區方形群組封面網格、右上角張數徽章、快速日期滑塊、
 * 點封面開第一張大圖、單點滑出淡出／滑入沉浸、手指向左滑下一張／末張左滑進比較／首張右滑保持／比較頁右滑回末張、
 * 上滑照片資訊與 OCR、下滑跟手關閉回原組、底部工具列（含安全回呼與唯讀降級）、放大平移不誤觸與窄屏大字不溢位。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class, qualifiers = "w411dp-h1600dp")
class F087ScanGroupGridUiTest {

    private class FakeDuplicateSource(
        private val entries: List<Triple<Long, String, Long>>
    ) : DuplicatePhotoSource {
        @Volatile var level: MediaAccessLevel = MediaAccessLevel.FULL
        private val contentMap = entries.associate { it.first to it.second }.toMutableMap()
        private val dateMap = entries.associate { it.first to it.third }

        fun replaceContent(mediaId: Long, newContent: String) {
            contentMap[mediaId] = newContent
        }

        private fun stamp(id: Long, content: String) =
            PhotoFileStamp(id, content.length.toLong(), 100L, 1L)

        override fun access() = DuplicateScanAccess(level, readsOriginalBytes = true)

        override fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit) =
            entries.forEach { (id, _, _) ->
                val content = contentMap[id] ?: return@forEach
                onStamp(stamp(id, content))
            }

        override fun loadPhotos(mediaIds: List<Long>): List<DuplicatePhoto> = mediaIds.mapNotNull { id ->
            val content = contentMap[id] ?: return@mapNotNull null
            DuplicatePhoto(stamp(id, content), "IMG_$id.jpg", "Camera", dateMap[id] ?: id)
        }

        override fun openStream(mediaId: Long, originalBytes: Boolean): InputStream? =
            contentMap[mediaId]?.toByteArray()?.let(::ByteArrayInputStream)
    }

    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity: Activity get() = controller.get()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Coil.setImageLoader(
            ImageLoader.Builder(app).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        SuccessResult(
                            drawable = BitmapDrawable(app.resources, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)),
                            request = chain.request,
                            dataSource = DataSource.MEMORY_CACHE
                        )
                })
            }.build()
        )
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun show(content: @Composable () -> Unit) {
        controller.get().setContent { PicnickTheme { content() } }
        pumpMain()
    }

    @Test
    fun duplicateGroupCoverGrid_previewStrip_swipeLeftNextAndLastToComparison_andBack() {
        val day1 = 1_704_067_200_000L // 2024/01/01
        val day2 = 1_704_153_600_000L // 2024/01/02
        val source = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day2),
                Triple(2L, "groupA", day2 + 1000L),
                Triple(3L, "groupA", day2 + 2000L),
                Triple(4L, "groupB", day1),
                Triple(5L, "groupB", day1 + 1000L)
            )
        )
        show { DuplicatePhotosScreen(onBack = {}, source = source) }
        click("開始比對")
        waitForText("找到 2 組，共 5 張")

        // 預設即為日期分區方形群組封面網格（免先手動切換），以穩定封面檔名與組內張數選取
        waitForText("快速日期滑塊")
        waitForText("2024年1月2日")
        waitForText("2024年1月1日")
        waitForText("共 3 張，封面 IMG_1.jpg")
        waitForText("共 2 張，封面 IMG_4.jpg")
        assertTrue(hasText("共 3 張，封面 IMG_1.jpg"))
        assertTrue(hasText("共 2 張，封面 IMG_4.jpg"))

        // 點封面開啟該組第一張大圖，並顯示底部橫向組內縮圖列
        click("共 3 張，封面 IMG_1.jpg")
        waitForText("本組第 1 / 3 張")
        waitForText("大圖：IMG_1.jpg")
        waitForText("縮圖：IMG_1.jpg")
        assertTrue(hasText("縮圖：IMG_2.jpg"))
        assertTrue(hasText("縮圖：IMG_3.jpg"))

        // 單點大圖區域切換沉浸模式：隱藏頂部工具列與底部縮圖列，再點還原
        singleTap(x = 200f, y = 500f)
        waitUntil("immersive hides chrome and strip") {
            !hasText("本組第 1 / 3 張") && !hasText("縮圖：IMG_1.jpg") && !hasText("返回結果")
        }
        assertTrue(hasText("大圖：IMG_1.jpg"))
        singleTap(x = 200f, y = 500f)
        waitForText("本組第 1 / 3 張")
        waitForText("縮圖：IMG_1.jpg")
        assertTrue(hasText("返回結果"))

        // 第一張向右滑保持在第一張
        horizontalSwipe(startX = 80f, endX = 360f)
        waitForText("本組第 1 / 3 張")
        assertTrue(hasText("大圖：IMG_1.jpg"))

        // 手指向左滑依序進入第 2 張、第 3 張（不跨組）
        horizontalSwipe(startX = 360f, endX = 80f)
        waitForText("本組第 2 / 3 張")
        waitForText("大圖：IMG_2.jpg")
        horizontalSwipe(startX = 360f, endX = 80f)
        waitForText("本組第 3 / 3 張")
        waitForText("大圖：IMG_3.jpg")

        // 末張再向左滑 -> 進入條列式差異比較（只含本組 3 張，不跨其他組）
        horizontalSwipe(startX = 360f, endX = 80f)
        waitForText("條列式差異比較（共 3 張）")
        waitForText("1. IMG_1.jpg")
        assertTrue(hasText("2. IMG_2.jpg"))
        assertTrue(hasText("3. IMG_3.jpg"))
        assertFalse(hasText("IMG_4.jpg"))

        // 比較頁手指向右滑 -> 必須回到本組最後一張（第 3 / 3 張）
        horizontalSwipe(startX = 80f, endX = 360f)
        waitForText("本組第 3 / 3 張")
        waitForText("大圖：IMG_3.jpg")

        // 手指向右滑回上一張（第 2 張），再點底部縮圖跳回第 1 張，最後返回封面網格
        horizontalSwipe(startX = 80f, endX = 360f)
        waitForText("本組第 2 / 3 張")
        waitForText("大圖：IMG_2.jpg")
        waitForText("縮圖：IMG_1.jpg")
        click("縮圖：IMG_1.jpg")
        waitForText("本組第 1 / 3 張")
        waitForText("大圖：IMG_1.jpg")

        click("返回結果")
        waitForText("快速日期滑塊")
        waitForText("共 3 張，封面 IMG_1.jpg")
        assertTrue(hasText("共 2 張，封面 IMG_4.jpg"))

        // 驗證可切換至條列檢視再切回封面網格
        click("條列檢視")
        waitForText("IMG_1.jpg")
        waitForText("IMG_2.jpg")
        click("封面網格")
        waitForText("快速日期滑塊")
        waitForText("共 3 張，封面 IMG_1.jpg")
    }

    @Test
    fun similarGroupCoverGrid_opensFirstPhoto_andSupportsThumbnailStripAndComparison() {
        val album = FakeSimilarAlbum()
        val pixels = TestScenes.render(TestScenes.scene(40))
        album.add(1L, pixels)
        album.add(2L, pixels)
        show { SimilarPhotosScreen(onBack = {}, source = album, pixelSource = album) }
        click("開始掃描")
        waitForText("找到 1 組，共 2 張相似的照片")

        // 預設即為日期分區方形群組封面網格，以穩定封面檔名與組內張數選取
        waitForText("快速日期滑塊")
        waitForText("共 2 張，封面 IMG_1.jpg")
        assertTrue(hasText("共 2 張，封面 IMG_1.jpg"))

        click("共 2 張，封面 IMG_1.jpg")
        waitForText("本組第 1 / 2 張")
        waitForText("大圖：IMG_1.jpg")
        waitForText("縮圖：IMG_1.jpg")
        assertTrue(hasText("縮圖：IMG_2.jpg"))

        // 單點切換沉浸模式再點還原
        singleTap(x = 200f, y = 500f)
        waitUntil("similar immersive hides chrome") {
            !hasText("本組第 1 / 2 張") && !hasText("縮圖：IMG_1.jpg")
        }
        singleTap(x = 200f, y = 500f)
        waitForText("本組第 1 / 2 張")

        // 第一張向右滑保持，點擊底部縮圖切至第 2 張，再向左滑進入條列式差異比較
        horizontalSwipe(startX = 80f, endX = 360f)
        waitForText("本組第 1 / 2 張")
        assertTrue(hasText("大圖：IMG_1.jpg"))
        click("縮圖：IMG_2.jpg")
        waitForText("本組第 2 / 2 張")
        waitForText("大圖：IMG_2.jpg")
        horizontalSwipe(startX = 360f, endX = 80f)
        waitForText("條列式差異比較（共 2 張）")
        waitForText("1. IMG_1.jpg")
        assertTrue(hasText("2. IMG_2.jpg"))

        // 比較頁向右滑回本組最後一張（第 2 / 2 張），再返回封面網格
        horizontalSwipe(startX = 80f, endX = 360f)
        waitForText("本組第 2 / 2 張")
        waitForText("大圖：IMG_2.jpg")
        click("返回結果")
        waitForText("快速日期滑塊")
        waitForText("共 2 張，封面 IMG_1.jpg")

        // 驗證可切換至條列檢視再切回封面網格
        click("條列檢視")
        waitForText("IMG_1.jpg")
        waitForText("IMG_2.jpg")
        click("封面網格")
        waitForText("快速日期滑塊")
        waitForText("共 2 張，封面 IMG_1.jpg")
    }

    @Test
    fun fullscreenDialogPreview_comparisonBackAndRightSwipeStayInDialog_andRevocationClosesDialog() {
        val day = 1_704_153_600_000L
        val source = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day),
                Triple(2L, "groupA", day + 1000L),
                Triple(3L, "groupA", day + 2000L)
            )
        )
        show {
            CompositionLocalProvider(LocalScanPreviewFullscreenDialog provides true) {
                DuplicatePhotosScreen(onBack = {}, source = source)
            }
        }
        click("開始比對")
        waitForText("找到 1 組，共 3 張")
        waitForText("共 3 張，封面 IMG_1.jpg")

        // 開啟大圖應以全螢幕 Dialog 呈現（遮蔽外層導覽）
        click("共 3 張，封面 IMG_1.jpg")
        waitUntil("fullscreen preview dialog shown") {
            val d = ShadowDialog.getLatestDialog()
            d != null && d.isShowing
        }
        val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
        assertNotNull(dialog.window)
        val dialogRoot = dialog.window!!.decorView

        waitForTextIn(dialogRoot, "本組第 1 / 3 張")
        waitForTextIn(dialogRoot, "大圖：IMG_1.jpg")

        // 單點沉浸與還原
        singleTapIn(dialogRoot, x = 200f, y = 500f)
        waitUntilIn(dialogRoot, "dialog immersive hides chrome") {
            !hasTextIn(dialogRoot, "本組第 1 / 3 張") && !hasTextIn(dialogRoot, "縮圖：IMG_1.jpg")
        }
        singleTapIn(dialogRoot, x = 200f, y = 500f)
        waitForTextIn(dialogRoot, "本組第 1 / 3 張")

        // 左滑至末張再左滑進比較頁（仍在同一個全螢幕 Dialog 內）
        horizontalSwipeIn(dialogRoot, startX = 360f, endX = 80f)
        waitForTextIn(dialogRoot, "本組第 2 / 3 張")
        horizontalSwipeIn(dialogRoot, startX = 360f, endX = 80f)
        waitForTextIn(dialogRoot, "本組第 3 / 3 張")
        horizontalSwipeIn(dialogRoot, startX = 360f, endX = 80f)
        waitForTextIn(dialogRoot, "條列式差異比較（共 3 張）")
        assertTrue(dialog.isShowing)

        // 比較頁按返回：必須回到末張，不得關閉整個 Dialog
        dialog.onBackPressedDispatcher.onBackPressed()
        waitForTextIn(dialogRoot, "本組第 3 / 3 張")
        assertTrue("Comparison back must stay in preview dialog", dialog.isShowing)

        // 再進比較頁後右滑：必須回到末張且 Dialog 保持開啟
        horizontalSwipeIn(dialogRoot, startX = 360f, endX = 80f)
        waitForTextIn(dialogRoot, "條列式差異比較（共 3 張）")
        horizontalSwipeIn(dialogRoot, startX = 80f, endX = 360f)
        waitForTextIn(dialogRoot, "本組第 3 / 3 張")
        assertTrue("Comparison right-swipe must stay in preview dialog", dialog.isShowing)

        // 撤權後必須立即關閉 Dialog 並回到無權限畫面
        controller.pause()
        source.level = MediaAccessLevel.NONE
        controller.resume()
        waitUntil("revocation dismisses preview dialog") { !dialog.isShowing }
        waitForText("沒有照片存取權")
    }

    @Test
    fun previewToolbar_verticalSwipeInfoAndDismiss_zoomedPanIsolation_andNarrowLargeFont() {
        val day = 1_704_153_600_000L
        val source = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day),
                Triple(2L, "groupA", day + 1000L)
            )
        )
        val entities = mapOf(
            1L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 1L,
                    contentUri = "content://media/external/images/media/1",
                    displayName = "IMG_1_very_long_filename_for_narrow_screen_check.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    isFavorite = false,
                    fileSizeBytes = 6L,
                    ocrText = "發票號碼 AB-12345678",
                    cityName = "台北市"
                )
            ),
            2L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 2L,
                    contentUri = "content://media/external/images/media/2",
                    displayName = "IMG_2.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day + 1000L,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    isFavorite = false,
                    fileSizeBytes = 6L
                )
            )
        )
        val toggledFavorites = mutableListOf<Long>()
        val actions = ScanPreviewActions(
            loadPhoto = { id -> entities.getValue(id) },
            onToggleFavorite = { photo ->
                toggledFavorites += photo.mediaId
                entities.getValue(photo.mediaId).value = photo.copy(isFavorite = !photo.isFavorite)
            },
            onDeletedConfirmed = {}
        )

        show {
            // 模擬窄屏與大字體（fontScale = 1.6f），驗證底部工具列與資訊抽屜不溢位且可正常操作
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.6f),
                LocalScanPreviewActions provides actions
            ) {
                DuplicatePhotosScreen(onBack = {}, source = source)
            }
        }
        click("開始比對")
        waitForText("找到 1 組，共 2 張")
        waitForText("共 2 張，封面 IMG_1.jpg")
        click("共 2 張，封面 IMG_1.jpg")
        waitForText("本組第 1 / 2 張")

        // 下排工具列具備收藏、分享、照片資訊與 OCR、刪除（安全回呼已提供）
        waitForText("收藏")
        assertTrue(hasText("分享"))
        assertTrue(hasText("照片資訊與 OCR"))
        assertTrue(hasText("刪除"))

        // 點收藏觸發安全回呼（經過 IO 身分校驗）
        click("收藏")
        waitUntil("favorite toggled") { toggledFavorites == listOf(1L) }

        // 點刪除只開啟既有確認視窗（絕不直接刪檔），取消後維持在大圖
        click("刪除")
        waitUntil("delete confirm dialog opened") {
            val d = ShadowDialog.getLatestDialog()
            d != null && d.isShowing && hasTextIn(d.window!!.decorView, "確定要刪除這張照片嗎？")
        }
        val deleteDialog = ShadowDialog.getLatestDialog()!!
        clickIn(deleteDialog.window!!.decorView, "取消")
        waitUntil("delete dialog dismissed") { !deleteDialog.isShowing }
        assertTrue(hasText("本組第 1 / 2 張"))

        // 上滑開啟照片資訊與 OCR 底部抽屜，驗證 OCR 內容顯示並可關閉
        verticalSwipe(startY = 700f, endY = 300f)
        waitUntil("info sheet opened") {
            val d = ShadowDialog.getLatestDialog()
            d != null && d.isShowing && hasTextIn(d.window!!.decorView, "發票號碼 AB-12345678")
        }
        val infoDialog = ShadowDialog.getLatestDialog() as ComponentDialog
        infoDialog.onBackPressedDispatcher.onBackPressed()
        waitUntil("info sheet closed") { !infoDialog.isShowing }

        // 雙擊放大後，左滑平移與下滑平移不得誤觸翻頁或關閉
        doubleTap(x = 200f, y = 500f)
        pumpMain(15)
        horizontalSwipe(startX = 360f, endX = 80f)
        waitForText("本組第 1 / 2 張")
        verticalSwipe(startY = 300f, endY = 850f)
        waitForText("本組第 1 / 2 張")

        // 再次雙擊還原為 1x 後，下滑超過門檻即跟手關閉回到原組封面網格
        doubleTap(x = 200f, y = 500f)
        pumpMain(15)
        verticalSwipe(startY = 300f, endY = 950f)
        waitForText("快速日期滑塊")
        waitForText("共 2 張，封面 IMG_1.jpg")
    }

    @Test
    fun previewDeleteSafety_cancelFailureReplacedAndSingleSuccess_noRealMediaTouched() {
        val day = 1_704_153_600_000L
        val source = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day),
                Triple(2L, "groupA", day + 1000L)
            )
        )
        val entities = mapOf(
            1L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 1L,
                    contentUri = "content://media/external/images/media/1",
                    displayName = "IMG_1.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    fileSizeBytes = 6L
                )
            ),
            2L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 2L,
                    contentUri = "content://media/external/images/media/2",
                    displayName = "IMG_2.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day + 1000L,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    fileSizeBytes = 6L
                )
            )
        )

        val dummySender: IntentSender = PendingIntent.getActivity(
            RuntimeEnvironment.getApplication(),
            0,
            Intent("com.picnick.TEST_DELETE_AUTH"),
            PendingIntent.FLAG_IMMUTABLE
        ).intentSender
        val requestedDeleteUris = mutableListOf<Uri>()
        val deletedIds = mutableListOf<Long>()
        var nextAuthResultCode: Int? = Activity.RESULT_CANCELED
        var launchShouldSucceed = true

        val fakePlatform = object : SinglePhotoDeletePlatform {
            override val sdkInt: Int = 34
            override fun createDeleteIntentSender(uri: Uri): IntentSender {
                requestedDeleteUris += uri
                return dummySender
            }
            override fun deleteLegacy(uri: Uri): PlatformDeleteOutcome = PlatformDeleteOutcome.Failed
        }

        val actions = ScanPreviewActions(
            loadPhoto = { id -> entities.getValue(id) },
            onToggleFavorite = {},
            onDeletedConfirmed = { id -> deletedIds += id },
            deletePlatform = fakePlatform,
            launchDeleteAuthorization = { _, deliverResult ->
                if (!launchShouldSucceed) {
                    false
                } else {
                    nextAuthResultCode?.let(deliverResult)
                    true
                }
            }
        )

        show {
            CompositionLocalProvider(LocalScanPreviewActions provides actions) {
                DuplicatePhotosScreen(onBack = {}, source = source)
            }
        }
        click("開始比對")
        waitForText("共 2 張，封面 IMG_1.jpg")
        click("共 2 張，封面 IMG_1.jpg")
        waitForText("本組第 1 / 2 張")

        // 四個操作完整顯示
        waitForText("收藏")
        assertTrue(hasText("分享"))
        assertTrue(hasText("照片資訊與 OCR"))
        assertTrue(hasText("刪除"))

        fun openConfirmDialog(): android.app.Dialog {
            click("刪除")
            waitUntil("delete confirm dialog opened") {
                val d = ShadowDialog.getLatestDialog()
                d != null && d.isShowing && hasTextIn(d.window!!.decorView, "確定要刪除這張照片嗎？")
            }
            return ShadowDialog.getLatestDialog()!!
        }

        // 1. 取消確認對話框：不得呼叫系統刪除或更新索引
        val cancelDialog = openConfirmDialog()
        clickIn(cancelDialog.window!!.decorView, "取消")
        waitUntil("cancel dialog dismissed") { !cancelDialog.isShowing }
        assertTrue(requestedDeleteUris.isEmpty())
        assertTrue(deletedIds.isEmpty())

        // 2. 系統授權取消：只請求當前單張 URI，但不得通知索引移除
        nextAuthResultCode = Activity.RESULT_CANCELED
        val authCancelDialog = openConfirmDialog()
        clickIn(authCancelDialog.window!!.decorView, "刪除")
        waitUntil("auth cancel completed") { requestedDeleteUris.size == 1 && !authCancelDialog.isShowing }
        assertEquals(listOf(Uri.parse("content://media/external/images/media/1")), requestedDeleteUris)
        assertTrue(deletedIds.isEmpty())

        // 3. 喚起授權失敗：不得崩潰、不得更新索引，且解除鎖定允許後續操作
        launchShouldSucceed = false
        val launchFailDialog = openConfirmDialog()
        clickIn(launchFailDialog.window!!.decorView, "刪除")
        waitUntil("launch fail completed") { requestedDeleteUris.size == 2 && !launchFailDialog.isShowing }
        assertTrue(deletedIds.isEmpty())
        launchShouldSucceed = true

        // 4. 確認當下檔案已被換圖（stamp 不一致）：IO 驗證攔截，不得呼叫系統刪除或更新索引
        val replacedDialog = openConfirmDialog()
        source.replaceContent(1L, "replaced_different_size")
        clickIn(replacedDialog.window!!.decorView, "刪除")
        waitUntil("replaced dialog dismissed") { !replacedDialog.isShowing }
        pumpMain(15)
        assertEquals(2, requestedDeleteUris.size)
        assertTrue(deletedIds.isEmpty())

        // 5. 還原一致 stamp 並授權成功：僅刪除當前單張（mediaId=1），絕不動到同組第 2 張
        source.replaceContent(1L, "groupA")
        nextAuthResultCode = Activity.RESULT_OK
        val okDialog = openConfirmDialog()
        clickIn(okDialog.window!!.decorView, "刪除")
        waitUntil("single photo deleted confirmed") { deletedIds == listOf(1L) }
        assertEquals(3, requestedDeleteUris.size)
        assertEquals(Uri.parse("content://media/external/images/media/1"), requestedDeleteUris.last())
    }

    @Test
    @Config(qualifiers = "w320dp-h480dp-xxhdpi")
    fun bottomFourActions_compactLargeFontHighDensityAndUnindexedFavorite_haveRealUnclippedBounds() {
        val day = 1_704_153_600_000L
        val source = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day),
                Triple(2L, "groupA", day + 1000L)
            )
        )
        // 未索引照片（loadPhoto 回傳 null）：收藏必須保留位置且禁用，其餘三鍵皆可用且四鍵不可被縮圖或標題擠出
        val actions = ScanPreviewActions(
            loadPhoto = { MutableStateFlow(null) },
            onToggleFavorite = {},
            onDeletedConfirmed = {}
        )

        val compactMode = mutableStateOf(false)
        show {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.6f),
                LocalScanPreviewActions provides actions
            ) {
                Box(
                    modifier = (if (compactMode.value) {
                        Modifier.size(width = 320.dp, height = 220.dp)
                    } else {
                        Modifier.fillMaxSize()
                    }).semantics { contentDescription = "compact_preview_container" }
                ) {
                    DuplicatePhotosScreen(onBack = {}, source = source)
                }
            }
        }
        click("開始比對")
        waitForText("共 2 張，封面 IMG_1.jpg")
        click("共 2 張，封面 IMG_1.jpg")
        waitForText("本組第 1 / 2 張")

        // 切換至窄矮屏（320dp × 220dp、xxhdpi 3x、fontScale 1.6f），驗證底部四鍵優先保留高度且完全不裁切
        compactMode.value = true
        val root = activity.window.decorView
        forceMeasureAndLayout(root)
        val container = allNodesIn(root).first { node ->
            strings(node).any { it == "compact_preview_container" }
        }.boundsInRoot
        assertTrue("Expected compact container non-zero bounds, got $container", container.width > 0f && container.height > 0f)

        val fav = assertActionVisibleAndUnclipped(root, "收藏", container)
        val share = assertActionVisibleAndUnclipped(root, "分享", container)
        val info = assertActionVisibleAndUnclipped(root, "照片資訊與 OCR", container)
        val delete = assertActionVisibleAndUnclipped(root, "刪除", container)

        assertTrue("Unindexed photo favorite button must be disabled placeholder", SemanticsProperties.Disabled in fav.config)
        assertFalse("Share button must stay enabled", SemanticsProperties.Disabled in share.config)
        assertFalse("Info button must stay enabled", SemanticsProperties.Disabled in info.config)
        assertFalse("Delete button must stay enabled", SemanticsProperties.Disabled in delete.config)
        assertTrue("Bottom actions must not overlap horizontally", fav.boundsInRoot.right <= share.boundsInRoot.left + 1f)
        assertTrue("Bottom actions must not overlap horizontally", share.boundsInRoot.right <= info.boundsInRoot.left + 1f)
        assertTrue("Bottom actions must not overlap horizontally", info.boundsInRoot.right <= delete.boundsInRoot.left + 1f)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xxhdpi")
    fun bottomFourActions_fullscreenDialogEntry_haveRealUnclippedBoundsAndToggleWithTap() {
        val day = 1_704_153_600_000L
        val source = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day),
                Triple(2L, "groupA", day + 1000L)
            )
        )
        val entities = mapOf(
            1L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 1L,
                    contentUri = "content://media/external/images/media/1",
                    displayName = "IMG_1.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    fileSizeBytes = 6L
                )
            ),
            2L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 2L,
                    contentUri = "content://media/external/images/media/2",
                    displayName = "IMG_2.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day + 1000L,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    fileSizeBytes = 6L
                )
            )
        )
        val actions = ScanPreviewActions(
            loadPhoto = { id -> entities.getValue(id) },
            onToggleFavorite = {},
            onDeletedConfirmed = {}
        )

        show {
            CompositionLocalProvider(
                LocalScanPreviewFullscreenDialog provides true,
                LocalScanPreviewActions provides actions
            ) {
                DuplicatePhotosScreen(onBack = {}, source = source)
            }
        }
        click("開始比對")
        waitForText("共 2 張，封面 IMG_1.jpg")
        click("共 2 張，封面 IMG_1.jpg")

        waitUntil("fullscreen preview dialog opened") {
            val d = ShadowDialog.getLatestDialog()
            d != null && d.isShowing
        }
        val dialog = ShadowDialog.getLatestDialog()!!
        val dialogRoot = dialog.window!!.decorView
        waitForTextIn(dialogRoot, "本組第 1 / 2 張")
        forceMeasureAndLayout(dialogRoot)

        val fav = assertActionVisibleAndUnclipped(dialogRoot, "收藏")
        val share = assertActionVisibleAndUnclipped(dialogRoot, "分享")
        val info = assertActionVisibleAndUnclipped(dialogRoot, "照片資訊與 OCR")
        val delete = assertActionVisibleAndUnclipped(dialogRoot, "刪除")
        assertFalse("Indexed photo favorite button must be enabled", SemanticsProperties.Disabled in fav.config)
        assertTrue("Dialog bottom actions must not overlap", fav.boundsInRoot.right <= share.boundsInRoot.left + 1f)
        assertTrue("Dialog bottom actions must not overlap", share.boundsInRoot.right <= info.boundsInRoot.left + 1f)
        assertTrue("Dialog bottom actions must not overlap", info.boundsInRoot.right <= delete.boundsInRoot.left + 1f)

        // 輕點隱藏與再點還原後，底部四鍵仍維持真實非零未裁切範圍
        singleTapIn(dialogRoot, x = dialogRoot.width / 2f, y = dialogRoot.height / 2f)
        waitUntilIn(dialogRoot, "dialog chrome hidden") { !hasTextIn(dialogRoot, "刪除") }
        singleTapIn(dialogRoot, x = dialogRoot.width / 2f, y = dialogRoot.height / 2f)
        waitForTextIn(dialogRoot, "刪除")
        forceMeasureAndLayout(dialogRoot)
        assertActionVisibleAndUnclipped(dialogRoot, "收藏")
        assertActionVisibleAndUnclipped(dialogRoot, "分享")
        assertActionVisibleAndUnclipped(dialogRoot, "照片資訊與 OCR")
        assertActionVisibleAndUnclipped(dialogRoot, "刪除")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xxhdpi")
    fun bottomFourActions_pureIconsBelowThumbnailsAndFilename_withoutVisibleButtonText() {
        val day = 1_704_153_600_000L
        val source = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day),
                Triple(2L, "groupA", day + 1000L)
            )
        )
        val entities = mapOf(
            1L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 1L,
                    contentUri = "content://media/external/images/media/1",
                    displayName = "IMG_1.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    fileSizeBytes = 6L
                )
            ),
            2L to MutableStateFlow<PhotoEntity?>(
                PhotoEntity(
                    mediaId = 2L,
                    contentUri = "content://media/external/images/media/2",
                    displayName = "IMG_2.jpg",
                    bucketName = "Camera",
                    dateTakenMillis = day + 1000L,
                    dateModifiedSeconds = 100L,
                    width = 1200,
                    height = 900,
                    isScreenshot = false,
                    fileSizeBytes = 6L
                )
            )
        )
        val actions = ScanPreviewActions(
            loadPhoto = { id -> entities.getValue(id) },
            onToggleFavorite = {},
            onDeletedConfirmed = {}
        )

        show {
            CompositionLocalProvider(LocalScanPreviewActions provides actions) {
                DuplicatePhotosScreen(onBack = {}, source = source)
            }
        }
        click("開始比對")
        waitForText("共 2 張，封面 IMG_1.jpg")
        click("共 2 張，封面 IMG_1.jpg")
        waitForText("本組第 1 / 2 張")

        val root = activity.window.decorView
        forceMeasureAndLayout(root)

        val thumb = assertActionVisibleAndUnclipped(root, "縮圖：IMG_1.jpg")
        val fav = assertActionVisibleAndUnclipped(root, "收藏")
        val share = assertActionVisibleAndUnclipped(root, "分享")
        val info = assertActionVisibleAndUnclipped(root, "照片資訊與 OCR")
        val delete = assertActionVisibleAndUnclipped(root, "刪除")
        val filename = allNodesIn(root).first { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "IMG_1.jpg" } == true
        }
        assertTrue("Filename must have non-zero bounds", filename.boundsInRoot.width > 0f && filename.boundsInRoot.height > 0f)

        // 由上至下順序：組內小縮圖 → 單行檔名 → 最底部四個純圖示
        assertTrue(
            "Thumbnail strip (${thumb.boundsInRoot}) must sit above filename (${filename.boundsInRoot})",
            thumb.boundsInRoot.bottom <= filename.boundsInRoot.top + 1f
        )
        assertTrue(
            "Filename (${filename.boundsInRoot}) must sit above favorite icon (${fav.boundsInRoot})",
            filename.boundsInRoot.bottom <= fav.boundsInRoot.top + 1f
        )
        assertTrue(
            "Filename (${filename.boundsInRoot}) must sit above delete icon (${delete.boundsInRoot})",
            filename.boundsInRoot.bottom <= delete.boundsInRoot.top + 1f
        )

        // 純圖示按鈕：無可見按鈕文字，僅保留各自的無障礙 contentDescription
        listOf(fav, share, info, delete).forEach { btn ->
            assertTrue(
                "IconButton must not render visible text labels, got ${btn.config.getOrNull(SemanticsProperties.Text)}",
                btn.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty()
            )
        }
        assertEquals(listOf("收藏"), strings(fav))
        assertEquals(listOf("分享"), strings(share))
        assertEquals(listOf("照片資訊與 OCR"), strings(info))
        assertEquals(listOf("刪除"), strings(delete))
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xxhdpi")
    fun scanHostContentRespectsSafeDrawingInsets_forDuplicateAndSimilarScreens() {
        val day = 1_704_153_600_000L
        val dupSource = FakeDuplicateSource(
            listOf(
                Triple(1L, "groupA", day),
                Triple(2L, "groupA", day + 1000L)
            )
        )
        val simAlbum = FakeSimilarAlbum()
        val pixels = TestScenes.render(TestScenes.scene(40))
        simAlbum.add(1L, pixels)
        simAlbum.add(2L, pixels)
        val showSimilar = mutableStateOf(false)
        val topInsetDp = 48.dp
        val bottomInsetDp = 36.dp
        val sideInsetDp = 16.dp
        val density = RuntimeEnvironment.getApplication().resources.displayMetrics.density
        val topInsetPx = topInsetDp.value * density
        val bottomInsetPx = bottomInsetDp.value * density
        val sideInsetPx = sideInsetDp.value * density

        show {
            CompositionLocalProvider(
                LocalScanContentWindowInsets provides WindowInsets(
                    left = sideInsetDp,
                    top = topInsetDp,
                    right = sideInsetDp,
                    bottom = bottomInsetDp
                )
            ) {
                if (!showSimilar.value) {
                    DuplicatePhotosScreen(onBack = {}, source = dupSource)
                } else {
                    SimilarPhotosScreen(onBack = {}, source = simAlbum, pixelSource = simAlbum)
                }
            }
        }

        fun verifyHeaderAndBottomWithinSafeArea(title: String, ctaText: String) {
            waitForText(title)
            waitForText(ctaText)
            val root = activity.window.decorView
            forceMeasureAndLayout(root)
            val safeBounds = Rect(
                left = sideInsetPx,
                top = topInsetPx,
                right = root.width.toFloat() - sideInsetPx,
                bottom = root.height.toFloat() - bottomInsetPx
            )
            val backNode = assertActionVisibleAndUnclipped(root, "返回相簿", safeBounds)
            val titleNode = assertActionVisibleAndUnclipped(root, title, safeBounds)
            val ctaNode = assertActionVisibleAndUnclipped(root, ctaText, safeBounds)
            assertTrue(
                "Back button top (${backNode.boundsInRoot.top}) must clear top safe inset ($topInsetPx)",
                backNode.boundsInRoot.top >= topInsetPx - 1f
            )
            assertTrue(
                "Title top (${titleNode.boundsInRoot.top}) must clear top safe inset ($topInsetPx)",
                titleNode.boundsInRoot.top >= topInsetPx - 1f
            )
            assertTrue(
                "CTA bottom (${ctaNode.boundsInRoot.bottom}) must stay above bottom safe inset (${safeBounds.bottom})",
                ctaNode.boundsInRoot.bottom <= safeBounds.bottom + 1f
            )
        }

        verifyHeaderAndBottomWithinSafeArea("重複照片", "開始比對")
        showSimilar.value = true
        verifyHeaderAndBottomWithinSafeArea("相似照片", "開始掃描")
    }

    private fun forceMeasureAndLayout(root: View) {
        val w = root.width.takeIf { it > 0 } ?: activity.window.decorView.width.takeIf { it > 0 } ?: 1080
        val h = root.height.takeIf { it > 0 } ?: activity.window.decorView.height.takeIf { it > 0 } ?: 1920
        root.requestLayout()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, w, h)
        nudgeComposeLayoutIn(root)
        pumpMain(5)
    }

    private fun assertActionVisibleAndUnclipped(
        root: View,
        label: String,
        containerBounds: Rect? = null
    ): SemanticsNode {
        waitForTextIn(root, label)
        forceMeasureAndLayout(root)
        val node = allNodesIn(root).firstOrNull { n -> strings(n).any { it.contains(label) } }
            ?: throw AssertionError("Missing semantics node for '$label'")
        val bounds = node.boundsInRoot
        assertTrue("Expected '$label' non-zero bounds, got $bounds", bounds.width > 0f && bounds.height > 0f)
        val leftLimit = containerBounds?.left ?: 0f
        val topLimit = containerBounds?.top ?: 0f
        val rightLimit = containerBounds?.right ?: root.width.toFloat()
        val bottomLimit = containerBounds?.bottom ?: root.height.toFloat()
        assertTrue(
            "Expected '$label' bounds $bounds within X [$leftLimit, $rightLimit]",
            bounds.left >= leftLimit - 1f && bounds.right <= rightLimit + 1f
        )
        assertTrue(
            "Expected '$label' bounds $bounds within Y [$topLimit, $bottomLimit]",
            bounds.top >= topLimit - 1f && bounds.bottom <= bottomLimit + 1f
        )
        return node
    }

    private fun doubleTap(x: Float, y: Float) {
        val root = activity.window.decorView
        val t1 = SystemClock.uptimeMillis()
        val down1 = MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, x, y, 0)
        root.dispatchTouchEvent(down1)
        down1.recycle()
        pumpMain(1)
        val up1 = MotionEvent.obtain(t1, t1 + 20L, MotionEvent.ACTION_UP, x, y, 0)
        root.dispatchTouchEvent(up1)
        up1.recycle()
        pumpMain(3)

        val t2 = SystemClock.uptimeMillis()
        val down2 = MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, x, y, 0)
        root.dispatchTouchEvent(down2)
        down2.recycle()
        pumpMain(1)
        val up2 = MotionEvent.obtain(t2, t2 + 20L, MotionEvent.ACTION_UP, x, y, 0)
        root.dispatchTouchEvent(up2)
        up2.recycle()
        pumpMain(15)
    }

    private fun verticalSwipe(startY: Float, endY: Float, x: Float = 200f) {
        val downTime = SystemClock.uptimeMillis()
        val steps = 10
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, startY, 0)
        activity.window.decorView.dispatchTouchEvent(down)
        down.recycle()
        pumpMain(1)
        for (i in 1..steps) {
            val y = startY + (endY - startY) * i / steps
            val t = downTime + i * 16L
            val move = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, x, y, 0)
            activity.window.decorView.dispatchTouchEvent(move)
            move.recycle()
            pumpMain(1)
        }
        val upTime = downTime + (steps + 1) * 16L
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, endY, 0)
        activity.window.decorView.dispatchTouchEvent(up)
        up.recycle()
        pumpMain(20)
    }

    private fun singleTap(x: Float, y: Float) = singleTapIn(activity.window.decorView, x, y)

    private fun singleTapIn(root: View, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        root.dispatchTouchEvent(down)
        down.recycle()
        pumpMain(1)
        val up = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, x, y, 0)
        root.dispatchTouchEvent(up)
        up.recycle()
        pumpMain(10)
    }

    private fun horizontalSwipe(startX: Float, endX: Float, y: Float = 500f) =
        horizontalSwipeIn(activity.window.decorView, startX, endX, y)

    private fun horizontalSwipeIn(root: View, startX: Float, endX: Float, y: Float = 500f) {
        val downTime = SystemClock.uptimeMillis()
        val steps = 8
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, y, 0)
        root.dispatchTouchEvent(down)
        down.recycle()
        pumpMain(1)
        for (i in 1..steps) {
            val x = startX + (endX - startX) * i / steps
            val t = downTime + i * 16L
            val move = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, x, y, 0)
            root.dispatchTouchEvent(move)
            move.recycle()
            pumpMain(1)
        }
        val upTime = downTime + (steps + 1) * 16L
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, endX, y, 0)
        root.dispatchTouchEvent(up)
        up.recycle()
        pumpMain(15)
    }

    private fun allNodesIn(root: View): List<SemanticsNode> {
        val nodes = mutableListOf<SemanticsNode>()
        fun walkNode(node: SemanticsNode) {
            nodes.add(node)
            for (child in node.children) walkNode(child)
        }
        fun walkView(view: View) {
            if (view is ViewRootForTest) walkNode(view.semanticsOwner.rootSemanticsNode)
            if (view is ViewGroup) for (i in 0 until view.childCount) walkView(view.getChildAt(i))
        }
        walkView(root)
        return nodes
    }

    private fun hasTextIn(root: View, needle: String): Boolean =
        allNodesIn(root).any { node -> strings(node).any { it.contains(needle) } }

    private fun nudgeComposeLayoutIn(root: View) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 2f, 2f, 0)
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 2f, 2f, 0)
        try {
            root.dispatchTouchEvent(down)
            root.dispatchTouchEvent(cancel)
        } finally {
            down.recycle()
            cancel.recycle()
        }
    }

    private fun waitUntilIn(root: View, description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            pumpMain(5)
            if (condition()) return
            nudgeComposeLayoutIn(root)
        }
        throw AssertionError("Timed out waiting for $description. Visible texts=${allNodesIn(root).flatMap(::strings)}")
    }

    private fun waitForTextIn(root: View, needle: String) = waitUntilIn(root, "'$needle'") { hasTextIn(root, needle) }

    private fun clickIn(root: View, needle: String) {
        waitForTextIn(root, needle)
        val action = allNodesIn(root).firstNotNullOfOrNull { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.action
                ?.takeIf { strings(node).any { it.contains(needle) } }
        } ?: throw AssertionError("No clickable node for '$needle'")
        assertTrue(action.invoke())
        pumpMain()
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
}
