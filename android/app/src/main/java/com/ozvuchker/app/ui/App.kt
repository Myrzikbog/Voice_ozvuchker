@file:OptIn(ExperimentalMaterial3Api::class)

package com.ozvuchker.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ozvuchker.app.AppViewModel
import com.ozvuchker.app.data.Room
import com.ozvuchker.app.data.Status
import com.ozvuchker.app.media.Gallery
import kotlin.math.roundToInt

@Composable
fun App(vm: AppViewModel) {
    val session by vm.session.collectAsState()
    val room by vm.room.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var showSettings by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        vm.messages.collect { snackbar.showSnackbar(it) }
    }

    val current = room
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            CenterAlignedTopAppBar(
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    if (session == null) {
                        Text("Озвучкер", fontWeight = FontWeight.Black)
                    } else {
                        Text("Комната ${session?.code}", fontWeight = FontWeight.Bold)
                    }
                },
                navigationIcon = {
                    if (session != null) {
                        IconButton(onClick = { confirmLeave = true }) {
                            Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = "Выйти")
                        }
                    }
                },
                actions = {
                    if (session != null) {
                        IconButton(onClick = {
                            Gallery.shareText(context, "Го озвучивать кино! Скачай «Озвучкер» и заходи в комнату ${session?.code}")
                        }) { Icon(Icons.Default.Share, contentDescription = "Позвать друзей") }
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Настройки")
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                session == null -> HomeScreen(vm)
                current == null -> BigCenterMessage("Подключаюсь к комнате…")
                else -> RoomScreen(vm, current)
            }
        }
    }

    if (session != null) {
        BackHandler { confirmLeave = true }
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("Выйти из комнаты?") },
            text = { Text("Вернуться можно по тому же коду, но записи этого раунда на телефоне пропадут.") },
            confirmButton = {
                TextButton(onClick = { confirmLeave = false; vm.leaveRoom() }) { Text("Выйти") }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Остаться") } },
        )
    }

    if (showSettings) SettingsDialog(vm) { showSettings = false }
}

@Composable
fun RoomScreen(vm: AppViewModel, room: Room) {
    // Экран не гаснет, пока мы в комнате (запись, просмотр).
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    when (room.status) {
        Status.LOBBY -> LobbyScreen(vm, room)
        Status.PROCESSING -> ProcessingScreen(room)
        Status.MARKUP -> if (room.isHost) MarkupScreen(vm, room) else WaitMarkupScreen(vm, room)
        Status.RECORDING -> RecordScreen(vm, room)
        Status.RENDERING -> RenderingScreen(room)
        Status.DONE -> ResultScreen(vm, room)
        else -> BigCenterMessage("Обнови приложение", "Сервер прислал незнакомое состояние: ${room.status}")
    }
}

@Composable
fun HomeScreen(vm: AppViewModel) {
    var name by remember { mutableStateOf(vm.prefs.name) }
    var server by remember { mutableStateOf(vm.prefs.serverUrl) }
    var code by remember { mutableStateOf("") }
    val busy by vm.busy.collectAsState()
    val health by vm.health.collectAsState()

    LaunchedEffect(Unit) { if (server.isNotBlank()) vm.checkServer() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            "Озвучивайте сцены из фильмов с друзьями. Каждый пишет свои реплики у себя — никто не слышит других до премьеры.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(24); vm.prefs.name = name.trim() },
            label = { Text("Твоё имя") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
        )

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = server,
                    onValueChange = { server = it.trim(); vm.prefs.serverUrl = server },
                    label = { Text("Адрес сервера") },
                    placeholder = { Text("http://34.140.10.20") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val h = health
                    Text(
                        when {
                            h == null -> "Сервер не проверен"
                            h.voiceRemoval -> "✓ На связи · голоса убираются автоматически"
                            else -> "✓ На связи · лёгкий режим (оригинал приглушается)"
                        },
                        modifier = Modifier.weight(1f),
                        color = if (h == null) MaterialTheme.colorScheme.onSurfaceVariant else Good,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { vm.checkServer() }) { Text("Проверить") }
                }
            }
        }

        Button(
            onClick = { vm.createRoom(name.trim()) },
            enabled = !busy && name.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text("Создать комнату", fontSize = 17.sp) }

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.uppercase().filter { c -> c.isLetter() }.take(4) },
                label = { Text("Код комнаты") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
            )
            Spacer(Modifier.width(10.dp))
            Button(
                onClick = { vm.joinRoom(code, name.trim()) },
                enabled = !busy && name.isNotBlank() && code.length == 4,
                modifier = Modifier.height(56.dp),
            ) { Text("Войти") }
        }

        Spacer(Modifier.height(6.dp))
        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionTitle("Как играть")
                Text("1. Хост создаёт комнату и кидает код друзьям.")
                Text("2. Хост выбирает видео — сервер сам убирает голоса и находит реплики.")
                Text("3. Хост раздаёт реплики. Каждый в наушниках записывает свои: видно текст оригинала, но можно нести любую отсебятину.")
                Text("4. Когда все готовы — сервер собирает ролик, и вы смотрите премьеру одновременно.")
            }
        }
    }
}

@Composable
fun SettingsDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    var shift by remember { mutableFloatStateOf(vm.prefs.voiceShiftMs.toFloat()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Настройки") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Сдвиг голоса: ${shift.roundToInt()} мс", fontWeight = FontWeight.Bold)
                Text(
                    "Если в готовом ролике твой голос опаздывает — двигай влево, если спешит — вправо. " +
                        "С Bluetooth-наушниками часто нужно −100…−250 мс.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = shift,
                    onValueChange = { shift = (it / 10f).roundToInt() * 10f },
                    valueRange = -400f..400f,
                )
                TextButton(onClick = { shift = 0f }) { Text("Сбросить") }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                vm.prefs.voiceShiftMs = shift.roundToInt()
                onDismiss()
            }) { Text("Готово") }
        },
    )
}
