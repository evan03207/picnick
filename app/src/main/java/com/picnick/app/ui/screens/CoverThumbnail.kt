package com.picnick.app.ui.screens

import android.content.Context
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import coil.ImageLoader
import coil.imageLoader
import coil.request.Disposable
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale
import com.picnick.app.ui.MediaStoreThumbFetcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.sqrt

/** 同一頁所有封面共用的載入相依物件與清晰度排程 */
@Stable
internal class CoverThumbHost(val context: Context, val imageLoader: ImageLoader) {
    val upgrades = ThumbUpgradeQueue()

    /** 低清封面全部就緒前不提升清晰度 */
    val loads = VisibleLoadTracker()
}

/** 封面張數少且一進頁就看得到，停穩後比時間軸更早開始提升；仍避開連續滑動之間的短暫停頓 */
private const val COVER_UPGRADE_IDLE_MS = 250L

/** 單張封面解碼的像素上限（全彩約 24 MB）；一般比例的照片遠低於此，只限制極長截圖與全景 */
internal const val MAX_COVER_DECODE_PIXELS = 6_000_000f

/**
 * 解碼須填滿方框，極端長寬比會連帶解出大量看不到的像素；依低清圖 [source] 的比例估算，
 * 超過上限時等比縮小方框。比例未知時照原方框。
 */
internal fun coverDecodeBox(box: IntSize, source: Size): IntSize {
    if (!source.isSpecified || source.isEmpty()) return box
    val scale = maxOf(box.width / source.width, box.height / source.height)
    val pixels = source.width * scale * source.height * scale
    if (pixels <= MAX_COVER_DECODE_PIXELS) return box
    val shrink = sqrt(MAX_COVER_DECODE_PIXELS / pixels)
    return IntSize((box.width * shrink).toInt().coerceAtLeast(1), (box.height * shrink).toInt().coerceAtLeast(1))
}

/**
 * [isScrolling] 涵蓋頁面上所有可捲動的清單；任何一個在動都暫停提升並取消載入中的高清圖。
 * 索引期間封面會陸續更換：新的低清圖載入中只暫緩開始，不取消已在解碼的，也不重新計時，
 * 否則其他封面會一直停在低清。
 */
@Composable
internal fun rememberCoverThumbHost(isScrolling: () -> Boolean): CoverThumbHost {
    val context = LocalContext.current
    val imageLoader = context.imageLoader
    val host = remember(context, imageLoader) { CoverThumbHost(context, imageLoader) }
    val scrolling by rememberUpdatedState(isScrolling)
    LaunchedEffect(host) {
        snapshotFlow { scrolling() }.collectLatest { moving ->
            if (moving) return@collectLatest
            delay(COVER_UPGRADE_IDLE_MS)
            host.upgrades.run(isPaused = { !host.loads.isIdle }) { (it.key as CoverPlace).isVisible }
        }
    }
    return host
}

/** 封面在畫面上的位置；清單會預先組合或保留畫面外的項目，只有真正看得到的才提升 */
private class CoverPlace {
    var coordinates: LayoutCoordinates? = null

    val isVisible: Boolean
        get() = coordinates?.takeIf { it.isAttached }?.boundsInWindow()?.isEmpty == false
}

/**
 * 一張相簿封面：先顯示 256px 縮圖，與時間軸共用同一份快取；停穩後才依實際方框換成清晰版本。
 * 用法與 `AsyncImage` 搭配 [ContentScale.Crop] 相同，尺寸由 [modifier] 決定。
 */
@Composable
internal fun CoverThumbnail(
    uri: String,
    contentDescription: String?,
    host: CoverThumbHost,
    modifier: Modifier = Modifier
) {
    val place = remember { CoverPlace() }
    // 封面換成另一張照片時整個重來，不留住前一張
    val cover = remember(uri, host) { CoverThumb(uri, place, host) }
    Spacer(
        modifier
            .onPlaced { place.coordinates = it }
            .drawBehind {
                cover.onDrawn(size)
                cover.image?.let { drawThumb(it, ContentScale.Crop) }
            }
            .then(
                if (contentDescription == null) Modifier else Modifier.semantics {
                    this.contentDescription = contentDescription
                    role = Role.Image
                }
            )
    )
}

private class CoverThumb(
    private val uri: String,
    place: CoverPlace,
    private val host: CoverThumbHost
) : RememberObserver {
    /** 只在繪製階段讀取；只會是通過驗證的請求結果 */
    var image by mutableStateOf<Painter?>(null)
        private set

    private var request: Disposable? = null
    private var released = false

    /** 低清圖未經裁切，比例即原圖比例 */
    private var lowResSize = Size.Unspecified

    private val upgrade = ThumbUpgrade(
        key = place,
        queue = host.upgrades,
        contentScale = ContentScale.Crop,
        load = { box ->
            loadUpgradedThumb(
                host.context, host.imageLoader, uri, coverDecodeBox(box, lowResSize), crop = true, fullColor = true
            ).toThumbPainter(square = false)
        },
        onReady = { image = it },
        onDenied = { image = null }
    )

    fun onDrawn(box: Size) {
        upgrade.box = box
    }

    override fun onRemembered() {
        host.loads.onStart(this)
        // 封面只有網址；鍵的版本由攔截器驗證後補上，補完即為時間軸的 256px 鍵
        val mediaId = MediaStoreThumbFetcher.extractMediaIdFromData(uri)
        request = host.imageLoader.enqueue(
            ImageRequest.Builder(host.context)
                .data(uri)
                .size(UNIFIED_THUMB_PX)
                .scale(Scale.FILL)
                .precision(Precision.INEXACT)
                .crossfade(false)
                .apply { if (mediaId != null) memoryCacheKey("thumb_${UNIFIED_THUMB_PX}_$mediaId") }
                .listener(
                    onSuccess = { _, result -> onLoaded(result.drawable.toThumbPainter(square = false)) },
                    onError = { _, _ -> host.loads.onFinish(this) },
                    onCancel = { host.loads.onFinish(this) }
                )
                .build()
        )
    }

    private fun onLoaded(painter: Painter) {
        host.loads.onFinish(this)
        if (released) return
        image = painter
        lowResSize = painter.intrinsicSize
        upgrade.onShown(painter.intrinsicSize)
    }

    override fun onForgotten() = release()
    override fun onAbandoned() = release()

    private fun release() {
        released = true
        request?.dispose()
        request = null
        upgrade.release()
        image = null
        host.loads.onFinish(this)
    }
}
