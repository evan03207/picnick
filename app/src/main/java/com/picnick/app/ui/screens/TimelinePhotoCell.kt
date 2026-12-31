package com.picnick.app.ui.screens

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.times
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.rememberAsyncImagePainter
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.Parameters
import coil.size.Precision
import coil.size.Scale
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.MediaStoreThumbFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlin.math.roundToInt

/**
 * 所有格子共用的相依物件。整個時間軸只有一份且身分不變，格子才能在上層重組時整格略過；
 * 會變動的點擊處理放在 [onOpen]，由上層在提交後更新。
 */
@Stable
internal class TimelineCellHost(
    private val context: Context,
    private val imageLoader: ImageLoader,
    private val limiter: VisibleThumbLimiter,
    private val visibleLoads: VisibleLoadTracker,
    private val prefetchController: TimelinePrefetchController
) {
    var onOpen: (Long) -> Unit = {}

    /** 密集列逐格朗讀節點的建立時機 */
    val denseNodes = DenseNodeGate()

    private val accessibility = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager

    /** 使用者以觸控探索（TalkBack）操作 */
    val touchExploration: Boolean get() = accessibility?.isTouchExplorationEnabled == true

    /**
     * 有無障礙服務（TalkBack、切換控制、自動化工具等）在讀取畫面。沒有時密集列的逐格節點無人使用，
     * 可以晚一點才建立
     */
    val accessibilityActive: Boolean get() = accessibility?.isEnabled == true

    /** 停穩後分批提升畫面內縮圖的清晰度 */
    val upgrades = ThumbUpgradeQueue()

    /** 只查是否存在，用來決定要不要發請求；不得據此直接顯示，授權與版本由請求經攔截器驗證 */
    fun isInMemory(photo: TimelinePhotoRow, targetPx: Int): Boolean = isInMemory(memoryKey(photo, targetPx))

    private fun isInMemory(key: MemoryCache.Key): Boolean = imageLoader.memoryCache?.get(key) != null

    /** 單欄大圖的名額與狀態 */
    fun detailLease(photo: TimelinePhotoRow): ThumbCellLease = ThumbCellLease(
        limiter = limiter,
        visibleLoads = visibleLoads,
        key = photoKey(photo),
        isCached = { isInMemory(photo, DETAIL_THUMB_PX) },
        hasPreview = { isInMemory(photo, UNIFIED_THUMB_PX) }
    ).also { it.cell.upgrade = detailUpgrade(photo, it.cell) }

    /** 800px 大圖以短邊計，原圖短邊不超過時已是原尺寸 */
    private fun detailUpgrade(photo: TimelinePhotoRow, cell: ThumbCellState): ThumbUpgrade? {
        if (photo.width > 0 && photo.height > 0 && minOf(photo.width, photo.height) <= DETAIL_THUMB_PX) return null
        val contentScale = detailContentScale(photo)
        return ThumbUpgrade(
            key = cell.key,
            queue = upgrades,
            contentScale = contentScale,
            load = { box -> loadSharp(photo, box, crop = contentScale == ContentScale.Crop).toThumbPainter(square = false) },
            onReady = { cell.sharp = it },
            onDenied = {
                cell.sharp = null
                cell.denied = true
            }
        )
    }

    private suspend fun loadSharp(photo: TimelinePhotoRow, box: IntSize, crop: Boolean): Drawable = loadUpgradedThumb(
        context, imageLoader, photo.contentUri, box, crop, photo.mediaInstanceId, photo.contentVersion
    )

    /**
     * 2..8 欄的一張縮圖；請求內容與攔截器都與單欄相同，只是由 [DenseThumb] 直接接收結果。
     * [rowKey] 為所在惰性項目的鍵：整列合併時是該列的鍵，否則就是照片自己的鍵。
     *
     * [wholeRow]（6..8 欄）快滑時一幀要驗證十多張，驗證請求的攔截器（解析網址與版本鍵、包裝點陣圖）
     * 因此改在背景執行緒執行，也不逐張向 Activity 生命週期登記；請求隨格子離屏取消，驗證內容不變。
     */
    fun denseThumb(photo: TimelinePhotoRow, rowKey: Any = photoKey(photo), wholeRow: Boolean = false): DenseThumb {
        // 查詢與請求共用同一個鍵，不必各組一次字串
        val cacheKey = memoryKey(photo, UNIFIED_THUMB_PX)
        // 縮圖長邊不超過 256px；原圖沒有更大時已是原尺寸，不必再提升。尺寸不明則照常嘗試
        val improvable = photo.width <= 0 || photo.height <= 0 || maxOf(photo.width, photo.height) > UNIFIED_THUMB_PX
        return DenseThumb(
            key = rowKey,
            limiter = limiter,
            visibleLoads = visibleLoads,
            cached = isInMemory(cacheKey),
            upgrades = if (improvable) upgrades else null,
            loadSharp = { box -> loadSharp(photo, box, crop = true).toThumbPainter(square = true) },
            maxUpscale = if (wholeRow) DENSE_THUMB_MAX_UPSCALE else THUMB_MAX_UPSCALE
        ) { memoryOnly, onResult ->
            prefetchController.recordVisibleRequest(memoryOnly)
            val offMain = wholeRow && memoryOnly
            imageLoader.enqueue(
                requestBuilder(
                    photo, UNIFIED_THUMB_PX, memoryOnly,
                    context = if (offMain) context.applicationContext else context,
                    key = cacheKey
                )
                    .apply { if (offMain) interceptorDispatcher(Dispatchers.Default) }
                    // 與 rememberAsyncImagePainter 的預設相同：接受快取中尺寸略有出入的縮圖
                    .precision(Precision.INEXACT)
                    .scale(Scale.FILL)
                    .listener(
                        onSuccess = { _, result ->
                            onResult(Result.success(result.drawable.toThumbPainter(square = true)))
                        },
                        onError = { _, result -> onResult(Result.failure(result.throwable)) },
                        onCancel = { onResult(Result.failure(CancellationException())) }
                    )
                    .build()
            )
        }
    }

    fun requestBuilder(
        photo: TimelinePhotoRow,
        targetPx: Int,
        memoryOnly: Boolean,
        context: Context = this.context,
        key: MemoryCache.Key = memoryKey(photo, targetPx)
    ): ImageRequest.Builder =
        ImageRequest.Builder(context)
            .data(photo.contentUri)
            .size(targetPx)
            .memoryCacheKey(key)
            .apply {
                if (memoryOnly) {
                    diskCachePolicy(CachePolicy.DISABLED)
                    networkCachePolicy(CachePolicy.DISABLED)
                }
            }
            .parameters(
                Parameters.Builder()
                    .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, photo.mediaInstanceId)
                    .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, photo.contentVersion)
                    .set(MediaStoreThumbFetcher.PARAM_MEMORY_ONLY, memoryOnly)
                    .build()
            )
            .crossfade(false)

    fun visibleRequest(photo: TimelinePhotoRow, targetPx: Int, memoryOnly: Boolean): ImageRequest {
        prefetchController.recordVisibleRequest(memoryOnly)
        return requestBuilder(photo, targetPx, memoryOnly).build()
    }

    private fun photoKey(photo: TimelinePhotoRow): String = "photo_${photo.mediaId}"

    private fun memoryKey(photo: TimelinePhotoRow, targetPx: Int): MemoryCache.Key = MemoryCache.Key(
        MediaStoreThumbFetcher.memoryKey(targetPx, photo.mediaId, photo.mediaInstanceId, photo.contentVersion)
    )
}

/**
 * 單欄大圖的載入狀態。大圖就緒前先墊同版本的 256px 記憶體縮圖；
 * 仍是正常請求，須通過授權與版本驗證才會顯示。
 */
@Composable
private fun rememberDetailCell(
    photo: TimelinePhotoRow,
    contentScale: ContentScale,
    host: TimelineCellHost
): ThumbCellState {
    val lease = remember(
        photo.mediaId,
        photo.mediaInstanceId,
        photo.contentVersion,
        photo.contentUri
    ) { host.detailLease(photo) }
    val cell = lease.cell
    val memoryOnly = cell.memoryOnly

    cell.preview = if (cell.showsPreview) {
        rememberAsyncImagePainter(
            model = remember(lease) { host.visibleRequest(photo, UNIFIED_THUMB_PX, memoryOnly = true) },
            contentScale = contentScale
        )
    } else {
        null
    }
    cell.image = if (cell.cached || !memoryOnly) {
        rememberAsyncImagePainter(
            model = remember(lease, memoryOnly) { host.visibleRequest(photo, DETAIL_THUMB_PX, memoryOnly) },
            onState = lease.onState,
            contentScale = contentScale
        )
    } else {
        null
    }
    return cell
}

/**
 * 1..5 欄的單張照片格。版面只依元資料（寬高）決定，圖片載入前後不改變尺寸。
 * 縮圖不在記憶體且尚無載入名額時只畫底色，不建立請求，使快滑與拖曳的整屏重建維持低成本。
 *
 * 2 欄以上由 [DenseThumb] 載入：快滑時每格不必建立圖片 painter 與它的協程、狀態，
 * 取得名額與圖片到達也都只重畫這一格，不重組。
 */
@Composable
internal fun TimelinePhotoCell(
    photo: TimelinePhotoRow,
    singleColumn: Boolean,
    showFavorite: Boolean,
    placeholder: Color,
    host: TimelineCellHost
) {
    // 2..8 欄統一固定 256px 縮圖鍵值，切欄數命中同一份記憶體快取；1 欄大圖用 800px
    val contentScale = if (singleColumn) detailContentScale(photo) else ContentScale.Crop
    val detail = if (singleColumn) rememberDetailCell(photo, contentScale, host) else null
    val thumb = if (singleColumn) {
        null
    } else {
        remember(photo.mediaId, photo.mediaInstanceId, photo.contentVersion, photo.contentUri) {
            host.denseThumb(photo)
        }
    }

    Box(
        modifier = (
            if (singleColumn) {
                Modifier.fillMaxWidth().aspectRatio(singleColumnRatio(photo)).clip(SingleColumnShape)
            } else {
                Modifier.aspectRatio(1f)
            }
            )
            // 縮圖直接畫在格子本身，不另建圖片節點：灰格與有圖格結構相同，回收後可互相重用，
            // 補載與圖片到達時只重畫，不增減節點
            .drawBehind {
                drawRect(placeholder)
                // 方格縮圖已裁成正方形，直接填滿，不必逐幀計算縮放與設定裁切
                if (thumb != null) {
                    thumb.onDrawn(size)
                    thumb.image?.let { image -> with(image) { draw(size) } }
                }
                if (detail != null) {
                    detail.upgrade?.box = size
                    val sharp = detail.sharp
                    when {
                        detail.denied -> Unit
                        sharp != null -> drawThumb(sharp, contentScale)
                        else -> {
                            detail.preview?.let { drawThumb(it, contentScale) }
                            detail.image?.let { drawThumb(it, contentScale) }
                        }
                    }
                }
            }
            // 明確傳入 indication：省略時每格每次組合都要額外展開一次 composed 修飾子
            .clickable(interactionSource = null, indication = LocalIndication.current) { host.onOpen(photo.mediaId) }
            // 放在外框而非圖片上，尚未載入的格子也能被朗讀
            .semantics {
                contentDescription = photo.displayName
                role = Role.Image
            },
        contentAlignment = Alignment.Center
    ) {
        if (showFavorite) {
            if (singleColumn) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .size(28.dp)
                        .background(Color(0x66000000), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    FavoriteIcon(Modifier.size(16.dp))
                }
            } else {
                FavoriteIcon(Modifier.align(Alignment.TopEnd).padding(4.dp).size(16.dp))
            }
        }
    }
}

/** 置中並依 [contentScale] 縮放，超出格子的部分裁掉；尚未載入的 painter 不會畫出任何內容 */
internal fun DrawScope.drawThumb(painter: Painter, contentScale: ContentScale) {
    if (size.isEmpty()) return
    val source = painter.intrinsicSize
    val target = if (source.isSpecified && !source.isEmpty()) {
        source * contentScale.computeScaleFactor(source, size)
    } else {
        size
    }
    val left = ((size.width - target.width) / 2f).roundToInt().toFloat()
    val top = ((size.height - target.height) / 2f).roundToInt().toFloat()
    clipRect {
        translate(left, top) { with(painter) { draw(target) } }
    }
}

@Composable
private fun FavoriteIcon(modifier: Modifier) {
    Icon(
        imageVector = Icons.Default.Favorite,
        contentDescription = "已收藏",
        tint = Color(0xFFFF5252),
        modifier = modifier
    )
}

private val SingleColumnShape = RoundedCornerShape(12.dp)

private fun photoAspect(photo: TimelinePhotoRow): Float =
    if (photo.width > 0 && photo.height > 0) photo.width.toFloat() / photo.height.toFloat() else 4f / 3f

/** 單欄大圖的縮放方式；只有極端長寬比才裁切 */
private fun detailContentScale(photo: TimelinePhotoRow): ContentScale =
    if (photoAspect(photo) in 0.35f..3.0f) ContentScale.Fit else ContentScale.Crop

internal fun singleColumnRatio(photo: TimelinePhotoRow): Float = photoAspect(photo).coerceIn(0.35f, 3.0f)
