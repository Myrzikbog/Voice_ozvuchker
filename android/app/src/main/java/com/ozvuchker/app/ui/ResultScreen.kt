package com.ozvuchker.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.ozvuchker.app.AppViewModel
import com.ozvuchker.app.DownloadState
import com.ozvuchker.app.data.Room
import com.ozvuchker.app.media.Gallery
import com.ozvuchker.app.media.awaitReady
import com.ozvuchker.app.media.createPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.ceil

@Composable
fun RenderingScreen(room: Room) {
    val p = room.processing
    BigCenterMessage(
        title = "Собираем вашу озвучку",
        subtitle = "Склеиваем голоса с видео. Ещё чуть-чуть — и премьера!",
        progress = p?.progress?.toFloat()?.coerceIn(0f, 1f),
    )
}

@Composable
fun ResultScreen(vm: AppViewModel, room: Room) {
    val final by vm.finalVideo.collectAsState()
    val busy by vm.busy.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val file = (final as? DownloadState.Ready)?.file
    val player = remember(file) { file?.let { createPlayer(context, it) } }
    DisposableEffect(player) { onDispose { player?.release() } }

    var countdown by remember { mutableStateOf<Int?>(null) }

    // Премьера: все стартуют в один момент по часам сервера.
    LaunchedEffect(room.premiereAt, player) {
        val p = player ?: return@LaunchedEffect
        val at = room.premiereAt ?: return@LaunchedEffect
        val localStart = at - vm.clockOffsetMs
        val duration = room.result?.durationMs ?: Long.MAX_VALUE
        if (System.currentTimeMillis() >= localStart) {
            val elapsed = System.currentTimeMillis() - localStart
            if (elapsed < duration - 1000) {
                p.seekTo(elapsed)
                p.play()
            }
            return@LaunchedEffect
        }
        p.pause()
        p.seekTo(0)
        p.awaitReady()
        try {
            while (true) {
                val left = localStart - System.currentTimeMillis()
                if (left <= 0) break
                countdown = ceil(left / 1000.0).toInt()
                delay(minOf(left, 40L))
            }
        } finally {
            countdown = null
        }
        p.play()
    }

    fun save(f: File) {
        scope.launch {
            val ok = Gallery.saveVideo(context, f, "ozvuchka_${room.code}_${System.currentTimeMillis() / 1000}.mp4")
            vm.reportError(if (ok) "Сохранено в «Фильмы/Ozvuchker»" else "Не получилось сохранить")
        }
    }

    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) file?.let { save(it) } else vm.reportError("Без разрешения не сохранить в галерею")
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        VideoBox(aspectOf(room.video), Modifier.padding(horizontal = 12.dp)) {
            if (player != null) {
                VideoSurface(player, Modifier.fillMaxSize(), controls = countdown == null)
                countdown?.let { left ->
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Премьера через", color = Color.White)
                            Text("$left", color = Accent, fontSize = 72.sp, fontWeight = FontWeight.Black)
                        }
                    }
                }
            } else {
                DownloadPlaceholder(final, "Скачиваю готовую озвучку", vm::retryDownloads)
            }
        }

        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Готово! 🎬", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black)
            Text(
                "Озвучено реплик: ${room.result?.takesUsed ?: 0}. Остальное — оригинал.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (room.isHost) {
                Button(
                    onClick = { vm.premiere() },
                    enabled = !busy && file != null && countdown == null,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) { Text("Премьера для всех", fontSize = 17.sp) }
            } else {
                Text(
                    "Хост может запустить премьеру — видео стартует у всех одновременно.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val f = file ?: return@OutlinedButton
                        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                            PackageManager.PERMISSION_GRANTED
                        if (Gallery.needsStoragePermission && !granted) {
                            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else {
                            save(f)
                        }
                    },
                    enabled = file != null,
                    modifier = Modifier.weight(1f),
                ) { Text("В галерею") }
                OutlinedButton(
                    onClick = { file?.let { Gallery.shareVideo(context, it) } },
                    enabled = file != null,
                    modifier = Modifier.weight(1f),
                ) { Text("Поделиться") }
            }

            if (room.isHost) {
                SectionTitle("Дальше")
                OutlinedButton(onClick = { vm.newRound(keepVideo = true) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Ещё раунд с этим видео (поменяться ролями)")
                }
                OutlinedButton(onClick = { vm.newRound(keepVideo = false) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Новое видео")
                }
            }
        }
    }
}
