package dev.watchlink.watch_link

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Forwards phone notifications to the watch (IDO message types from NewMessageInfo). */
class NotificationForwarder : NotificationListenerService() {
    private val types = mapOf(
        "com.whatsapp" to 8, "com.whatsapp.w4b" to 8,
        "org.telegram.messenger" to 23, "com.instagram.android" to 10,
        "com.facebook.katana" to 6, "com.facebook.orca" to 9,
        "com.google.android.gm" to 20, "com.microsoft.office.outlook" to 21,
        "com.google.android.apps.messaging" to 1, "com.android.mms" to 1,
        "com.twitter.android" to 7, "com.linkedin.android" to 11,
        "com.snapchat.android" to 22, "com.skype.raider" to 13,
        "com.Slack" to 33, "com.viber.voip" to 18, "com.google.android.youtube" to 36,
        "com.google.android.calendar" to 12, "com.microsoft.teams" to 55, "us.zoom.videomeetings" to 44,
    )
    private val recent = LinkedHashMap<String, Long>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!Prefs.forwardEnabled(this)) return
        if (sbn.packageName == packageName || sbn.isOngoing) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
        // de-duplicate updates of the same notification within 3 s
        val key = "${sbn.packageName}|$title|$text"
        val now = System.currentTimeMillis()
        if ((recent[key] ?: 0) > now - 3000) return
        recent[key] = now; if (recent.size > 50) recent.remove(recent.keys.first())
        WatchBleService.instance?.notifyMessage(types[sbn.packageName] ?: 24, title, text)
    }
}
