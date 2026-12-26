package com.picnick.app.ui.screens

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.picnick.app.ai.DefaultCategories
import com.picnick.app.ai.OcrEngine
import com.picnick.app.data.local.PhotoEntity
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoDetailScreen(
    photo: PhotoEntity?,
    highlightTerms: List<String> = emptyList(),
    onBack: () -> Unit,
    onToggleFavorite: (PhotoEntity) -> Unit,
    onDeletedConfirmed: (Long) -> Unit,
    onFindSameSession: (PhotoEntity) -> Unit = {},
    onFindSimilar: (PhotoEntity) -> Unit = {},
    onJumpToTimeline: (Long) -> Unit = {},
    onShowMessage: (String) -> Unit = {}
) {
    if (photo == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("找不到此照片")
        }
        return
    }

    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var scale by remember(photo.mediaId) { mutableFloatStateOf(1f) }
    var offset by remember(photo.mediaId) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    fun clampOffset(raw: Offset, currentScale: Float): Offset {
        if (currentScale <= 1f || viewportSize.width == 0 || viewportSize.height == 0) {
            return Offset.Zero
        }
        val maxX = (viewportSize.width * (currentScale - 1f)) / 2f
        val maxY = (viewportSize.height * (currentScale - 1f)) / 2f
        return Offset(
            x = raw.x.coerceIn(-maxX, maxX),
            y = raw.y.coerceIn(-maxY, maxY)
        )
    }

    // 解析命中關鍵字的 OCR 行座標，並播放由左向右劃過的螢光筆動畫
    val matchedBoxes = remember(photo.ocrBoxesJson, highlightTerms) {
        if (highlightTerms.isEmpty() || photo.ocrBoxesJson.isBlank()) {
            emptyList()
        } else {
            OcrEngine.parseBoxes(photo.ocrBoxesJson).filter { box ->
                highlightTerms.any { term -> term.isNotBlank() && box.text.contains(term, ignoreCase = true) }
            }
        }
    }

    val sweepProgress = remember(photo.mediaId, highlightTerms) { Animatable(0f) }
    LaunchedEffect(photo.mediaId, highlightTerms, matchedBoxes.size) {
        if (matchedBoxes.isNotEmpty()) {
            sweepProgress.snapTo(0f)
            delay(180)
            sweepProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 520 + (matchedBoxes.size.coerceAtMost(5) * 90), easing = FastOutSlowInEasing)
            )
        }
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                runCatching { context.contentResolver.delete(Uri.parse(photo.contentUri), null, null) }
            }
            onDeletedConfirmed(photo.mediaId)
        }
    }

    fun requestSystemDelete() {
        val uri = Uri.parse(photo.contentUri)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val pendingIntent = MediaStore.createDeleteRequest(context.contentResolver, listOf(uri))
            deleteLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
        } else {
            try {
                val deleted = context.contentResolver.delete(uri, null, null)
                if (deleted > 0) onDeletedConfirmed(photo.mediaId)
            } catch (e: SecurityException) {
                val recoverable = e as? RecoverableSecurityException
                if (recoverable != null) {
                    val sender = recoverable.userAction.actionIntent.intentSender
                    deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                }
            }
        }
    }

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = { Text(photo.displayName, maxLines = 1, color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0x88000000))
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xAA000000))
            ) {
                // 順藤摸瓜三跳板：同場拍攝 / 找類似畫面 / 定位時間軸
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AssistChip(
                        onClick = { onFindSameSession(photo) },
                        leadingIcon = { Icon(Icons.Default.Schedule, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("同場拍攝") },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = Color(0x44FFFFFF),
                            labelColor = Color.White,
                            leadingIconContentColor = Color.White
                        )
                    )
                    if (photo.embedding != null) {
                        AssistChip(
                            onClick = { onFindSimilar(photo) },
                            leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text("找類似畫面") },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = Color(0x44FFFFFF),
                                labelColor = Color.White,
                                leadingIconContentColor = Color.White
                            )
                        )
                    }
                    AssistChip(
                        onClick = { onJumpToTimeline(photo.mediaId) },
                        leadingIcon = { Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("定位時間軸") },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = Color(0x44FFFFFF),
                            labelColor = Color.White,
                            leadingIconContentColor = Color.White
                        )
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    IconButton(onClick = { onToggleFavorite(photo) }) {
                        Icon(
                            imageVector = if (photo.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = "收藏",
                            tint = if (photo.isFavorite) Color(0xFFFF5252) else Color.White
                        )
                    }
                    IconButton(onClick = {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "image/*"
                            putExtra(Intent.EXTRA_STREAM, Uri.parse(photo.contentUri))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(intent, "分享照片"))
                    }) {
                        Icon(Icons.Default.Share, contentDescription = "分享", tint = Color.White)
                    }
                    IconButton(onClick = { showInfoSheet = true }) {
                        Icon(Icons.Default.Info, contentDescription = "照片資訊與 OCR", tint = Color.White)
                    }
                    IconButton(onClick = { showDeleteConfirm = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "刪除", tint = Color.White)
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .onSizeChanged { viewportSize = it }
                .pointerInput(photo.mediaId) {
                    detectTapGestures(
                        onDoubleTap = { tapOffset ->
                            if (scale > 1.2f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                val targetScale = 2.5f
                                val center = Offset(viewportSize.width / 2f, viewportSize.height / 2f)
                                val rawOffset = (center - tapOffset) * (targetScale - 1f)
                                scale = targetScale
                                offset = clampOffset(rawOffset, targetScale)
                            }
                        }
                    )
                }
                .pointerInput(photo.mediaId) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale * zoom).coerceIn(1f, 5f)
                        val nextOffset = if (nextScale > 1f) {
                            clampOffset(offset + pan, nextScale)
                        } else {
                            Offset.Zero
                        }
                        scale = nextScale
                        offset = nextOffset
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y
                    )
            ) {
                AsyncImage(
                    model = photo.contentUri,
                    contentDescription = photo.displayName,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )

                if (matchedBoxes.isNotEmpty()) {
                    val imgRatio = if (photo.width > 0 && photo.height > 0) {
                        photo.width.toFloat() / photo.height.toFloat()
                    } else 1f

                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val canvasRatio = size.width / size.height.coerceAtLeast(1f)
                        val drawW: Float
                        val drawH: Float
                        if (imgRatio > canvasRatio) {
                            drawW = size.width
                            drawH = size.width / imgRatio
                        } else {
                            drawH = size.height
                            drawW = size.height * imgRatio
                        }
                        val offsetX = (size.width - drawW) / 2f
                        val offsetY = (size.height - drawH) / 2f

                        val totalBoxes = matchedBoxes.size.toFloat()
                        val overall = sweepProgress.value

                        matchedBoxes.forEachIndexed { idx, box ->
                            // 逐行錯開劃線，模擬螢光筆手寫感
                            val segStart = (idx / (totalBoxes + 0.6f)).coerceIn(0f, 0.9f)
                            val segEnd = ((idx + 1.4f) / (totalBoxes + 0.6f)).coerceAtMost(1f)
                            val localProgress = ((overall - segStart) / (segEnd - segStart)).coerceIn(0f, 1f)
                            if (localProgress <= 0f) return@forEachIndexed

                            val padX = 6f
                            val padY = 4f
                            val left = offsetX + box.left * drawW - padX
                            val top = offsetY + box.top * drawH - padY
                            val fullW = (box.right - box.left) * drawW + padX * 2
                            val h = (box.bottom - box.top) * drawH + padY * 2
                            val currentW = (fullW * localProgress).coerceAtLeast(0f)

                            drawRoundRect(
                                color = Color(0x80FFEB3B),
                                topLeft = Offset(left, top),
                                size = Size(currentW, h),
                                cornerRadius = CornerRadius(10f, 10f)
                            )
                            drawRoundRect(
                                color = Color(0xCCFFC107),
                                topLeft = Offset(left, top),
                                size = Size(currentW, h),
                                cornerRadius = CornerRadius(10f, 10f),
                                style = Stroke(width = 3f)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showInfoSheet) {
        val dateText = remember(photo.dateTakenMillis) {
            SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(photo.dateTakenMillis))
        }
        ModalBottomSheet(onDismissRequest = { showInfoSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("照片資訊", style = MaterialTheme.typography.titleMedium)
                Text("拍攝時間：$dateText", style = MaterialTheme.typography.bodyMedium)
                Text("資料夾：${photo.bucketName}", style = MaterialTheme.typography.bodyMedium)
                Text("尺寸：${photo.width} × ${photo.height}", style = MaterialTheme.typography.bodyMedium)
                if (photo.cityName != null) {
                    Text("離線地點：${photo.countryName ?: ""} ${photo.cityName}", style = MaterialTheme.typography.bodyMedium)
                }
                if (photo.categoryKey != null) {
                    Text(
                        "智慧分類：${DefaultCategories.displayNameFor(photo.categoryKey)}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("圖內文字（OCR）", style = MaterialTheme.typography.titleSmall)
                    if (photo.ocrText.isNotBlank()) {
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(photo.ocrText))
                            onShowMessage("已複製圖內文字")
                        }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Text(" 複製")
                        }
                    }
                }
                Text(
                    text = if (photo.ocrText.isNotBlank()) {
                        buildHighlightedText(photo.ocrText, highlightTerms)
                    } else {
                        AnnotatedString("未辨識到文字")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("確定要刪除這張照片嗎？") },
            text = { Text("照片將從裝置與 Picnick 索引中移除。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    requestSystemDelete()
                }) { Text("刪除") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }
}
