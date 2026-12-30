package com.andrerinas.openheadunit.neta

import com.andrerinas.openheadunit.aap.AapMessage
import com.andrerinas.openheadunit.aap.VideoFragmentAssembler
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.utils.AppLog
import java.io.ByteArrayOutputStream

/**
 * Fragment reassembler + wire-level protobuf parser for Android Auto `Channel.ID_NAV` (ch=10),
 * 1:1 with BeeLauncher's `AapFrameAssembler` + `ProtoReader` + `AapMessages.parseNavigationStatusMessage`.
 *
 * Why both are needed:
 * 1. `NavigationState` (`0x8006`) and large `ID_NAV` messages exceed AAP's 16 KB frame limit and
 *    arrive split across `FLAG_FIRST (9)`, `FLAG_MIDDLE (8)`, `FLAG_LAST (10)`. Continuation
 *    fragments carry no 2-byte `msgType` header, so without reassembly their first two raw bytes
 *    can fall in `0..31` and be dropped or misrouted before reaching `AapNavigation`.
 * 2. Parsing `0x8002`, `0x8003`, `0x8006`, `0x8007` directly from wire fields avoids losing
 *    `remainingDistanceKm` when `0x8007` (`CURRENT_POSITION`) arrives before `0x8003` (`ACTIVE`)
 *    or across `REROUTING -> ACTIVE` transitions while parked.
 */
internal class NetaAapNavAssembler {

    sealed class FrameOutcome {
        object NotNavPayload : FrameOutcome()
        object ConsumedFragment : FrameOutcome()
        data class Complete(val message: AapMessage) : FrameOutcome()
    }

    private val buffer = ByteArrayOutputStream()
    private var assembling = false

    fun onFrame(message: AapMessage): FrameOutcome {
        if (message.channel != Channel.ID_NAV) return FrameOutcome.NotNavPayload
        val flags = message.flags.toInt() and 0xFF
        // Control messages on ID_NAV (e.g. ChannelOpenRequest, flags = 0x0F -> bit 0x04 set)
        // must pass untouched to AapControlGateway.
        if ((flags and FLAG_CONTROL_BIT) != 0) {
            return FrameOutcome.NotNavPayload
        }

        return when (flags) {
            VideoFragmentAssembler.FLAG_SINGLE -> {
                if (assembling) {
                    buffer.reset()
                    assembling = false
                }
                FrameOutcome.Complete(message)
            }
            VideoFragmentAssembler.FLAG_FIRST -> {
                buffer.reset()
                if (message.size > 0 && message.size <= MAX_NAV_MESSAGE_BYTES) {
                    buffer.write(message.data, 0, message.size)
                    assembling = true
                } else {
                    assembling = false
                }
                FrameOutcome.ConsumedFragment
            }
            VideoFragmentAssembler.FLAG_MIDDLE -> {
                if (assembling && message.size > 0) {
                    if (buffer.size() + message.size <= MAX_NAV_MESSAGE_BYTES) {
                        buffer.write(message.data, 0, message.size)
                    } else {
                        AppLog.w("NetaNav: Dropping oversized fragmented ID_NAV message")
                        buffer.reset()
                        assembling = false
                    }
                }
                FrameOutcome.ConsumedFragment
            }
            VideoFragmentAssembler.FLAG_LAST -> {
                if (!assembling) {
                    return FrameOutcome.ConsumedFragment
                }
                assembling = false
                if (message.size > 0 && buffer.size() + message.size <= MAX_NAV_MESSAGE_BYTES) {
                    buffer.write(message.data, 0, message.size)
                } else if (buffer.size() + message.size > MAX_NAV_MESSAGE_BYTES) {
                    buffer.reset()
                    return FrameOutcome.ConsumedFragment
                }
                val full = buffer.toByteArray()
                buffer.reset()
                if (full.size < 2) {
                    return FrameOutcome.ConsumedFragment
                }
                val msgType = ((full[0].toInt() and 0xFF) shl 8) or (full[1].toInt() and 0xFF)
                val assembled = AapMessage(
                    Channel.ID_NAV,
                    VideoFragmentAssembler.FLAG_SINGLE.toByte(),
                    msgType,
                    2,
                    full.size,
                    full
                )
                FrameOutcome.Complete(assembled)
            }
            else -> FrameOutcome.NotNavPayload
        }
    }

    fun reset() {
        buffer.reset()
        assembling = false
    }

    companion object {
        private const val FLAG_CONTROL_BIT = 0x04
        private const val MAX_NAV_MESSAGE_BYTES = 1024 * 1024 // 1 MB cap
    }
}

object NetaAapNavWireParser {
    const val MSG_CLUSTER_START = 32769          // 0x8001
    const val MSG_CLUSTER_STOP = 32770           // 0x8002
    const val MSG_NAVIGATION_STATUS = 32771      // 0x8003
    const val MSG_NAVIGATION_STATE = 32774       // 0x8006
    const val MSG_CURRENT_POSITION = 32775       // 0x8007

    private val NUMBER_TOKEN_REGEX = Regex("[-+]?\\d+(?:[.,]\\d+)*")

    data class WireField(
        val fieldNumber: Int,
        val wireType: Int,
        val varintValue: Long = 0L,
        val bytesValue: ByteArray = EMPTY_BYTES
    ) {
        fun asInt(): Int = varintValue.toInt()
        fun asString(): String = String(bytesValue, Charsets.UTF_8)
    }

    private val EMPTY_BYTES = ByteArray(0)

    fun parseNavMessage(
        msgType: Int,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset
    ): NetaNavStateBus.NavUpdate? {
        if (length < 0 || offset < 0 || offset + length > data.size) return null

        return when (msgType) {
            MSG_CLUSTER_STOP -> NetaNavStateBus.NavUpdate(
                isActive = false,
                destinationAddress = null,
                destinationCount = null,
                remainingDistanceKm = null,
                etaSeconds = null
            )

            MSG_NAVIGATION_STATUS -> {
                val fields = parseWireFields(data, offset, length)
                val status = fields.firstOrNull { it.fieldNumber == 1 && it.wireType == 0 }?.asInt() ?: 0
                // 1 = ACTIVE, 3 = REROUTING
                val active = (status == 1 || status == 3)
                NetaNavStateBus.NavUpdate(
                    isActive = active,
                    destinationAddress = null,
                    destinationCount = null,
                    remainingDistanceKm = null,
                    etaSeconds = null
                )
            }

            MSG_NAVIGATION_STATE -> {
                val fields = parseWireFields(data, offset, length)
                val dests = parseDestinations(fields)
                val lastNonBlank = dests.lastOrNull { it.isNotBlank() }
                val destCount = fields.count {
                    it.fieldNumber == 2 && it.wireType == 2 && it.bytesValue.isNotEmpty()
                }
                if (lastNonBlank == null && destCount == 0) {
                    null
                } else {
                    NetaNavStateBus.NavUpdate(
                        isActive = null,
                        destinationAddress = lastNonBlank,
                        destinationCount = destCount.takeIf { it > 0 },
                        remainingDistanceKm = null,
                        etaSeconds = null
                    )
                }
            }

            MSG_CURRENT_POSITION -> {
                val fields = parseWireFields(data, offset, length)
                val destDistFields = fields.filter { it.fieldNumber == 2 && it.wireType == 2 }
                var remainingKm: Double? = null
                var etaSec: Long? = null

                for (dd in destDistFields) {
                    val sub = parseWireFields(dd.bytesValue)
                    val distBytes = sub.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }?.bytesValue
                    val km = distBytes?.let { parseNavigationDistanceKm(it) }
                    if (km != null && km >= 0.0) {
                        remainingKm = km
                    }
                    val eta = sub.firstOrNull { it.fieldNumber == 3 && it.wireType == 0 }?.varintValue
                    if (eta != null && eta > 0L) {
                        etaSec = eta
                    }
                }

                if (remainingKm == null && etaSec == null) {
                    null
                } else {
                    NetaNavStateBus.NavUpdate(
                        isActive = if (remainingKm != null) true else null,
                        destinationAddress = null,
                        destinationCount = null,
                        remainingDistanceKm = remainingKm,
                        etaSeconds = etaSec
                    )
                }
            }

            else -> null
        }
    }

    /**
     * Parses `NavigationDistance` wire bytes into kilometers, matching BeeLauncher's
     * `AapMessages.parseNavigationDistanceKm` (including unit=0 fallback and localized decimals).
     */
    fun parseNavigationDistanceKm(bytes: ByteArray): Double? {
        val fields = parseWireFields(bytes)
        val metersVarint = fields.firstOrNull { it.fieldNumber == 1 && it.wireType == 0 }?.varintValue
        if (metersVarint != null && metersVarint > 0L && metersVarint <= Int.MAX_VALUE.toLong()) {
            return metersVarint.toDouble() / 1000.0
        }

        val rawDisplay = fields.firstOrNull { it.fieldNumber == 2 && it.wireType == 2 }
            ?.asString()
            ?.trim()
        val units = fields.firstOrNull { it.fieldNumber == 3 && it.wireType == 0 }?.asInt() ?: 0
        val parsedDisplay = parseLocalizedNumber(rawDisplay, units)
        if (parsedDisplay == null) {
            return if (metersVarint != null && metersVarint == 0L) 0.0 else null
        }

        return when (units) {
            1 -> parsedDisplay / 1000.0             // METERS
            2, 3 -> parsedDisplay                   // KILOMETERS, KILOMETERS_P1
            4, 5 -> parsedDisplay * 1.609344        // MILES, MILES_P1
            6 -> parsedDisplay * 0.0003048          // FEET
            7 -> parsedDisplay * 0.0009144          // YARDS
            else -> {
                // Unit omitted (0 = UNKNOWN_DISTANCE_UNIT): inspect suffix if any, else km
                // (1:1 with BeeLauncher's default branch).
                val lower = rawDisplay.orEmpty().lowercase()
                val explicitlyMeters = (lower.endsWith(" m") || lower.endsWith("ม.") || lower.endsWith(" เมตร")) &&
                    !lower.contains("km") && !lower.contains("กม")
                when {
                    explicitlyMeters -> parsedDisplay / 1000.0
                    metersVarint != null && metersVarint > 0L -> metersVarint.toDouble() / 1000.0
                    else -> parsedDisplay
                }
            }
        }
    }

    private fun parseLocalizedNumber(raw: String?, units: Int): Double? {
        if (raw.isNullOrBlank()) return null
        val token = NUMBER_TOKEN_REGEX.find(raw)?.value ?: return null
        val normalized = when {
            token.contains('.') && token.contains(',') -> {
                // Whichever separator appears last is the decimal separator.
                if (token.lastIndexOf(',') > token.lastIndexOf('.')) {
                    token.replace(".", "").replace(',', '.')
                } else {
                    token.replace(",", "")
                }
            }
            token.contains(',') -> {
                val parts = token.split(',')
                // Single comma with 1-2 trailing digits (e.g. "12,4" km) -> decimal comma;
                // 3 trailing digits on meters/unknown (e.g. "1,250") -> thousands separator.
                val after = parts.last()
                if (parts.size == 2 && (after.length in 1..2 || units in listOf(3, 5))) {
                    token.replace(',', '.')
                } else {
                    token.replace(",", "")
                }
            }
            else -> token
        }
        return normalized.toDoubleOrNull()
    }

    private fun parseDestinations(topFields: List<WireField>): List<String> {
        val destFields = topFields.filter {
            it.fieldNumber == 2 && it.wireType == 2 && it.bytesValue.isNotEmpty()
        }
        val out = ArrayList<String>(destFields.size)
        for (df in destFields) {
            val sub = parseWireFields(df.bytesValue)
            val f1 = sub.firstOrNull {
                it.fieldNumber == 1 && it.wireType == 2 && it.bytesValue.isNotEmpty()
            }
            val text = when {
                f1 != null && looksLikeUtf8Text(f1.bytesValue) -> f1.asString().trim()
                looksLikeUtf8Text(df.bytesValue) -> df.asString().trim()
                else -> sub.firstOrNull {
                    it.wireType == 2 && it.bytesValue.isNotEmpty() && looksLikeUtf8Text(it.bytesValue)
                }?.asString()?.trim().orEmpty()
            }
            out.add(text)
        }
        return out
    }

    private fun looksLikeUtf8Text(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > 512) return false
        val str = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return false
        if (str.isBlank()) return false
        var printable = 0
        for (ch in str) {
            if (ch == '\uFFFD') return false
            if (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') return false
            if (!Character.isISOControl(ch)) printable++
        }
        return printable > 0
    }

    fun parseWireFields(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset
    ): List<WireField> {
        val out = ArrayList<WireField>()
        val end = (offset + length).coerceAtMost(bytes.size)
        var pos = offset.coerceAtLeast(0)

        while (pos < end) {
            val tagPair = readVarint(bytes, pos, end) ?: break
            val tag = tagPair.first
            pos = tagPair.second
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            if (fieldNum <= 0) break

            when (wireType) {
                0 -> { // Varint
                    val vPair = readVarint(bytes, pos, end) ?: return out
                    pos = vPair.second
                    out.add(WireField(fieldNum, 0, varintValue = vPair.first))
                }
                1 -> { // 64-bit fixed
                    if (pos + 8 > end) return out
                    pos += 8
                    out.add(WireField(fieldNum, 1))
                }
                2 -> { // Length-delimited
                    val lenPair = readVarint(bytes, pos, end) ?: return out
                    val len = lenPair.first.toInt()
                    pos = lenPair.second
                    if (len < 0 || pos + len > end) return out
                    val slice = bytes.copyOfRange(pos, pos + len)
                    pos += len
                    out.add(WireField(fieldNum, 2, bytesValue = slice))
                }
                5 -> { // 32-bit fixed
                    if (pos + 4 > end) return out
                    pos += 4
                    out.add(WireField(fieldNum, 5))
                }
                else -> return out
            }
        }
        return out
    }

    private fun readVarint(bytes: ByteArray, start: Int, end: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < end && shift < 64) {
            val b = bytes[pos].toInt() and 0xFF
            pos++
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return Pair(result, pos)
            }
            shift += 7
        }
        return null
    }
}
