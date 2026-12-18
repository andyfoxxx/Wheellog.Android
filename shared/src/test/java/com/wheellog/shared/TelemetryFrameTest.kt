package com.wheellog.shared

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

internal class TelemetryFrameTest {

    @Test
    fun `encode produces contract sized versioned frame`() {
        val bytes = TelemetryFrame().encode()

        assertThat(bytes).hasLength(TelemetryFrame.SIZE)
        assertThat(bytes[0].toInt()).isEqualTo(TelemetryFrame.VERSION)
    }

    @Test
    fun `round trip keeps all fields`() {
        val frame = TelemetryFrame(
            speedKmh = 42.5,
            batteryEnginePercent = 77,
            batteryRawPercent = 81,
            rangeKm = 31.4,
            rangeSafeKm = 25.7,
            voltageV = 100.25,
            currentA = -12.3,
            powerW = -1234.0,
            pwmPercent = 63,
            motorTempC = 41,
            airTempC = -7,
            tripKm = 12.34,
            whPerKm = 18.6,
            alarmBits = 0b00010101,
            timestampSec = 1_795_000_000L,
        )

        val decoded = TelemetryFrame.decode(frame.encode())

        // Doubles survive quantization only up to the unit resolution, so
        // compare with tolerance instead of bitwise equality.
        assertThat(decoded.speedKmh).isWithin(0.25).of(frame.speedKmh)
        assertThat(decoded.rangeKm!!).isWithin(0.05).of(frame.rangeKm!!)
        assertThat(decoded.rangeSafeKm!!).isWithin(0.05).of(frame.rangeSafeKm!!)
        assertThat(decoded.voltageV).isWithin(0.005).of(frame.voltageV)
        assertThat(decoded.currentA).isWithin(0.05).of(frame.currentA)
        assertThat(decoded.tripKm).isWithin(0.005).of(frame.tripKm)
        assertThat(decoded.whPerKm!!).isWithin(0.05).of(frame.whPerKm!!)
        assertThat(decoded.powerW).isEqualTo(frame.powerW)
        assertThat(decoded.batteryEnginePercent).isEqualTo(77)
        assertThat(decoded.batteryRawPercent).isEqualTo(81)
        assertThat(decoded.pwmPercent).isEqualTo(63)
        assertThat(decoded.motorTempC).isEqualTo(41)
        assertThat(decoded.airTempC).isEqualTo(-7)
        assertThat(decoded.alarmBits).isEqualTo(0b00010101)
        assertThat(decoded.timestampSec).isEqualTo(1_795_000_000L)
    }

    @Test
    fun `round trip keeps unknown sentinels as nulls`() {
        val frame = TelemetryFrame(
            batteryEnginePercent = TelemetryFrame.UNKNOWN_U8,
            batteryRawPercent = TelemetryFrame.UNKNOWN_U8,
            rangeKm = null,
            rangeSafeKm = null,
            airTempC = null,
            whPerKm = null,
            motorTempC = TelemetryFrame.UNKNOWN_S8,
        )

        val decoded = TelemetryFrame.decode(frame.encode())

        assertThat(decoded.rangeKm).isNull()
        assertThat(decoded.rangeSafeKm).isNull()
        assertThat(decoded.airTempC).isNull()
        assertThat(decoded.whPerKm).isNull()
        assertThat(decoded.batteryEnginePercent).isEqualTo(TelemetryFrame.UNKNOWN_U8)
        assertThat(decoded.batteryRawPercent).isEqualTo(TelemetryFrame.UNKNOWN_U8)
        assertThat(decoded.motorTempC).isEqualTo(TelemetryFrame.UNKNOWN_S8)
    }

    @Test
    fun `negative battery percent encodes as unknown`() {
        val frame = TelemetryFrame(batteryEnginePercent = -1, batteryRawPercent = -1)

        val decoded = TelemetryFrame.decode(frame.encode())

        assertThat(decoded.batteryEnginePercent).isEqualTo(TelemetryFrame.UNKNOWN_U8)
        assertThat(decoded.batteryRawPercent).isEqualTo(TelemetryFrame.UNKNOWN_U8)
    }

    @Test
    fun `scaling matches contract units`() {
        val frame = TelemetryFrame(
            speedKmh = 21.0,      // u8 in 0.5 km/h -> 42
            voltageV = 54.32,     // u16 in 0.01 V -> 5432
            currentA = 3.4,       // s16 in 0.1 A -> 34
            tripKm = 100.07,      // u16 in 0.01 km -> 10007
            whPerKm = 15.5,       // u16 in 0.1 -> 155
            rangeKm = 30.0,       // u16 in 0.1 km -> 300
        )

        val decoded = TelemetryFrame.decode(frame.encode())

        assertThat(decoded.speedKmh).isWithin(0.25).of(21.0)
        assertThat(decoded.voltageV).isWithin(0.005).of(54.32)
        assertThat(decoded.currentA).isWithin(0.05).of(3.4)
        assertThat(decoded.tripKm).isWithin(0.005).of(100.07)
        assertThat(decoded.whPerKm).isWithin(0.05).of(15.5)
        assertThat(decoded.rangeKm).isWithin(0.05).of(30.0)
    }

    @Test
    fun `values saturate instead of wrapping around`() {
        val frame = TelemetryFrame(
            speedKmh = 300.0,
            voltageV = 999.0,
            currentA = 9999.0,
            powerW = 999_999.0,
            pwmPercent = 300,
            motorTempC = 200,
            airTempC = -300,
            tripKm = 99_999.0,
            whPerKm = 99_999.0,
            rangeKm = 99_999.0,
            alarmBits = 0x1_FF,
        )

        val decoded = TelemetryFrame.decode(frame.encode())

        assertThat(decoded.speedKmh).isEqualTo(127.5) // 255 * 0.5, exact
        assertThat(decoded.voltageV).isWithin(0.005).of(655.35)
        assertThat(decoded.currentA).isWithin(0.05).of(3276.7)
        assertThat(decoded.powerW).isEqualTo(32767.0)
        assertThat(decoded.pwmPercent).isEqualTo(255)
        assertThat(decoded.motorTempC).isEqualTo(126) // 127 reserved for "unknown"
        assertThat(decoded.airTempC).isEqualTo(-128)
        assertThat(decoded.tripKm).isWithin(0.01).of(655.34)
        assertThat(decoded.whPerKm).isWithin(0.05).of(6553.4)
        assertThat(decoded.rangeKm).isWithin(0.05).of(6553.4)
        assertThat(decoded.alarmBits).isEqualTo(0xFF)
    }

    @Test
    fun `hex envelope round trips and is ascii safe`() {
        val frame = TelemetryFrame(
            speedKmh = 255.0 / 2,
            powerW = -20000.0,
            timestampSec = 4_294_967_295L, // u32 max
        )

        val hex = frame.encodeHex()

        assertThat(hex).hasLength(TelemetryFrame.SIZE * 2)
        assertThat(hex).matches("[0-9a-f]+")
        assertThat(TelemetryFrame.decodeHex(hex)).isEqualTo(frame)
    }

    @Test
    fun `decode hex rejects malformed input`() {
        assertThrows(IllegalArgumentException::class.java) {
            TelemetryFrame.decodeHex("abc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelemetryFrame.decodeHex("zz".repeat(TelemetryFrame.SIZE))
        }
        val hex = TelemetryFrame().encodeHex()
        assertThrows(IllegalArgumentException::class.java) {
            TelemetryFrame.decodeHex(hex.dropLast(2))
        }
    }

    @Test
    fun `decode rejects short buffer and unknown version`() {
        assertThrows(IllegalArgumentException::class.java) {
            TelemetryFrame.decode(ByteArray(4))
        }
        val bytes = TelemetryFrame().encode()
        bytes[0] = 2
        assertThrows(IllegalArgumentException::class.java) {
            TelemetryFrame.decode(bytes)
        }
    }

    @Test
    fun `decode rejects unknown hex char`() {
        val hex = TelemetryFrame().encodeHex()
        val broken = hex.substring(0, 24) + "!" + hex.substring(25)
        assertThrows(IllegalArgumentException::class.java) {
            TelemetryFrame.decodeHex(broken)
        }
    }
}
