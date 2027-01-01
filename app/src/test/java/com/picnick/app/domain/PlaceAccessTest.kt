package com.picnick.app.domain

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.location.Address
import android.location.Geocoder
import android.net.Uri
import android.provider.MediaStore
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import androidx.work.workDataOf
import com.picnick.app.PicnickApp
import com.picnick.app.data.geo.OfflineGeoResolver
import com.picnick.app.data.geo.OldPhotosState
import com.picnick.app.data.geo.PlaceResolutionStore
import com.picnick.app.data.geo.RecentPlaceFailures
import com.picnick.app.data.geo.getVisibleValidGpsIdentities
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoGpsRow
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.indexing.PhotoIndexWorker
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.PlaceHintState
import com.picnick.app.ui.PlaceResolveBatch
import com.picnick.app.ui.PlaceResolveState
import com.picnick.app.ui.cancelAndJoinAll
import com.picnick.app.ui.screens.PlacePrecisionHintPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 記錄所有送往系統 Geocoder 的座標；hold 為 true 時不回應，由測試自行放行；fail 為 true 時回報查詢失敗。 */
@Implements(Geocoder::class)
class RecordingGeocoderShadow {
    @Implementation
    fun __constructor__(context: Context, locale: Locale) = Unit

    @Implementation
    fun getFromLocation(
        latitude: Double,
        longitude: Double,
        maxResults: Int,
        listener: Geocoder.GeocodeListener
    ) {
        listeners += listener
        latitudes += latitude
        when {
            hold -> Unit
            fail -> listener.onError("offline")
            else -> answer(listener)
        }
    }

    companion object {
        val latitudes = CopyOnWriteArrayList<Double>()
        val listeners = CopyOnWriteArrayList<Geocoder.GeocodeListener>()

        @Volatile
        var hold = false

        @Volatile
        var fail = false

        @JvmStatic
        @Implementation
        fun isPresent(): Boolean = true

        fun answer(listener: Geocoder.GeocodeListener) {
            val address = Address(Locale.TRADITIONAL_CHINESE).apply {
                countryName = "台灣"
                adminArea = "台北市"
                subLocality = "中山區"
            }
            listener.onGeocode(mutableListOf(address))
        }

        fun reset() {
            latitudes.clear()
            listeners.clear()
            hold = false
            fail = false
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class, shadows = [RecordingGeocoderShadow::class])
class PlaceAccessTest {

    private class FakeMediaProvider : ContentProvider() {
        @Volatile
        var ids: List<Long> = emptyList()

        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val cursor = MatrixCursor(COLUMNS)
            val requestedId = uri.lastPathSegment?.toLongOrNull()
            ids.filter { requestedId == null || it == requestedId }.forEach { id ->
                cursor.addRow(
                    arrayOf<Any?>(
                        id, "IMG_$id.jpg", "Camera", BASE_TIME + id * 1000L,
                        BASE_TIME / 1000L + id, MODIFIED_SECONDS,
                        4000, 3000, 0, "image/jpeg", "DCIM/Camera/", 100_000L
                    )
                )
            }
            return cursor
        }

        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = 0
    }

    private lateinit var testDispatcher: TestDispatcher
    private lateinit var app: PicnickApp
    private lateinit var provider: FakeMediaProvider
    private lateinit var vm: PicnickViewModel

    @Before
    fun setUp() {
        RecordingGeocoderShadow.reset()
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)

        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        resetAndroidViewModelFactory()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")
        File(app.noBackupFilesDir, PlaceResolutionStore.FILE_NAME).delete()
        File(app.noBackupFilesDir, PlaceResolutionStore.FIRST_ATTEMPT_MARKER).delete()
        ReflectionHelpers.setStaticField(PlaceResolutionStore::class.java, "unsavedOldPhotos", null)
        PlacePrecisionHintPrefs.reenable(app)
        OfflineGeoResolver.clearCache()

        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(info).get()

        try {
            WorkManager.initialize(
                app,
                Configuration.Builder().setExecutor(Executors.newSingleThreadExecutor()).build()
            )
        } catch (_: IllegalStateException) {
            // Already initialized
        }

        app.onCreate()
        grantFull()
        runBlocking {
            app.container.preferences.setIndexingPaused(true)
            app.container.preferences.setOnboardingCompletedVersion(1)
        }
        vm = PicnickViewModel(app)
        testDispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        vm.cancelAndJoinAll { testDispatcher.scheduler.runCurrent() }
        runCatching { WorkManager.getInstance(app).cancelAllWork().result.get() }
        runCatching { app.container.database.close() }
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        resetAndroidViewModelFactory()
        resetDataStoreSingleton()
        RecordingGeocoderShadow.reset()
        Dispatchers.resetMain()
    }

    private fun resetDataStoreSingleton() {
        runCatching {
            val prefsKt = Class.forName("com.picnick.app.data.settings.AppPreferencesKt")
            val delegateField = prefsKt.getDeclaredField("dataStore\$delegate").apply { isAccessible = true }
            val delegate = delegateField.get(null) ?: return
            val instanceField = delegate.javaClass.getDeclaredField("INSTANCE").apply { isAccessible = true }
            instanceField.set(delegate, null)
        }
    }

    private fun resetAndroidViewModelFactory() {
        val factoryClass = ViewModelProvider.AndroidViewModelFactory::class.java
        for (field in factoryClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) && field.type == factoryClass) {
                field.isAccessible = true
                field.set(null, null)
            }
        }
    }

    private fun grantFull() {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
    }

    private fun grantPartialOnly() {
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    }

    private fun denyAll() {
        Shadows.shadowOf(app).denyPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
    }

    private fun seed(vararg ids: Long) {
        provider.ids = ids.toList()
        runBlocking {
            app.container.photoDao.upsertReplace(
                ids.map { id ->
                    PhotoEntity(
                        mediaId = id,
                        contentUri = "content://media/external/images/media/$id",
                        displayName = "IMG_$id.jpg",
                        bucketName = "Camera",
                        dateTakenMillis = BASE_TIME + id * 1000L,
                        dateModifiedSeconds = MODIFIED_SECONDS,
                        width = 4000,
                        height = 3000,
                        isScreenshot = false,
                        fileSizeBytes = 100_000L,
                        latitude = 25.0 + id * 0.1,
                        longitude = 121.5,
                        indexedAtMillis = 500L,
                        mediaInstanceId = id
                    )
                }
            )
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            testDispatcher.scheduler.runCurrent()
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("Timed out awaiting condition; state=${vm.placeResolveState.value}", condition())
    }

    private fun awaitAccessSync() =
        awaitCondition { ReflectionHelpers.getField<Job?>(vm, "accessSyncJob")?.isCompleted != false }

    private fun requestCount() = RecordingGeocoderShadow.latitudes.size

    /** 啟動批次並停在第一張照片的地理編碼請求。 */
    private fun startAndHoldFirstRequest() {
        RecordingGeocoderShadow.hold = true
        vm.reResolveAllPlaces()
        awaitCondition { requestCount() == 1 }
        assertTrue(vm.placeResolveState.value is PlaceResolveState.Running)
    }

    private fun releaseHeldRequests() {
        RecordingGeocoderShadow.hold = false
        RecordingGeocoderShadow.listeners.toList().forEach { RecordingGeocoderShadow.answer(it) }
    }

    private fun assertNoFurtherRequests() {
        releaseHeldRequests()
        Thread.sleep(200)
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, requestCount())
        assertEquals(PlaceResolveState.Idle, vm.placeResolveState.value)
    }

    @Test
    fun fullAccess_resolvesEveryPhoto() {
        seed(1L, 2L)
        vm.reResolveAllPlaces()
        awaitCondition { vm.placeResolveState.value is PlaceResolveState.Done }
        assertEquals(PlaceResolveState.Done(updated = 2, total = 2), vm.placeResolveState.value)
        assertEquals(2, requestCount())
    }

    @Test
    fun startWithoutPermission_sendsNothing() {
        seed(1L, 2L)
        denyAll()
        vm.reResolveAllPlaces()
        Thread.sleep(200)
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, requestCount())
        assertEquals(PlaceResolveState.Idle, vm.placeResolveState.value)
    }

    @Test
    fun revokeObserved_cancelsEvenOnEarlyReturnPath() {
        // 先觀察一次 NONE，使下一次 NONE 走 shouldCleanup == false 的早退路徑
        vm.onAccessLevelObserved(MediaAccessLevel.NONE)
        awaitAccessSync()

        seed(1L, 2L)
        startAndHoldFirstRequest()
        // 系統權限仍為 FULL，因此只有觀察事件本身的取消能停止批次
        vm.onAccessLevelObserved(MediaAccessLevel.NONE)
        assertEquals(PlaceResolveState.Idle, vm.placeResolveState.value)
        assertNoFurtherRequests()
    }

    @Test
    fun permissionRevokedWithoutObservation_stopsBeforeNextPhoto() {
        seed(1L, 2L)
        startAndHoldFirstRequest()
        denyAll()
        releaseHeldRequests()
        awaitCondition { vm.placeResolveState.value == PlaceResolveState.Idle }
        assertNoFurtherRequests()
    }

    @Test
    fun fullReducedToPartialWithoutObservation_stopsBeforeNextPhoto() {
        seed(1L, 2L)
        startAndHoldFirstRequest()
        grantPartialOnly()
        releaseHeldRequests()
        awaitCondition { vm.placeResolveState.value == PlaceResolveState.Idle }
        assertNoFurtherRequests()
    }

    @Test
    fun partialReselection_cancelsRunningBatch() {
        grantPartialOnly()
        seed(1L, 2L)
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        awaitAccessSync()
        seed(1L, 2L)

        startAndHoldFirstRequest()
        vm.onAccessLevelObserved(MediaAccessLevel.PARTIAL, forceResync = true)
        assertEquals(PlaceResolveState.Idle, vm.placeResolveState.value)
        awaitAccessSync()
        assertNoFurtherRequests()
    }

    @Test
    fun partialPhotoNoLongerSelected_isSkipped() {
        grantPartialOnly()
        seed(1L, 2L)
        startAndHoldFirstRequest()
        val sentId = Math.round((RecordingGeocoderShadow.latitudes.single() - 25.0) * 10)
        provider.ids = listOf(sentId)
        releaseHeldRequests()
        awaitCondition { vm.placeResolveState.value is PlaceResolveState.Done }
        assertEquals(PlaceResolveState.Done(updated = 1, total = 2), vm.placeResolveState.value)
        assertEquals(1, requestCount())
    }

    @Test
    fun cancelThenImmediateRestart_oldBatchCannotOverwriteNewState() {
        seed(1L, 2L)
        startAndHoldFirstRequest()
        repeat(10) { round ->
            vm.cancelReResolvePlaces()
            vm.reResolveAllPlaces()
            awaitCondition { requestCount() == round + 2 }
            Thread.sleep(20)
            assertTrue(vm.placeResolveState.value is PlaceResolveState.Running)
        }
        releaseHeldRequests()
        awaitCondition { vm.placeResolveState.value is PlaceResolveState.Done }
        assertEquals(PlaceResolveState.Done(updated = 2, total = 2), vm.placeResolveState.value)
    }

    /** 全新安裝：索引仍為空時完成第一次同步，之後的照片都不算舊照片。 */
    private fun startAsFreshInstall() {
        provider.ids = emptyList()
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
    }

    private fun refreshedHint(): PlaceHintState {
        vm.refreshPlaceHint()
        awaitCondition { ReflectionHelpers.getField<Job?>(vm, "placeHintJob")?.isCompleted == true }
        return vm.placeHint.value
    }

    private fun batchOf(hint: PlaceHintState): PlaceResolveBatch = (hint as PlaceHintState.Visible).batch

    private fun idsOf(hint: PlaceHintState): Set<Long> = batchOf(hint).photos.map { it.mediaId }.toSet()

    private fun awaitBatchDone() = awaitCondition {
        vm.placeResolveState.value is PlaceResolveState.Done &&
            ReflectionHelpers.getField<Job?>(vm, "placeResolveJob")?.isCompleted == true
    }

    private fun restartViewModel() {
        vm.cancelAndJoinAll { testDispatcher.scheduler.runCurrent() }
        vm = PicnickViewModel(app)
        testDispatcher.scheduler.runCurrent()
    }

    /** 以既有照片為底改出新的列，例如換檔、重用 ID 或新增照片。 */
    private fun upsertFrom(sourceId: Long, change: (PhotoEntity) -> PhotoEntity) = runBlocking {
        val source = checkNotNull(app.container.photoDao.getPhoto(sourceId))
        app.container.photoDao.upsertReplace(listOf(change(source)))
    }

    @Test
    fun consentedBatch_excludesPhotosAddedAfterTheSnapshot() {
        startAsFreshInstall()
        seed(1L, 2L)
        val hint = refreshedHint()
        assertTrue("Never resolved before: $hint", hint is PlaceHintState.Intro)
        assertEquals(setOf(1L, 2L), idsOf(hint))

        seed(1L, 2L, 3L)
        vm.resolvePlaceBatch(batchOf(hint))
        assertEquals(PlaceHintState.Hidden, vm.placeHint.value)
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 2, total = 2), vm.placeResolveState.value)
        assertEquals(setOf(25.0 + 1 * 0.1, 25.0 + 2 * 0.1), RecordingGeocoderShadow.latitudes.toSet())

        val after = refreshedHint()
        assertTrue("Has history now: $after", after is PlaceHintState.Pending)
        assertEquals(setOf(3L), idsOf(after))
    }

    @Test
    fun failureStaysPending_andUnchangedAddressStillCountsAsSuccess() {
        startAsFreshInstall()
        seed(1L, 2L)
        RecordingGeocoderShadow.fail = true
        vm.resolvePlaceBatch(batchOf(refreshedHint()))
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 0, total = 2), vm.placeResolveState.value)
        val failed = refreshedHint()
        assertTrue(failed is PlaceHintState.Pending)
        assertEquals(setOf(1L, 2L), idsOf(failed))

        RecordingGeocoderShadow.fail = false
        vm.resolvePlaceBatch(batchOf(failed))
        awaitBatchDone()
        assertEquals(PlaceHintState.Hidden, refreshedHint())

        // Photo 3 already carries the exact address the service will return
        provider.ids = listOf(1L, 2L, 3L)
        upsertFrom(1L) { it.copy(mediaId = 3L, mediaInstanceId = 3L, latitude = 25.3) }
        val unchanged = refreshedHint()
        assertEquals(setOf(3L), idsOf(unchanged))
        vm.resolvePlaceBatch(batchOf(unchanged))
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 0, total = 1), vm.placeResolveState.value)
        assertEquals(PlaceHintState.Hidden, refreshedHint())
    }

    @Test
    fun replacedContentOrReusedId_becomesPendingAgain() {
        startAsFreshInstall()
        seed(1L, 2L)
        vm.reResolveAllPlaces()
        awaitBatchDone()
        assertEquals(PlaceHintState.Hidden, refreshedHint())

        upsertFrom(1L) { it.copy(contentVersion = it.contentVersion + 1) }
        assertEquals(setOf(1L), idsOf(refreshedHint()))
        upsertFrom(2L) { it.copy(mediaInstanceId = 99L) }
        assertEquals(setOf(1L, 2L), idsOf(refreshedHint()))
    }

    @Test
    fun invalidCoordinatesAndHiddenPhotos_neverPrompt() {
        startAsFreshInstall()
        seed(1L, 2L, 3L)
        upsertFrom(1L) { it.copy(latitude = 0.0, longitude = 0.0) }
        upsertFrom(2L) { it.copy(latitude = 123.0) }
        upsertFrom(3L) { it.copy(isVisible = false) }
        assertEquals(PlaceHintState.Hidden, refreshedHint())
    }

    @Test
    fun cancelledBatch_keepsProgressAcrossRestart() {
        startAsFreshInstall()
        seed(1L, 2L, 3L)
        RecordingGeocoderShadow.hold = true
        vm.resolvePlaceBatch(batchOf(refreshedHint()))
        awaitCondition { requestCount() == 1 }
        val finishedId = Math.round((RecordingGeocoderShadow.latitudes.single() - 25.0) * 10)
        RecordingGeocoderShadow.answer(RecordingGeocoderShadow.listeners.single())
        awaitCondition { requestCount() == 2 }
        vm.cancelReResolvePlaces()

        val expected = setOf(1L, 2L, 3L) - finishedId
        val remaining = refreshedHint()
        assertTrue(remaining is PlaceHintState.Pending)
        assertEquals(expected, idsOf(remaining))

        restartViewModel()
        assertEquals(expected, idsOf(refreshedHint()))
        assertEquals(2, requestCount())
    }

    /** 強制同步、重開 App 再同步：都只會更新提示，不得送出座標。 */
    private fun syncAndRestartWithoutConsent() {
        vm.onAccessLevelObserved(MediaAccessLevel.FULL, forceResync = true)
        awaitAccessSync()
        restartViewModel()
        // 新程序沒有地點的記憶體快取，若有多餘查詢一定會送出
        OfflineGeoResolver.clearCache()
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        refreshedHint()
        Thread.sleep(200)
        testDispatcher.scheduler.runCurrent()
    }

    /** F-066：同意只對當次批次有效，完成後新增的照片須重新同意才送出 */
    @Test
    fun consentEndsWithTheBatch_newPhotosAreNotSentBySyncOrRestart() {
        startAsFreshInstall()
        seed(1L, 2L)
        vm.resolvePlaceBatch(batchOf(refreshedHint()))
        awaitBatchDone()
        assertEquals(2, requestCount())

        seed(1L, 2L, 3L)
        syncAndRestartWithoutConsent()
        assertEquals("Consent must not carry over", 2, requestCount())
        assertEquals(setOf(3L), idsOf(refreshedHint()))

        vm.resolvePlaceBatch(batchOf(vm.placeHint.value))
        awaitBatchDone()
        assertEquals("Only the new photo is sent", listOf(25.0 + 3 * 0.1), RecordingGeocoderShadow.latitudes.drop(2))
    }

    /** F-066：取消後不得自行接續；再次同意時只送尚未完成的照片 */
    @Test
    fun cancelledBatch_isNotResumedBySyncOrRestart_andNewConsentSendsOnlyTheRest() {
        startAsFreshInstall()
        seed(1L, 2L, 3L)
        RecordingGeocoderShadow.hold = true
        vm.resolvePlaceBatch(batchOf(refreshedHint()))
        awaitCondition { requestCount() == 1 }
        val finishedLatitude = RecordingGeocoderShadow.latitudes.single()
        RecordingGeocoderShadow.answer(RecordingGeocoderShadow.listeners.single())
        awaitCondition { requestCount() == 2 }
        vm.cancelReResolvePlaces()
        RecordingGeocoderShadow.hold = false

        syncAndRestartWithoutConsent()
        assertEquals("A cancelled batch must stay cancelled", 2, requestCount())

        vm.resolvePlaceBatch(batchOf(refreshedHint()))
        awaitBatchDone()
        assertEquals(
            listOf(1, 2, 3).map { 25.0 + it * 0.1 }.toSet() - finishedLatitude,
            RecordingGeocoderShadow.latitudes.drop(2).toSet()
        )
        assertEquals(4, requestCount())
    }

    /** F-066：背景索引使用的預設查詢只比對內建城市表 */
    @Test
    fun defaultResolve_usesTheBuiltInTableOnly() {
        assertEquals("台北", OfflineGeoResolver.resolve(25.0330, 121.5654)?.cityName)
        assertEquals(0, requestCount())
    }

    @Test
    fun revokedPermission_hidesHintAndStopsConsentedBatch() {
        startAsFreshInstall()
        seed(1L, 2L)
        val batch = batchOf(refreshedHint())

        denyAll()
        assertEquals(PlaceHintState.Hidden, refreshedHint())
        vm.resolvePlaceBatch(batch)
        Thread.sleep(100)
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, requestCount())

        grantFull()
        RecordingGeocoderShadow.hold = true
        vm.resolvePlaceBatch(batch)
        awaitCondition { requestCount() == 1 }
        denyAll()
        releaseHeldRequests()
        awaitCondition { vm.placeResolveState.value == PlaceResolveState.Idle }
        assertNoFurtherRequests()

        grantFull()
        assertEquals(1, batchOf(refreshedHint()).size)
    }

    @Test
    fun later_isRememberedByIdentityAcrossRestart_andCanBeUndone() {
        startAsFreshInstall()
        seed(1L, 2L)
        vm.snoozePlaceHint(batchOf(refreshedHint()))
        assertEquals(PlaceHintState.Hidden, vm.placeHint.value)
        awaitCondition { vm.placeReminderSuppressed.value }
        restartViewModel()
        assertEquals(PlaceHintState.Hidden, refreshedHint())

        // The count stays at two, but one of them is a photo the user has not been asked about
        runBlocking { app.container.photoDao.deleteById(1L) }
        seed(2L, 3L)
        assertEquals(setOf(2L, 3L), idsOf(refreshedHint()))

        vm.snoozePlaceHint(batchOf(vm.placeHint.value))
        awaitCondition { refreshedHint() == PlaceHintState.Hidden }
        PlacePrecisionHintPrefs.dismissPermanently(app)

        vm.reenablePlaceReminder()
        awaitCondition { !vm.placeReminderSuppressed.value && vm.placeHint.value is PlaceHintState.Visible }
        assertEquals(setOf(2L, 3L), idsOf(vm.placeHint.value))
        assertEquals("Re-enabling the reminder must not send anything", 0, requestCount())
    }

    @Test
    fun upgrade_declaringOldPhotosHandled_doesNotCoverPhotosFoundByTheFirstSync() {
        seed(1L, 2L)
        // Photo 3 was taken after the upgrade and is only discovered by the first sync
        provider.ids = listOf(1L, 2L, 3L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        upsertFrom(3L) { it.copy(latitude = 25.3, longitude = 121.5, indexedAtMillis = 500L) }

        val question = refreshedHint()
        assertTrue("Expected the upgrade question: $question", question is PlaceHintState.OldPhotosQuestion)
        assertEquals(setOf(1L, 2L), idsOf(question))

        vm.confirmOldPlacesHandled()
        awaitCondition { vm.placeHint.value is PlaceHintState.Pending }
        assertEquals(setOf(3L), idsOf(vm.placeHint.value))

        restartViewModel()
        val afterRestart = refreshedHint()
        assertTrue("The question is only asked once: $afterRestart", afterRestart is PlaceHintState.Pending)
        assertEquals(setOf(3L), idsOf(afterRestart))
        assertEquals(0, requestCount())
    }

    @Test
    fun upgrade_recheckSendsOnlyAfterConsent_andFailuresBecomeOrdinaryPending() {
        seed(1L, 2L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        val question = refreshedHint()
        assertTrue(question is PlaceHintState.OldPhotosQuestion)
        assertEquals(0, requestCount())

        RecordingGeocoderShadow.fail = true
        vm.resolvePlaceBatch(batchOf(question))
        awaitBatchDone()
        assertEquals(2, requestCount())
        val after = refreshedHint()
        assertTrue("Answered questions do not return: $after", after is PlaceHintState.Pending)
        assertEquals(setOf(1L, 2L), idsOf(after))
    }

    @Test
    fun upgrade_existingPermanentDismissalStaysSilent_butManualResolveWorks() {
        PlacePrecisionHintPrefs.dismissPermanently(app)
        seed(1L, 2L)
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        assertEquals(PlaceHintState.Hidden, refreshedHint())
        assertTrue(vm.placeReminderSuppressed.value)

        vm.reResolveAllPlaces()
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 2, total = 2), vm.placeResolveState.value)
    }

    @Test
    fun manualResolve_neverSendsInvalidCoordinates() {
        seed(1L, 2L, 3L)
        upsertFrom(1L) { it.copy(latitude = 0.0, longitude = 0.0) }
        upsertFrom(2L) { it.copy(latitude = 123.0) }
        vm.reResolveAllPlaces()
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 1, total = 1), vm.placeResolveState.value)
        assertEquals(listOf(25.0 + 3 * 0.1), RecordingGeocoderShadow.latitudes.toList())
    }

    @Test
    fun consentedBatch_skipsPhotoWhoseCoordinatesBecameInvalid() {
        startAsFreshInstall()
        seed(1L, 2L)
        val batch = batchOf(refreshedHint())
        assertEquals(2, batch.size)

        upsertFrom(1L) { it.copy(latitude = 0.0, longitude = 0.0) }
        vm.resolvePlaceBatch(batch)
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 1, total = 1), vm.placeResolveState.value)
        assertEquals(listOf(25.0 + 2 * 0.1), RecordingGeocoderShadow.latitudes.toList())
        assertEquals(PlaceHintState.Hidden, refreshedHint())
    }

    /** 全部位於同一個地點網格的照片。 */
    private fun seedSameCell(vararg ids: Long) {
        seed(*ids)
        ids.forEach { id -> upsertFrom(id) { it.copy(latitude = 25.1) } }
    }

    @Test
    fun sameCell_successIsQueriedOnce() {
        seedSameCell(1L, 2L, 3L, 4L)
        vm.reResolveAllPlaces()
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 4, total = 4), vm.placeResolveState.value)
        assertEquals(1, requestCount())
    }

    @Test
    fun sameCell_failureIsQueriedOncePerBatch_staysPending_andTheNextBatchRetriesAtOnce() {
        startAsFreshInstall()
        seed(1L, 2L, 3L, 4L, 5L)
        listOf(1L, 2L, 3L, 4L).forEach { id -> upsertFrom(id) { it.copy(latitude = 25.1) } }
        RecordingGeocoderShadow.fail = true
        vm.resolvePlaceBatch(batchOf(refreshedHint()))
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 0, total = 5), vm.placeResolveState.value)
        assertEquals("One request per failing cell", 2, requestCount())
        val failed = refreshedHint()
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L), idsOf(failed))

        RecordingGeocoderShadow.fail = false
        vm.resolvePlaceBatch(batchOf(failed))
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 5, total = 5), vm.placeResolveState.value)
        assertEquals(4, requestCount())
        assertEquals(PlaceHintState.Hidden, refreshedHint())
    }

    @Test
    fun sameCell_isTriedAgainWithinTheBatchOnceTheBackoffHasPassed() {
        startAsFreshInstall()
        seedSameCell(1L, 2L, 3L)
        val batch = batchOf(refreshedHint())
        // 依序為：第一張失敗、第二張仍在退避、第三張退避期滿
        val times = listOf(0L, RecentPlaceFailures.BACKOFF_MILLIS - 1, RecentPlaceFailures.BACKOFF_MILLIS)
        val reads = AtomicInteger()
        vm.elapsedMsProvider = {
            val read = reads.getAndIncrement()
            if (read == 2) RecordingGeocoderShadow.fail = false
            times[read.coerceAtMost(2)]
        }
        RecordingGeocoderShadow.fail = true
        vm.resolvePlaceBatch(batch)
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 1, total = 3), vm.placeResolveState.value)
        assertEquals(2, requestCount())
        assertEquals("Skipped photos are not recorded as resolved", 2, idsOf(refreshedHint()).size)
    }

    @Test
    fun sameCell_cancelledRequestIsNotAFailure_andARestartQueriesAgain() {
        seedSameCell(1L, 2L, 3L)
        startAndHoldFirstRequest()
        vm.cancelReResolvePlaces()
        assertEquals(PlaceResolveState.Idle, vm.placeResolveState.value)
        assertEquals(1, requestCount())

        RecordingGeocoderShadow.hold = false
        vm.reResolveAllPlaces()
        awaitBatchDone()
        assertEquals(PlaceResolveState.Done(updated = 3, total = 3), vm.placeResolveState.value)
        assertEquals(2, requestCount())
    }

    @Test
    fun sameCell_revocationStillStopsABatchWhosePhotosWouldBeSkipped() {
        seedSameCell(1L, 2L, 3L)
        startAndHoldFirstRequest()
        denyAll()
        RecordingGeocoderShadow.listeners.single().onError("offline")
        awaitCondition { vm.placeResolveState.value == PlaceResolveState.Idle }
        assertNoFurtherRequests()
    }

    private fun recordedOldIds(): Set<Long> = runBlocking {
        checkNotNull(PlaceResolutionStore(app, app.container.photoDao).read()).oldPhotos.map { it.mediaId }.toSet()
    }

    @Test
    fun upgrade_backgroundWorkerRecordsOldPhotosBeforeItsOwnSync() {
        seed(1L, 2L)
        // Photo 3 is only discovered by the worker, before the app has been opened
        provider.ids = listOf(1L, 2L, 3L)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val params = WorkerParameters(
                UUID.randomUUID(),
                workDataOf(PhotoIndexWorker.KEY_MAX_PHOTOS to 0),
                emptyList(),
                WorkerParameters.RuntimeExtras(),
                0,
                0,
                executor,
                Dispatchers.Default,
                WorkManagerTaskExecutor(executor),
                Configuration.Builder().build().workerFactory,
                ProgressUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } },
                ForegroundUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } }
            )
            runBlocking {
                app.container.preferences.setIndexingPaused(false)
                assertEquals(ListenableWorker.Result.success(), PhotoIndexWorker(app, params).doWork())
                app.container.preferences.setIndexingPaused(true)
                assertNotNull("The worker must have synced photo 3", app.container.photoDao.getPhoto(3L))
            }
        } finally {
            executor.shutdownNow()
        }
        assertEquals(setOf(1L, 2L), recordedOldIds())

        // Photo 3 gets its GPS from indexing; opening the app later must not add it to the old set
        upsertFrom(3L) { it.copy(latitude = 25.3, longitude = 121.5, indexedAtMillis = 500L) }
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        val question = refreshedHint()
        assertTrue("Expected the upgrade question: $question", question is PlaceHintState.OldPhotosQuestion)
        assertEquals(setOf(1L, 2L), idsOf(question))
        assertEquals("Background work must not send coordinates", 0, requestCount())
    }

    @Test
    fun concurrentInitialisation_secondStoreWaitsAndKeepsTheFirstSnapshot() {
        seed(1L, 2L)
        val baseDao = app.container.photoDao
        val rowsLoaded = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowDao = object : PhotoDao by baseDao {
            override suspend fun getPhotosWithGpsLite(): List<PhotoGpsRow> {
                val rows = baseDao.getPhotosWithGpsLite()
                rowsLoaded.complete(Unit)
                release.await()
                return rows
            }
        }
        runBlocking {
            val first = async(Dispatchers.Default) { PlaceResolutionStore(app, slowDao).ensureInitialized() }
            withTimeout(5_000L) { rowsLoaded.await() }
            seed(1L, 2L, 3L)
            val second = async(Dispatchers.Default) { PlaceResolutionStore(app, baseDao).ensureInitialized() }
            delay(200L)
            assertFalse("The second caller must not start syncing before the snapshot is stored", second.isCompleted)

            release.complete(Unit)
            withTimeout(5_000L) {
                assertTrue(first.await())
                assertTrue(second.await())
            }
        }
        assertEquals(setOf(1L, 2L), recordedOldIds())
        // An open handle blocks deletion on Windows
        assertTrue(File(app.noBackupFilesDir, PlaceResolutionStore.FILE_NAME).delete())
    }

    /** A directory at the database path makes every open fail, like a full or broken disk. */
    private fun blockStoreFile(): File =
        File(app.noBackupFilesDir, PlaceResolutionStore.FILE_NAME).also { assertTrue(it.mkdir()) }

    @Test
    fun failedFirstSnapshot_doesNotBlockSync_andRetryKeepsTheOriginalOldPhotos() {
        seed(1L, 2L)
        provider.ids = listOf(1L, 2L, 3L)
        val blocker = blockStoreFile()
        vm.onAccessLevelObserved(MediaAccessLevel.FULL)
        awaitAccessSync()
        assertNotNull("Sync must go on", runBlocking { app.container.photoDao.getPhoto(3L) })
        upsertFrom(3L) { it.copy(latitude = 25.3, longitude = 121.5, indexedAtMillis = 500L) }
        assertEquals(PlaceHintState.Hidden, refreshedHint())

        assertTrue(blocker.delete())
        val question = refreshedHint()
        assertTrue("Expected the upgrade question: $question", question is PlaceHintState.OldPhotosQuestion)
        assertEquals(setOf(1L, 2L), idsOf(question))
        vm.confirmOldPlacesHandled()
        awaitCondition { vm.placeHint.value is PlaceHintState.Pending }
        assertEquals(setOf(3L), idsOf(vm.placeHint.value))
        assertEquals(0, requestCount())
    }

    @Test
    fun failedFirstSnapshot_afterProcessRestart_treatsNoPhotoAsAlreadyHandled() {
        seed(1L, 2L)
        val blocker = blockStoreFile()
        assertFalse(runBlocking { PlaceResolutionStore(app, app.container.photoDao).ensureInitialized() })
        // A new process no longer has the snapshot in memory
        ReflectionHelpers.setStaticField(PlaceResolutionStore::class.java, "unsavedOldPhotos", null)
        seed(1L, 2L, 3L)
        assertTrue(blocker.delete())

        val hint = refreshedHint()
        assertTrue("Old and new cannot be told apart: $hint", hint is PlaceHintState.Intro)
        assertEquals(setOf(1L, 2L, 3L), idsOf(hint))
        assertEquals(emptySet<Long>(), recordedOldIds())
        assertEquals(0, requestCount())
    }

    @Test
    fun recheckStartedBeforeTheSnapshotWasSaved_isStillRecordedAsAnswered() {
        seed(1L, 2L)
        val store = PlaceResolutionStore(app, app.container.photoDao)
        val records = runBlocking {
            store.beginBatch(app.container.photoDao.getVisibleValidGpsIdentities(), includesOldPhotos = true)
            assertTrue(store.ensureInitialized())
            checkNotNull(store.read())
        }
        assertEquals(OldPhotosState.RECHECKED, records.oldPhotosState)
        assertTrue(records.hasHistory)
        assertTrue("Consent is not success", records.succeeded.isEmpty())
    }

    private companion object {
        const val BASE_TIME = 1_700_000_000_000L
        const val MODIFIED_SECONDS = 200L
        val COLUMNS = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.ORIENTATION,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.SIZE
        )
    }
}
