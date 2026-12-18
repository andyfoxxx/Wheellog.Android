package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class BatteryModelTest {

    private fun config(
        capacityWh: Double = 1000.0,
        gain: Double = 0.05,
        resistanceOhm: Double = 0.0,
        restThresholdW: Double = 30.0,
    ) = BatteryModel.Config(
        cellCount = 20,
        capacityWh = capacityWh,
        ocvCurve = OcvCurve.NMC,
        packInternalResistanceOhm = resistanceOhm,
        ocvCorrectionGain = gain,
        restPowerThresholdW = restThresholdW,
    )

    @Test
    fun `energy integration under constant discharge`() {
        val model = BatteryModel(config())
        model.update(Telemetry(timestampMs = 0L, powerW = 500.0, voltageV = 74.0, currentA = 6.7))
        for (i in 1..60) {
            model.update(Telemetry(timestampMs = i * 60_000L, powerW = 500.0, voltageV = 74.0, currentA = 6.7))
        }
        // 500 W for 60 minutes == 500 Wh discharged from 1000 Wh.
        assertThat(model.remainingWh).isWithin(1.0).of(500.0)
        assertThat(model.socPercent).isEqualTo(50)
    }

    @Test
    fun `regen adds energy back with efficiency`() {
        val model = BatteryModel(config())
        // Hour of 100 W discharge at 1-minute ticks: 100 Wh gone, 900 Wh left.
        model.update(Telemetry(timestampMs = 0L, powerW = 100.0))
        for (i in 1..60) {
            model.update(Telemetry(timestampMs = i * 60_000L, powerW = 100.0))
        }
        assertThat(model.remainingWh).isWithin(1.0).of(900.0)
        // Then an hour of 100 W regenerative braking at 90% charging efficiency:
        // +90 Wh. Long descents must be able to grow the remaining range.
        for (i in 61..120) {
            model.update(Telemetry(timestampMs = i * 60_000L, powerW = -100.0))
        }
        assertThat(model.remainingWh).isWithin(1.0).of(990.0)
    }

    @Test
    fun `rest correction converges to the ocv soc`() {
        // Start with a deliberately wrong estimate (full), true SOC is 50%:
        // NMC 3.78 V/cell * 20 cells == 75.6 V.
        val model = BatteryModel(config(gain = 0.2))
        model.update(Telemetry(timestampMs = 0L, powerW = 0.0, voltageV = 75.6, currentA = 0.0))
        for (i in 1..200) {
            model.update(Telemetry(timestampMs = i * 1_000L, powerW = 0.0, voltageV = 75.6, currentA = 0.0))
        }
        assertThat(model.socFraction).isWithin(0.01).of(0.5)
    }

    @Test
    fun `ocv correction compensates the voltage sag under load`() {
        // 72.6 V terminal with 4 A flowing through 0.1 Ohm internal resistance:
        // true OCV == 73.0 V == 3.65 V/cell == ~26% SOC (not the 23.8% of the
        // uncompensated sagged voltage).
        val model = BatteryModel(config(gain = 1.0, resistanceOhm = 0.1, restThresholdW = 500.0))
        model.update(Telemetry(timestampMs = 0L, powerW = 0.0, voltageV = 75.6, currentA = 0.0))
        model.update(Telemetry(timestampMs = 1_000L, powerW = 290.0, voltageV = 72.6, currentA = 4.0))
        assertThat(model.socFraction).isWithin(0.01).of(0.2625)
        assertThat(model.socFraction).isGreaterThan(0.25)
    }

    @Test
    fun `no ocv correction under heavy load`() {
        val model = BatteryModel(config(gain = 1.0, resistanceOhm = 0.1))
        model.update(Telemetry(timestampMs = 0L, powerW = 0.0, voltageV = 84.0, currentA = 0.0))
        model.update(Telemetry(timestampMs = 1_000L, powerW = 2_000.0, voltageV = 60.0, currentA = 33.0))
        // 2000 W is above the rest threshold: the sagged 60 V must NOT snap SOC down.
        assertThat(model.socFraction).isGreaterThan(0.99)
    }

    @Test
    fun `cold temperature derates usable energy`() {
        val model = BatteryModel(config())
        assertThat(model.usableWh(25.0)).isWithin(0.01).of(1000.0)
        assertThat(model.usableWh(0.0)).isWithin(1.0).of(820.0)
        assertThat(model.usableWh(null)).isWithin(0.01).of(1000.0)
    }
}
