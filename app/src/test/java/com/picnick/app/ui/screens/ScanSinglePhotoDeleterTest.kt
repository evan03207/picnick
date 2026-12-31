package com.picnick.app.ui.screens

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import com.picnick.app.data.media.MediaStoreDuplicatePhotoSource
import com.picnick.app.data.media.PhotoFileStamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 單張系統授權刪除狀態機（[ScanSinglePhotoDeleter]）無破壞回歸測試：
 * 覆蓋 Android 10 recoverable（取消、0 筆、重試前換圖、例外、喚起失敗、成功僅當前一張）
 * 與 Android 11+ 單項 createDeleteRequest（取消、喚起失敗、防重入、非法 URI、成功）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScanSinglePhotoDeleterTest {

    private fun dummySender(): IntentSender = PendingIntent.getActivity(
        RuntimeEnvironment.getApplication(),
        0,
        Intent("com.picnick.TEST_DELETE_SENDER"),
        PendingIntent.FLAG_IMMUTABLE
    ).intentSender

    private val stamp1 = PhotoFileStamp(mediaId = 101L, sizeBytes = 4096L, dateModifiedSeconds = 1_700_000L, generationModified = 1L)
    private val uri1: Uri get() = MediaStoreDuplicatePhotoSource.photoUri(101L)

    @Test
    fun android10_recoverableOk_rechecksIdentityAndOnlyNotifiesWhenDeleteReturnsPositive() {
        val sender = dummySender()
        var deleteCalls = 0
        var identityValid = true
        var nextRetryOutcome: PlatformDeleteOutcome = PlatformDeleteOutcome.Deleted(1)
        val deletedIds = mutableListOf<Long>()
        var launchedCount = 0

        val platform = object : SinglePhotoDeletePlatform {
            override val sdkInt: Int = 29
            override fun createDeleteIntentSender(uri: Uri): IntentSender? = null
            override fun deleteLegacy(uri: Uri): PlatformDeleteOutcome {
                deleteCalls++
                return if (deleteCalls % 2 == 1) {
                    PlatformDeleteOutcome.NeedsAuthorization(sender)
                } else {
                    nextRetryOutcome
                }
            }
        }

        val deleter = ScanSinglePhotoDeleter(
            platform = platform,
            launchAuthorization = {
                launchedCount++
                true
            },
            verifyIdentity = { identityValid },
            onDeletedConfirmed = { deletedIds += it },
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined
        )

        // 1. 授權取消：不重試 delete、不通知索引
        assertTrue(deleter.requestDelete(stamp1, uri1))
        assertEquals(1, launchedCount)
        deleter.onAuthorizationResult(Activity.RESULT_CANCELED)
        assertEquals(1, deleteCalls)
        assertTrue(deletedIds.isEmpty())
        assertFalse(deleter.isBusy)

        // 2. 授權 OK 但重試前已換圖／撤權：攔截不重試 delete、不通知索引
        deleteCalls = 0
        assertTrue(deleter.requestDelete(stamp1, uri1))
        identityValid = false
        deleter.onAuthorizationResult(Activity.RESULT_OK)
        assertEquals(1, deleteCalls)
        assertTrue(deletedIds.isEmpty())
        assertFalse(deleter.isBusy)

        // 3. 授權 OK 且身分一致，但實際 delete 回傳 0 筆：不通知索引
        identityValid = true
        deleteCalls = 0
        nextRetryOutcome = PlatformDeleteOutcome.Deleted(0)
        assertTrue(deleter.requestDelete(stamp1, uri1))
        deleter.onAuthorizationResult(Activity.RESULT_OK)
        assertEquals(2, deleteCalls)
        assertTrue(deletedIds.isEmpty())
        assertFalse(deleter.isBusy)

        // 4. 授權 OK 且身分一致，實際 delete 回傳 1 筆：僅通知當前單張 mediaId
        deleteCalls = 0
        nextRetryOutcome = PlatformDeleteOutcome.Deleted(1)
        assertTrue(deleter.requestDelete(stamp1, uri1))
        deleter.onAuthorizationResult(Activity.RESULT_OK)
        assertEquals(2, deleteCalls)
        assertEquals(listOf(101L), deletedIds)
        assertFalse(deleter.isBusy)
    }

    @Test
    fun android10_directZeroFailedAndLaunchThrow_neverCrashOrNotify() {
        val sender = dummySender()
        val deletedIds = mutableListOf<Long>()
        var outcome: PlatformDeleteOutcome = PlatformDeleteOutcome.Deleted(0)

        val platform = object : SinglePhotoDeletePlatform {
            override val sdkInt: Int = 29
            override fun createDeleteIntentSender(uri: Uri): IntentSender? = null
            override fun deleteLegacy(uri: Uri): PlatformDeleteOutcome = outcome
        }

        val deleter = ScanSinglePhotoDeleter(
            platform = platform,
            launchAuthorization = { throw IllegalStateException("launcher failed") },
            verifyIdentity = { true },
            onDeletedConfirmed = { deletedIds += it },
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined
        )

        // 0 筆不通知
        assertTrue(deleter.requestDelete(stamp1, uri1))
        assertTrue(deletedIds.isEmpty())
        assertFalse(deleter.isBusy)

        // 例外 / Failed 不崩潰不通知
        outcome = PlatformDeleteOutcome.Failed
        assertTrue(deleter.requestDelete(stamp1, uri1))
        assertTrue(deletedIds.isEmpty())
        assertFalse(deleter.isBusy)

        // 喚起授權丟例外不崩潰不通知且釋放鎖定
        outcome = PlatformDeleteOutcome.NeedsAuthorization(sender)
        assertTrue(deleter.requestDelete(stamp1, uri1))
        assertTrue(deletedIds.isEmpty())
        assertFalse(deleter.isBusy)
    }

    @Test
    fun android11Plus_singleUriReentrancyGuardAndNonCanonicalUriRejected() {
        val sender = dummySender()
        val requestedUris = mutableListOf<Uri>()
        val deletedIds = mutableListOf<Long>()

        val platform = object : SinglePhotoDeletePlatform {
            override val sdkInt: Int = 34
            override fun createDeleteIntentSender(uri: Uri): IntentSender {
                requestedUris += uri
                return sender
            }
            override fun deleteLegacy(uri: Uri): PlatformDeleteOutcome = PlatformDeleteOutcome.Failed
        }

        val deleter = ScanSinglePhotoDeleter(
            platform = platform,
            launchAuthorization = { true },
            verifyIdentity = { true },
            onDeletedConfirmed = { deletedIds += it },
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined
        )

        // 非標準 MediaStore 圖片 URI（或指到別張圖）直接拒絕
        assertFalse(deleter.requestDelete(stamp1, MediaStoreDuplicatePhotoSource.photoUri(999L)))
        assertFalse(deleter.requestDelete(stamp1, Uri.parse("file:///sdcard/DCIM/101.jpg")))
        assertTrue(requestedUris.isEmpty())

        // 進行中防重入：第二次呼叫直接忽略
        assertTrue(deleter.requestDelete(stamp1, uri1))
        assertTrue(deleter.isBusy)
        assertFalse(deleter.requestDelete(stamp1, uri1))
        assertEquals(listOf(uri1), requestedUris)

        // 授權成功才通知該單張
        deleter.onAuthorizationResult(Activity.RESULT_OK)
        assertEquals(listOf(101L), deletedIds)
        assertFalse(deleter.isBusy)
    }
}
