package com.wheellog.shared

/**
 * Binary telemetry frame phone -> Huawei watch (contract v1).
 *
 * Wire format: 26 bytes, little-endian, versioned by the first byte.
 * Layout (see docs/03-huawei-d2-watch-session.md, section 4):
 *
 * | # | field       | type | unit      | unknown value |
 * |---|-------------|------|-----------|---------------|
 * | 0 | version     | u8   | -         | -             |
 * | 1 | speed       | u8   | 0.5 km/h  | -             |
 * | 2 | batt engine | u8   | %         | 255           |
 * | 3 | batt raw    | u8   | %         | 255           |
 * | 4 | range       | u16  | 0.1 km    | 0xFFFF        |
 * | 6 | range safe  | u16  | 0.1 km    | 0xFFFF        |
 * | 8 | voltage     | u16  | 0.01 V    | -             |
 * | 10| current     | s16  | 0.1 A     | -             |
 * | 12| power       | s16  | W         | -             |
 * | 14| pwm         | u8   | %         | -             |
 * | 15| temp motor  | s8   | C         | 127           |
 * | 16| temp air    | s8   | C         | 127           |
 * | 17| dist trip   | u16  | 0.01 km   | -             |
 * | 19| wh per km   | u16  | 0.1 Wh/km | 0xFFFF        |
 * | 21| alarm       | u8   | bit mask  | -             |
 * | 22| timestamp   | u32  | seconds   | -             |
 *
 * The Wear Engine channel is string based on the watch side, so the frame
 * travels as a lowercase hex envelope ([encodeHex]/[decodeHex]) to keep the
 * payload ASCII safe: 52 characters, well inside the 1 KB message limit.
 *
 * This class is pure Kotlin/JVM: it is the single source of truth for the
 * contract and is mirrored by `utils/telemetry.js` in the watch project.
 */
data class TelemetryFrame(
    val speedKmh: Double = 0.0,
    /** Engine (model) SOC in percent, 0..100 or [UNKNOWN_U8] when no estimate. */
    val batteryEnginePercent: Int = UNKNOWN_U8,
    /** Raw SOC as reported by the wheel, 0..100 or [UNKNOWN_U8]. */
    val batteryRawPercent: Int = UNKNOWN_U8,
    /** Remaining range in km, null when the engine has no estimate yet. */
    val rangeKm: Double? = null,
    /** Conservative ("guaranteed") remaining range in km, null when unknown. */
    val rangeSafeKm: Double? = null,
    val voltageV: Double = 0.0,
    val currentA: Double = 0.0,
    val powerW: Double = 0.0,
    val pwmPercent: Int = 0,
    /** Motor temperature in C, [UNKNOWN_S8] when unknown. */
    val motorTempC: Int = UNKNOWN_S8,
    /** Air temperature in C, null when unknown. */
    val airTempC: Int? = null,
    /** Trip distance in km. */
    val tripKm: Double = 0.0,
    /** Current consumption estimate in Wh/km, null when unknown. */
    val whPerKm: Double? = null,
    /** Alarm bit mask (Alarms.alarm). */
    val alarmBits: Int = 0,
    /** Unix time in seconds (u32). */
    val timestampSec: Long = 0L,
) {

    fun encode(): ByteArray {
        val out = ByteArray(SIZE)
        out[0] = VERSION.toByte()
        out[1] = encodeSpeed(speedKmh)
        out[2] = encodePercent(batteryEnginePercent)
        out[3] = encodePercent(batteryRawPercent)
        putU16(out, 4, encodeKm01(rangeKm))
        putU16(out, 6, encodeKm01(rangeSafeKm))
        putU16(out, 8, encodeVoltage(voltageV))
        putS16(out, 10, encodeCurrent(currentA))
        putS16(out, 12, encodePower(powerW))
        out[14] = encodePwm(pwmPercent)
        out[15] = encodeTemp(motorTempC)
        out[16] = encodeTemp(airTempC)
        putU16(out, 17, encodeKm02(tripKm))
        putU16(out, 19, encodeWhPerKm(whPerKm))
        out[21] = (alarmBits and 0xFF).toByte()
        putU32(out, 22, timestampSec)
        return out
    }

    /** ASCII safe transport envelope: lowercase hex, 2 * [SIZE] characters. */
    fun encodeHex(): String {
        val bytes = encode()
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            out.append(HEX_DIGITS[(b.toInt() shr 4) and 0x0F])
            out.append(HEX_DIGITS[b.toInt() and 0x0F])
        }
        return out.toString()
    }

    companion object {
        const val VERSION = 1
        const val SIZE = 26

        /** Sentinel for "no value" in unsigned byte fields (battery percents). */
        const val UNKNOWN_U8 = 255
        /** Sentinel for "no value" in unsigned short fields (range, Wh/km). */
        const val UNKNOWN_U16 = 0xFFFF
        /** Sentinel for "no value" in signed byte fields (temperatures). */
        const val UNKNOWN_S8 = 127

        private const val MAX_U16 = 0xFFFF
        private const val MAX_U32 = 0xFFFFFFFFL
        private const val HEX_DIGITS = "0123456789abcdef"

        fun decode(bytes: ByteArray): TelemetryFrame {
            require(bytes.size >= SIZE) {
                "telemetry frame too short: ${bytes.size} < $SIZE"
            }
            val version = bytes[0].toInt() and 0xFF
            require(version == VERSION) {
                "unsupported telemetry frame version: $version"
            }
            return TelemetryFrame(
                speedKmh = (bytes[1].toInt() and 0xFF) * 0.5,
                batteryEnginePercent = bytes[2].toInt() and 0xFF,
                batteryRawPercent = bytes[3].toInt() and 0xFF,
                rangeKm = decodeKm01(getU16(bytes, 4)),
                rangeSafeKm = decodeKm01(getU16(bytes, 6)),
                voltageV = getU16(bytes, 8) * 0.01,
                currentA = getS16(bytes, 10) * 0.1,
                powerW = getS16(bytes, 12).toDouble(),
                pwmPercent = bytes[14].toInt() and 0xFF,
                motorTempC = bytes[15].toInt(),
                airTempC = decodeTemp(bytes[16].toInt()),
                tripKm = getU16(bytes, 17) * 0.01,
                whPerKm = decodeWhPerKm(getU16(bytes, 19)),
                alarmBits = bytes[21].toInt() and 0xFF,
                timestampSec = getU32(bytes, 22),
            )
        }

        fun decodeHex(hex: String): TelemetryFrame {
            require(hex.length == SIZE * 2) {
                "telemetry frame hex must be ${SIZE * 2} chars, got ${hex.length}"
            }
            val bytes = ByteArray(SIZE)
            for (i in 0 until SIZE) {
                val hi = hexDigit(hex[i * 2])
                val lo = hexDigit(hex[i * 2 + 1])
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return decode(bytes)
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> throw IllegalArgumentException("bad hex char: '$c'")
        }

        // --- scalers ------------------------------------------------------

        private fun encodeSpeed(kmh: Double): Byte =
            clampLong(Math.round(kmh * 2.0), 0, 0xFF).toByte()

        /** Unknown (255 / negative input) passes through as the sentinel. */
        private fun encodePercent(percent: Int): Byte =
            if (percent < 0 || percent == UNKNOWN_U8) UNKNOWN_U8.toByte()
            else clampLong(percent.toLong(), 0, 100).toByte()

        private fun encodeKm01(km: Double?): Int =
            if (km == null) UNKNOWN_U16
            else clampLong(Math.round(km * 10.0), 0, UNKNOWN_U16 - 1)

        private fun decodeKm01(raw: Int): Double? =
            if (raw == UNKNOWN_U16) null else raw * 0.1

        private fun encodeKm02(km: Double): Int =
            clampLong(Math.round(km * 100.0), 0, UNKNOWN_U16 - 1)

        private fun encodeVoltage(v: Double): Int =
            clampLong(Math.round(v * 100.0), 0, MAX_U16)

        private fun encodeCurrent(a: Double): Int =
            clampLong(Math.round(a * 10.0), -32768, 32767).toInt()

        private fun encodePower(w: Double): Int =
            clampLong(Math.round(w), -32768, 32767).toInt()

        private fun encodePwm(percent: Int): Byte =
            clampLong(percent.toLong(), 0, 0xFF).toByte()

        /** 127 is the "unknown" sentinel: null/127 pass through, values clamp to -128..126. */
        private fun encodeTemp(c: Int?): Byte =
            if (c == null || c == UNKNOWN_S8) UNKNOWN_S8.toByte()
            else clampLong(c.toLong(), -128, UNKNOWN_S8 - 1).toByte()

        private fun decodeTemp(raw: Int): Int? =
            if (raw == UNKNOWN_S8) null else raw

        private fun encodeWhPerKm(v: Double?): Int =
            if (v == null) UNKNOWN_U16
            else clampLong(Math.round(v * 10.0), 0, UNKNOWN_U16 - 1)

        private fun decodeWhPerKm(raw: Int): Double? =
            if (raw == UNKNOWN_U16) null else raw * 0.1

        private fun clampLong(v: Long, min: Int, max: Int): Int =
            if (v < min) min else if (v > max) max else v.toInt()

        // --- little-endian primitives ------------------------------------

        private fun putU16(out: ByteArray, offset: Int, v: Int) {
            out[offset] = (v and 0xFF).toByte()
            out[offset + 1] = ((v shr 8) and 0xFF).toByte()
        }

        private fun putS16(out: ByteArray, offset: Int, v: Int) = putU16(out, offset, v)

        private fun putU32(out: ByteArray, offset: Int, v: Long) {
            val raw = v and MAX_U32
            out[offset] = (raw and 0xFF).toByte()
            out[offset + 1] = ((raw shr 8) and 0xFF).toByte()
            out[offset + 2] = ((raw shr 16) and 0xFF).toByte()
            out[offset + 3] = ((raw shr 24) and 0xFF).toByte()
        }

        private fun getU16(b: ByteArray, offset: Int): Int {
            val lo = b[offset].toInt() and 0xFF
            val hi = b[offset + 1].toInt() and 0xFF
            return lo or (hi shl 8)
        }

        private fun getS16(b: ByteArray, offset: Int): Int {
            val v = getU16(b, offset)
            return if (v >= 0x8000) v - 0x10000 else v
        }

        private fun getU32(b: ByteArray, offset: Int): Long {
            var v = 0L
            for (i in 3 downTo 0) {
                v = (v shl 8) or (b[offset + i].toLong() and 0xFF)
            }
            return v
        }
    }
}
