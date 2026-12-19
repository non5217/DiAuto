package com.andrerinas.openheadunit.utils

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Watches the Neta illumination property published by MainUI. */
internal class CarIlluminationMonitor(private val onChange: (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var executor: ScheduledExecutorService? = null
    @Volatile private var generation = 0
    @Volatile var value: Boolean? = null
        private set

    fun start() {
        if (executor != null) return
        val token = ++generation
        val worker = Executors.newSingleThreadScheduledExecutor()
        executor = worker
        worker.scheduleWithFixedDelay({
            val signal = readSignal()
            if (signal != null && signal != value) {
                main.post {
                    if (generation == token && value != signal) {
                        value = signal
                        AppLog.i("Car ILL+ changed: on=$signal")
                        onChange(signal)
                    }
                }
            }
        }, 0, 500, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        generation++
        executor?.shutdownNow()
        executor = null
        value = null
    }

    private fun readSignal(): Boolean? {
        val property = try {
            val cls = Class.forName("android.os.SystemProperties")
            cls.getMethod("get", String::class.java, String::class.java)
                .invoke(null, "forfan_light_state", "") as? String
        } catch (_: Exception) {
            try {
                val process = ProcessBuilder("/system/bin/getprop", "forfan_light_state").start()
                process.inputStream.bufferedReader().use { it.readText() }.also { process.waitFor() }
            } catch (_: Exception) { null }
        }
        return when (property?.trim()?.lowercase()) {
            "on" -> true
            "off" -> false
            else -> null
        }
    }
}
