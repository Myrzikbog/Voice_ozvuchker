package com.ozvuchker.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(message: String, val code: Int = 0) : Exception(message)

/**
 * Клиент сервера. Все методы — suspend и выполняются на IO-потоке.
 * Ошибки приходят как [ApiException] с понятным текстом.
 */
class Api(private val baseUrl: () -> String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.MINUTES)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun url(path: String): String {
        val base = normalizeBaseUrl(baseUrl())
        if (base.isEmpty() || base.toHttpUrlOrNull() == null) {
            throw ApiException("Укажи адрес сервера (например http://34.140.10.20)")
        }
        return base + path
    }

    private fun request(path: String, token: String?): Request.Builder {
        val builder = Request.Builder().url(url(path))
        if (token != null) builder.header("X-Player-Token", token)
        return builder
    }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw ApiException(errorMessage(body, response.code), response.code)
                }
                body
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException("Нет связи с сервером. Проверь интернет и адрес сервера.")
        }
    }

    private suspend fun roomCall(request: Request): Room = AppJson.decodeFromString(Room.serializer(), execute(request))

    private fun jsonBody(text: String): RequestBody = text.toRequestBody(jsonType)
    private fun emptyBody(): RequestBody = ByteArray(0).toRequestBody(null)

    // --- служебное -------------------------------------------------------------

    suspend fun health(): Health =
        AppJson.decodeFromString(Health.serializer(), execute(request("/api/health", null).get().build()))

    suspend fun serverTime(): Long =
        AppJson.decodeFromString(TimeResponse.serializer(), execute(request("/api/time", null).get().build())).now

    // --- комнаты ---------------------------------------------------------------

    suspend fun createRoom(name: String): JoinResponse {
        val body = jsonBody(AppJson.encodeToString(NameBody.serializer(), NameBody(name)))
        return AppJson.decodeFromString(JoinResponse.serializer(), execute(request("/api/rooms", null).post(body).build()))
    }

    suspend fun joinRoom(code: String, name: String): JoinResponse {
        val body = jsonBody(AppJson.encodeToString(NameBody.serializer(), NameBody(name)))
        val path = "/api/rooms/${code.trim().uppercase()}/join"
        return AppJson.decodeFromString(JoinResponse.serializer(), execute(request(path, null).post(body).build()))
    }

    suspend fun room(code: String, token: String): Room = roomCall(request("/api/rooms/$code", token).get().build())

    suspend fun leave(code: String, token: String) {
        execute(request("/api/rooms/$code/leave", token).post(emptyBody()).build())
    }

    // --- видео -----------------------------------------------------------------

    suspend fun uploadVideo(code: String, token: String, body: RequestBody, language: String? = null): Room {
        val query = if (language.isNullOrBlank()) "" else "?language=$language"
        return roomCall(request("/api/rooms/$code/video$query", token).post(body).build())
    }

    suspend fun download(
        code: String,
        token: String,
        name: String,
        dest: File,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val req = request("/api/rooms/$code/$name", token).get().build()
        val tmp = File(dest.parentFile, dest.name + ".part")
        try {
            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ApiException(errorMessage(response.body?.string().orEmpty(), response.code), response.code)
                }
                val body = response.body ?: throw ApiException("Пустой ответ сервера")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        var lastReport = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            done += n
                            if (total > 0 && done - lastReport > 256 * 1024) {
                                lastReport = done
                                onProgress(done.toFloat() / total)
                            }
                        }
                    }
                }
            }
            if (!tmp.renameTo(dest)) throw ApiException("Не удалось сохранить файл")
            onProgress(1f)
        } catch (e: ApiException) {
            tmp.delete()
            throw e
        } catch (e: IOException) {
            tmp.delete()
            throw ApiException("Не получилось скачать видео. Проверь интернет.")
        }
    }

    // --- разметка и запись -----------------------------------------------------

    suspend fun putLines(code: String, token: String, lines: List<Line>): Room {
        val body = jsonBody(AppJson.encodeToString(LinesBody.serializer(), LinesBody(lines)))
        return roomCall(request("/api/rooms/$code/lines", token).put(body).build())
    }

    suspend fun startRecording(code: String, token: String): Room =
        roomCall(request("/api/rooms/$code/start", token).post(emptyBody()).build())

    suspend fun backToMarkup(code: String, token: String): Room =
        roomCall(request("/api/rooms/$code/back-to-markup", token).post(emptyBody()).build())

    suspend fun uploadTake(code: String, token: String, lineId: String, wav: File, offsetMs: Long): Room {
        val body = wav.asRequestBody("audio/wav".toMediaType())
        return roomCall(request("/api/rooms/$code/takes/$lineId?offsetMs=$offsetMs", token).post(body).build())
    }

    suspend fun setReady(code: String, token: String, ready: Boolean): Room =
        roomCall(request("/api/rooms/$code/ready?ready=$ready", token).post(emptyBody()).build())

    suspend fun forceRender(code: String, token: String): Room =
        roomCall(request("/api/rooms/$code/render", token).post(emptyBody()).build())

    // --- результат -------------------------------------------------------------

    suspend fun premiere(code: String, token: String): Room =
        roomCall(request("/api/rooms/$code/premiere", token).post(emptyBody()).build())

    suspend fun reset(code: String, token: String, keepVideo: Boolean): Room {
        val body = jsonBody(AppJson.encodeToString(ResetBody.serializer(), ResetBody(keepVideo)))
        return roomCall(request("/api/rooms/$code/reset", token).post(body).build())
    }

    companion object {
        fun normalizeBaseUrl(raw: String): String {
            var url = raw.trim().trimEnd('/')
            if (url.isEmpty()) return ""
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
            return url
        }

        fun errorMessage(body: String, code: Int): String {
            val detail = try {
                val obj: JsonObject = AppJson.parseToJsonElement(body).jsonObject
                (obj["detail"] as? JsonPrimitive)?.content
            } catch (_: Exception) {
                null
            }
            return when {
                !detail.isNullOrBlank() -> detail
                code == 413 -> "Файл слишком большой."
                code == 422 -> "Сервер не понял запрос — обнови приложение."
                code >= 500 -> "Ошибка на сервере ($code). Попробуй ещё раз."
                else -> "Ошибка $code"
            }
        }
    }
}
