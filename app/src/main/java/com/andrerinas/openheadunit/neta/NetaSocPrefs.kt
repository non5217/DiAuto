package com.andrerinas.openheadunit.neta

import android.content.Context

/**
 * Persistence and auto-refresh policy for Neta V battery SOC readings and floating card options,
 * matching BeeLauncher's `SocRefreshPrefs` + `SocAutoReadPolicy`.
 */
object NetaSocPrefs {
    private const val PREFS = "neta_soc_refresh_prefs"
    private const val KEY_CARD_ENABLED = "battery_card_enabled"
    private const val KEY_SOC = "last_soc_pct"
    private const val KEY_CHARGING_TIP = "last_charging_tip"
    private const val KEY_UPDATED_MS = "last_updated_ms"
    private const val KEY_INTERVAL_SEC = "refresh_interval_sec"
    private const val KEY_RESERVE_PCT = "reserve_soc_pct"

    const val DEFAULT_INTERVAL_SEC = 300
    const val DEFAULT_RESERVE_PCT = 20
    const val USER_TOUCH_GRACE_MS = 2500L
    const val AFTER_REVERSE_MS = 10_000L

    data class SocSnapshot(
        val socPercent: Int?,
        val chargingTipRaw: String,
        val updatedAtMs: Long
    )

    fun isCardEnabled(context: Context): Boolean {
        val defaultEnabled = NetaBackCarMonitor.isNetaHeadUnit(context)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CARD_ENABLED, defaultEnabled)
    }

    fun setCardEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CARD_ENABLED, enabled)
            .apply()
    }

    fun loadSnapshot(context: Context): SocSnapshot {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val rawSoc = prefs.getInt(KEY_SOC, -1)
        val soc = if (rawSoc in 0..100) rawSoc else null
        val tip = prefs.getString(KEY_CHARGING_TIP, "") ?: ""
        val updatedMs = prefs.getLong(KEY_UPDATED_MS, 0L)
        return SocSnapshot(soc, tip, updatedMs)
    }

    fun saveSnapshot(
        context: Context,
        socPercent: Int,
        chargingTipRaw: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SOC, socPercent.coerceIn(0, 100))
            .putString(KEY_CHARGING_TIP, chargingTipRaw)
            .putLong(KEY_UPDATED_MS, nowMs)
            .apply()
    }

    fun getIntervalSeconds(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_INTERVAL_SEC, DEFAULT_INTERVAL_SEC)
            .coerceAtLeast(0)

    fun setIntervalSeconds(context: Context, seconds: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_INTERVAL_SEC, seconds.coerceAtLeast(0))
            .apply()
    }

    fun getReservePercent(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_RESERVE_PCT, DEFAULT_RESERVE_PCT)
            .coerceIn(10, 30)

    fun setReservePercent(context: Context, percent: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_RESERVE_PCT, percent.coerceIn(10, 30))
            .apply()
    }

    fun shouldSkipAutoRefresh(
        isManual: Boolean,
        hasWindowFocus: Boolean,
        overlayBlocking: Boolean,
        isUserTouchingScreen: Boolean,
        nowElapsedMs: Long,
        lastTouchUpElapsedMs: Long,
        reversing: Boolean?,
        msSinceReverse: Long?
    ): Boolean {
        if (reversing == true) return true
        if (!isManual && msSinceReverse != null && msSinceReverse < AFTER_REVERSE_MS) {
            return true
        }
        if (isManual) return false
        if (!hasWindowFocus || overlayBlocking || isUserTouchingScreen) {
            return true
        }
        if (lastTouchUpElapsedMs > 0L) {
            val dt = nowElapsedMs - lastTouchUpElapsedMs
            if (dt in 0 until USER_TOUCH_GRACE_MS) {
                return true
            }
        }
        return false
    }
}
