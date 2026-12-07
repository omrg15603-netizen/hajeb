package com.hajeb.blocker

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Build

/**
 * The device-owner Private DNS setter is a system API, so it is reached by
 * reflection. Two shapes have shipped: setGlobalPrivateDns(admin, mode, host)
 * and setGlobalPrivateDnsModeSpecifiedHost(admin, host).
 */
object PrivateDns {

    private const val MODE_OPPORTUNISTIC = 2
    private const val MODE_PROVIDER_HOSTNAME = 3

    fun apply(dpm: DevicePolicyManager, admin: ComponentName, host: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "error: Private DNS enforcement needs Android 9 or newer"
        }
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
            // try the other shipped name below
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

    fun clear(dpm: DevicePolicyManager, admin: ComponentName): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "error: Private DNS enforcement needs Android 9 or newer"
        }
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
            // try the other shipped name below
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
}
