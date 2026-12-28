package com.picnick.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.knowledge.KnowledgeSyncState
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.ui.PlaceResolveState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun IndexSettingsSheet(
    stats: IndexProgressStats,
    prefs: IndexingPreferences,
    modelState: ModelDownloadState,
    modelSizeMb: Int,
    knowledgeSnapshot: KnowledgeSnapshot,
    knowledgeSyncState: KnowledgeSyncState,
    placeResolveState: PlaceResolveState,
    failedIndexCount: Int = 0,
    embedderError: String? = null,
    onDismiss: () -> Unit,
    onTogglePause: () -> Unit,
    onQuickIndexNow: () -> Unit,
    onRetryFailedIndex: () -> Unit = {},
    onToggleChargingIdleOnly: (Boolean) -> Unit,
    onDownloadModels: () -> Unit,
    onDeleteModels: () -> Unit,
    onToggleAutoUpdateKnowledge: (Boolean) -> Unit,
    onCheckKnowledgeUpdateNow: () -> Unit,
    onReResolvePlaces: () -> Unit,
    onCancelReResolvePlaces: () -> Unit = {},
    onToggleVisualConceptLexicon: (Boolean) -> Unit = {},
    onReplayOnboarding: () -> Unit = {},
    hasMediaAccess: Boolean = true,
    onRequestMediaPermission: (() -> Unit)? = null,
    onOpenAppSettings: (() -> Unit)? = null,
    onSelectSearchDebounceMs: (Long) -> Unit = {},
    onClearConceptTextCache: () -> Unit = {},
    onToggleSearchResultCache: (Boolean) -> Unit = {},
    onClearSearchResultCache: () -> Unit = {}
) {
    val progress = if (stats.totalCount > 0) {
        stats.indexedCount.toFloat() / stats.totalCount.toFloat()
    } else 0f

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("離線索引與模型設定", style = MaterialTheme.typography.titleLarge)

            // 索引進度區塊
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "OCR 與基礎索引：${stats.indexedCount} / ${stats.totalCount} 張（${(progress * 100).toInt()}%）",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = "語意向量索引：${stats.embeddedCount} / ${stats.totalCount} 張",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onTogglePause, enabled = hasMediaAccess) {
                        Text(if (prefs.isIndexingPaused) "恢復索引" else "暫停索引")
                    }
                    OutlinedButton(onClick = onQuickIndexNow, enabled = hasMediaAccess) {
                        Text("立即索引全部剩餘照片")
                    }
                }
                if (!hasMediaAccess) {
                    Text(
                        text = "尚未授權相片存取，授權後才會啟動本機索引。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (onRequestMediaPermission != null) {
                            OutlinedButton(onClick = onRequestMediaPermission) {
                                Text("授權相片存取")
                            }
                        }
                        if (onOpenAppSettings != null) {
                            OutlinedButton(onClick = onOpenAppSettings) {
                                Text("前往系統設定")
                            }
                        }
                    }
                }
                if (failedIndexCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "有 $failedIndexCount 張照片索引失敗",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        OutlinedButton(onClick = onRetryFailedIndex) {
                            Text("重試失敗照片")
                        }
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
            Text("端側多模態語意模型（SigLIP 2 多語系）", style = MaterialTheme.typography.titleSmall)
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onClearConceptTextCache) { Text("清除常用詞向量快取") }
                        OutlinedButton(onClick = onDeleteModels) { Text("移除本機模型快取") }
                    }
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
            if (!embedderError.isNullOrBlank()) {
                Text(
                    text = "模型載入／推論錯誤：$embedderError",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            HorizontalDivider()

            // 單向離線知識包管理（公開活動 / 場館 / 節日）
            Text("公開活動與地標知識包（單向只讀）", style = MaterialTheme.typography.titleSmall)
            Text(
                text = "已載入：${knowledgeSnapshot.venues.size} 個場館地標 · ${knowledgeSnapshot.events.size} 筆公開活動 · ${knowledgeSnapshot.holidays.size} 個節日 · ${knowledgeSnapshot.visualConcepts.size} 個視覺概念（絕不上傳任何照片或搜尋紀錄）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("中文語意概念詞表強化", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "離線將單一明確中文名詞對齊語意向量，可隨時關閉回退（詞表 v${knowledgeSnapshot.visualConceptsVersion}）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = prefs.enableVisualConceptLexicon,
                    onCheckedChange = onToggleVisualConceptLexicon
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("每週 Wi-Fi 自動檢查更新", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "有新版本才下載靜態知識包，無變動零流量",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = prefs.autoUpdateKnowledgePacks,
                    onCheckedChange = onToggleAutoUpdateKnowledge
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 28.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                when (knowledgeSyncState) {
                    is KnowledgeSyncState.Checking -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    is KnowledgeSyncState.Updated -> Text(
                        text = if (knowledgeSyncState.updatedCount > 0) "已更新 ${knowledgeSyncState.updatedCount} 個知識包" else "知識包已是最新版本",
                        style = MaterialTheme.typography.bodySmall
                    )
                    is KnowledgeSyncState.Error -> Text(
                        text = "檢查失敗：${knowledgeSyncState.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    KnowledgeSyncState.Idle -> Text(
                        text = "點擊下方按鈕可立即檢查更新",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 32.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                when (placeResolveState) {
                    is PlaceResolveState.Running -> {
                        val p = if (placeResolveState.total > 0) {
                            placeResolveState.done.toFloat() / placeResolveState.total.toFloat()
                        } else 0f
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "正在精準解析地點：${placeResolveState.done} / ${placeResolveState.total} 張…",
                                style = MaterialTheme.typography.bodySmall
                            )
                            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                    is PlaceResolveState.Done -> Text(
                        text = "地點解析完成：共更新 ${placeResolveState.updated} / ${placeResolveState.total} 張含 GPS 照片",
                        style = MaterialTheme.typography.bodySmall
                    )
                    PlaceResolveState.Idle -> Text(
                        text = "可將既有 GPS 照片批次升級為精準縣市·鄉鎮區（免重跑 OCR 與向量）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onCheckKnowledgeUpdateNow) {
                    Text("檢查知識包更新")
                }
                if (placeResolveState is PlaceResolveState.Running) {
                    OutlinedButton(onClick = onCancelReResolvePlaces) {
                        Text("取消解析")
                    }
                } else {
                    OutlinedButton(onClick = onReResolvePlaces, enabled = hasMediaAccess) {
                        Text("精準重解析地點")
                    }
                }
            }

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("搜尋與快取設定", style = MaterialTheme.typography.titleSmall)
                Text(
                    "搜尋採「明確送出」模式：打字編輯草稿不自動觸發推論，按下搜尋鍵或 Enter 立即查詢。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("搜尋結果記憶體快取（L2）", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "程序內有界快取（不寫入磁碟），重複查詢可快速複核後直接呈現",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = prefs.enableSearchResultCache,
                        onCheckedChange = onToggleSearchResultCache
                    )
                }
                OutlinedButton(onClick = onClearSearchResultCache) {
                    Text("清除搜尋結果快取")
                }
            }

            HorizontalDivider()

            OutlinedButton(
                onClick = onReplayOnboarding,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("重看新手使用導覽")
            }

            Spacer(Modifier.height(20.dp))
        }
    }
}
