package com.ozvuchker.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.ozvuchker.app.AppViewModel
import com.ozvuchker.app.DownloadState
import com.ozvuchker.app.LocalTake
import com.ozvuchker.app.data.Line
import com.ozvuchker.app.data.Room
import com.ozvuchker.app.media.DubController
import com.ozvuchker.app.media.DubPhase
import com.ozvuchker.app.media.headphonesConnected
import kotlin.math.ceil

@Composable
fun RecordScreen(vm: AppViewModel, room: Room) {
    val practice by vm.practice.collectAsState()
    val localTakes by vm.localTakes.collectAsState()
    val busy by vm.busy.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val me = room.me
    val myLines = room.linesOf(me)
    val video = room.video

    var hasMic by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMic = granted
        if (!granted) vm.reportError("Без микрофона записать реплику не получится")
    }

    var showText by remember { mutableStateOf(vm.prefs.showText) }
    var withBackground by remember { mutableStateOf(headphonesConnected(context)) }

    val file = (practice as? DownloadState.Ready)?.file
    val controller = remember(file) {
        if (file != null && video != null) DubController(context, file, video.voicesRemoved, video.durationMs) else null
    }
    DisposableEffect(controller) { onDispose { controller?.release() } }

    fun startRecord(line: Line) {
        val c = controller ?: return
        if (!hasMic) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        c.record(
            scope = scope,
            line = line,
            withBackground = withBackground,
            shiftMs = vm.prefs.voiceShiftMs,
            outFile = vm.takeFile(line.id),
            onDone = { take -> vm.onTakeRecorded(line.id, take) },
            onError = { vm.reportError(it) },
        )
    }

    Column(Modifier.fillMaxSize()) {
        VideoBox(aspectOf(video), Modifier.padding(horizontal = 12.dp)) {
            if (controller != null) {
                VideoSurface(controller.player, Modifier.fillMaxSize(), controls = false)
                val active = myLines.firstOrNull { it.id == controller.activeLineId }
                if (active != null && controller.phase != DubPhase.Idle) {
                    DubOverlay(controller, active, showText)
                }
            } else {
                DownloadPlaceholder(practice, "Скачиваю видео", vm::retryDownloads)
            }
        }

        room.error?.let { error ->
            Panel(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp), color = RecordRed.copy(alpha = 0.2f)) { Text(error) }
        }

        if (myLines.isEmpty()) {
            Panel(Modifier.padding(12.dp)) {
                Text("В этом раунде у тебя нет реплик — жди премьеру 🍿", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Текст оригинала", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Switch(checked = showText, onCheckedChange = { showText = it; vm.prefs.showText = it })
                Spacer(Modifier.width(12.dp))
                Text("Фон в ушах", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
                Spacer(Modifier.width(6.dp))
                Switch(checked = withBackground, onCheckedChange = { withBackground = it })
            }
            if (!headphonesConnected(context)) {
                Text(
                    "Надень наушники — так микрофон не поймает звук видео.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Accent,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(myLines, key = { _, line -> line.id }) { index, line ->
                MyLineCard(
                    index = index,
                    total = myLines.size,
                    line = line,
                    showText = showText,
                    recordedOnServer = room.takes.containsKey(line.id),
                    local = localTakes[line.id],
                    controller = controller,
                    onRecord = { startRecord(line) },
                    onOriginal = { controller?.previewOriginal(scope, line) },
                    onMine = { take -> controller?.previewMine(scope, line, take) { vm.reportError(it) } },
                    onRetryUpload = { vm.uploadTake(line.id) },
                )
            }
            item { PlayersProgress(room) }
        }

        BottomBar(vm, room, myLines, busy)
    }
}

@Composable
private fun DubOverlay(controller: DubController, line: Line, showText: Boolean) {
    val pos = controller.position
    val phase = controller.phase
    Box(Modifier.fillMaxSize().padding(10.dp)) {
        if (phase == DubPhase.Recording || phase == DubPhase.Preparing) {
            val untilStart = line.startMs - pos
            val status = when {
                phase == DubPhase.Preparing -> "Готовлюсь…"
                untilStart > 0 -> ceil(untilStart / 1000.0).toInt().toString()
                pos <= line.endMs -> "● ГОВОРИ"
                else -> "● можно договорить"
            }
            Surface(
                color = if (untilStart > 0) Color.Black.copy(alpha = 0.55f) else RecordRed,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.align(Alignment.TopStart),
            ) {
                Text(
                    status,
                    color = Color.White,
                    fontWeight = FontWeight.Black,
                    fontSize = if (untilStart > 0) 28.sp else 16.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            // Индикатор микрофона
            LinearProgressIndicator(
                progress = { (controller.micLevel * 2f).coerceIn(0f, 1f) },
                modifier = Modifier.align(Alignment.TopEnd).width(70.dp).padding(top = 10.dp),
                color = Good,
            )
        } else {
            Surface(
                color = Color.Black.copy(alpha = 0.55f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.align(Alignment.TopStart),
            ) {
                Text(
                    if (phase == DubPhase.PreviewOriginal) "Оригинал" else if (phase == DubPhase.PreviewMine) "Твоя запись" else "Сохраняю…",
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        // Субтитры и полоска длины реплики
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (showText && line.text.isNotBlank()) {
                Text(
                    line.text,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                Spacer(Modifier.height(6.dp))
            }
            val progress = ((pos - line.startMs).toFloat() / line.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().height(6.dp),
                color = if (pos in line.startMs..line.endMs) RecordRed else Accent,
            )
        }
    }
}

@Composable
private fun MyLineCard(
    index: Int,
    total: Int,
    line: Line,
    showText: Boolean,
    recordedOnServer: Boolean,
    local: LocalTake?,
    controller: DubController?,
    onRecord: () -> Unit,
    onOriginal: () -> Unit,
    onMine: (com.ozvuchker.app.media.RecordedTake) -> Unit,
    onRetryUpload: () -> Unit,
) {
    val isActive = controller?.activeLineId == line.id
    val anyBusy = controller?.busy == true
    val color = when {
        isActive -> RecordRed.copy(alpha = 0.18f)
        recordedOnServer -> Good.copy(alpha = 0.12f)
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    Panel(color = color) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Реплика ${index + 1} из $total · ${formatTime(line.startMs)} · ${"%.1f".format(line.durationMs / 1000.0)} с",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                val status = when {
                    local?.uploading == true -> "отправляю…"
                    local?.error != null -> "не отправилось"
                    recordedOnServer -> "✓ записано"
                    else -> "не записано"
                }
                Text(
                    status,
                    style = MaterialTheme.typography.labelMedium,
                    color = when {
                        local?.error != null -> RecordRed
                        recordedOnServer -> Good
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (showText) {
                Text(line.text.ifBlank { "(без текста — импровизируй!)" }, fontSize = 16.sp)
            }
            if (local?.error != null) {
                TextButton(onClick = onRetryUpload) { Text("Отправить ещё раз") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isActive) {
                    Button(
                        onClick = { controller?.stop() },
                        colors = ButtonDefaults.buttonColors(containerColor = RecordRed, contentColor = Color.White),
                        modifier = Modifier.weight(1f),
                    ) { Text("■ Стоп") }
                } else {
                    OutlinedButton(
                        onClick = onOriginal,
                        enabled = controller != null && !anyBusy,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp),
                    ) { Text("▶ Оригинал", fontSize = 13.sp) }
                    Button(
                        onClick = onRecord,
                        enabled = controller != null && !anyBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = RecordRed, contentColor = Color.White),
                        modifier = Modifier.weight(1.2f),
                        contentPadding = PaddingValues(horizontal = 4.dp),
                    ) { Text(if (recordedOnServer || local != null) "● Перезаписать" else "● Запись", fontSize = 13.sp) }
                    OutlinedButton(
                        onClick = { local?.let { onMine(it.take) } },
                        enabled = controller != null && !anyBusy && local != null,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp),
                    ) { Text("▶ Моя", fontSize = 13.sp) }
                }
            }
        }
    }
}

@Composable
private fun PlayersProgress(room: Room) {
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle("Кто как")
            room.players.forEachIndexed { i, p ->
                val lines = room.linesOf(p.id).size
                val done = room.recordedCount(p.id)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(playerColor(i))
                    Spacer(Modifier.width(8.dp))
                    Text(p.name, modifier = Modifier.weight(1f))
                    Text(
                        when {
                            lines == 0 -> "без реплик"
                            p.ready -> "готов ✓"
                            else -> "$done / $lines"
                        },
                        color = if (p.ready) Good else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "Чужие записи никто не слышит до премьеры.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BottomBar(vm: AppViewModel, room: Room, myLines: List<Line>, busy: Boolean) {
    val me = room.player(room.me)
    val recorded = myLines.count { room.takes.containsKey(it.id) }
    var confirmRender by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (myLines.isNotEmpty()) {
                val ready = me?.ready == true
                Button(
                    onClick = { vm.setReady(!ready) },
                    enabled = !busy && (ready || recorded == myLines.size),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    colors = if (ready) ButtonDefaults.buttonColors(containerColor = Good, contentColor = Color.Black) else ButtonDefaults.buttonColors(),
                ) {
                    Text(
                        when {
                            ready -> "Готов ✓ (нажми, чтобы переписать)"
                            recorded == myLines.size -> "Я всё записал — готов!"
                            else -> "Записано $recorded из ${myLines.size}"
                        },
                    )
                }
            }
            if (room.isHost) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.backToMarkup() }, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text("К разметке", fontSize = 13.sp)
                    }
                    OutlinedButton(
                        onClick = { confirmRender = true },
                        enabled = !busy && room.takes.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    ) { Text("Собрать сейчас", fontSize = 13.sp) }
                }
            }
        }
    }
    if (confirmRender) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmRender = false },
            title = { Text("Собрать без остальных?") },
            text = { Text("Где реплики не записаны, останется оригинал.") },
            confirmButton = { TextButton(onClick = { confirmRender = false; vm.forceRender() }) { Text("Собрать") } },
            dismissButton = { TextButton(onClick = { confirmRender = false }) { Text("Подождать") } },
        )
    }
}
