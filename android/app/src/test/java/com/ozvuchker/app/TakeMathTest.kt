package com.ozvuchker.app

import com.ozvuchker.app.media.ClockFit
import com.ozvuchker.app.media.TakeMath
import com.ozvuchker.app.media.Wav
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TakeMathTest {

    @Test
    fun clockFitUsesMedianAndIgnoresOutliers() {
        val fit = ClockFit()
        assertNull(fit.offsetMs())
        // Видео идёт с позиции 10_000 мс в момент nanoTime = 5 c; один замер «дёрнулся».
        val base = 5_000_000_000L
        for (i in 0 until 50) {
            val t = base + i * 20_000_000L
            val pos = 10_000L + i * 20L
            fit.add(if (i == 7) pos + 400 else pos, t)
        }
        assertEquals(10_000.0 - 5_000.0, fit.offsetMs()!!, 0.001)
    }

    @Test
    fun cutMapsVideoWindowToSamples() {
        // Нулевой сэмпл записан, когда видео было на 7000 мс.
        val micStart = TakeMath.micStartVideoMs(frame0Nanos = 2_000_000_000L, clockOffsetMs = 5000.0)
        assertEquals(7000.0, micStart, 0.001)
        val rate = 44100
        val total = rate * 6 // 6 секунд записи: видео 7000..13000
        val cut = TakeMath.cut(micStart, windowStartMs = 9600, windowEndMs = 12500, sampleRate = rate, totalSamples = total)
        assertEquals(((9600 - 7000) * rate / 1000.0).toInt(), cut.from)
        assertEquals(((12500 - 7000) * rate / 1000.0).toInt(), cut.to)
        assertEquals(9600L, cut.offsetMs)
        assertEquals(2900L, cut.durationMs)
    }

    @Test
    fun cutClampsToRecordedRange() {
        // Окно начинается раньше, чем включился микрофон, и кончается позже.
        val cut = TakeMath.cut(micStartMs = 1000.0, windowStartMs = 500, windowEndMs = 9000, sampleRate = 1000, totalSamples = 3000)
        assertEquals(0, cut.from)
        assertEquals(3000, cut.to)
        assertEquals(1000L, cut.offsetMs)
        assertEquals(3000L, cut.durationMs)
    }

    @Test
    fun cutCanBeEmpty() {
        val cut = TakeMath.cut(micStartMs = 1000.0, windowStartMs = 5000, windowEndMs = 6000, sampleRate = 1000, totalSamples = 2000)
        assertTrue(cut.isEmpty)
    }

    @Test
    fun wavWriterProducesValidFile() {
        val file = File.createTempFile("take", ".wav")
        try {
            val pcm = ShortArray(100) { (it * 300 - 15000).toShort() }
            Wav.write(file, pcm, 10, 60, 44100)
            val bytes = file.readBytes()
            assertEquals(44 + 50 * 2, bytes.size)
            assertEquals("RIFF", String(bytes, 0, 4))
            assertEquals("WAVE", String(bytes, 8, 4))
            assertEquals("data", String(bytes, 36, 4))
            fun le32(at: Int) = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8) or
                ((bytes[at + 2].toInt() and 0xff) shl 16) or ((bytes[at + 3].toInt() and 0xff) shl 24)
            assertEquals(44100, le32(24))
            assertEquals(100, le32(40))
            val first = ((bytes[44].toInt() and 0xff) or (bytes[45].toInt() shl 8)).toShort()
            assertEquals(pcm[10], first)
            val header = Wav.header(100, 44100)
            assertArrayEquals(header, bytes.copyOfRange(0, 44))
        } finally {
            file.delete()
        }
    }
}
