package com.andrerinas.openheadunit.utils

import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Monitors the Neta V headlight / illumination signal exposed via the `forfan_light_state`
 * system property (`on` = night, `off` = day) on a dedicated background thread.
 *
 * Ported 1:1 from the previously installed `com.andrerinas.headunitrevived` build on the car.
 */
internal class CarIlluminationMonitor(
    private val onChange: (Boolean) -> Unit
) {
    private var executor: ScheduledExecutorService? = null
    @Volatile
    private var generation: Int = 0
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    var value: Boolean? = null
        private set

    fun start() {
        if (executor != null) return
        generation++
        val token = generation
        val worker = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "CarIlluminationMonitor").apply { isDaemon = true }
        }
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
        }, 0L, 500L, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        generation++
        executor?.shutdownNow()
        executor = null
        value = null
    }

    private fun readSignal(): Boolean? {
        val property: String? = try {
            val method = Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
            method.invoke(null, "forfan_light_state", "") as? String
        } catch (_: Exception) {
            try {
                val process = ProcessBuilder("/system/bin/getprop", "forfan_light_state").start()
                val text = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use {
                    it.readText()
                }
                process.waitFor()
                text
            } catch (_: Exception) {
                null
            }
        }
        val normalized = property?.trim()?.lowercase(Locale.ROOT)
        return when (normalized) {
            "on" -> true
            "off" -> false
            else -> null
        }
    }
}
