package com.ozvuchker.app.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ozvuchker.app.AppViewModel
import com.ozvuchker.app.DownloadState
import com.ozvuchker.app.data.Line
import com.ozvuchker.app.data.Room
import com.ozvuchker.app.media.PracticeTrack
import com.ozvuchker.app.media.awaitTracks
import com.ozvuchker.app.media.createPlayer
import com.ozvuchker.app.media.selectAudioTrack
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private fun Long.clampSafe(lo: Long, hi: Long): Long = if (hi < lo) lo else coerceIn(lo, hi)

/** Хост проверяет найденные реплики, правит их и раздаёт игрокам. */
@Composable
fun MarkupScreen(vm: AppViewModel, room: Room) {
    val practice by vm.practice.collectAsState()
    val draft by vm.draft.collectAsState()
    val busy by vm.busy.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val durationMs = room.video?.durationMs ?: 0L

    val file = (practice as? DownloadState.Ready)?.file
    val player = remember(file) { file?.let { createPlayer(context, it) } }
    DisposableEffect(player) { onDispose { player?.release() } }
    LaunchedEffect(player) {
        val p = player ?: return@LaunchedEffect
        p.awaitTracks()
        p.selectAudioTrack(PracticeTrack.ORIGINAL) // хосту нужно слышать оригинальные голоса
    }
    var position by remember { mutableLongStateOf(0L) }
    LaunchedEffect(player) {
        val p = player ?: return@LaunchedEffect
        while (isActive) {
            position = p.currentPosition
            delay(100)
        }
    }

    var editingId by remember { mutableStateOf<String?>(null) }
    var segmentJob by remember { mutableStateOf<Job?>(null) }

    fun playSegment(line: Line) {
        val p = player ?: return
        segmentJob?.cancel()
        segmentJob = scope.launch {
            p.seekTo((line.startMs - 300).coerceAtLeast(0L))
            p.play()
            delay(100)
            while (isActive && p.isPlaying && p.currentPosition < line.endMs + 300) delay(30)
            p.pause()
        }
    }

    Column(Modifier.fillMaxSize()) {
        VideoBox(aspectOf(room.video), Modifier.padding(horizontal = 12.dp)) {
            if (player != null) {
                VideoSurface(player, Modifier.fillMaxSize(), controls = true)
            } else {
                DownloadPlaceholder(practice, "Скачиваю видео", vm::retryDownloads)
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(formatTime(position), fontWeight = FontWeight.Bold, modifier = Modifier.width(64.dp))
            OutlinedButton(
                onClick = {
                    val start = position.clampSafe(0L, (durationMs - 300).coerceAtLeast(0L))
                    val line = Line(vm.newLineId(), start, (start + 2000).coerceAtMost(durationMs), "", null)
                    vm.editDraft { it + line }
                    editingId = line.id
                },
                enabled = player != null,
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Text("Реплика здесь")
            }
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = {
                    val players = room.players
                    if (players.isNotEmpty()) {
                        vm.editDraft { list -> list.mapIndexed { i, l -> l.copy(playerId = players[i % players.size].id) } }
                    }
                },
                enabled = draft.isNotEmpty(),
            ) { Text("Раздать по кругу") }
        }

        if (draft.isEmpty()) {
            Panel(Modifier.padding(horizontal = 12.dp)) {
                Text(
                    if (room.video?.linesDetected == false) {
                        "Реплики автоматически не нашлись. Включи видео, останови в начале фразы и нажми «Реплика здесь»."
                    } else {
                        "Реплик нет. Добавь их кнопкой «Реплика здесь»."
                    },
                )
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(draft, key = { _, line -> line.id }) { index, line ->
                LineRow(
                    index = index,
                    line = line,
                    room = room,
                    editable = true,
                    highlight = line.startMs <= position && position <= line.endMs,
                    onPlay = { playSegment(line) },
                    onEdit = { player?.pause(); editingId = line.id },
                    onAssign = { pid -> vm.editDraft { list -> list.map { if (it.id == line.id) it.copy(playerId = pid) else it } } },
                )
            }
        }

        val assigned = draft.count { it.playerId != null }
        Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Реплик: ${draft.size}\nРоздано: $assigned",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = { vm.startRecording() }, enabled = !busy && assigned > 0) {
                    Text("Начать запись")
                }
            }
        }
    }

    val editing = draft.firstOrNull { it.id == editingId }
    if (editing != null) {
        LineEditDialog(
            line = editing,
            durationMs = durationMs,
            currentPosition = { player?.currentPosition ?: 0L },
            onSave = { updated ->
                vm.editDraft { list -> list.map { if (it.id == updated.id) updated else it } }
                editingId = null
            },
            onDelete = {
                vm.editDraft { list -> list.filterNot { it.id == editing.id } }
                editingId = null
            },
            onDismiss = { editingId = null },
        )
    }
}

/** Остальные ждут, пока хост раздаст реплики, и заранее качают видео. */
@Composable
fun WaitMarkupScreen(vm: AppViewModel, room: Room) {
    val practice by vm.practice.collectAsState()
    val mine = room.linesOf(room.me)
    Column(Modifier.fillMaxSize()) {
        Panel(Modifier.padding(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionTitle("Хост раздаёт реплики…")
                Text(
                    when (val p = practice) {
                        is DownloadState.Ready -> "Видео скачано ✓"
                        is DownloadState.Loading -> "Скачиваю видео: ${(p.progress * 100).toInt()}%"
                        is DownloadState.Failed -> "Видео не скачалось: ${p.message}"
                        DownloadState.None -> "Готовлюсь скачать видео…"
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (practice is DownloadState.Failed) TextButton(onClick = vm::retryDownloads) { Text("Скачать ещё раз") }
                Text("Твоих реплик пока: ${mine.size}", fontWeight = FontWeight.Bold)
            }
        }
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(room.lines, key = { _, line -> line.id }) { index, line ->
                LineRow(
                    index = index,
                    line = line,
                    room = room,
                    editable = false,
                    highlight = line.playerId == room.me,
                    onPlay = {},
                    onEdit = {},
                    onAssign = {},
                )
            }
        }
    }
}

@Composable
fun LineRow(
    index: Int,
    line: Line,
    room: Room,
    editable: Boolean,
    highlight: Boolean,
    onPlay: () -> Unit,
    onEdit: () -> Unit,
    onAssign: (String?) -> Unit,
) {
    Panel(color = if (highlight) Accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "#${index + 1}  ${formatTime(line.startMs)} – ${formatTime(line.endMs)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (editable) {
                    IconButton(onClick = onPlay, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Проиграть")
                    }
                    IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Edit, contentDescription = "Изменить")
                    }
                }
            }
            Text(
                line.text.ifBlank { "(без текста)" },
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = if (editable) Modifier.clickable(onClick = onEdit) else Modifier,
            )
            PlayerPicker(room, line.playerId, editable, onAssign)
        }
    }
}

@Composable
fun PlayerPicker(room: Room, playerId: String?, editable: Boolean, onAssign: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val index = room.players.indexOfFirst { it.id == playerId }
    val name = room.players.getOrNull(index)?.name
    Box {
        Surface(
            shape = RoundedCornerShape(50),
            color = if (index >= 0) playerColor(index).copy(alpha = 0.22f) else MaterialTheme.colorScheme.background,
            modifier = if (editable) Modifier.clickable { open = true } else Modifier,
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Dot(playerColor(index))
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        name == null -> "Никто — останется оригинал"
                        playerId == room.me -> "$name (ты)"
                        else -> name
                    },
                    fontSize = 14.sp,
                )
                if (editable) Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            room.players.forEachIndexed { i, p ->
                DropdownMenuItem(
                    text = { Text(p.name) },
                    leadingIcon = { Dot(playerColor(i), 12) },
                    onClick = { open = false; onAssign(p.id) },
                )
            }
            DropdownMenuItem(
                text = { Text("Никто — оставить оригинал") },
                leadingIcon = { Dot(playerColor(-1), 12) },
                onClick = { open = false; onAssign(null) },
            )
        }
    }
}

@Composable
fun LineEditDialog(
    line: Line,
    durationMs: Long,
    currentPosition: () -> Long,
    onSave: (Line) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember(line.id) { mutableStateOf(line.text) }
    var start by remember(line.id) { mutableLongStateOf(line.startMs) }
    var end by remember(line.id) { mutableLongStateOf(line.endMs) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Реплика") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LineEditorFields(
                    text = text,
                    onText = { text = it },
                    start = start,
                    end = end,
                    durationMs = durationMs,
                    currentPosition = currentPosition,
                    onStart = { start = it },
                    onEnd = { end = it },
                    onDelete = onDelete,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(line.copy(text = text.trim(), startMs = start, endMs = end)) }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

/** Поля редактора реплики. Время уже ограничено: начало ≥ 0, длина ≥ 0.3 с, конец ≤ длины видео. */
@Composable
fun LineEditorFields(
    text: String,
    onText: (String) -> Unit,
    start: Long,
    end: Long,
    durationMs: Long,
    currentPosition: () -> Long,
    onStart: (Long) -> Unit,
    onEnd: (Long) -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { onText(it.take(500)) },
            label = { Text("Текст оригинала (подсказка)") },
            modifier = Modifier.fillMaxWidth(),
        )
        TimeAdjuster("Начало", start, currentPosition) { onStart(it.clampSafe(0L, end - 300)) }
        TimeAdjuster("Конец", end, currentPosition) { onEnd(it.clampSafe(start + 300, durationMs)) }
        Text(
            "Длина: ${"%.1f".format((end - start) / 1000.0)} с",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onDelete, colors = ButtonDefaults.textButtonColors(contentColor = RecordRed)) {
            Text("Удалить реплику")
        }
    }
}

@Composable
private fun TimeAdjuster(label: String, value: Long, currentPosition: () -> Long, onChange: (Long) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("$label: ${formatTime(value)}", fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(-500L to "−0.5", -100L to "−0.1", 100L to "+0.1", 500L to "+0.5").forEach { (delta, title) ->
                OutlinedButton(
                    onClick = { onChange(value + delta) },
                    modifier = Modifier.weight(1f).height(36.dp),
                    contentPadding = PaddingValues(0.dp),
                ) { Text(title, fontSize = 13.sp) }
            }
        }
        TextButton(onClick = { onChange(currentPosition()) }, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text("= текущий момент видео (${formatTime(currentPosition())})")
        }
        Spacer(Modifier.height(2.dp))
    }
}
