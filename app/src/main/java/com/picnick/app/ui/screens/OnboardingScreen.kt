package com.picnick.app.ui.screens

import android.Manifest
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.data.settings.IndexingPreferences

enum class OnboardingStep {
    PRIVACY,
    PERMISSION,
    MODEL_AND_INDEX
}

object OnboardingPolicy {
    fun shouldAutoShowOnboarding(
        prefs: IndexingPreferences,
        accessLevel: MediaAccessLevel,
        inActiveSession: Boolean = false
    ): Boolean {
        if (inActiveSession || prefs.onboardingInProgress) {
            return prefs.onboardingCompletedVersion < AppPreferences.CURRENT_ONBOARDING_VERSION
        }
        return prefs.onboardingCompletedVersion < AppPreferences.CURRENT_ONBOARDING_VERSION &&
            !prefs.quickStartCompleted &&
            accessLevel == MediaAccessLevel.NONE
    }

    fun shouldSilentlyUpgradeExistingUser(
        prefs: IndexingPreferences,
        accessLevel: MediaAccessLevel,
        inActiveSession: Boolean = false
    ): Boolean {
        if (inActiveSession || prefs.onboardingInProgress) {
            return false
        }
        return prefs.onboardingCompletedVersion < AppPreferences.CURRENT_ONBOARDING_VERSION &&
            (prefs.quickStartCompleted || accessLevel != MediaAccessLevel.NONE)
    }

    fun photoPermissionsForSdk(sdkInt: Int = Build.VERSION.SDK_INT): Array<String> = when {
        sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        sdkInt >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES
        )
        else -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE
        )
    }

    fun optionalNotificationPermission(sdkInt: Int = Build.VERSION.SDK_INT): String? =
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null

    fun optionalLocationPermission(): String = Manifest.permission.ACCESS_MEDIA_LOCATION

    fun buildIndexStatusMessage(
        accessLevel: MediaAccessLevel,
        stats: IndexProgressStats
    ): String = when {
        accessLevel == MediaAccessLevel.NONE -> "尚未授權相片存取，授權後才會在本機開始建立索引。"
        stats.totalCount == 0 -> "目前沒有偵測到已授權的照片。"
        stats.indexedCount < stats.totalCount ->
            "本機索引進行中：${stats.indexedCount} / ${stats.totalCount} 張（文字與日期篩選可邊索引邊使用）"
        else -> "基礎索引已完成：共 ${stats.totalCount} 張照片（語意向量：${stats.embeddedCount} / ${stats.totalCount} 張）"
    }

    val readyContentExamples: List<String> = listOf("美食", "貓", "火車")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    step: OnboardingStep,
    accessLevel: MediaAccessLevel,
    permissionDeniedOnce: Boolean,
    notificationGranted: Boolean,
    showNotificationOption: Boolean,
    locationGranted: Boolean,
    modelState: ModelDownloadState,
    modelSizeMb: Int,
    indexStats: IndexProgressStats,
    isReplay: Boolean,
    onStepChange: (OnboardingStep) -> Unit,
    onRequestPhotoPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onDownloadModels: () -> Unit,
    onTryExampleQuery: (String) -> Unit,
    onSkip: () -> Unit,
    onComplete: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val stepIndex = step.ordinal + 1
                Text(
                    text = if (isReplay) "導覽重播 · $stepIndex / 3" else "新手導覽 · $stepIndex / 3",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                TextButton(onClick = onSkip) {
                    Text(if (isReplay) "結束導覽" else "先略過")
                }
            }

            when (step) {
                OnboardingStep.PRIVACY -> PrivacyStepContent(
                    isReplay = isReplay,
                    onNext = { onStepChange(OnboardingStep.PERMISSION) },
                    onSkip = onSkip
                )

                OnboardingStep.PERMISSION -> PermissionStepContent(
                    accessLevel = accessLevel,
                    permissionDeniedOnce = permissionDeniedOnce,
                    notificationGranted = notificationGranted,
                    showNotificationOption = showNotificationOption,
                    locationGranted = locationGranted,
                    onRequestPhotoPermission = onRequestPhotoPermission,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onRequestLocationPermission = onRequestLocationPermission,
                    onOpenAppSettings = onOpenAppSettings,
                    onContinue = { onStepChange(OnboardingStep.MODEL_AND_INDEX) },
                    onSkipLater = onSkip
                )

                OnboardingStep.MODEL_AND_INDEX -> ModelAndIndexStepContent(
                    accessLevel = accessLevel,
                    modelState = modelState,
                    modelSizeMb = modelSizeMb,
                    indexStats = indexStats,
                    isReplay = isReplay,
                    onDownloadModels = onDownloadModels,
                    onTryExampleQuery = onTryExampleQuery,
                    onComplete = onComplete
                )
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun PrivacyStepContent(
    isReplay: Boolean,
    onNext: () -> Unit,
    onSkip: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            text = "歡迎使用 Picnick",
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.semantics { heading() }
        )
        Text(
            text = "用記憶中的內容、文字、地點或活動，在手機端離線找回照片。",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OnboardingInfoCard(
            icon = Icons.Default.Security,
            title = "本機離線索引，照片絕不上傳",
            description = "文字辨識（OCR）、語意索引與背景城市地點比對都在本機離線完成，不會上傳照片檔案或搜尋紀錄；僅在你手動執行「精準重解析地點」並當次允許時，才會將經緯度交由系統地理編碼服務查詢。"
        )
        OnboardingInfoCard(
            icon = Icons.Default.CloudOff,
            title = "核心搜尋可離線，連網項目皆可控",
            description = "不下載語意模型也可離線使用文字、日期、資料夾與來源篩選；除模型下載外，僅每週 Wi-Fi 知識包自動檢查更新與手動「精準重解析地點」可能連網，皆可在設定中控管。"
        )

        Button(
            onClick = onNext,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isReplay) "下一步：權限說明" else "開始設定")
        }
        OutlinedButton(
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isReplay) "返回相簿" else "先略過")
        }
    }
}

@Composable
private fun PermissionStepContent(
    accessLevel: MediaAccessLevel,
    permissionDeniedOnce: Boolean,
    notificationGranted: Boolean,
    showNotificationOption: Boolean,
    locationGranted: Boolean,
    onRequestPhotoPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onContinue: () -> Unit,
    onSkipLater: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            text = "選擇相片存取權限",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() }
        )
        Text(
            text = "請點擊下方按鈕才會開啟系統相片授權視窗。你也可以選擇部分相片，或稍後再授權。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        when (accessLevel) {
            MediaAccessLevel.FULL -> {
                OnboardingStatusCard(
                    icon = Icons.Default.CheckCircle,
                    title = "已授權完整相片存取",
                    description = "Picnick 可以為你的裝置相片建立離線搜尋索引。"
                )
                Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                    Text("繼續")
                }
            }

            MediaAccessLevel.PARTIAL -> {
                OnboardingStatusCard(
                    icon = Icons.Default.PhotoLibrary,
                    title = "已授權部分相片",
                    description = "目前僅能瀏覽與搜尋你選取的照片；你隨時可以重新選擇要開放的相片。"
                )
                Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                    Text("繼續")
                }
                OutlinedButton(
                    onClick = onRequestPhotoPermission,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("重新選擇相片")
                }
            }

            MediaAccessLevel.NONE -> {
                if (permissionDeniedOnce) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "尚未取得相片權限",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "如果剛剛不小心按到拒絕，你可以重新嘗試、前往系統設定調整，或先進入未授權首頁稍後再設定。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = onRequestPhotoPermission,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("重試授權")
                            }
                            OutlinedButton(
                                onClick = onOpenAppSettings,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("前往系統設定")
                            }
                            TextButton(
                                onClick = onSkipLater,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("稍後再說")
                            }
                        }
                    }
                } else {
                    Button(
                        onClick = onRequestPhotoPermission,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("授權相片存取")
                    }
                    OutlinedButton(
                        onClick = onContinue,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("跳過這一步")
                    }
                }
            }
        }

        Surface(
            tonalElevation = 1.dp,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "選填權限（拒絕不會阻斷一般瀏覽）",
                    style = MaterialTheme.typography.titleSmall
                )
                if (showNotificationOption) {
                    OptionalPermissionRow(
                        icon = Icons.Default.Notifications,
                        title = "背景索引通知",
                        description = "背景建立索引時顯示進度狀態，隨時可關閉。",
                        granted = notificationGranted,
                        buttonLabel = "啟用通知",
                        onRequest = onRequestNotificationPermission
                    )
                }
                OptionalPermissionRow(
                    icon = Icons.Default.LocationOn,
                    title = "照片位置資訊（EXIF）",
                    description = "背景索引僅以本機城市表離線比對並留存於裝置；僅在你手動執行「精準重解析地點」並當次允許時，才會將經緯度交由系統地理編碼服務查詢。",
                    granted = locationGranted,
                    buttonLabel = "允許讀取位置",
                    onRequest = onRequestLocationPermission
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelAndIndexStepContent(
    accessLevel: MediaAccessLevel,
    modelState: ModelDownloadState,
    modelSizeMb: Int,
    indexStats: IndexProgressStats,
    isReplay: Boolean,
    onDownloadModels: () -> Unit,
    onTryExampleQuery: (String) -> Unit,
    onComplete: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            text = "離線模型與索引狀態",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() }
        )

        Surface(
            tonalElevation = 1.dp,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("端側多模態語意模型（約 $modelSizeMb MB）", style = MaterialTheme.typography.titleSmall)
                when (modelState) {
                    is ModelDownloadState.NotDownloaded -> {
                        Text(
                            text = "尚未下載。你可以現在下載以開啟自然語言語意找圖，或稍後再下載；文字、日期與資料夾篩選現在即可離線使用。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = onDownloadModels) {
                            Text("下載端側模型")
                        }
                    }

                    is ModelDownloadState.Downloading -> {
                        Text(
                            text = "下載中：${modelState.currentFile}（${(modelState.progress * 100).toInt()}%）",
                            style = MaterialTheme.typography.bodySmall
                        )
                        LinearProgressIndicator(
                            progress = { modelState.progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    is ModelDownloadState.Ready -> {
                        Text(
                            text = "模型已就緒，目前 100% 離線運作。",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    is ModelDownloadState.Error -> {
                        Text(
                            text = "下載失敗：${modelState.message}。請確認網路後重試，或稍後再下載。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        Button(onClick = onDownloadModels) {
                            Text("重試下載")
                        }
                    }
                }
            }
        }

        Surface(
            tonalElevation = 1.dp,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("本機索引狀態", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = OnboardingPolicy.buildIndexStatusMessage(accessLevel, indexStats),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (accessLevel != MediaAccessLevel.NONE && indexStats.totalCount > 0) {
                    val progress = (indexStats.indexedCount.toFloat() / indexStats.totalCount.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        if (modelState is ModelDownloadState.Ready) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("內容搜尋範例（模型已就緒）", style = MaterialTheme.typography.titleSmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OnboardingPolicy.readyContentExamples.forEach { example ->
                        AssistChip(
                            onClick = { onTryExampleQuery(example) },
                            label = { Text(example) },
                            modifier = Modifier.semantics {
                                contentDescription = "搜尋範例：$example"
                            }
                        )
                    }
                }
            }
        }

        Button(
            onClick = onComplete,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                when {
                    isReplay -> "返回相簿"
                    modelState is ModelDownloadState.Ready -> "開始使用 Picnick"
                    else -> "稍後再下載，開始使用"
                }
            )
        }
    }
}

@Composable
private fun OnboardingInfoCard(
    icon: ImageVector,
    title: String,
    description: String
) {
    Surface(
        tonalElevation = 1.dp,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun OnboardingStatusCard(
    icon: ImageVector,
    title: String,
    description: String
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(24.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

@Composable
private fun OptionalPermissionRow(
    icon: ImageVector,
    title: String,
    description: String,
    granted: Boolean,
    buttonLabel: String,
    onRequest: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f).padding(end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (granted) {
            Text(
                text = "已允許",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        } else {
            OutlinedButton(onClick = onRequest) {
                Text(buttonLabel)
            }
        }
    }
}
