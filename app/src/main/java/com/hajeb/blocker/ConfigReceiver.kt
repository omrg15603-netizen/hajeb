package com.hajeb.blocker

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.content.ServiceConnection
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import com.rosan.dhizuku.api.DhizukuUserServiceArgs
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Every knob this app has is turned from a shell: adb from a computer, or Shizuku
 * on the phone itself. There is no activity, no icon and no screen.
 *
 *   am broadcast -a com.hajeb.blocker.STATUS -n com.hajeb.blocker/.ConfigReceiver
 *   am broadcast -a com.hajeb.blocker.SET_PRIVATE_DNS --es host family.adguard-dns.com -n com.hajeb.blocker/.ConfigReceiver
 *   am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver
 *   am broadcast -a com.hajeb.blocker.BLOCK_UNINSTALL -n com.hajeb.blocker/.ConfigReceiver
 *   am broadcast -a com.hajeb.blocker.ADD_DOMAINS --es domains "a.com,b.com" -n com.hajeb.blocker/.ConfigReceiver
 *   am broadcast -a com.hajeb.blocker.CLEAR_DEVICE_OWNER -n com.hajeb.blocker/.ConfigReceiver
 *
 * The receiver only obeys the shell user and root, so no ordinary app on the
 * phone can reconfigure it.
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
        const val ACTION_CLEAR_DEVICE_OWNER = "com.hajeb.blocker.CLEAR_DEVICE_OWNER"
        const val ACTION_REQUEST_DHIZUKU = "com.hajeb.blocker.REQUEST_DHIZUKU"

        const val KEY_PRIVATE_DNS_MODE = "private_dns_mode"
        const val KEY_PRIVATE_DNS_SERVER = "private_dns_specified_server"
        const val KEY_PRIVATE_DNS_HOSTNAME = "private_dns_specified_hostname"

        // Values of DevicePolicyManager.PRIVATE_DNS_MODE_* (the setter itself is not in the public SDK).
        private const val MODE_OPPORTUNISTIC = 2
        private const val MODE_PROVIDER_HOSTNAME = 3
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: ""

        // The only action any caller may trigger: it just asks Dhizuku to show its
        // own consent dialog, and nothing happens unless the user taps Allow.
        if (action == ACTION_REQUEST_DHIZUKU) {
            val message = requestDhizuku(context)
            Log.i(TAG, message)
            setResultData(message)
            return
        }

        // Who may configure this app is enforced by the system, not here: the
        // manifest puts android.permission.DUMP on this receiver, which only the
        // shell user (adb, Shizuku) and root hold. Reading Binder.getCallingUid()
        // here would always answer 1000, the system server that delivers it.

        if (action == ACTION_SET_PRIVATE_DNS ||
            action == ACTION_CLEAR_PRIVATE_DNS ||
            action == ACTION_BLOCK_UNINSTALL ||
            action == ACTION_CLEAR_DEVICE_OWNER
        ) {
            // These go through Dhizuku, which means waiting on a service binding,
            // so the receiver stays alive with goAsync() until it answers.
            val host = intent.getStringExtra("host")
            val pending = goAsync()
            val thread = Thread {
                var message = try {
                    runPrivileged(context, action, host)
                } catch (e: Exception) {
                    "error: " + e.message
                }
                if (action == ACTION_SET_PRIVATE_DNS && message.startsWith("ok")) {
                    message = verifyPrivateDns(context, host, message)
                }
                finishWith(context, message, pending)
            }
            thread.isDaemon = true
            thread.start()
            return
        }

        val message = try {
            when (action) {
                ACTION_STATUS -> status(context)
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

    /**
     * The privileged write happens inside Dhizuku's process. Read the global
     * settings back before reporting success, so a set that silently did not land
     * answers with an error instead of "ok".
     */
    private fun verifyPrivateDns(context: Context, host: String?, message: String): String {
        if (host.isNullOrEmpty()) return "error: pass --es host <hostname>"
        repeat(6) {
            val mode = Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_MODE)
            val server = Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_SERVER)
                ?: Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_HOSTNAME)
            if (mode == "hostname" && server == host) return message + " (confirmed in settings)"
            try {
                Thread.sleep(500)
            } catch (e: InterruptedException) {
                return message
            }
        }
        val mode = Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_MODE)
        val server = Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_SERVER)
            ?: Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_HOSTNAME)
        return "error: Private DNS did not change (mode=" + mode + ", server=" + server +
            "). The Dhizuku call answered ok but the setting did not land."
    }

    private fun finishWith(context: Context, message: String, pending: BroadcastReceiver.PendingResult) {
        Log.i(TAG, message)
        try {
            File(context.filesDir, "last_result.txt").writeText(message)
        } catch (e: Exception) {
            // ignore
        }
        pending.setResultData(message)
        pending.finish()
    }

    // ---------------------------------------------------------------- Dhizuku

    private fun requestDhizuku(context: Context): String {
        if (!Dhizuku.init(context)) return "error: Dhizuku is not installed"
        if (!Dhizuku.isAvailable()) return "error: Dhizuku is installed but not active"
        if (Dhizuku.isPermissionGranted()) return "ok: Dhizuku permission already granted"
        Dhizuku.requestPermission(object : DhizukuRequestPermissionListener() {
            override fun onRequestPermission(grantResult: Int) {
                Log.i(TAG, "Dhizuku permission result: " + grantResult)
            }
        })
        return "ok: asked Dhizuku for permission, tap Allow in its dialog"
    }

    /**
     * Runs one privileged call inside Dhizuku's Device Owner process, so this app
     * never has to be Device Owner itself.
     */
    private fun runPrivileged(context: Context, action: String, host: String?): String {
        if (!Dhizuku.init(context)) return "error: Dhizuku is not installed"
        if (!Dhizuku.isAvailable()) return "error: Dhizuku is installed but not active"
        if (!Dhizuku.isPermissionGranted()) {
            return "error: Dhizuku permission not granted. Run: am broadcast -a com.hajeb.blocker.REQUEST_DHIZUKU -n com.hajeb.blocker/.ConfigReceiver"
        }

        val latch = CountDownLatch(1)
        var remote: IHajebPrivileged? = null
        val args = DhizukuUserServiceArgs(ComponentName(context, HajebUserService::class.java))
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) remote = IHajebPrivileged.Stub.asInterface(service)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // the call below reports the failure
            }
        }
        val bound = Dhizuku.bindUserService(args, connection, 15000L, null)
        if (!bound) return "error: Dhizuku refused to start the service"
        if (!latch.await(20, TimeUnit.SECONDS)) {
            return "error: the Dhizuku service did not come up in 20 seconds"
        }
        val service = remote ?: return "error: the Dhizuku service returned no binder"

        return when (action) {
            ACTION_SET_PRIVATE_DNS -> service.setPrivateDns(host)
            ACTION_CLEAR_PRIVATE_DNS -> service.clearPrivateDns()
            ACTION_BLOCK_UNINSTALL -> service.blockUninstall(context.packageName)
            ACTION_CLEAR_DEVICE_OWNER -> service.clearPrivateDns()
            else -> "error: unknown privileged action"
        }
    }

    // ------------------------------------------------------------- private DNS

    /**
     * The device-owner Private DNS setter is a system API, so it is called by
     * reflection. Two shapes have shipped: setGlobalPrivateDns(admin, mode, host)
     * and setGlobalPrivateDnsModeSpecifiedHost(admin, host).
     */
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

        try {
            val method = dpm.javaClass.getMethod(
                "setGlobalPrivateDns",
                ComponentName::class.java,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            val code = method.invoke(dpm, admin, MODE_PROVIDER_HOSTNAME, host) as Int
            return if (code == 0) {
                "ok: Private DNS enforced through " + host + ", no VPN slot used"
            } else {
                "error: Private DNS rejected, code " + code + " (2 means the host does not answer DNS-over-TLS on port 853)"
            }
        } catch (e: NoSuchMethodException) {
            // fall through to the other name
        } catch (e: Exception) {
            return "error: " + e.message
        }

        return try {
            val method = dpm.javaClass.getMethod(
                "setGlobalPrivateDnsModeSpecifiedHost",
                ComponentName::class.java,
                String::class.java
            )
            method.invoke(dpm, admin, host)
            "ok: Private DNS enforced through " + host + ", no VPN slot used"
        } catch (e: Exception) {
            "error: this Android build does not expose the device-owner Private DNS setter (" + e.message + ")"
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
        try {
            val method = dpm.javaClass.getMethod(
                "setGlobalPrivateDns",
                ComponentName::class.java,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            method.invoke(dpm, admin, MODE_OPPORTUNISTIC, null)
            return "ok: Private DNS no longer enforced"
        } catch (e: NoSuchMethodException) {
            // fall through
        } catch (e: Exception) {
            return "error: " + e.message
        }
        return try {
            val method = dpm.javaClass.getMethod("setGlobalPrivateDnsModeOpportunistic", ComponentName::class.java)
            method.invoke(dpm, admin)
            "ok: Private DNS no longer enforced"
        } catch (e: Exception) {
            "error: could not release Private DNS (" + e.message + ")"
        }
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

    /**
     * Full undo, in the right order: stop blocking, give Private DNS back, then
     * drop Device Owner so the app can be uninstalled normally.
     */
    @Suppress("DEPRECATION")
    private fun clearDeviceOwner(context: Context): String {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            return "ok: not device owner, nothing to clear"
        }
        val admin = ComponentName(context, AdminReceiver::class.java)
        val notes = StringBuilder()
        try {
            dpm.setUninstallBlocked(admin, context.packageName, false)
            notes.append("uninstall unblocked, ")
        } catch (e: Exception) {
            notes.append("uninstall still blocked (" + e.message + "), ")
        }
        notes.append(clearPrivateDns(context)).append(", ")
        return try {
            dpm.clearDeviceOwnerApp(context.packageName)
            "ok: " + notes + "device owner cleared. adb uninstall now works."
        } catch (e: Exception) {
            "error: " + notes + "could not clear device owner (" + e.message + ")"
        }
    }

    // ------------------------------------------------------------ local filter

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
            "error: could not start the filter (" + e.message + "). Use am start-foreground-service -n com.hajeb.blocker/.DnsVpnService"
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

    // ------------------------------------------------------------------ status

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
        }
        val mode = try {
            Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_MODE)
        } catch (e: Exception) {
            null
        }
        val host = try {
            Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_SERVER)
                ?: Settings.Global.getString(context.contentResolver, KEY_PRIVATE_DNS_HOSTNAME)
        } catch (e: Exception) {
            null
        }
        parts.add("private dns: " + (mode ?: "unknown") + (if (!host.isNullOrEmpty()) " (" + host + ")" else ""))
        return parts.joinToString(" | ")
    }
}
