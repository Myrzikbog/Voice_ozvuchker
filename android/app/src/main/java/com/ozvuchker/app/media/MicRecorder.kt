package com.ozvuchker.app.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.max

/**
 * Запись с микрофона в память (моно, 16 бит).
 * Помимо звука запоминает, в какой момент System.nanoTime() был записан нулевой сэмпл.
 */
class MicRecorder(val sampleRate: Int = SAMPLE_RATE) {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    private val lock = Any()
    private var buffer = ShortArray(sampleRate * 20)
    private var size = 0

    /** Момент записи нулевого сэмпла в часах System.nanoTime(). */
    @Volatile var frame0Nanos: Long = 0L
        private set

    /** Текущая громкость 0..1 для индикатора. */
    @Volatile var level: Float = 0f
        private set

    @SuppressLint("MissingPermission")
    fun start() {
        abort()
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) throw IllegalStateException("Микрофон не поддерживает запись")
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuffer * 2, sampleRate / 2),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("Микрофон занят другим приложением")
        }
        synchronized(lock) { size = 0 }
        frame0Nanos = 0L
        level = 0f
        rec.startRecording()
        record = rec
        running = true
        thread = Thread({ loop(rec) }, "mic").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun loop(rec: AudioRecord) {
        val chunk = ShortArray(1024)
        val ts = AudioTimestamp()
        var exactTimestamp = false
        var reads = 0
        while (running) {
            val n = rec.read(chunk, 0, chunk.size)
            if (n <= 0) continue
            val afterRead = System.nanoTime()
            val total: Int
            synchronized(lock) {
                if (size + n > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + n))
                System.arraycopy(chunk, 0, buffer, size, n)
                size += n
                total = size
            }
            reads++
            if (!exactTimestamp) {
                // Точное время от системы, если устройство его даёт…
                if (reads >= 3 && rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    frame0Nanos = ts.nanoTime - ts.framePosition * 1_000_000_000L / sampleRate
                    exactTimestamp = true
                } else if (frame0Nanos == 0L || reads < 3) {
                    // …иначе оценка: момент чтения минус длительность уже записанного.
                    frame0Nanos = afterRead - total.toLong() * 1_000_000_000L / sampleRate
                }
            }
            var peak = 0
            for (i in 0 until n) peak = max(peak, abs(chunk[i].toInt()))
            level = peak / 32768f
        }
    }

    /** Остановить и вернуть записанное. */
    fun stop(): ShortArray {
        running = false
        thread?.join(1500)
        thread = null
        record?.let {
            try { it.stop() } catch (_: IllegalStateException) {}
            it.release()
        }
        record = null
        level = 0f
        synchronized(lock) { return buffer.copyOf(size) }
    }

    /** Остановить и выбросить запись. */
    fun abort() {
        if (record != null || thread != null) stop()
    }

    companion object {
        const val SAMPLE_RATE = 44100
    }
}
