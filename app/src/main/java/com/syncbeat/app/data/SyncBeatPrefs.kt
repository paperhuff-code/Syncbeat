package com.syncbeat.app.data

import android.content.Context
import com.syncbeat.app.shizuku.TargetApps

enum class DeviceRole(val label: String) {
    HOST("Host"),
    CLIENT("Client"),
}

/**
 * Lightweight synchronous SharedPreferences persistence for SyncBeat settings.
 * Avoids an extra DataStore dependency and eliminates startup role-toggle flicker.
 */
class SyncBeatPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val ownPackage = context.applicationContext.packageName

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

    var manualOffsetMs: Float
        get() = prefs.getFloat(KEY_MANUAL_OFFSET_MS, 0.0f).coerceIn(MIN_MANUAL_OFFSET_MS, MAX_MANUAL_OFFSET_MS)
        set(value) {
            prefs.edit()
                .putFloat(KEY_MANUAL_OFFSET_MS, value.coerceIn(MIN_MANUAL_OFFSET_MS, MAX_MANUAL_OFFSET_MS))
                .apply()
        }

    /**
     * Persistent Host capture allowlist. Defaults to Spotify + YouTube Music on first launch
     * (when the key is absent), respects an explicitly saved empty set, and always excludes
     * SyncBeat itself to prevent audio feedback loops.
     */
    var allowedPackages: Set<String>
        get() {
            val raw = if (prefs.contains(KEY_ALLOWED_PACKAGES)) {
                prefs.getStringSet(KEY_ALLOWED_PACKAGES, emptySet()).orEmpty()
            } else {
                TargetApps.DEFAULT_PACKAGES
            }
            return raw
                .map { it.trim() }
                .filter { it.isNotEmpty() && !isSelfPackage(it) }
                .toSet()
        }
        set(value) {
            val sanitized = value
                .map { it.trim() }
                .filter { it.isNotEmpty() && !isSelfPackage(it) }
                .toSet()
            prefs.edit().putStringSet(KEY_ALLOWED_PACKAGES, sanitized).apply()
        }

    private fun isSelfPackage(pkg: String): Boolean =
        pkg == TargetApps.SELF_PACKAGE || pkg == ownPackage

    companion object {
        const val MIN_MANUAL_OFFSET_MS = -150.0f
        const val MAX_MANUAL_OFFSET_MS = 150.0f
        private const val PREFS_NAME = "syncbeat_prefs"
        private const val KEY_DEVICE_ROLE = "device_role"
        private const val KEY_MANUAL_HOST_IP = "manual_host_ip"
        private const val KEY_MANUAL_OFFSET_MS = "manual_offset_ms"
        private const val KEY_ALLOWED_PACKAGES = "allowed_packages"
    }
}
