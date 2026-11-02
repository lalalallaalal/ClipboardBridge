package com.lala.clipboardbridge.history

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@Composable
fun HistoryPanel(history: HistoryStore, canResend: Boolean, actionStatus: String,
    onCopy: (UUID) -> Unit, onResend: (UUID) -> Unit) {
    var confirmClear by remember { mutableStateOf(false) }
    Text("공유 기록", style = MaterialTheme.typography.headlineMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Switch(checked = history.enabled, onCheckedChange = history::updateEnabled)
        Text("공유 기록 보관")
    }
    Text("최근 7일 · 최대 100개 · 128 MiB. 이 앱으로 실제 공유한 항목만 이 기기에 암호화해 저장합니다.")
    Text(history.status, style = MaterialTheme.typography.bodySmall)
    Text(actionStatus, style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = history::refresh) { Text("새로고침") }
        TextButton(onClick = { confirmClear = true }) { Text("전체 삭제") }
    }
    if (history.entries.isEmpty()) Text("공유 기록이 없습니다. 앞으로 주고받는 텍스트·이미지가 여기에 표시됩니다.")
    val zone = ZoneId.systemDefault()
    val groups = history.entries.groupBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate() }
    for ((day, rows) in groups) {
        Text(when (day) {
            LocalDate.now() -> "오늘"
            LocalDate.now().minusDays(1) -> "어제"
            else -> day.format(DateTimeFormatter.ofPattern("yyyy.MM.dd"))
        }, style = MaterialTheme.typography.titleMedium)
        for (row in rows) key(row.id) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val time = Instant.ofEpochMilli(row.timestamp).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                    val direction = if (row.direction == HistoryDirection.TO_PHONE) "Mac → Galaxy" else "Galaxy → Mac"
                    Text("$time · $direction", style = MaterialTheme.typography.labelMedium)
                    Text("${if (row.kind == HistoryKind.IMAGE) "이미지" else "텍스트"} · ${row.bytes}바이트", style = MaterialTheme.typography.bodySmall)
                    val thumbnail = remember(row.id, row.thumbnail) {
                        row.thumbnail?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
                    }
                    if (thumbnail != null) Image(thumbnail, "공유 이미지 미리보기", Modifier.sizeIn(maxWidth = 192.dp, maxHeight = 140.dp))
                    else Text(row.preview, maxLines = 3)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onCopy(row.id) }) { Text("복사") }
                        OutlinedButton(onClick = { onResend(row.id) }, enabled = canResend && row.kind == HistoryKind.TEXT) { Text("다시 보내기") }
                        TextButton(onClick = { history.delete(row.id) }) { Text("삭제") }
                    }
                    if (row.kind == HistoryKind.IMAGE) Text("Galaxy → Mac 이미지 보내기는 다음 단계에서 지원합니다.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        title = { Text("이 Galaxy의 공유 기록을 모두 삭제할까요?") },
        text = { Text("이 기기의 기록만 삭제합니다. 상대 기기의 기록과 현재 클립보드는 유지됩니다.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; history.clear() }) { Text("전체 삭제") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("취소") } })
}
