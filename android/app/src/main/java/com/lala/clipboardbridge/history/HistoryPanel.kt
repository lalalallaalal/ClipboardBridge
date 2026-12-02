package com.lala.clipboardbridge.history

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@Composable
fun HistoryPanel(history: HistoryStore, canResend: Boolean, canResendImage: Boolean, actionStatus: String,
    onCopy: (UUID) -> Unit, onResend: (UUID) -> Unit) {
    var confirmClear by remember { mutableStateOf(false) }
    var management by remember { mutableStateOf(false) }
    var selectedImage by rememberSaveable { mutableStateOf<UUID?>(null) }
    val context = LocalContext.current.applicationContext
    // The status line lives in the collapsed settings card, so confirm each save with a toast.
    val saveImage: (UUID) -> Unit = { id ->
        history.saveImage(id) { message -> Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }
    Text("함께 나눈 내용을 시간순으로 모았어요.", style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(actionStatus, style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = history::refresh) { Text("새로고침") }
        TextButton(onClick = { management = !management }) { Text(if (management) "기록 설정 접기" else "기록 설정") }
    }
    if (management) {
        com.lala.clipboardbridge.ui.BridgeCard {
            com.lala.clipboardbridge.ui.SettingSwitch("공유 기록 보관", "최근 7일 · 최대 100개 · 128 MiB",
                history.enabled, onChange = history::updateEnabled)
            Text("이 앱으로 실제 공유한 항목만 이 기기에 암호화해 저장합니다.", style = MaterialTheme.typography.bodySmall)
            Text(history.status, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { confirmClear = true }) { Text("전체 삭제") }
        }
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
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val time = Instant.ofEpochMilli(row.timestamp).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                    val direction = if (row.direction == HistoryDirection.TO_PHONE) "Mac → Galaxy" else "Galaxy → Mac"
                    Text("$time · $direction", style = MaterialTheme.typography.labelMedium)
                    Text("${if (row.kind == HistoryKind.IMAGE) "이미지" else "텍스트"} · ${row.bytes}바이트", style = MaterialTheme.typography.bodySmall)
                    val thumbnail = remember(row.id, row.thumbnail) {
                        row.thumbnail?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
                    }
                    if (row.kind == HistoryKind.IMAGE) {
                        if (thumbnail != null) {
                            Image(thumbnail, "공유 이미지 미리보기", Modifier.sizeIn(maxWidth = 192.dp, maxHeight = 140.dp)
                                .clickable(role = Role.Button, onClickLabel = "이미지 크게 보기") { selectedImage = row.id })
                        } else {
                            OutlinedButton(onClick = { selectedImage = row.id }) { Text("이미지 크게 보기") }
                        }
                    } else Text(row.preview, maxLines = 3)
                    // Four actions do not fit one line on a phone; wrap instead of clipping the last one.
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onCopy(row.id) }) { Text("복사") }
                        if (row.kind == HistoryKind.IMAGE) OutlinedButton(onClick = { saveImage(row.id) }) { Text("저장") }
                        OutlinedButton(onClick = { onResend(row.id) }, enabled = if (row.kind == HistoryKind.IMAGE) canResendImage else canResend) { Text("다시 보내기") }
                        TextButton(onClick = { history.delete(row.id) }) { Text("삭제") }
                    }
                }
            }
        }
    }
    selectedImage?.let { id ->
        HistoryImagePreview(history, id, onSave = { saveImage(id) }, onClose = { selectedImage = null })
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        title = { Text("이 Galaxy의 공유 기록을 모두 삭제할까요?") },
        text = { Text("이 기기의 기록만 삭제합니다. 상대 기기의 기록과 현재 클립보드는 유지됩니다.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; history.clear() }) { Text("전체 삭제") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("취소") } })
}

@Composable
private fun HistoryImagePreview(history: HistoryStore, id: UUID, onSave: () -> Unit, onClose: () -> Unit) {
    var image by remember(id) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(id) { mutableStateOf(true) }
    var zoom by remember(id) { mutableFloatStateOf(1f) }
    var offset by remember(id) { mutableStateOf(Offset.Zero) }
    LaunchedEffect(id) {
        image = history.previewImage(id)
        loading = false
    }

    Dialog(onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
            Column {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("공유 이미지", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (image != null) {
                        TextButton(onClick = {
                            zoom = if (zoom > 1f) 1f else 2f
                            offset = Offset.Zero
                        }, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) {
                            Text(if (zoom > 1f) "화면에 맞추기" else "확대")
                        }
                        TextButton(onClick = onSave, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) {
                            Text("저장")
                        }
                    }
                    TextButton(onClick = onClose, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) {
                        Text("닫기")
                    }
                }
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.Center) {
                    val bitmap = image
                    when {
                        bitmap != null -> {
                            val width = constraints.maxWidth.toFloat()
                            val height = constraints.maxHeight.toFloat()
                            val fit = minOf(width / bitmap.width, height / bitmap.height)
                            val transform = rememberTransformableState { zoomChange, panChange, _ ->
                                zoom = (zoom * zoomChange).coerceIn(1f, 4f)
                                val maxX = ((bitmap.width * fit * zoom - width) / 2).coerceAtLeast(0f)
                                val maxY = ((bitmap.height * fit * zoom - height) / 2).coerceAtLeast(0f)
                                offset = Offset((offset.x + panChange.x).coerceIn(-maxX, maxX),
                                    (offset.y + panChange.y).coerceIn(-maxY, maxY))
                            }
                            Box(Modifier.fillMaxSize().transformable(transform).pointerInput(id) {
                                detectTapGestures(onDoubleTap = {
                                    zoom = if (zoom > 1f) 1f else 2f
                                    offset = Offset.Zero
                                })
                            }) {
                                Image(remember(bitmap) { bitmap.asImageBitmap() }, "공유 이미지",
                                    Modifier.fillMaxSize().graphicsLayer {
                                        scaleX = zoom
                                        scaleY = zoom
                                        translationX = offset.x
                                        translationY = offset.y
                                    }, contentScale = ContentScale.Fit)
                            }
                        }
                        loading -> CircularProgressIndicator(color = Color.White)
                        else -> Text("이미지를 열 수 없습니다. 기록이 만료됐거나 삭제되었을 수 있어요.", Modifier.padding(24.dp))
                    }
                }
            }
        }
    }
}
