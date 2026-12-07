package com.hajeb.blocker

import android.app.admin.DeviceAdminReceiver

/**
 * Device admin receiver. Needed so the app can be promoted to Device Owner with
 *
 *   adb shell dpm set-device-owner com.hajeb.blocker/.AdminReceiver
 *
 * Once it is Device Owner it can block its own uninstall and pin itself as the
 * always-on VPN.
 */
class AdminReceiver : DeviceAdminReceiver()
