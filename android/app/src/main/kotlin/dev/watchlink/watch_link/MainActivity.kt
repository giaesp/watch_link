package dev.watchlink.watch_link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    @SuppressLint("MissingPermission", "BatteryLife")
    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        EventChannel(engine.dartExecutor.binaryMessenger, "watch_link/events").setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(a: Any?, s: EventChannel.EventSink) { Bridge.sink = s }
                override fun onCancel(a: Any?) { Bridge.sink = null }
            })
        MethodChannel(engine.dartExecutor.binaryMessenger, "watch_link/cmd").setMethodCallHandler { call, res ->
            val svc = WatchBleService.instance
            when (call.method) {
                "bondedWatches" -> {
                    val bm = getSystemService(BluetoothManager::class.java)
                    res.success(bm.adapter?.bondedDevices.orEmpty()
                        .filter { (it.name ?: "").contains("watch", true) || (it.name ?: "").contains("band", true) }
                        .map { mapOf("name" to it.name, "mac" to it.address) })
                }
                "savedMac" -> res.success(Prefs.getMac(this))
                "connect" -> { WatchBleService.start(this, call.argument<String>("mac")!!); res.success(null) }
                "disconnect" -> { WatchBleService.stop(this); res.success(null) }
                "state" -> res.success(svc?.currentState() ?: "IDLE")
                "battery" -> { svc?.getBattery(); res.success(null) }
                "basicInfo" -> { svc?.getBasicInfo(); res.success(null) }
                "syncTime" -> { svc?.syncTime(); res.success(null) }
                "healthDays" -> res.success(HealthStore.days(this))
                "healthDay" -> res.success(HealthStore.day(this, call.argument<String>("day")!!))
                "syncHealth" -> { svc?.startHealthSync(); res.success(null) }
                "testNotify" -> { svc?.notifyMessage(24, "Watch Link", "Notifica di prova ✔"); res.success(null) }
                "isIgnoringBattery" -> res.success(getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
                "requestIgnoreBattery" -> {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    res.success(null)
                }
                "hasNotificationAccess" -> res.success(
                    Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
                        ?.contains(ComponentName(this, NotificationForwarder::class.java).flattenToString()) == true)
                "openNotificationAccess" -> {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); res.success(null)
                }
                else -> res.notImplemented()
            }
        }
    }
}
