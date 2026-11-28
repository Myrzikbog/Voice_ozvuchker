package com.ozvuchker.app.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val AppJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

object Status {
    const val LOBBY = "lobby"
    const val PROCESSING = "processing"
    const val MARKUP = "markup"
    const val RECORDING = "recording"
    const val RENDERING = "rendering"
    const val DONE = "done"
}

@Serializable
data class Player(
    val id: String,
    val name: String,
    val ready: Boolean = false,
    val joinedAt: Long = 0,
)

@Serializable
data class Line(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val text: String = "",
    val playerId: String? = null,
) {
    val durationMs: Long get() = endMs - startMs
}

@Serializable
data class Take(
    val playerId: String,
    val offsetMs: Long,
    val durationMs: Long,
    val uploadedAt: Long = 0,
)

@Serializable
data class VideoInfo(
    val durationMs: Long,
    val width: Int = 0,
    val height: Int = 0,
    val voicesRemoved: Boolean = false,
    val linesDetected: Boolean = false,
    val practiceVersion: Long = 0,
)

@Serializable
data class Processing(
    val step: String = "",
    val progress: Double = 0.0,
    val message: String = "",
)

@Serializable
data class RenderResult(
    val version: Long,
    val durationMs: Long = 0,
    val takesUsed: Int = 0,
)

@Serializable
data class Room(
    val code: String,
    val version: Long = 0,
    val hostId: String,
    val status: String,
    val round: Int = 1,
    val players: List<Player> = emptyList(),
    val video: VideoInfo? = null,
    val processing: Processing? = null,
    val lines: List<Line> = emptyList(),
    val takes: Map<String, Take> = emptyMap(),
    val result: RenderResult? = null,
    val premiereAt: Long? = null,
    val error: String? = null,
    val serverTime: Long = 0,
    val me: String? = null,
) {
    val isHost: Boolean get() = me != null && me == hostId
    fun player(id: String?): Player? = players.firstOrNull { it.id == id }
    fun linesOf(playerId: String?): List<Line> = lines.filter { it.playerId != null && it.playerId == playerId }
    fun recordedCount(playerId: String?): Int = linesOf(playerId).count { takes.containsKey(it.id) }
}

@Serializable
data class JoinResponse(
    val code: String,
    val playerId: String,
    val token: String,
    val room: Room,
)

@Serializable
data class Health(
    val ok: Boolean = false,
    val voiceRemoval: Boolean = false,
    val transcription: Boolean = false,
    val maxVideoSeconds: Int = 600,
    val maxUploadMb: Int = 500,
)

@Serializable
data class NameBody(val name: String)

@Serializable
data class LinesBody(val lines: List<Line>)

@Serializable
data class ResetBody(val keepVideo: Boolean)

@Serializable
data class TimeResponse(val now: Long)
