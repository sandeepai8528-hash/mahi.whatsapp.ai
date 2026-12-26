package com.sandeep.maya

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

object WaInbox {
    data class Msg(val appName: String, val sender: String, val text: String)
    var lastMsg: Msg? = null
    var pendingAsk: Boolean = false
    var alertsEnabled: Boolean = true
    var onAskCallback: ((String) -> Unit)? = null
}

class MayaWaListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (!WaInbox.alertsEnabled) return
        if (sbn.packageName == packageName) return

        val extras = sbn.notification.extras
        val sender = extras.getString(Notification.EXTRA_TITLE)?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (sender.isEmpty() || text.isEmpty()) return

        val appName = getAppLabel(sbn.packageName)
        WaInbox.lastMsg = WaInbox.Msg(appName, sender, text)
        WaInbox.pendingAsk = true
        WaInbox.onAskCallback?.invoke("डार्लिंग, $appName पर $sender का मैसेज आया है, बता दें या नहीं?")
    }

    private fun getAppLabel(pkg: String): String {
        return try {
            val pm = applicationContext.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString().trim().ifEmpty { pkg }
        } catch (_: PackageManager.NameNotFoundException) {
            pkg
        }
    }
}
