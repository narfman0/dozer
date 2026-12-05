package dev.narfman0.dozer

import android.content.Context
import android.os.Build

/** Settings, kept in app-private storage. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("dozer", Context.MODE_PRIVATE)

    var url: String
        get() = sp.getString("url", "") ?: ""
        set(v) = sp.edit().putString("url", v.trim()).apply()
    var key: String
        get() = sp.getString("key", "") ?: ""
        set(v) = sp.edit().putString("key", v.trim()).apply()
    /** Talking over a reply stops it. Off means the microphone is ignored while a reply is in progress. */
    var bargeIn: Boolean
        get() = sp.getBoolean("bargeIn", true)
        set(v) = sp.edit().putBoolean("bargeIn", v).apply()
    /** Record with the voice-call microphone path, which is the one the platform echo canceller works on. */
    var voiceCallMic: Boolean
        get() = sp.getBoolean("voiceCallMic", true)
        set(v) = sp.edit().putBoolean("voiceCallMic", v).apply()
    /** Speak replies on the call stream in call audio mode, which is what lets the echo canceller remove them. */
    var callMode: Boolean
        get() = sp.getBoolean("callMode", true)
        set(v) = sp.edit().putBoolean("callMode", v).apply()

    val device: String get() = Build.MODEL ?: "phone"
    val configured: Boolean get() = url.isNotBlank() && key.isNotBlank()
    fun serverConfig() = ServerConfig(url, key)
}
