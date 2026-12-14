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
    fun forwardEnabled(c: Context) = p(c).getBoolean("fwd", true)
    fun setForward(c: Context, on: Boolean) = p(c).edit().putBoolean("fwd", on).apply()
}
