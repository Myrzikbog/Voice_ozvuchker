package com.ozvuchker.app.ui

import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.ozvuchker.app.DownloadState
import com.ozvuchker.app.data.VideoInfo
import java.util.Locale

val Accent = Color(0xFFFFB020)
val RecordRed = Color(0xFFFF4D5E)
val Good = Color(0xFF4CD787)

private val PlayerColors = listOf(
    Color(0xFF5AB2FF), Color(0xFFFF7AC6), Color(0xFF7CE08A), Color(0xFFFFB020),
    Color(0xFFB18CFF), Color(0xFF4FE3D6), Color(0xFFFF8A5B), Color(0xFFE0E36B),
)

fun playerColor(index: Int): Color = if (index < 0) Color.Gray else PlayerColors[index % PlayerColors.size]

@Composable
fun OzvuchkerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color(0xFF1B1200),
            secondary = Color(0xFF5AB2FF),
            background = Color(0xFF15121C),
            surface = Color(0xFF15121C),
            surfaceVariant = Color(0xFF241F2E),
            onSurface = Color(0xFFF2EEF8),
            onSurfaceVariant = Color(0xFFC3BCD0),
            error = RecordRed,
        ),
        content = content,
    )
}

fun formatTime(ms: Long): String {
    val safe = ms.coerceAtLeast(0)
    val minutes = safe / 60000
    val seconds = (safe % 60000) / 1000.0
    return String.format(Locale.US, "%d:%04.1f", minutes, seconds)
}

fun aspectOf(video: VideoInfo?): Float {
    if (video == null || video.width <= 0 || video.height <= 0) return 16f / 9f
    return (video.width.toFloat() / video.height).coerceIn(0.5f, 2.4f)
}

/** Видео на экране. */
@OptIn(UnstableApi::class)
@Composable
fun VideoSurface(player: Player, modifier: Modifier = Modifier, controls: Boolean = false) {
    AndroidView(
        modifier = modifier.background(Color.Black),
        factory = { context ->
            PlayerView(context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                useController = controls
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShutterBackgroundColor(android.graphics.Color.BLACK)
                setShowSubtitleButton(false)
                this.player = player
            }
        },
        update = { view ->
            if (view.player !== player) view.player = player
            view.useController = controls
        },
    )
}

@Composable
fun VideoBox(aspect: Float, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(aspect.coerceAtLeast(1.2f))
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** Состояние скачивания видео: прогресс, ошибка с кнопкой «ещё раз». */
@Composable
fun DownloadPlaceholder(state: DownloadState, label: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        when (state) {
            is DownloadState.Failed -> {
                Text(state.message, color = Color.White, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Button(onClick = onRetry) { Text("Ещё раз") }
            }
            is DownloadState.Loading -> {
                Text(label, color = Color.White)
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth(0.7f))
                Text("${(state.progress * 100).toInt()}%", color = Color.White.copy(alpha = 0.7f))
            }
            else -> CircularProgressIndicator()
        }
    }
}

@Composable
fun Panel(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.surfaceVariant, content: @Composable () -> Unit) {
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = color) {
        Box(Modifier.padding(14.dp)) { content() }
    }
}

@Composable
fun Dot(color: Color, size: Int = 10) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(color))
}

@Composable
fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
fun BigCenterMessage(title: String, subtitle: String? = null, progress: Float? = null, extra: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center, fontWeight = FontWeight.Bold)
        if (subtitle != null) {
            Spacer(Modifier.height(8.dp))
            Text(subtitle, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(20.dp))
        if (progress != null) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(0.8f))
            Spacer(Modifier.height(6.dp))
            Text("${(progress * 100).toInt()}%", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            CircularProgressIndicator()
        }
        Spacer(Modifier.height(20.dp))
        extra()
    }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled) { Text(text) }
}
