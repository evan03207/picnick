package com.picnick.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.picnick.app.data.media.ScanEnd
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 掃描進行中的說明與取消；取消會清掉進度，因此要再確認一次。[action] 為「比對」或「掃描」。 */
@Composable
internal fun ScanningControls(action: String, onCancel: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "可以離開此頁或切換到其他 App，${action}會在背景繼續。先前若有結果，會保留到這次完成。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (confirming) {
            Text(
                text = "要停止這次${action}嗎？目前的進度會清除，先前的結果會保留。",
                style = MaterialTheme.typography.bodyMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onCancel) { Text("確定取消") }
                OutlinedButton(onClick = { confirming = false }) { Text("繼續$action") }
            }
        } else {
            OutlinedButton(onClick = { confirming = true }) { Text("取消") }
        }
    }
}

/** 結果的完成時間；之後的重掃沒有成功時一併說明。 */
internal fun savedResultNotes(action: String, completedAtMillis: Long, lastEnd: ScanEnd?): List<String> = buildList {
    when (lastEnd) {
        null, ScanEnd.COMPLETED -> Unit
        ScanEnd.CANCELLED -> add("上次重新${action}已取消，以下仍是先前的結果。")
        ScanEnd.PERMISSION_DENIED, ScanEnd.ACCESS_CHANGED, ScanEnd.FAILED ->
            add("上次重新${action}沒有完成，以下仍是先前的結果。")
    }
    val time = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(completedAtMillis))
    add("完成時間：$time。之後新增的照片不在這份結果中。")
}
