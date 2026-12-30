package com.andrerinas.openheadunit.neta

import kotlin.math.roundToInt

/**
 * Data model, auto-hide policy, and Thai display text builder for the floating Android Auto
 * navigation battery card, 1:1 with BeeLauncher's `NavBatteryCard.kt`.
 */
data class NavBatteryCardModel(
    val socPercent: Int,
    val reservePercent: Int,
    val titleThai: String,
    val socLabel: String,
    val rangeLabel: String,
    val detailThai: String,
    val detailPending: Boolean,
    val arrivalPercent: Int?,
    val arrivalInReserve: Boolean,
    val batteryShortPercent: Int? = null
)

class NavBatteryCardPolicy(
    private val returnAfterTouchMs: Long = RETURN_AFTER_TOUCH_MS,
    private val afterRouteChangeMs: Long = AFTER_ROUTE_CHANGE_MS
) {
    private var navActive: Boolean = false
    private var lastDestination: String? = null
    private var lastDestinationCount: Int? = null
    private var lastTouchMs: Long? = null
    private var hiddenUntilMs: Long? = null

    fun onNavigation(
        active: Boolean?,
        destination: String? = null,
        destinationCount: Int? = null,
        nowMs: Long? = null
    ) {
        if (active == false) {
            navActive = false
            lastDestination = null
            lastDestinationCount = null
            lastTouchMs = null
            hiddenUntilMs = null
            return
        }

        if (active == true && !navActive) {
            navActive = true
            lastTouchMs = null
            hiddenUntilMs = null
        }

        var routeChanged = false
        val cleanDest = destination?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanDest != null) {
            if (navActive && lastDestination != null && cleanDest != lastDestination) {
                routeChanged = true
            }
            lastDestination = cleanDest
        }

        if (destinationCount != null && destinationCount > 0) {
            if (navActive && lastDestinationCount != null && destinationCount != lastDestinationCount) {
                routeChanged = true
            }
            lastDestinationCount = destinationCount
        }

        if (routeChanged) {
            lastTouchMs = null
            hiddenUntilMs = nowMs?.let { it + afterRouteChangeMs }
        }
    }

    fun onTouch(nowMs: Long) {
        lastTouchMs = nowMs
        hiddenUntilMs = null
    }

    fun isVisible(nowMs: Long): Boolean {
        if (!navActive) return false
        val hideUntil = hiddenUntilMs
        if (hideUntil != null && nowMs < hideUntil) return false
        val touchedAt = lastTouchMs
        return touchedAt == null || (nowMs - touchedAt) >= returnAfterTouchMs
    }

    fun msUntilReturn(nowMs: Long): Long? {
        if (!navActive) return null
        val fromRoute = hiddenUntilMs?.let { it - nowMs }?.takeIf { it > 0L }
        val fromTouch = lastTouchMs?.let { (it + returnAfterTouchMs) - nowMs }?.takeIf { it > 0L }
        return listOfNotNull(fromRoute, fromTouch).maxOrNull()
    }

    companion object {
        const val RETURN_AFTER_TOUCH_MS = 20_000L
        const val AFTER_ROUTE_CHANGE_MS = 8_000L
    }
}

object NavBatteryCardText {
    const val WAITING_FOR_DISTANCE_THAI = "ถึงปลายทาง: รอข้อมูลระยะทาง"

    fun build(
        socPercent: Int?,
        reservePercent: Int,
        arrivalSocPercent: Double? = null,
        remainingKm: Double? = null,
        kmPerPct: Double = NetaEvRangeCalculator.USABLE_KM_PER_PCT
    ): NavBatteryCardModel? {
        if (socPercent == null) return null
        val soc = socPercent.coerceIn(0, 100)
        val reserve = reservePercent.coerceIn(5, 50)
        val est = NetaEvRangeCalculator.range(soc, reserve, kmPerPct)
        val displayKm = if (est.isInReserve) est.reserveKm else est.usableKm

        val socLabel = "$soc%"
        val rangeLabel = "วิ่งได้ ~$displayKm กม."

        val arrivalPct: Int? = if (remainingKm == null || remainingKm <= 0.0) {
            null
        } else {
            val rawArrival = arrivalSocPercent
                ?: NetaEvRangeCalculator.estimateArrivalSoc(soc, remainingKm, kmPerPct)
            rawArrival.coerceIn(0.0, soc.toDouble()).roundToInt()
        }

        val shortPct: Int? = if (remainingKm != null && remainingKm > 0.0) {
            NetaEvRangeCalculator.missingSocPercent(remainingKm, est.totalRealKm, kmPerPct)
        } else {
            null
        }

        val detail = when {
            shortPct != null -> "ขาด ~$shortPct% · ชาร์จก่อน กม.ที่ ~$displayKm"
            arrivalPct != null -> "ใช้แบต ${soc - arrivalPct}% · ถึงแล้วเหลือ $arrivalPct%"
            else -> WAITING_FOR_DISTANCE_THAI
        }

        return NavBatteryCardModel(
            socPercent = soc,
            reservePercent = reserve,
            titleThai = "$socLabel · $rangeLabel",
            socLabel = socLabel,
            rangeLabel = rangeLabel,
            detailThai = detail,
            detailPending = arrivalPct == null,
            arrivalPercent = arrivalPct,
            arrivalInReserve = arrivalPct != null && arrivalPct < reserve,
            batteryShortPercent = shortPct
        )
    }
}
