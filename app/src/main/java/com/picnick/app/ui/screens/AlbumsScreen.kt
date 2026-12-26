package com.picnick.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CategoryCount
import com.picnick.app.data.local.SmartAlbumEntity

@Composable
fun AlbumsScreen(
    categories: List<CategoryCount>,
    smartAlbums: List<SmartAlbumEntity>,
    buckets: List<BucketCount>,
    onCategoryClick: (String, String) -> Unit,
    onSmartAlbumClick: (SmartAlbumEntity) -> Unit,
    onSaveSmartAlbum: (id: Long, title: String, query: String, onlyScreenshots: Boolean, onlyWithText: Boolean, cityFilter: String?, scopeName: String, bucketFilter: String?) -> Unit,
    onDeleteSmartAlbum: (Long) -> Unit,
    onBucketClick: (String) -> Unit
) {
    var editingAlbum by remember { mutableStateOf<SmartAlbumEntity?>(null) }
    var showDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // 1. 系統預設智慧主題分類
        item {
            Column {
                Text(
                    text = "智慧主題分類",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                if (categories.isEmpty()) {
                    Text(
                        text = "完成照片索引後，系統會自動依內容整理主題分類。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                } else {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(categories, key = { it.categoryKey }) { cat ->
                            val label = DefaultCategories.displayNameFor(cat.categoryKey)
                            AlbumCoverCard(
                                title = label,
                                subtitle = "${cat.count} 張",
                                coverUri = cat.coverUri,
                                onClick = { onCategoryClick(cat.categoryKey, label) }
                            )
                        }
                    }
                }
            }
        }

        // 2. 使用者自訂「動態智慧相簿」
        item {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("動態智慧相簿", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = {
                        editingAlbum = null
                        showDialog = true
                    }) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("新增")
                    }
                }
                if (smartAlbums.isEmpty()) {
                    Text(
                        text = "建立自訂規則（例如「咖啡廳」「發票收據」「我的貓」），未來新拍的照片會自動歸類。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                } else {
                    smartAlbums.forEach { album ->
                        ListItem(
                            headlineContent = { Text(album.title) },
                            supportingContent = {
                                val tags = buildList {
                                    if (album.queryText.isNotBlank()) add("條件：${album.queryText}")
                                    if (album.onlyScreenshots) add("僅截圖")
                                    if (album.onlyWithText) add("含文字")
                                    album.cityFilter?.let { add("地點：$it") }
                                    album.bucketFilter?.let { add("資料夾：$it") }
                                }.joinToString(" · ")
                                Text(tags.ifBlank { "自訂動態相簿" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            leadingContent = { Icon(Icons.Default.AutoAwesome, contentDescription = null) },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = {
                                        editingAlbum = album
                                        showDialog = true
                                    }) {
                                        Icon(Icons.Default.Edit, contentDescription = "編輯智慧相簿")
                                    }
                                    IconButton(onClick = { onDeleteSmartAlbum(album.id) }) {
                                        Icon(Icons.Default.Delete, contentDescription = "刪除智慧相簿")
                                    }
                                }
                            },
                            modifier = Modifier.clickable { onSmartAlbumClick(album) }
                        )
                    }
                }
            }
        }

        // 3. 裝置原始資料夾
        item {
            Column {
                Text(
                    text = "裝置資料夾",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(buckets, key = { it.bucketName }) { bucket ->
                        AlbumCoverCard(
                            title = bucket.bucketName,
                            subtitle = "${bucket.count} 張",
                            coverUri = bucket.coverUri,
                            onClick = { onBucketClick(bucket.bucketName) }
                        )
                    }
                }
            }
        }
    }

    if (showDialog) {
        val current = editingAlbum
        SmartAlbumEditorDialog(
            existing = current,
            onDismiss = { showDialog = false },
            onConfirm = { title, query, onlyScreenshots, onlyWithText ->
                onSaveSmartAlbum(
                    current?.id ?: 0L,
                    title,
                    query,
                    onlyScreenshots,
                    onlyWithText,
                    current?.cityFilter,
                    current?.scopeName ?: "ALL",
                    current?.bucketFilter
                )
                showDialog = false
            }
        )
    }
}

@Composable
private fun AlbumCoverCard(
    title: String,
    subtitle: String,
    coverUri: String,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .width(136.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp)
    ) {
        val context = LocalContext.current
        val req = remember(coverUri) {
            ImageRequest.Builder(context)
                .data(coverUri)
                .size(256)
                .crossfade(false)
                .build()
        }
        Column {
            AsyncImage(
                model = req,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
            )
            Column(modifier = Modifier.padding(10.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SmartAlbumEditorDialog(
    existing: SmartAlbumEntity?,
    onDismiss: () -> Unit,
    onConfirm: (title: String, query: String, onlyScreenshots: Boolean, onlyWithText: Boolean) -> Unit
) {
    var title by remember(existing) { mutableStateOf(existing?.title ?: "") }
    var query by remember(existing) { mutableStateOf(existing?.queryText ?: "") }
    var onlyScreenshots by remember(existing) { mutableStateOf(existing?.onlyScreenshots ?: false) }
    var onlyWithText by remember(existing) { mutableStateOf(existing?.onlyWithText ?: false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "新增動態智慧相簿" else "編輯動態智慧相簿") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("相簿名稱（例：旅遊收據）") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("語意或文字關鍵字（例：收據 發票 帳單）") },
                    singleLine = true
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = onlyWithText, onCheckedChange = { onlyWithText = it })
                    Text("只包含辨識出文字的照片")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = onlyScreenshots, onCheckedChange = { onlyScreenshots = it })
                    Text("只包含手機截圖")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = title.isNotBlank() && (query.isNotBlank() || onlyScreenshots || onlyWithText),
                onClick = { onConfirm(title, query, onlyScreenshots, onlyWithText) }
            ) { Text(if (existing == null) "建立" else "儲存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
