package com.lala.clipboardbridge.history

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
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
import com.lala.clipboardbridge.ui.BridgeCard
import com.lala.clipboardbridge.protocol.sizeText
import com.lala.clipboardbridge.sharing.ReceivedDownloads
import com.lala.clipboardbridge.ui.SettingSwitch
import com.lala.clipboardbridge.ui.theme.BridgeMintWash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    val withFile: (HistorySummary, (Uri) -> Unit) -> Unit = { row, action ->
        val uri = ReceivedDownloads.find(context, row.preview, row.bytes.toLong())
        if (uri != null) action(uri)
        else Toast.makeText(context, "파일을 옮겼거나 지워서 찾을 수 없어요.", Toast.LENGTH_SHORT).show()
    }
    val zone = ZoneId.systemDefault()
    val groups = remember(history.entries) {
        history.entries.groupBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate() }
    }
    // Lazy: only visible rows are built, so opening a full history does not stall the tab change.
    LazyColumn(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item(key = "intro") {
            Column(Modifier.widthIn(max = 680.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Mac과 주고받은 내용을 시간순으로 모았어요.", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (actionStatus != "—") Text(actionStatus, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = history::refresh) { Text("새로고침") }
                    TextButton(onClick = { management = !management }) { Text(if (management) "기록 설정 접기" else "기록 설정") }
                }
                AnimatedVisibility(management) {
                    BridgeCard {
                        SettingSwitch("공유 기록 보관", "최근 7일, 100개까지(전체 128MB)",
                            history.enabled, onChange = history::updateEnabled)
                        Text("이 앱으로 주고받은 내용만 이 휴대폰에 암호화해서 저장해요. 파일은 이름과 크기만 남기고, 받은 파일은 다운로드 › ClipboardBridge에 있어요.", style = MaterialTheme.typography.bodySmall)
                        Text(history.status, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { confirmClear = true }) { Text("전체 삭제") }
                    }
                }
                if (history.entries.isEmpty()) Text("아직 기록이 없어요. Mac과 주고받은 내용이 여기에 쌓여요.")
            }
        }
        for ((day, rows) in groups) {
            item(key = day.toString(), contentType = "day") {
                Text(when (day) {
                    LocalDate.now() -> "오늘"
                    LocalDate.now().minusDays(1) -> "어제"
                    else -> day.format(DateTimeFormatter.ofPattern("yyyy.MM.dd"))
                }, Modifier.widthIn(max = 680.dp).fillMaxWidth().animateItem(), style = MaterialTheme.typography.titleMedium)
            }
            items(rows, key = { it.id.toString() }, contentType = { it.kind }) { row ->
                HistoryRow(row, zone, canSend = if (row.kind == HistoryKind.IMAGE) canResendImage else canResend,
                    onOpen = { selectedImage = row.id }, onCopy = { onCopy(row.id) }, onSave = { saveImage(row.id) },
                    onOpenFile = { withFile(row) { ReceivedDownloads.open(context, it) } },
                    onShareFile = { withFile(row) { ReceivedDownloads.share(context, it) } },
                    onResend = { onResend(row.id) }, onDelete = { history.delete(row.id) },
                    modifier = Modifier.widthIn(max = 680.dp).animateItem())
            }
        }
    }
    selectedImage?.let { id ->
        HistoryImagePreview(history, id, onSave = { saveImage(id) }, onClose = { selectedImage = null })
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        title = { Text("이 휴대폰의 공유 기록을 모두 삭제할까요?") },
        text = { Text("삭제하면 되돌릴 수 없어요. Mac에 있는 기록은 그대로 남아요.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; history.clear() }) { Text("전체 삭제") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("취소") } })
}

@Composable
private fun HistoryRow(row: HistorySummary, zone: ZoneId, canSend: Boolean, onOpen: () -> Unit, onCopy: () -> Unit,
    onSave: () -> Unit, onOpenFile: () -> Unit, onShareFile: () -> Unit, onResend: () -> Unit, onDelete: () -> Unit, modifier: Modifier) {
    Card(modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val time = Instant.ofEpochMilli(row.timestamp).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm:ss"))
            val direction = if (row.direction == HistoryDirection.TO_PHONE) "Mac → Galaxy" else "Galaxy → Mac"
            Text("$time · $direction", style = MaterialTheme.typography.labelMedium)
            val kind = when (row.kind) { HistoryKind.TEXT -> "텍스트"; HistoryKind.IMAGE -> "이미지"; HistoryKind.FILE -> "파일" }
            Text("$kind · ${sizeText(row.bytes)}", style = MaterialTheme.typography.bodySmall)
            if (row.kind == HistoryKind.IMAGE) {
                val bytes = row.thumbnail
                if (bytes != null) Thumbnail(row.id, bytes, onOpen)
                else OutlinedButton(onClick = onOpen) { Text("이미지 크게 보기") }
            } else Text(row.preview, maxLines = 3)
            // Four actions do not fit one line on a phone; wrap instead of clipping the last one.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row.kind != HistoryKind.FILE) Button(onClick = onCopy) { Text("복사") }
                if (row.kind == HistoryKind.IMAGE) OutlinedButton(onClick = onSave) { Text("저장") }
                // Files that went to the Mac came from another app, so there is nothing of them here.
                if (row.kind == HistoryKind.FILE && row.direction == HistoryDirection.TO_PHONE) {
                    Button(onClick = onOpenFile) { Text("열기") }
                    OutlinedButton(onClick = onShareFile) { Text("공유") }
                }
                if (row.kind != HistoryKind.FILE) OutlinedButton(onClick = onResend, enabled = canSend) { Text("다시 보내기") }
                TextButton(onClick = onDelete) { Text("삭제") }
            }
        }
    }
}

/** Decoded off the main thread. The space is reserved from the image header, so rows do not jump while scrolling. */
@Composable
private fun Thumbnail(id: UUID, bytes: ByteArray, onOpen: () -> Unit) {
    val ratio = remember(id) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) (bounds.outWidth.toFloat() / bounds.outHeight).coerceIn(0.4f, 2f) else 1f
    }
    val image by produceState(thumbnails.get(id), id) {
        if (value == null) value = withContext(Dispatchers.Default) {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }?.also { thumbnails.put(id, it) }
    }
    Box(Modifier.height(96.dp).aspectRatio(ratio).clip(RoundedCornerShape(12.dp)).background(BridgeMintWash)
        .clickable(role = Role.Button, onClickLabel = "이미지 크게 보기", onClick = onOpen)) {
        image?.let { Image(it, "공유 이미지 미리보기", Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}
private val thumbnails = LruCache<UUID, ImageBitmap>(48)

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
                        else -> Text("이미지를 열 수 없어요. 보관 기간이 지났거나 삭제됐을 수 있어요.", Modifier.padding(24.dp))
                    }
                }
            }
        }
    }
}
