package dev.watchlink.watch_link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

/** Restarts the link after reboot or app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Prefs.getMac(c)?.let { WatchBleService.start(c, it) }
    }
}

/** Incoming call → watch. */
class CallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val svc = WatchBleService.instance ?: return
        when (i.getStringExtra(TelephonyManager.EXTRA_STATE)) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                @Suppress("DEPRECATION")
                val num = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: return
                svc.notifyCall(num, num)
            }
            TelephonyManager.EXTRA_STATE_IDLE, TelephonyManager.EXTRA_STATE_OFFHOOK -> svc.stopCall()
        }
    }
}
