package com.picnick.app.ui

import android.Manifest
import android.os.Build
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.ui.screens.OnboardingPolicy
import com.picnick.app.ui.screens.OnboardingScreen
import com.picnick.app.ui.screens.OnboardingStep
import com.picnick.app.ui.theme.PicnickTheme
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingFlowTest {

    @Test
    fun permissionSplitNeverBundlesNotificationsOrLocationWithPhotoRequest() {
        assertArrayEquals(
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ),
            OnboardingPolicy.photoPermissionsForSdk(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        )
        assertArrayEquals(
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES),
            OnboardingPolicy.photoPermissionsForSdk(Build.VERSION_CODES.TIRAMISU)
        )
        assertArrayEquals(
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
            OnboardingPolicy.photoPermissionsForSdk(Build.VERSION_CODES.S_V2)
        )

        assertEquals(
            Manifest.permission.POST_NOTIFICATIONS,
            OnboardingPolicy.optionalNotificationPermission(Build.VERSION_CODES.TIRAMISU)
        )
        assertNull(OnboardingPolicy.optionalNotificationPermission(Build.VERSION_CODES.S_V2))
        assertEquals(Manifest.permission.ACCESS_MEDIA_LOCATION, OnboardingPolicy.optionalLocationPermission())
    }

    @Test
    fun upgradeGuardAndAutoShowPolicyProtectExistingUsers() {
        val fresh = IndexingPreferences(onboardingCompletedVersion = 0, quickStartCompleted = false)
        assertTrue(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.NONE))
        assertFalse(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.NONE))

        // 既有使用者（已完成 quickStart 或已授部分／完整權限）不可強迫重播引導
        val quickStarted = IndexingPreferences(onboardingCompletedVersion = 0, quickStartCompleted = true)
        assertFalse(OnboardingPolicy.shouldAutoShowOnboarding(quickStarted, MediaAccessLevel.NONE))
        assertTrue(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(quickStarted, MediaAccessLevel.NONE))

        assertFalse(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.PARTIAL))
        assertTrue(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.PARTIAL))

        assertFalse(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.FULL))
        assertTrue(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.FULL))

        val completed = IndexingPreferences(onboardingCompletedVersion = AppPreferences.CURRENT_ONBOARDING_VERSION)
        assertFalse(OnboardingPolicy.shouldAutoShowOnboarding(completed, MediaAccessLevel.NONE))
        assertFalse(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(completed, MediaAccessLevel.FULL))
    }

    @Test
    fun indexStatusMessageDistinguishesAllStates() {
        assertTrue(
            OnboardingPolicy.buildIndexStatusMessage(MediaAccessLevel.NONE, IndexProgressStats(0, 0))
                .contains("尚未授權")
        )
        assertTrue(
            OnboardingPolicy.buildIndexStatusMessage(MediaAccessLevel.FULL, IndexProgressStats(0, 0))
                .contains("沒有偵測到")
        )
        assertTrue(
            OnboardingPolicy.buildIndexStatusMessage(MediaAccessLevel.FULL, IndexProgressStats(10, 4, 2))
                .contains("4 / 10")
        )
        assertTrue(
            OnboardingPolicy.buildIndexStatusMessage(MediaAccessLevel.FULL, IndexProgressStats(10, 10, 8))
                .contains("已完成")
        )
    }

    @Test
    fun onboardingStepsRenderWithoutAutoPromptOrCrashIncludingLargeFontAndReplay() {
        val cases = listOf(
            Triple(OnboardingStep.PRIVACY, MediaAccessLevel.NONE, ModelDownloadState.NotDownloaded),
            Triple(OnboardingStep.PERMISSION, MediaAccessLevel.NONE, ModelDownloadState.NotDownloaded),
            Triple(OnboardingStep.PERMISSION, MediaAccessLevel.PARTIAL, ModelDownloadState.NotDownloaded),
            Triple(OnboardingStep.PERMISSION, MediaAccessLevel.FULL, ModelDownloadState.NotDownloaded),
            Triple(OnboardingStep.MODEL_AND_INDEX, MediaAccessLevel.FULL, ModelDownloadState.NotDownloaded),
            Triple(OnboardingStep.MODEL_AND_INDEX, MediaAccessLevel.FULL, ModelDownloadState.Error("offline")),
            Triple(OnboardingStep.MODEL_AND_INDEX, MediaAccessLevel.FULL, ModelDownloadState.Ready)
        )

        var photoPromptsTriggered = 0
        var notifPromptsTriggered = 0
        var locPromptsTriggered = 0

        for ((step, accessLevel, modelState) in cases) {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controller.get().setContent {
                CompositionLocalProvider(LocalDensity provides Density(density = 2.0f, fontScale = 1.6f)) {
                    PicnickTheme {
                        OnboardingScreen(
                            step = step,
                            accessLevel = accessLevel,
                            permissionDeniedOnce = (step == OnboardingStep.PERMISSION && accessLevel == MediaAccessLevel.NONE),
                            notificationGranted = false,
                            showNotificationOption = true,
                            locationGranted = false,
                            modelState = modelState,
                            modelSizeMb = 450,
                            indexStats = IndexProgressStats(totalCount = 20, indexedCount = 8, embeddedCount = 5),
                            isReplay = (modelState is ModelDownloadState.Ready),
                            onStepChange = {},
                            onRequestPhotoPermission = { photoPromptsTriggered++ },
                            onRequestNotificationPermission = { notifPromptsTriggered++ },
                            onRequestLocationPermission = { locPromptsTriggered++ },
                            onOpenAppSettings = {},
                            onDownloadModels = {},
                            onTryExampleQuery = {},
                            onSkip = {},
                            onComplete = {}
                        )
                    }
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        // 未明確點擊授權按鈕前，進入任何步驟均不得自動觸發權限請求
        assertEquals(0, photoPromptsTriggered)
        assertEquals(0, notifPromptsTriggered)
        assertEquals(0, locPromptsTriggered)
    }
}
