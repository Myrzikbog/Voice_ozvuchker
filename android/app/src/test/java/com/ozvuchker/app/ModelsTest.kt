package com.ozvuchker.app

import com.ozvuchker.app.data.Api
import com.ozvuchker.app.data.AppJson
import com.ozvuchker.app.data.Line
import com.ozvuchker.app.data.LinesBody
import com.ozvuchker.app.data.Room
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {

    /** Настоящий ответ сервера (снят тестом server/tests). */
    private fun sample(): String =
        javaClass.classLoader!!.getResource("room_recording.json")!!.readText()

    @Test
    fun decodesServerRoom() {
        val room = AppJson.decodeFromString(Room.serializer(), sample())
        assertEquals("recording", room.status)
        assertEquals(2, room.players.size)
        assertTrue(room.isHost)
        assertEquals(3, room.lines.size)
        val hostLines = room.linesOf(room.hostId)
        assertEquals(2, hostLines.size)
        assertEquals(1, room.recordedCount(room.hostId))
        assertFalse(room.video!!.voicesRemoved)
        assertNull(room.result)
    }

    @Test
    fun encodesLinesWithoutNulls() {
        val body = LinesBody(listOf(Line("c1", 100, 900, "Привет", null)))
        val json = AppJson.encodeToString(LinesBody.serializer(), body)
        assertEquals("""{"lines":[{"id":"c1","startMs":100,"endMs":900,"text":"Привет"}]}""", json)
    }

    @Test
    fun normalizesServerUrl() {
        assertEquals("http://34.1.2.3", Api.normalizeBaseUrl(" 34.1.2.3/ "))
        assertEquals("https://x.sslip.io", Api.normalizeBaseUrl("https://x.sslip.io"))
        assertEquals("", Api.normalizeBaseUrl("  "))
    }

    @Test
    fun readsErrorDetail() {
        assertEquals("Комната не найдена.", Api.errorMessage("""{"detail":"Комната не найдена."}""", 404))
        assertEquals("Файл слишком большой.", Api.errorMessage("<html>", 413))
        assertEquals("Сервер не понял запрос — обнови приложение.", Api.errorMessage("""{"detail":[{"loc":["x"]}]}""", 422))
    }
}
