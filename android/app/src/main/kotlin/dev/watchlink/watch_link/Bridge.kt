package dev.watchlink.watch_link

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel

/** Pushes service events to Flutter (if the UI is alive). */
object Bridge {
    private val main = Handler(Looper.getMainLooper())
    @Volatile var sink: EventChannel.EventSink? = null
    fun emit(m: Map<String, Any?>) { main.post { sink?.success(m) } }
}

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("watch_link", Context.MODE_PRIVATE)
    fun getMac(c: Context): String? = p(c).getString("mac", null)
    fun setMac(c: Context, mac: String?) = p(c).edit().putString("mac", mac).apply()
    // Bind auth code generated at pairing (taken from Realme Link's traffic).
    fun authCode(c: Context): IntArray = (p(c).getString("auth", null) ?: BuildConfig.WATCH_AUTH_CODE)
        .split(",").filter { it.isNotBlank() }.map { it.trim().toInt() }.toIntArray()
    fun setAuthCode(c: Context, v: String) = p(c).edit().putString("auth", v).apply()
    fun forwardEnabled(c: Context) = p(c).getBoolean("fwd", true)
    fun setForward(c: Context, on: Boolean) = p(c).edit().putBoolean("fwd", on).apply()
}
