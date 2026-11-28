package com.ozvuchker.app.media

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.roundToLong

/**
 * Синхронизация записи с видео.
 *
 * Пока идёт запись, мы много раз замеряем пару (позиция видео, System.nanoTime()).
 * Разница «позиция − время» постоянна, пока видео играет с обычной скоростью,
 * поэтому медиана этих разниц даёт надёжную связь часов телефона с таймлайном видео.
 * AudioRecord сообщает, в какой момент (в тех же часах) был записан нулевой сэмпл —
 * значит, мы знаем, какому месту видео соответствует начало записи.
 */
class ClockFit {
    private val samples = ArrayList<Double>()

    fun add(videoPositionMs: Long, nanoTime: Long) {
        samples += videoPositionMs - nanoTime / 1_000_000.0
    }

    val size: Int get() = samples.size

    /** videoMs = nanoTime/1e6 + offset. null, если замеров не было. */
    fun offsetMs(): Double? {
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }
}

data class Cut(val from: Int, val to: Int, val offsetMs: Long, val durationMs: Long) {
    val isEmpty: Boolean get() = to <= from
}

object TakeMath {
    /** Позиция видео (мс), которой соответствует первый сэмпл записи. */
    fun micStartVideoMs(frame0Nanos: Long, clockOffsetMs: Double): Double = frame0Nanos / 1_000_000.0 + clockOffsetMs

    /**
     * Какой кусок записи оставить, чтобы он покрывал окно [windowStartMs, windowEndMs] видео.
     * Возвращает индексы сэмплов и позицию начала куска на таймлайне видео.
     */
    fun cut(micStartMs: Double, windowStartMs: Long, windowEndMs: Long, sampleRate: Int, totalSamples: Int): Cut {
        fun index(videoMs: Double): Int {
            val i = ((videoMs - micStartMs) * sampleRate / 1000.0).roundToLong()
            return i.coerceIn(0L, totalSamples.toLong()).toInt()
        }
        val from = index(windowStartMs.toDouble())
        val to = maxOf(from, index(windowEndMs.toDouble()))
        val offset = (micStartMs + from * 1000.0 / sampleRate).roundToLong()
        val duration = ((to - from) * 1000L) / sampleRate
        return Cut(from, to, offset, duration)
    }
}

/** Запись моно WAV 16 бит. */
object Wav {
    fun write(file: File, pcm: ShortArray, from: Int, to: Int, sampleRate: Int) {
        val count = (to - from).coerceAtLeast(0)
        val dataBytes = count * 2
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            raf.write(header(dataBytes, sampleRate))
            val buffer = ByteArray(8192)
            var pos = from
            while (pos < to) {
                val n = minOf((buffer.size / 2), to - pos)
                for (i in 0 until n) {
                    val s = pcm[pos + i].toInt()
                    buffer[i * 2] = (s and 0xff).toByte()
                    buffer[i * 2 + 1] = ((s shr 8) and 0xff).toByte()
                }
                raf.write(buffer, 0, n * 2)
                pos += n
            }
        }
    }

    fun header(dataBytes: Int, sampleRate: Int, channels: Int = 1): ByteArray {
        val byteRate = sampleRate * channels * 2
        val h = ByteArray(44)
        fun str(at: Int, s: String) = s.forEachIndexed { i, c -> h[at + i] = c.code.toByte() }
        fun int(at: Int, v: Int) { for (i in 0..3) h[at + i] = ((v shr (8 * i)) and 0xff).toByte() }
        fun short(at: Int, v: Int) { h[at] = (v and 0xff).toByte(); h[at + 1] = ((v shr 8) and 0xff).toByte() }
        str(0, "RIFF"); int(4, 36 + dataBytes); str(8, "WAVE")
        str(12, "fmt "); int(16, 16); short(20, 1); short(22, channels)
        int(24, sampleRate); int(28, byteRate); short(32, channels * 2); short(34, 16)
        str(36, "data"); int(40, dataBytes)
        return h
    }
}
