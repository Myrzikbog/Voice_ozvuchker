package com.ozvuchker.app

import com.ozvuchker.app.data.Api
import com.ozvuchker.app.data.Line
import com.ozvuchker.app.data.Status
import com.ozvuchker.app.media.Wav
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * Полный раунд через настоящий клиент против запущенного сервера.
 * Запускается, только если заданы OZV_SERVER (адрес) и OZV_VIDEO (путь к mp4).
 */
class ApiIntegrationTest {

    @Test
    fun fullRoundAgainstRealServer() = runBlocking<Unit> {
        val server = System.getenv("OZV_SERVER")
        val videoPath = System.getenv("OZV_VIDEO")
        assumeTrue(server != null && videoPath != null)
        val api = Api { server!! }

        assertTrue(api.health().ok)
        val host = api.createRoom("Хост")
        val friend = api.joinRoom(host.code.lowercase(), "Друг")
        val code = host.code

        var room = api.uploadVideo(code, host.token, File(videoPath!!).asRequestBody("video/mp4".toMediaType()))
        while (room.status == Status.PROCESSING) {
            delay(300)
            room = api.room(code, host.token)
        }
        assertEquals(Status.MARKUP, room.status)

        val practice = File.createTempFile("practice", ".mp4")
        var lastProgress = 0f
        api.download(code, friend.token, "practice.mp4", practice) { lastProgress = it }
        assertTrue(practice.length() > 1000)
        assertEquals(1f, lastProgress)

        room = api.putLines(
            code, host.token,
            listOf(
                Line("c1", 500, 1500, "Раз", friend.playerId),
                Line("c2", 2000, 3000, "Два", host.playerId),
            ),
        )
        assertEquals(listOf("c1", "c2"), room.lines.map { it.id })
        api.startRecording(code, host.token)

        val wav = File.createTempFile("take", ".wav")
        val pcm = ShortArray(44100) { (6000 * sin(2 * PI * 330 * it / 44100.0)).toInt().toShort() }
        Wav.write(wav, pcm, 0, pcm.size, 44100)
        api.uploadTake(code, friend.token, "c1", wav, 400)
        api.uploadTake(code, host.token, "c2", wav, 1900)
        api.setReady(code, friend.token, true)
        room = api.setReady(code, host.token, true)
        while (room.status == Status.RENDERING || room.status == Status.RECORDING) {
            delay(300)
            room = api.room(code, friend.token)
        }
        assertEquals(Status.DONE, room.status)
        assertEquals(2, room.result!!.takesUsed)

        val final = File.createTempFile("final", ".mp4")
        api.download(code, friend.token, "final.mp4", final) {}
        assertTrue(final.length() > 1000)

        room = api.premiere(code, host.token)
        assertTrue(room.premiereAt!! > room.serverTime)
        val offset = api.serverTime() - System.currentTimeMillis()
        assertTrue(kotlin.math.abs(offset) < 5000)
        room = api.reset(code, host.token, keepVideo = true)
        assertEquals(Status.MARKUP, room.status)
        practice.delete(); wav.delete(); final.delete()
    }
}
