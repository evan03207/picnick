package com.picnick.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.settings.IndexingPreferences

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IndexSettingsSheet(
    stats: IndexProgressStats,
    prefs: IndexingPreferences,
    modelState: ModelDownloadState,
    modelSizeMb: Int,
    onDismiss: () -> Unit,
    onTogglePause: () -> Unit,
    onQuickIndexNow: () -> Unit,
    onToggleChargingIdleOnly: (Boolean) -> Unit,
    onDownloadModels: () -> Unit,
    onDeleteModels: () -> Unit
) {
    val progress = if (stats.totalCount > 0) {
        stats.indexedCount.toFloat() / stats.totalCount.toFloat()
    } else 0f

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("離線索引與模型設定", style = MaterialTheme.typography.titleLarge)

            // 索引進度區塊
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "索引進度：${stats.indexedCount} / ${stats.totalCount} 張（${(progress * 100).toInt()}%）",
                    style = MaterialTheme.typography.titleSmall
                )
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onTogglePause) {
                        Text(if (prefs.isIndexingPaused) "恢復索引" else "暫停索引")
                    }
                    OutlinedButton(onClick = onQuickIndexNow) {
                        Text("立即索引近期 500 張")
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("背景僅在充電＋閒置時索引", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "減少日常耗電與發熱（建議開啟）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = prefs.backgroundOnlyWhenChargingAndIdle,
                    onCheckedChange = onToggleChargingIdleOnly
                )
            }

            HorizontalDivider()

            // 端側模型管理
            Text("端側多模態語意模型（中英文）", style = MaterialTheme.typography.titleSmall)
            when (modelState) {
                is ModelDownloadState.NotDownloaded -> {
                    Text(
                        "尚未下載模型（約 $modelSizeMb MB）。下載後即可完全離線進行自然語言找圖與智慧分類。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(onClick = onDownloadModels) { Text("下載端側模型") }
                }
                is ModelDownloadState.Downloading -> {
                    Text("下載中：${modelState.currentFile}（${(modelState.progress * 100).toInt()}%）")
                    LinearProgressIndicator(progress = { modelState.progress }, modifier = Modifier.fillMaxWidth())
                }
                is ModelDownloadState.Ready -> {
                    Text("模型已就緒，目前 100% 離線運作。", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = onDeleteModels) { Text("移除本機模型快取") }
                }
                is ModelDownloadState.Error -> {
                    Text(
                        "下載失敗：${modelState.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Button(onClick = onDownloadModels) { Text("重試下載") }
                }
            }

            Spacer(Modifier.height(20.dp))
        }
    }
}
