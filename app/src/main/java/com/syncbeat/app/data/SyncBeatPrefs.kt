package com.syncbeat.app.data

import android.content.Context

enum class DeviceRole(val label: String) {
    HOST("Host"),
    CLIENT("Client"),
}

/**
 * Lightweight synchronous SharedPreferences persistence for Phase 3 settings.
 * Avoids an extra DataStore dependency and eliminates startup role-toggle flicker.
 */
class SyncBeatPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var deviceRole: DeviceRole
        get() {
            val raw = prefs.getString(KEY_DEVICE_ROLE, DeviceRole.HOST.name)
            return DeviceRole.entries.firstOrNull { it.name == raw } ?: DeviceRole.HOST
        }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_ROLE, value.name).apply()
        }

    var manualHostIp: String
        get() = prefs.getString(KEY_MANUAL_HOST_IP, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_MANUAL_HOST_IP, value.trim()).apply()
        }

    companion object {
        private const val PREFS_NAME = "syncbeat_prefs"
        private const val KEY_DEVICE_ROLE = "device_role"
        private const val KEY_MANUAL_HOST_IP = "manual_host_ip"
    }
}
