package com.hajeb.blocker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Restarts the filter after a reboot or an app update, if the user had it on.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences(DnsVpnService.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(DnsVpnService.KEY_ENABLED, false)) return
        val serviceIntent = Intent(context, DnsVpnService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (e: Exception) {
            // Android may refuse a background service start; the app will pick it up on next open
        }
    }
}
