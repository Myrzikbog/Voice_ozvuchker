package com.ozvuchker.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ozvuchker.app.data.Api
import com.ozvuchker.app.data.ApiException
import com.ozvuchker.app.data.Health
import com.ozvuchker.app.data.Line
import com.ozvuchker.app.data.Prefs
import com.ozvuchker.app.data.Room
import com.ozvuchker.app.data.Session
import com.ozvuchker.app.data.Status
import com.ozvuchker.app.media.Gallery
import com.ozvuchker.app.media.RecordedTake
import com.ozvuchker.app.media.UriRequestBody
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

sealed interface DownloadState {
    data object None : DownloadState
    data class Loading(val progress: Float) : DownloadState
    data class Ready(val file: File) : DownloadState
    data class Failed(val message: String) : DownloadState
}

data class LocalTake(
    val lineId: String,
    val take: RecordedTake,
    val uploading: Boolean = false,
    val error: String? = null,
)

class AppViewModel(app: Application) : AndroidViewModel(app) {

    val prefs = Prefs(app)
    private val api = Api { prefs.serverUrl }

    private val mediaDir = File(app.filesDir, "media").apply { mkdirs() }
    private val takesDir = File(app.filesDir, "takes").apply { mkdirs() }

    private val _session = MutableStateFlow(prefs.loadSession())
    val session: StateFlow<Session?> = _session

    private val _room = MutableStateFlow<Room?>(null)
    val room: StateFlow<Room?> = _room

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _uploadProgress = MutableStateFlow<Float?>(null)
    val uploadProgress: StateFlow<Float?> = _uploadProgress

    private val _health = MutableStateFlow<Health?>(null)
    val health: StateFlow<Health?> = _health

    private val _practice = MutableStateFlow<DownloadState>(DownloadState.None)
    val practice: StateFlow<DownloadState> = _practice

    private val _final = MutableStateFlow<DownloadState>(DownloadState.None)
    val finalVideo: StateFlow<DownloadState> = _final

    private val _localTakes = MutableStateFlow<Map<String, LocalTake>>(emptyMap())
    val localTakes: StateFlow<Map<String, LocalTake>> = _localTakes

    private val _draft = MutableStateFlow<List<Line>>(emptyList())
    val draft: StateFlow<List<Line>> = _draft

    /** serverTime = System.currentTimeMillis() + clockOffsetMs */
    @Volatile var clockOffsetMs: Long = 0L
        private set

    private var pollJob: Job? = null
    private var saveJob: Job? = null
    private var draftDirty = false
    private var draftRound = -1
    private var takesKey: String? = null
    private var practiceKey: String? = null
    private var finalKey: String? = null
    private var clockRound = -1

    init {
        if (_session.value != null) startPolling()
    }

    private fun message(text: String) {
        _messages.tryEmit(text)
    }

    // --- сессия ------------------------------------------------------------------

    fun checkServer(onResult: (Health?) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val h = api.health()
                _health.value = h
                onResult(h)
            } catch (e: ApiException) {
                _health.value = null
                message(e.message ?: "Сервер недоступен")
                onResult(null)
            }
        }
    }

    fun createRoom(name: String) = enter { api.createRoom(name) }

    fun joinRoom(code: String, name: String) {
        if (code.trim().length != 4) {
            message("Код комнаты — 4 буквы")
            return
        }
        enter { api.joinRoom(code, name) }
    }

    private fun enter(call: suspend () -> com.ozvuchker.app.data.JoinResponse) {
        if (prefs.name.isBlank()) {
            message("Сначала напиши своё имя")
            return
        }
        viewModelScope.launch {
            _busy.value = true
            try {
                val resp = call()
                val s = Session(resp.code, resp.playerId, resp.token)
                prefs.saveSession(s)
                resetLocalState()
                _session.value = s
                onRoom(resp.room)
                startPolling()
                if (_health.value == null) checkServer()
            } catch (e: ApiException) {
                message(e.message ?: "Ошибка")
            } finally {
                _busy.value = false
            }
        }
    }

    fun leaveRoom() {
        val s = _session.value
        pollJob?.cancel()
        _session.value = null
        prefs.saveSession(null)
        _room.value = null
        resetLocalState()
        if (s != null) {
            viewModelScope.launch {
                try { api.leave(s.code, s.token) } catch (_: ApiException) {}
            }
        }
    }

    private fun resetLocalState() {
        _practice.value = DownloadState.None
        _final.value = DownloadState.None
        _localTakes.value = emptyMap()
        _draft.value = emptyList()
        _uploadProgress.value = null
        draftDirty = false
        draftRound = -1
        takesKey = null
        practiceKey = null
        finalKey = null
        clockRound = -1
        saveJob?.cancel()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            var failures = 0
            while (isActive) {
                val s = _session.value ?: break
                try {
                    onRoom(api.room(s.code, s.token))
                    failures = 0
                } catch (e: ApiException) {
                    if (e.code == 404 || e.code == 401) {
                        message(e.message ?: "Комната закрыта")
                        leaveRoom()
                        break
                    }
                    failures++
                    if (failures == 3) message(e.message ?: "Нет связи с сервером")
                }
                val status = _room.value?.status
                delay(if (status == Status.PROCESSING || status == Status.RENDERING) 1000 else 1500)
            }
        }
    }

    fun refresh() {
        val s = _session.value ?: return
        viewModelScope.launch {
            try { onRoom(api.room(s.code, s.token)) } catch (e: ApiException) { message(e.message ?: "Ошибка") }
        }
    }

    private fun onRoom(r: Room) {
        val s = _session.value ?: return
        if (r.code != s.code) return
        _room.value = r

        // Черновик разметки синхронизируем с сервером, если хост сейчас ничего не правит.
        if (draftRound != r.round || !draftDirty) {
            if (draftRound != r.round) draftDirty = false
            _draft.value = r.lines
            draftRound = r.round
        }

        // Новый раунд — старые локальные записи больше не нужны.
        val key = "${r.code}_${r.round}"
        if (takesKey != key) {
            takesKey = key
            _localTakes.value = emptyMap()
            takesDir.listFiles()?.forEach { if (!it.name.startsWith(key + "_")) it.delete() }
        }

        val video = r.video
        if (video != null && (r.status == Status.MARKUP || r.status == Status.RECORDING)) {
            ensureDownload(isFinal = false, code = r.code, version = video.practiceVersion)
        }
        val result = r.result
        if (r.status == Status.DONE && result != null) {
            ensureDownload(isFinal = true, code = r.code, version = result.version)
            if (clockRound != r.round) {
                clockRound = r.round
                syncClock()
            }
        }
    }

    // --- загрузки ----------------------------------------------------------------

    private fun ensureDownload(isFinal: Boolean, code: String, version: Long) {
        val prefix = if (isFinal) "final" else "practice"
        val key = "${prefix}_${code}_$version"
        if ((if (isFinal) finalKey else practiceKey) == key) return
        if (isFinal) finalKey = key else practiceKey = key
        val state = if (isFinal) _final else _practice
        val file = File(mediaDir, "$key.mp4")
        mediaDir.listFiles()?.forEach { if (it.name.startsWith(prefix + "_") && it.name != file.name) it.delete() }
        if (file.exists() && file.length() > 0) {
            state.value = DownloadState.Ready(file)
            return
        }
        val s = _session.value ?: return
        viewModelScope.launch {
            state.value = DownloadState.Loading(0f)
            try {
                api.download(s.code, s.token, if (isFinal) "final.mp4" else "practice.mp4", file) { p ->
                    state.value = DownloadState.Loading(p)
                }
                state.value = DownloadState.Ready(file)
            } catch (e: ApiException) {
                state.value = DownloadState.Failed(e.message ?: "Ошибка загрузки")
            }
        }
    }

    fun retryDownloads() {
        practiceKey = null
        finalKey = null
        _room.value?.let { onRoom(it) }
    }

    private fun syncClock() {
        viewModelScope.launch {
            var bestRtt = Long.MAX_VALUE
            repeat(5) {
                try {
                    val t0 = System.currentTimeMillis()
                    val server = api.serverTime()
                    val t1 = System.currentTimeMillis()
                    val rtt = t1 - t0
                    if (rtt < bestRtt) {
                        bestRtt = rtt
                        clockOffsetMs = server + rtt / 2 - t1
                    }
                } catch (_: ApiException) {
                }
            }
        }
    }

    // --- действия в комнате -------------------------------------------------------

    private fun act(block: suspend (Session) -> Room) {
        val s = _session.value ?: return
        viewModelScope.launch {
            _busy.value = true
            try {
                onRoom(block(s))
            } catch (e: ApiException) {
                message(e.message ?: "Ошибка")
            } finally {
                _busy.value = false
            }
        }
    }

    fun uploadVideo(uri: Uri) {
        val s = _session.value ?: return
        val context = getApplication<Application>()
        viewModelScope.launch {
            _uploadProgress.value = 0f
            try {
                val size = Gallery.fileSize(context, uri)
                val maxMb = _health.value?.maxUploadMb ?: 500
                if (size > maxMb * 1024L * 1024L) {
                    message("Файл больше $maxMb МБ — обрежь видео")
                    return@launch
                }
                val body = UriRequestBody(context, uri, size) { p -> _uploadProgress.value = p }
                onRoom(api.uploadVideo(s.code, s.token, body, prefs.videoLanguage.ifBlank { null }))
            } catch (e: ApiException) {
                message(e.message ?: "Не получилось загрузить видео")
            } catch (e: Exception) {
                message("Не получилось прочитать файл")
            } finally {
                _uploadProgress.value = null
            }
        }
    }

    // Разметка (только хост)

    fun newLineId(): String = "c" + UUID.randomUUID().toString().replace("-", "").take(10)

    fun editDraft(transform: (List<Line>) -> List<Line>) {
        _draft.value = transform(_draft.value).sortedBy { it.startMs }
        draftDirty = true
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(700)
            saveDraftNow()
        }
    }

    private suspend fun saveDraftNow(): Boolean {
        val s = _session.value ?: return false
        val sent = _draft.value
        return try {
            val r = api.putLines(s.code, s.token, sent)
            if (_draft.value == sent) draftDirty = false
            onRoom(r)
            true
        } catch (e: ApiException) {
            message(e.message ?: "Не получилось сохранить разметку")
            false
        }
    }

    fun startRecording() {
        val s = _session.value ?: return
        saveJob?.cancel()
        viewModelScope.launch {
            _busy.value = true
            try {
                if (draftDirty && !saveDraftNow()) return@launch
                onRoom(api.startRecording(s.code, s.token))
            } catch (e: ApiException) {
                message(e.message ?: "Ошибка")
            } finally {
                _busy.value = false
            }
        }
    }

    fun backToMarkup() = act { api.backToMarkup(it.code, it.token) }

    // Запись

    fun takeFile(lineId: String): File {
        val key = takesKey ?: "x"
        return File(takesDir, "${key}_${lineId}_${System.currentTimeMillis()}.wav")
    }

    fun onTakeRecorded(lineId: String, take: RecordedTake) {
        _localTakes.value[lineId]?.take?.file?.let { if (it != take.file) it.delete() }
        _localTakes.update { it + (lineId to LocalTake(lineId, take, uploading = true)) }
        uploadTake(lineId)
    }

    fun uploadTake(lineId: String) {
        val s = _session.value ?: return
        val local = _localTakes.value[lineId] ?: return
        _localTakes.update { it + (lineId to local.copy(uploading = true, error = null)) }
        viewModelScope.launch {
            try {
                val r = api.uploadTake(s.code, s.token, lineId, local.take.file, local.take.offsetMs)
                _localTakes.update { map -> map[lineId]?.let { map + (lineId to it.copy(uploading = false)) } ?: map }
                onRoom(r)
            } catch (e: ApiException) {
                _localTakes.update { map ->
                    map[lineId]?.let { map + (lineId to it.copy(uploading = false, error = e.message)) } ?: map
                }
                message(e.message ?: "Запись не отправилась")
            }
        }
    }

    fun setReady(ready: Boolean) = act { api.setReady(it.code, it.token, ready) }

    fun forceRender() = act { api.forceRender(it.code, it.token) }

    // Результат

    fun premiere() = act { api.premiere(it.code, it.token) }

    fun newRound(keepVideo: Boolean) = act { api.reset(it.code, it.token, keepVideo) }

    fun reportError(text: String) = message(text)
}
