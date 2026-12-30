package com.andrerinas.openheadunit.neta

import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Neta V battery range and arrival SOC calculator, 1:1 with BeeLauncher's
 * `EvRangeCalculator` + `EvEfficiency`.
 */
object NetaEvRangeCalculator {
    const val DEFAULT_RESERVE_SOC = 20
    const val BOTTOM_ZONE_SOC = 20
    const val TOP_DROP_SOC = 97
    const val TOP_DROP_KM_PER_PCT = 1.0
    const val USABLE_KM_PER_PCT = 2.9
    const val BOTTOM_KM_PER_PCT = 2.5

    data class EvRangeEstimate(
        val socPercent: Int,
        val reserveSoc: Int,
        val usableKm: Int,
        val reserveKm: Int,
        val isInReserve: Boolean
    ) {
        val totalRealKm: Int get() = usableKm + reserveKm
    }

    data class SocRefreshOption(val seconds: Int, val label: String)

    data class ChargingTipInfo(val isCharging: Boolean, val summary: String)

    val RESERVE_OPTIONS: List<Int> = listOf(10, 15, 20, 25, 30)

    val REFRESH_OPTIONS: List<SocRefreshOption> = listOf(
        SocRefreshOption(0, "ปิด (กดเอง)"),
        SocRefreshOption(30, "30 วินาที"),
        SocRefreshOption(60, "1 นาที"),
        SocRefreshOption(120, "2 นาที"),
        SocRefreshOption(180, "3 นาที"),
        SocRefreshOption(300, "5 นาที"),
        SocRefreshOption(600, "10 นาที")
    )

    private val SOC_REGEX = Regex("\\d{1,3}")
    private val HOUR_REGEX = Regex("(\\d+)\\s*(?:ชั่วโมง|ชม\\.?|h|hr)", RegexOption.IGNORE_CASE)
    private val MIN_REGEX = Regex("(\\d+)\\s*(?:นาที|น\\.?|m|min)", RegexOption.IGNORE_CASE)

    fun kmBetween(fromPct: Int, toPct: Int): Double {
        val lo = fromPct.coerceIn(0, 100)
        val hi = toPct.coerceIn(0, 100)
        if (hi <= lo) return 0.0

        var km = 0.0
        val bLo = max(lo, 0)
        val bHi = min(hi, BOTTOM_ZONE_SOC)
        if (bHi > bLo) {
            km += (bHi - bLo) * BOTTOM_KM_PER_PCT
        }

        val mLo = max(lo, BOTTOM_ZONE_SOC)
        val mHi = min(hi, TOP_DROP_SOC)
        if (mHi > mLo) {
            km += (mHi - mLo) * USABLE_KM_PER_PCT
        }

        val tLo = max(lo, TOP_DROP_SOC)
        val tHi = min(hi, 100)
        if (tHi > tLo) {
            km += (tHi - tLo) * TOP_DROP_KM_PER_PCT
        }
        return km
    }

    fun kmBetweenAtPace(fromSoc: Int, toSoc: Int, kmPerPct: Double = USABLE_KM_PER_PCT): Double {
        val factor = (kmPerPct / USABLE_KM_PER_PCT).coerceIn(0.55, 1.25)
        val lo = fromSoc.coerceIn(0, 100)
        val hi = toSoc.coerceIn(0, 100)
        if (hi <= lo) return 0.0
        return kmBetween(lo, min(hi, BOTTOM_ZONE_SOC)) * factor.coerceAtMost(1.0) +
            kmBetween(max(lo, BOTTOM_ZONE_SOC), hi) * factor
    }

    fun range(
        socPercent: Int,
        reserveSoc: Int,
        kmPerPct: Double = USABLE_KM_PER_PCT
    ): EvRangeEstimate {
        val soc = socPercent.coerceIn(0, 100)
        val res = reserveSoc.coerceIn(5, 50)
        val clampedPace = kmPerPct.coerceIn(1.595, 3.625)
        val usable = if (soc > res) kmBetweenAtPace(res, soc, clampedPace).roundToInt() else 0
        val reserve = kmBetweenAtPace(0, min(soc, res), clampedPace).roundToInt()
        return EvRangeEstimate(
            socPercent = soc,
            reserveSoc = res,
            usableKm = usable,
            reserveKm = reserve,
            isInReserve = soc <= res
        )
    }

    fun estimateArrivalSoc(
        currentSoc: Int,
        remainingKm: Double,
        kmPerPct: Double = USABLE_KM_PER_PCT
    ): Double {
        val soc = currentSoc.coerceIn(0, 100).toDouble()
        if (remainingKm <= 0.0) return soc
        val paceFactor = (kmPerPct.coerceIn(1.595, 3.625) / USABLE_KM_PER_PCT).coerceIn(0.45, 1.25)

        var curSoc = soc
        var rem = remainingKm

        if (curSoc > TOP_DROP_SOC.toDouble()) {
            val topRate = TOP_DROP_KM_PER_PCT * paceFactor
            val topKm = (curSoc - TOP_DROP_SOC.toDouble()) * topRate
            if (rem <= topKm) {
                return curSoc - (rem / topRate)
            }
            rem -= topKm
            curSoc = TOP_DROP_SOC.toDouble()
        }

        val drop: Double
        if (curSoc <= BOTTOM_ZONE_SOC.toDouble() || rem <= 0.0) {
            drop = rem / (paceFactor.coerceAtMost(1.0) * BOTTOM_KM_PER_PCT)
        } else {
            val midRate = USABLE_KM_PER_PCT * paceFactor
            val midKm = (curSoc - BOTTOM_ZONE_SOC.toDouble()) * midRate
            if (rem <= midKm) {
                drop = rem / midRate
            } else {
                rem -= midKm
                curSoc = BOTTOM_ZONE_SOC.toDouble()
                drop = rem / (paceFactor.coerceAtMost(1.0) * BOTTOM_KM_PER_PCT)
            }
        }
        return curSoc - drop
    }

    fun missingSocPercent(
        remainingKm: Double,
        totalRealKm: Int,
        kmPerPct: Double = USABLE_KM_PER_PCT
    ): Int? {
        if (remainingKm <= totalRealKm.toDouble()) return null
        val clampedPace = kmPerPct.coerceIn(1.595, 3.625)
        return ceil((remainingKm - totalRealKm.toDouble()) / clampedPace).toInt().coerceAtLeast(1)
    }

    fun parseSocText(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val match = SOC_REGEX.find(raw) ?: return null
        val value = match.value.toIntOrNull() ?: return null
        return if (value in 0..100) value else null
    }

    fun parseChargingTip(raw: String?): ChargingTipInfo {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ChargingTipInfo(false, "")
        if (!text.contains("กำลังชาร์จ") && !text.contains("Charging", ignoreCase = true)) {
            if (text.contains("ชาร์จเต็มแล้ว") || text.contains("Fully charged", ignoreCase = true)) {
                return ChargingTipInfo(false, "ชาร์จเต็มแล้ว")
            }
            return ChargingTipInfo(false, "")
        }
        val hours = HOUR_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val mins = MIN_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val summary = when {
            hours != null && hours > 0 && mins != null -> "ชาร์จเต็มใน $hours ชม. $mins น."
            hours != null && hours > 0 -> "ชาร์จเต็มใน $hours ชม."
            mins != null && mins > 0 -> "ชาร์จเต็มใน $mins น."
            else -> "กำลังชาร์จ"
        }
        return ChargingTipInfo(true, summary)
    }

    fun intervalLabel(seconds: Int): String =
        REFRESH_OPTIONS.firstOrNull { it.seconds == seconds }?.label
            ?: if (seconds <= 0) "ปิด (กดเอง)" else "$seconds วินาที"
}
