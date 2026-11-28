package com.ozvuchker.app.media

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Индексы звуковых дорожек в practice.mp4 (так их собирает сервер). */
object PracticeTrack {
    const val BACKGROUND = 0
    const val ORIGINAL = 1
}

fun createPlayer(context: Context, file: File): ExoPlayer =
    ExoPlayer.Builder(context).build().apply {
        setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        playWhenReady = false
        prepare()
    }

/** Выбрать звуковую дорожку по порядковому номеру. */
fun Player.selectAudioTrack(index: Int) {
    val groups = currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    val group = groups.getOrNull(index) ?: return
    if (group.isSelected && groups.count { it.isSelected } == 1) return
    trackSelectionParameters = trackSelectionParameters.buildUpon()
        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
        .build()
}

/** Дождаться, пока плеер готов играть (после seek, смены дорожки и т.п.). */
suspend fun Player.awaitReady(timeoutMs: Long = 8000) {
    delay(30)
    withTimeoutOrNull(timeoutMs) {
        while (playbackState != Player.STATE_READY) {
            if (playbackState == Player.STATE_IDLE) prepare()
            delay(20)
        }
    }
}

/** Дождаться, пока дорожки файла станут известны. */
suspend fun Player.awaitTracks(timeoutMs: Long = 8000) {
    withTimeoutOrNull(timeoutMs) {
        while (currentTracks.groups.none { it.type == C.TRACK_TYPE_AUDIO }) delay(30)
    }
}

/** Подключены ли наушники (проводные, USB или Bluetooth). */
fun headphonesConnected(context: Context): Boolean {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val types = mutableSetOf(
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_USB_HEADSET,
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        types += AudioDeviceInfo.TYPE_BLE_HEADSET
    }
    return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
}
