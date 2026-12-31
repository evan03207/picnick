package com.picnick.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.media.SourceAppAlbumSummary
import com.picnick.app.data.media.SourceAppClassifier
import com.picnick.app.data.media.SourceAppSelection

private data class SourceAppCardModel(
    val key: String,
    val title: String,
    val count: Int,
    val coverUri: String,
    val fallbackIcon: ImageVector,
    val selection: SourceAppSelection
)

/**
 * F-078 / QA27：「螢幕截圖」與「下載／存圖」下的虛擬來源 App 相簿（固定三欄方形縮圖卡片）。
 * 僅依已授權照片與本機可靠訊號即時分組，透過 Coil 與既有授權攔截器載入縮圖，無法讀取時退回圖示；
 * 絕不建立實體資料夾或搬移檔案。
 */
@Composable
internal fun SourceAppSubAlbumsScreen(
    sourceType: PhotoSourceType,
    summary: SourceAppAlbumSummary,
    onSelect: (SourceAppSelection) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)

    val allIcon = when (sourceType) {
        PhotoSourceType.SCREENSHOT -> Icons.Default.Screenshot
        PhotoSourceType.DOWNLOADED -> Icons.Default.Download
        PhotoSourceType.CAMERA -> Icons.Default.PhotoLibrary
    }

    val cards = remember(sourceType, summary, allIcon) {
        buildList {
            add(
                SourceAppCardModel(
                    key = "all",
                    title = "全部",
                    count = summary.totalCount,
                    coverUri = summary.allCoverUri,
                    fallbackIcon = allIcon,
                    selection = SourceAppSelection.All
                )
            )
            summary.appGroups.forEach { group ->
                add(
                    SourceAppCardModel(
                        key = "app_${group.appName}",
                        title = group.appName,
                        count = group.count,
                        coverUri = group.coverUri,
                        fallbackIcon = Icons.Default.Apps,
                        selection = SourceAppSelection.App(group.appName)
                    )
                )
            }
            add(
                SourceAppCardModel(
                    key = "unknown",
                    title = SourceAppClassifier.UNKNOWN_LABEL,
                    count = summary.unknownCount,
                    coverUri = summary.unknownCoverUri,
                    fallbackIcon = Icons.Default.Info,
                    selection = SourceAppSelection.Unknown
                )
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回相簿")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = sourceType.label,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "虛擬來源相簿，不會建立資料夾或移動原檔",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        HorizontalDivider()

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(cards, key = { it.key }) { item ->
                SourceAppSquareCoverCard(
                    title = item.title,
                    subtitle = "${item.count} 張",
                    coverUri = item.coverUri,
                    fallbackIcon = item.fallbackIcon,
                    onClick = { onSelect(item.selection) }
                )
            }
        }
    }
}

@Composable
private fun SourceAppSquareCoverCard(
    title: String,
    subtitle: String,
    coverUri: String,
    fallbackIcon: ImageVector,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var loadFailed by remember(coverUri) { mutableStateOf(false) }

    Card(
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                if (coverUri.isNotBlank() && !loadFailed) {
                    val request = remember(coverUri) {
                        ImageRequest.Builder(context)
                            .data(coverUri)
                            .size(256)
                            .crossfade(false)
                            .build()
                    }
                    AsyncImage(
                        model = request,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        onError = { loadFailed = true },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = fallbackIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
