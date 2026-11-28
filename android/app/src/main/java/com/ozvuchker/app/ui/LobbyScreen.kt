package com.ozvuchker.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ozvuchker.app.AppViewModel
import com.ozvuchker.app.data.Room

@Composable
fun LobbyScreen(vm: AppViewModel, room: Room) {
    val upload by vm.uploadProgress.collectAsState()
    val health by vm.health.collectAsState()
    val busy by vm.busy.collectAsState()

    LaunchedEffect(Unit) { if (vm.health.value == null) vm.checkServer() }

    val galleryPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.uploadVideo(uri)
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.uploadVideo(uri)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Panel {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Код комнаты", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(room.code, fontSize = 52.sp, fontWeight = FontWeight.Black, letterSpacing = 8.sp, color = Accent)
                Text("Скажи его друзьям — или нажми «поделиться» сверху", style = MaterialTheme.typography.bodySmall)
            }
        }

        room.error?.let { error ->
            Panel(color = RecordRed.copy(alpha = 0.2f)) { Text(error) }
        }

        SectionTitle("Игроки (${room.players.size})")
        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                room.players.forEachIndexed { index, player ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(playerColor(index), 12)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            player.name + if (player.id == room.me) " (ты)" else "",
                            modifier = Modifier.weight(1f),
                            fontWeight = if (player.id == room.me) FontWeight.Bold else FontWeight.Normal,
                        )
                        if (player.id == room.hostId) {
                            Icon(Icons.Default.Star, contentDescription = "Хост", tint = Accent)
                        }
                    }
                }
            }
        }

        if (room.isHost) {
            SectionTitle("Видео")
            LanguagePicker(vm.prefs.videoLanguage) { vm.prefs.videoLanguage = it }
            val progress = upload
            if (progress != null) {
                Panel {
                    Column {
                        Text("Загружаю видео на сервер…")
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text("${(progress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else {
                Button(
                    onClick = {
                        galleryPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) { Text("Выбрать видео из галереи") }
                SecondaryButton(
                    text = "Выбрать файл (mp4, mkv, mov…)",
                    onClick = { filePicker.launch(arrayOf("video/*")) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val maxMin = (health?.maxVideoSeconds ?: 600) / 60
            Text(
                "Лучше всего заходят сцены на 30 секунд – 2 минуты. Максимум $maxMin мин. " +
                    if (health?.voiceRemoval == false) "Сервер в лёгком режиме: голоса не вырезаются, а приглушаются." else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Panel {
                Text(
                    "Ждём, пока хост выберет видео…",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private val Languages = listOf("ru" to "Русский", "en" to "English", "" to "Авто")

/** На каком языке говорят в видео — так Whisper точнее найдёт реплики. */
@Composable
private fun LanguagePicker(initial: String, onChange: (String) -> Unit) {
    var selected by remember { mutableStateOf(initial) }
    Text("На каком языке говорят в видео:", style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Languages.forEach { (code, title) ->
            val active = selected == code
            Surface(
                shape = RoundedCornerShape(50),
                color = if (active) Accent else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (active) Color.Black else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.clickable { selected = code; onChange(code) },
            ) {
                Text(title, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            }
        }
    }
}

@Composable
fun ProcessingScreen(room: Room) {
    val p = room.processing
    BigCenterMessage(
        title = p?.message?.ifBlank { null } ?: "Готовлю видео",
        subtitle = "Сервер убирает голоса и ищет реплики. Минутный клип — несколько минут, зависит от мощности сервера.",
        progress = p?.progress?.toFloat()?.coerceIn(0f, 1f),
    )
}
