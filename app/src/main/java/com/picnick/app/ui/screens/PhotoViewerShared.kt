package com.picnick.app.ui.screens

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.media.DuplicatePhoto
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import com.picnick.app.data.media.PhotoFileStamp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 供重複／相似照片群組大圖共用的安全動作回呼。
 * 任一寫入型回呼（收藏、系統授權刪除）未提供時維持唯讀，絕不直接刪檔或批次操作。
 */
internal data class ScanPreviewActions(
    val loadPhoto: ((Long) -> Flow<PhotoEntity?>)? = null,
    val onToggleFavorite: ((PhotoEntity) -> Unit)? = null,
    val onDeletedConfirmed: ((Long) -> Unit)? = null,
    val onShowMessage: (String) -> Unit = {},
    internal val deletePlatform: SinglePhotoDeletePlatform? = null,
    internal val launchDeleteAuthorization: ((IntentSender, (Int) -> Unit) -> Boolean)? = null
)

/**
 * 顯式注入動作（主要供測試或外層覆寫）；null 表示未顯式注入，
 * 由 [ScanPreviewHost] 於預覽展開且使用正式相片庫（source == null）時自動綁定 Activity 的 PicnickViewModel。
 */
internal val LocalScanPreviewActions = compositionLocalOf<ScanPreviewActions?> { null }

internal fun isCanonicalMediaStoreImageUri(uri: Uri, mediaId: Long): Boolean {
    if (mediaId <= 0L) return false
    return uri == MediaStoreDuplicatePhotoSource.photoUri(mediaId)
}

internal fun PhotoEntity.matchesStamp(stamp: PhotoFileStamp): Boolean {
    if (mediaId != stamp.mediaId) return false
    if (!isVisible) return false
    if (fileSizeBytes > 0L && fileSizeBytes != stamp.sizeBytes) return false
    if (dateModifiedSeconds > 0L && dateModifiedSeconds != stamp.dateModifiedSeconds) return false
    return true
}

internal fun sharePhotoUri(context: Context, contentUri: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/*"
        putExtra(Intent.EXTRA_STREAM, Uri.parse(contentUri))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享照片"))
    }
}

internal sealed interface PlatformDeleteOutcome {
    data class Deleted(val rows: Int) : PlatformDeleteOutcome
    data class NeedsAuthorization(val intentSender: IntentSender) : PlatformDeleteOutcome
    data object Failed : PlatformDeleteOutcome
}

internal interface SinglePhotoDeletePlatform {
    val sdkInt: Int

    /** API 30+：向系統請求單張刪除授權（嚴格僅接受單一 URI）。 */
    fun createDeleteIntentSender(uri: Uri): IntentSender?

    /** API < 30：透過 ContentResolver 刪除單一 URI；遇 RecoverableSecurityException 回傳授權請求，其他錯誤安全回傳 Failed。 */
    fun deleteLegacy(uri: Uri): PlatformDeleteOutcome
}

internal class AndroidSinglePhotoDeletePlatform(
    private val context: Context
) : SinglePhotoDeletePlatform {
    override val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    override fun createDeleteIntentSender(uri: Uri): IntentSender? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            MediaStore.createDeleteRequest(context.contentResolver, listOf(uri)).intentSender
        }.getOrNull()
    }

    override fun deleteLegacy(uri: Uri): PlatformDeleteOutcome {
        return try {
            val deleted = context.contentResolver.delete(uri, null, null)
            PlatformDeleteOutcome.Deleted(deleted)
        } catch (e: SecurityException) {
            val recoverable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                e as? RecoverableSecurityException
            } else {
                null
            }
            if (recoverable != null) {
                PlatformDeleteOutcome.NeedsAuthorization(recoverable.userAction.actionIntent.intentSender)
            } else {
                PlatformDeleteOutcome.Failed
            }
        } catch (_: Throwable) {
            PlatformDeleteOutcome.Failed
        }
    }
}

private data class PendingDeleteTarget(
    val stamp: PhotoFileStamp,
    val uri: Uri
)

/**
 * 單張照片系統授權刪除狀態機：
 * - 刪除前防重入、檢查標準 MediaStore 單張圖片 URI 並於 IO 再次驗證完整 stamp 與存取權。
 * - Android 11+：嚴格走單項 `MediaStore.createDeleteRequest`，僅在系統回傳 RESULT_OK 時通知索引。
 * - Android 10-：`ContentResolver.delete` 僅在實際回傳 > 0 時通知索引；遇 RecoverableSecurityException
 *   且授權結果 RESULT_OK 後，重試實際 delete 前必須再次驗證身分，僅在重試回傳 > 0 時才通知索引。
 * - 取消、回傳 0 筆、身分不一致、例外或喚起授權失敗一律不更新索引且不崩潰。
 */
internal class ScanSinglePhotoDeleter(
    private val platform: SinglePhotoDeletePlatform,
    private val launchAuthorization: (IntentSender) -> Boolean,
    private val verifyIdentity: suspend (PhotoFileStamp) -> Boolean,
    private val onDeletedConfirmed: (Long) -> Unit,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    @Volatile
    private var inFlight: Boolean = false
    private var pendingTarget: PendingDeleteTarget? = null

    val isBusy: Boolean get() = inFlight

    fun requestDelete(stamp: PhotoFileStamp, expectedUri: Uri): Boolean {
        if (inFlight) return false
        if (!isCanonicalMediaStoreImageUri(expectedUri, stamp.mediaId)) return false
        inFlight = true
        scope.launch {
            val verified = try {
                verifyIdentity(stamp)
            } catch (_: Throwable) {
                false
            }
            if (!verified) {
                inFlight = false
                return@launch
            }
            if (platform.sdkInt >= Build.VERSION_CODES.R) {
                val sender = withContext(ioDispatcher) {
                    platform.createDeleteIntentSender(expectedUri)
                }
                if (sender == null) {
                    inFlight = false
                    return@launch
                }
                pendingTarget = PendingDeleteTarget(stamp, expectedUri)
                val launched = runCatching { launchAuthorization(sender) }.getOrDefault(false)
                if (!launched) {
                    pendingTarget = null
                    inFlight = false
                }
            } else {
                val outcome = withContext(ioDispatcher) {
                    platform.deleteLegacy(expectedUri)
                }
                when (outcome) {
                    is PlatformDeleteOutcome.Deleted -> {
                        inFlight = false
                        if (outcome.rows > 0) {
                            onDeletedConfirmed(stamp.mediaId)
                        }
                    }
                    is PlatformDeleteOutcome.NeedsAuthorization -> {
                        pendingTarget = PendingDeleteTarget(stamp, expectedUri)
                        val launched = runCatching { launchAuthorization(outcome.intentSender) }.getOrDefault(false)
                        if (!launched) {
                            pendingTarget = null
                            inFlight = false
                        }
                    }
                    PlatformDeleteOutcome.Failed -> {
                        inFlight = false
                    }
                }
            }
        }
        return true
    }

    fun onAuthorizationResult(resultCode: Int) {
        val target = pendingTarget
        pendingTarget = null
        if (target == null) {
            inFlight = false
            return
        }
        if (resultCode != Activity.RESULT_OK) {
            inFlight = false
            return
        }
        if (platform.sdkInt >= Build.VERSION_CODES.R) {
            inFlight = false
            onDeletedConfirmed(target.stamp.mediaId)
        } else {
            scope.launch {
                val stillValid = try {
                    isCanonicalMediaStoreImageUri(target.uri, target.stamp.mediaId) && verifyIdentity(target.stamp)
                } catch (_: Throwable) {
                    false
                }
                if (!stillValid) {
                    inFlight = false
                    return@launch
                }
                val retryOutcome = withContext(ioDispatcher) {
                    platform.deleteLegacy(target.uri)
                }
                inFlight = false
                if (retryOutcome is PlatformDeleteOutcome.Deleted && retryOutcome.rows > 0) {
                    onDeletedConfirmed(target.stamp.mediaId)
                }
            }
        }
    }
}

@Composable
internal fun rememberScanSinglePhotoDeleter(
    verifyIdentity: suspend (PhotoFileStamp) -> Boolean,
    onDeletedConfirmed: (Long) -> Unit,
    deletePlatform: SinglePhotoDeletePlatform? = null,
    customAuthLauncher: ((IntentSender, (Int) -> Unit) -> Boolean)? = null
): ScanSinglePhotoDeleter {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestVerify by rememberUpdatedState(verifyIdentity)
    val latestOnDeleted by rememberUpdatedState(onDeletedConfirmed)
    val latestCustomLauncher by rememberUpdatedState(customAuthLauncher)
    val platform = remember(context, deletePlatform) {
        deletePlatform ?: AndroidSinglePhotoDeletePlatform(context.applicationContext)
    }

    val deleterHolder = remember { arrayOfNulls<ScanSinglePhotoDeleter>(1) }
    val activityResultLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        deleterHolder[0]?.onAuthorizationResult(result.resultCode)
    }

    val deleter = remember(platform, scope, activityResultLauncher) {
        ScanSinglePhotoDeleter(
            platform = platform,
            launchAuthorization = { sender ->
                val custom = latestCustomLauncher
                if (custom != null) {
                    custom(sender) { resultCode ->
                        deleterHolder[0]?.onAuthorizationResult(resultCode)
                    }
                } else {
                    activityResultLauncher.launch(IntentSenderRequest.Builder(sender).build())
                    true
                }
            },
            verifyIdentity = { stamp -> latestVerify(stamp) },
            onDeletedConfirmed = { mediaId -> latestOnDeleted(mediaId) },
            scope = scope
        ).also { deleterHolder[0] = it }
    }
    return deleter
}

@Composable
internal fun PhotoDeleteConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("確定要刪除這張照片嗎？") },
        text = { Text("照片將從裝置與 Picnick 索引中移除。") },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("刪除") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 共用的照片資訊與 OCR 底部抽屜：支援完整 [PhotoEntity] 或唯讀 [DuplicatePhoto] 欄位，
 * 具備垂直捲動與系統導覽列安全內距，避免窄屏與大字溢位或被導覽列遮擋。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharedPhotoInfoBottomSheet(
    photoEntity: PhotoEntity?,
    fallbackPhoto: DuplicatePhoto? = null,
    highlightTerms: List<String> = emptyList(),
    onShowMessage: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val displayName = photoEntity?.displayName ?: fallbackPhoto?.displayName.orEmpty()
    val dateTakenMillis = photoEntity?.dateTakenMillis ?: fallbackPhoto?.dateTakenMillis ?: 0L
    val bucketName = photoEntity?.bucketName ?: fallbackPhoto?.bucketName.orEmpty()
    val sizeBytes = photoEntity?.fileSizeBytes?.takeIf { it > 0L } ?: fallbackPhoto?.stamp?.sizeBytes ?: 0L
    val dateText = remember(dateTakenMillis) {
        SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(dateTakenMillis))
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("照片資訊", style = MaterialTheme.typography.titleMedium)
            if (displayName.isNotBlank()) {
                Text(
                    text = "檔名：$displayName",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text("拍攝時間：$dateText", style = MaterialTheme.typography.bodyMedium)
            if (bucketName.isNotBlank()) {
                Text(
                    text = "資料夾：$bucketName",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (sizeBytes > 0L) {
                Text(
                    text = "檔案大小：${Formatter.formatFileSize(context, sizeBytes)}",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (photoEntity != null && photoEntity.width > 0 && photoEntity.height > 0) {
                Text("尺寸：${photoEntity.width} × ${photoEntity.height}", style = MaterialTheme.typography.bodyMedium)
            }
            if (photoEntity?.cityName != null) {
                val localizedCity = PlaceNameLocalizer.toChineseLabel(photoEntity.cityName)
                val localizedCountry = photoEntity.countryName?.let { PlaceNameLocalizer.toChineseLabel(it) }.orEmpty()
                val placeText = listOf(localizedCountry, localizedCity)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                if (placeText.isNotBlank()) {
                    Text("離線地點：$placeText", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (photoEntity?.categoryKey != null) {
                Text(
                    "智慧分類：${DefaultCategories.displayNameFor(photoEntity.categoryKey)}",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Spacer(Modifier.height(4.dp))
            val ocrText = photoEntity?.ocrText.orEmpty()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "圖內文字（OCR）",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                if (ocrText.isNotBlank()) {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(ocrText))
                        onShowMessage("已複製圖內文字")
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null)
                        Text(" 複製")
                    }
                }
            }
            Text(
                text = when {
                    ocrText.isNotBlank() -> buildHighlightedText(ocrText, highlightTerms)
                    photoEntity != null -> AnnotatedString("未辨識到文字")
                    else -> AnnotatedString("目前以唯讀預覽檢視，尚未連結索引 OCR 資料")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(20.dp))
        }
    }
}
