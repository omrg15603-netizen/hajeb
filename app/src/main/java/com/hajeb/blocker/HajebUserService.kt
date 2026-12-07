package com.hajeb.blocker

import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * This service does not run in our process. Dhizuku binds it into its own
 * Device Owner process, which is how the DevicePolicyManager calls below carry
 * Device Owner rights without this app ever holding Device Owner itself.
 *
 * Dhizuku's own admin component is the Device Owner on the phone:
 *   com.rosan.dhizuku/.server.DhizukuDAReceiver
 */
class HajebUserService : Service() {

    private val dhizukuAdmin =
        ComponentName("com.rosan.dhizuku", "com.rosan.dhizuku.server.DhizukuDAReceiver")

    private val binder = object : IHajebPrivileged.Stub() {
        override fun setPrivateDns(host: String?): String {
            val value = host?.trim().orEmpty()
            if (value.isEmpty()) return "error: empty hostname"
            val dpm = getSystemService(DevicePolicyManager::class.java)
            return PrivateDns.apply(dpm, dhizukuAdmin, value)
        }

        override fun clearPrivateDns(): String {
            val dpm = getSystemService(DevicePolicyManager::class.java)
            return PrivateDns.clear(dpm, dhizukuAdmin)
        }

        override fun blockUninstall(packageName: String?): String {
            if (packageName.isNullOrEmpty()) return "error: empty package name"
            val dpm = getSystemService(DevicePolicyManager::class.java)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return "error: needs Android 5+"
            return try {
                dpm.setUninstallBlocked(dhizukuAdmin, packageName, true)
                "ok: uninstall blocked for $packageName, factory reset is the only way out"
            } catch (e: Exception) {
                "error: " + e.message
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
