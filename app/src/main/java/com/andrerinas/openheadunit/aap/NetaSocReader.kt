package com.andrerinas.openheadunit.aap

import java.io.File

/** Reads the existing Neta V state heartbeat without accessing the MCU. */
internal object NetaSocReader {
    private val file = File("/sdcard/Android/data/com.neta.vclimate/files/carstate.txt")
    private val rawPattern = Regex("(?:^|\\s)socraw=(\\d+)(?:\\s|$)")
    private val timePattern = Regex("(?:^|\\s)ts=(\\d+)(?:\\s|$)")

    fun percent(now: Long = System.currentTimeMillis()): Int? = try {
        val line = file.bufferedReader().use { it.readLine() }.orEmpty()
        val timestamp = timePattern.find(line)?.groupValues?.get(1)?.toLongOrNull()
        val raw = rawPattern.find(line)?.groupValues?.get(1)?.toIntOrNull()
        if (!line.startsWith("v=1 ") || line.contains(" err=") || timestamp == null ||
            now - timestamp !in 0L..90_000L || raw == null || raw !in 0..10000) null
        else raw / 100
    } catch (_: Exception) { null }
}
