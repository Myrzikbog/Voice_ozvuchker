package com.ozvuchker.app.data

import android.content.Context
import com.ozvuchker.app.BuildConfig

data class Session(val code: String, val playerId: String, val token: String)

/** Локальные настройки: имя, адрес сервера, текущая комната, сдвиг голоса. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("ozvuchker", Context.MODE_PRIVATE)

    var name: String
        get() = sp.getString("name", "").orEmpty()
        set(value) = sp.edit().putString("name", value).apply()

    var serverUrl: String
        get() = sp.getString("server", null) ?: BuildConfig.DEFAULT_SERVER_URL
        set(value) = sp.edit().putString("server", value).apply()

    /** Сдвиг записи в мс: плюс — голос позже, минус — раньше. */
    var voiceShiftMs: Int
        get() = sp.getInt("shift", 0)
        set(value) = sp.edit().putInt("shift", value).apply()

    /** Язык реплик для распознавания: "" — автоматически, иначе код (ru, en…). */
    var videoLanguage: String
        get() = sp.getString("lang", "ru").orEmpty()
        set(value) = sp.edit().putString("lang", value).apply()

    var showText: Boolean
        get() = sp.getBoolean("showText", true)
        set(value) = sp.edit().putBoolean("showText", value).apply()

    fun loadSession(): Session? {
        val code = sp.getString("s_code", null) ?: return null
        val id = sp.getString("s_id", null) ?: return null
        val token = sp.getString("s_token", null) ?: return null
        return Session(code, id, token)
    }

    fun saveSession(session: Session?) {
        val e = sp.edit()
        if (session == null) {
            e.remove("s_code").remove("s_id").remove("s_token")
        } else {
            e.putString("s_code", session.code).putString("s_id", session.playerId).putString("s_token", session.token)
        }
        e.apply()
    }
}
