package com.syncbeat.app.ui

import java.util.Locale

/**
 * Thread-safe bounded diagnostic log using monotonic System.nanoTime() offsets
 * (no wall-clock timestamps).
 */
class DiagnosticsLog(
    private val maxEntries: Int = 1_000,
) {
    private val startEpochNs = System.nanoTime()
    private val entries = ArrayDeque<String>(maxEntries)
    private val lock = Any()

    fun appendApp(message: String): List<String> {
        val elapsedMs = (System.nanoTime() - startEpochNs) / 1_000_000L
        val minutes = elapsedMs / 60_000L
        val seconds = (elapsedMs % 60_000L) / 1_000L
        val millis = elapsedMs % 1_000L
        val line = String.format(Locale.US, "[+%02d:%02d.%03d] %s", minutes, seconds, millis, message)
        return appendRaw(line)
    }

    fun appendRaw(formattedLine: String): List<String> = synchronized(lock) {
        if (entries.size >= maxEntries) {
            entries.removeFirst()
        }
        entries.addLast(formattedLine)
        entries.toList()
    }

    fun clear(): List<String> = synchronized(lock) {
        entries.clear()
        emptyList()
    }
}
