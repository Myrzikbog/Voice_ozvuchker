package com.ozvuchker.app.media

import android.content.Context
import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.ozvuchker.app.data.Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class DubPhase { Idle, Preparing, Recording, Saving, PreviewOriginal, PreviewMine }

data class RecordedTake(val file: File, val offsetMs: Long, val durationMs: Long)

/**
 * Плеер + микрофон для экрана записи.
 * Все методы вызываются с главного потока; состояние читается из Compose.
 */
class DubController(
    context: Context,
    file: File,
    private val voicesRemoved: Boolean,
    private val durationMs: Long,
) {
    val player: ExoPlayer = createPlayer(context, file)
    private val recorder = MicRecorder()

    var phase by mutableStateOf(DubPhase.Idle)
        private set
    var activeLineId by mutableStateOf<String?>(null)
        private set
    var position by mutableLongStateOf(0L)
        private set
    var micLevel by mutableFloatStateOf(0f)
        private set

    @Volatile private var stopRequested = false
    private var job: Job? = null

    val busy: Boolean get() = phase != DubPhase.Idle

    fun stop() {
        stopRequested = true
    }

    fun release() {
        job?.cancel()
        recorder.abort()
        player.release()
    }

    private fun duckFor(line: Line, pos: Long): Float =
        if (!voicesRemoved && pos in (line.startMs - 100)..(line.endMs + 200)) DUCK_VOLUME else 1f

    /**
     * Записать реплику: видео стартует за пару секунд до неё (отсчёт 3-2-1),
     * микрофон пишет до конца реплики плюс небольшой запас — можно договорить.
     */
    fun record(
        scope: CoroutineScope,
        line: Line,
        withBackground: Boolean,
        shiftMs: Int,
        outFile: File,
        onDone: (RecordedTake) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (busy) return
        job = scope.launch {
            stopRequested = false
            activeLineId = line.id
            phase = DubPhase.Preparing
            try {
                val windowStart = (line.startMs - PREROLL_MS).coerceAtLeast(0L)
                val stopAt = (line.endMs + TAIL_MS).coerceAtMost(durationMs)
                player.pause()
                player.awaitTracks()
                player.selectAudioTrack(PracticeTrack.BACKGROUND)
                player.volume = if (withBackground) 1f else 0f
                player.seekTo(windowStart)
                player.awaitReady()
                position = windowStart

                recorder.start()
                delay(150)
                player.play()
                phase = DubPhase.Recording

                val clock = ClockFit()
                var lastPos = windowStart
                while (isActive) {
                    val now = System.nanoTime()
                    val pos = player.currentPosition
                    if (player.isPlaying && pos > windowStart + 120) clock.add(pos, now)
                    position = pos
                    lastPos = pos
                    micLevel = recorder.level
                    if (withBackground) player.volume = duckFor(line, pos)
                    if (pos >= stopAt || stopRequested || player.playbackState == Player.STATE_ENDED) break
                    delay(15)
                }
                player.pause()
                phase = DubPhase.Saving
                val pcm = recorder.stop()
                micLevel = 0f

                val offset = clock.offsetMs()
                if (offset == null || clock.size < 5 || recorder.frame0Nanos == 0L) {
                    onError("Запись прервалась слишком рано — попробуй ещё раз")
                    return@launch
                }
                val micStart = TakeMath.micStartVideoMs(recorder.frame0Nanos, offset)
                val cut = TakeMath.cut(
                    micStartMs = micStart,
                    windowStartMs = (line.startMs - LEAD_MS).coerceAtLeast(0L),
                    windowEndMs = minOf(stopAt, lastPos),
                    sampleRate = recorder.sampleRate,
                    totalSamples = pcm.size,
                )
                if (cut.isEmpty || cut.durationMs < 250) {
                    onError("Запись получилась пустой — нажми «Запись» и дождись отсчёта")
                    return@launch
                }
                withContext(Dispatchers.IO) { Wav.write(outFile, pcm, cut.from, cut.to, recorder.sampleRate) }
                onDone(RecordedTake(outFile, cut.offsetMs + shiftMs, cut.durationMs))
            } catch (e: CancellationException) {
                recorder.abort()
                throw e
            } catch (e: Exception) {
                recorder.abort()
                onError(e.message ?: "Не получилось записать")
            } finally {
                player.pause()
                player.volume = 1f
                phase = DubPhase.Idle
                activeLineId = null
                micLevel = 0f
            }
        }
    }

    /** Послушать, как это звучит в оригинале. */
    fun previewOriginal(scope: CoroutineScope, line: Line) {
        if (busy) return
        job = scope.launch {
            stopRequested = false
            activeLineId = line.id
            phase = DubPhase.PreviewOriginal
            try {
                player.pause()
                player.awaitTracks()
                player.selectAudioTrack(PracticeTrack.ORIGINAL)
                player.volume = 1f
                player.seekTo((line.startMs - 800).coerceAtLeast(0L))
                player.awaitReady()
                player.play()
                val end = (line.endMs + 600).coerceAtMost(durationMs)
                while (isActive) {
                    val pos = player.currentPosition
                    position = pos
                    if (pos >= end || stopRequested || player.playbackState == Player.STATE_ENDED) break
                    delay(30)
                }
            } finally {
                player.pause()
                player.selectAudioTrack(PracticeTrack.BACKGROUND)
                phase = DubPhase.Idle
                activeLineId = null
            }
        }
    }

    /** Послушать свою запись поверх видео (примерно синхронно — для проверки). */
    fun previewMine(scope: CoroutineScope, line: Line, take: RecordedTake, onError: (String) -> Unit) {
        if (busy) return
        job = scope.launch {
            stopRequested = false
            activeLineId = line.id
            phase = DubPhase.PreviewMine
            val voice = MediaPlayer()
            try {
                voice.setDataSource(take.file.absolutePath)
                withContext(Dispatchers.IO) { voice.prepare() }
                player.pause()
                player.awaitTracks()
                player.selectAudioTrack(PracticeTrack.BACKGROUND)
                player.volume = 1f
                player.seekTo((take.offsetMs - 1000).coerceAtLeast(0L))
                player.awaitReady()
                player.play()
                var started = false
                val end = (take.offsetMs + take.durationMs + 400).coerceAtMost(durationMs)
                while (isActive) {
                    val pos = player.currentPosition
                    position = pos
                    player.volume = duckFor(line, pos)
                    if (!started && pos >= take.offsetMs) {
                        voice.start()
                        started = true
                    }
                    if (pos >= end || stopRequested || player.playbackState == Player.STATE_ENDED) break
                    delay(10)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError("Не получилось проиграть запись")
            } finally {
                voice.release()
                player.pause()
                player.volume = 1f
                phase = DubPhase.Idle
                activeLineId = null
            }
        }
    }

    companion object {
        /** Сколько видео показываем до реплики (отсчёт). */
        const val PREROLL_MS = 3000L
        /** Сколько пишем после конца реплики, чтобы можно было договорить. */
        const val TAIL_MS = 1500L
        /** Сколько оставляем до начала реплики (если начнёшь чуть раньше). */
        const val LEAD_MS = 400L
        /** Громкость оригинала во время реплики, если голоса не удалось убрать. */
        const val DUCK_VOLUME = 0.12f
    }
}
