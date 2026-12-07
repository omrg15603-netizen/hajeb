package com.hajeb.blocker

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.util.Log
import java.io.File

/**
 * Every knob this app has is turned from adb. There is no activity, no icon and
 * no screen.
 *
 *   adb shell am broadcast -a com.hajeb.blocker.STATUS -n com.hajeb.blocker/.ConfigReceiver
 *   adb shell am broadcast -a com.hajeb.blocker.SET_PRIVATE_DNS --es host family.adguard-dns.com -n com.hajeb.blocker/.ConfigReceiver
 *   adb shell am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver
 *   adb shell am broadcast -a com.hajeb.blocker.BLOCK_UNINSTALL -n com.hajeb.blocker/.ConfigReceiver
 *   adb shell am broadcast -a com.hajeb.blocker.ADD_DOMAINS --es domains "a.com,b.com" -n com.hajeb.blocker/.ConfigReceiver
 *
 * The receiver only obeys the shell user (adb) and root, so no ordinary app on
 * the phone can reconfigure it.
 */
class ConfigReceiver : BroadcastReceiver() {

    companion object {
        const val TAG = "Hajeb"
        const val ACTION_STATUS = "com.hajeb.blocker.STATUS"
        const val ACTION_SET_PRIVATE_DNS = "com.hajeb.blocker.SET_PRIVATE_DNS"
        const val ACTION_CLEAR_PRIVATE_DNS = "com.hajeb.blocker.CLEAR_PRIVATE_DNS"
        const val ACTION_BLOCK_UNINSTALL = "com.hajeb.blocker.BLOCK_UNINSTALL"
        const val ACTION_START = "com.hajeb.blocker.START"
        const val ACTION_STOP = "com.hajeb.blocker.STOP"
        const val ACTION_ADD_DOMAINS = "com.hajeb.blocker.ADD_DOMAINS"

        private const val SHELL_UID = 2000
        private const val ROOT_UID = 0
    }

    override fun onReceive(context: Context, intent: Intent) {
        val uid = Binder.getCallingUid()
        if (uid != SHELL_UID && uid != ROOT_UID) {
            Log.w(TAG, "refused " + intent.action + " from uid " + uid)
            setResultData("denied: only adb (shell) or root can configure this app")
            return
        }

        val action = intent.action ?: ""
        val message = try {
            when (action) {
                ACTION_STATUS -> status(context)
                ACTION_SET_PRIVATE_DNS -> setPrivateDns(context, intent.getStringExtra("host"))
                ACTION_CLEAR_PRIVATE_DNS -> clearPrivateDns(context)
                ACTION_BLOCK_UNINSTALL -> blockUninstall(context)
                ACTION_START -> startFilter(context)
                ACTION_STOP -> stopFilter(context)
                ACTION_ADD_DOMAINS -> addDomains(context, intent.getStringExtra("domains"))
                else -> "unknown action: " + action
            }
        } catch (e: Exception) {
            "error: " + e.message
        }

        Log.i(TAG, message)
        setResultData(message)
        try {
            File(context.filesDir, "last_result.txt").writeText(message)
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun setPrivateDns(context: Context, hostRaw: String?): String {
        val host = hostRaw?.trim().orEmpty()
        if (host.isEmpty()) return "error: pass --es host <dns-over-tls hostname>"
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            return "error: not device owner, so Private DNS cannot be enforced"
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "error: Private DNS enforcement needs Android 9 or newer"
        }
        val admin = ComponentName(context, AdminReceiver::class.java)
        val result = dpm.setGlobalPrivateDns(
            admin,
            DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME,
            host
        )
        return when (result) {
            DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR ->
                "ok: Private DNS enforced through " + host + ", no VPN slot used"
            DevicePolicyManager.PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING ->
                "error: " + host + " does not answer DNS-over-TLS on port 853"
            else -> "error: Private DNS not set, code " + result
        }
    }

    private fun clearPrivateDns(context: Context): String {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            return "error: not device owner, so Private DNS cannot be changed"
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "error: Private DNS enforcement needs Android 9 or newer"
        }
        val admin = ComponentName(context, AdminReceiver::class.java)
        dpm.setGlobalPrivateDns(admin, DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC, null)
        return "ok: Private DNS no longer enforced"
    }

    private fun blockUninstall(context: Context): String {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            return "error: not device owner, so uninstall cannot be blocked"
        }
        val admin = ComponentName(context, AdminReceiver::class.java)
        dpm.setUninstallBlocked(admin, context.packageName, true)
        return "ok: uninstall blocked, factory reset is the only way out"
    }

    private fun startFilter(context: Context): String {
        val intent = Intent(context, DnsVpnService::class.java).setAction(DnsVpnService.ACTION_START)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            "ok: local filter starting"
        } catch (e: Exception) {
            "error: could not start the filter (" + e.message + "). Use adb shell am start-foreground-service -n com.hajeb.blocker/.DnsVpnService"
        }
    }

    private fun stopFilter(context: Context): String {
        context.startService(Intent(context, DnsVpnService::class.java).setAction(DnsVpnService.ACTION_STOP))
        return "ok: local filter stopping"
    }

    private fun addDomains(context: Context, raw: String?): String {
        val domains = raw?.split(',', '\n')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        if (domains.isEmpty()) return "error: pass --es domains one.com,two.com"
        val file = File(context.filesDir, "user_blocklist.txt")
        try {
            file.appendText(domains.joinToString("\n") + "\n")
        } catch (e: Exception) {
            return "error: could not write the list (" + e.message + ")"
        }
        return "ok: added " + domains.size + " domains. Restart the filter to load them."
    }

    private fun status(context: Context): String {
        val prefs = context.getSharedPreferences(DnsVpnService.PREFS, Context.MODE_PRIVATE)
        val running = prefs.getBoolean(DnsVpnService.KEY_ENABLED, false)
        val blocked = prefs.getLong(DnsVpnService.KEY_BLOCKED, 0L)
        val rules = prefs.getInt(DnsVpnService.KEY_RULES, 0)
        val last = prefs.getString(DnsVpnService.KEY_LAST_BLOCKED, "").orEmpty()

        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val owner = dpm.isDeviceOwnerApp(context.packageName)
        val admin = ComponentName(context, AdminReceiver::class.java)

        val parts = ArrayList<String>()
        parts.add("local filter: " + (if (running) "on" else "off"))
        parts.add("rules: " + rules)
        parts.add("blocked: " + blocked)
        if (last.isNotEmpty()) parts.add("last blocked: " + last)
        parts.add("device owner: " + (if (owner) "yes" else "no"))
        if (owner) {
            parts.add("uninstall blocked: " + (if (dpm.isUninstallBlocked(admin, context.packageName)) "yes" else "no"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val mode = dpm.getGlobalPrivateDnsMode(admin)
                val host = dpm.getGlobalPrivateDnsHost(admin)
                when (mode) {
                    DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME ->
                        parts.add("private dns: enforced, " + host)
                    DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC ->
                        parts.add("private dns: opportunistic, not filtering")
                    else -> parts.add("private dns: off")
                }
            }
        }
        return parts.joinToString(" | ")
    }
}
