package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.roundToInt

class OcvCalibratorTest {

    @Test
    fun `recovers capacity and curve from noisy rest points`() {
        val trueCapacity = 1500.0
        val trueCurve = OcvCurve.NMC
        val random = java.util.Random(21)

        // Simulate a slow discharge with a rest point every ~100 Wh.
        val samples = ArrayList<OcvCalibrator.RestSample>()
        var energy = 0.0
        while (true) {
            energy += 100.0 + random.nextGaussian() * 10.0
            val soc = 0.95 - energy / trueCapacity
            if (soc < 0.08) break
            val voltage = trueCurve.voltageAt(soc) + random.nextGaussian() * 0.005
            samples.add(OcvCalibrator.RestSample(voltage, energy))
        }

        val result = OcvCalibrator.calibrate(samples)
        checkNotNull(result)
        assertThat(result.capacityWh).isWithin(150.0).of(trueCapacity)
        // The fitted curve must track the true one through the plateau.
        for (soc in listOf(0.2, 0.5, 0.8)) {
            assertThat(result.ocvCurve.voltageAt(soc)).isWithin(0.05).of(trueCurve.voltageAt(soc))
        }
    }

    @Test
    fun `mixed charge and discharge timeline still calibrates`() {
        val trueCapacity = 1000.0
        val trueCurve = OcvCurve.NMC
        val random = java.util.Random(7)
        val samples = ArrayList<OcvCalibrator.RestSample>()
        var energy = 200.0 // mid-pack start
        while (samples.size < 60) {
            val step = if (random.nextBoolean()) 90.0 else -120.0
            energy += step + random.nextGaussian() * 10.0
            val soc = (0.95 - energy / trueCapacity).coerceIn(0.05, 0.99)
            samples.add(OcvCalibrator.RestSample(trueCurve.voltageAt(soc) + random.nextGaussian() * 0.004, energy))
        }

        val result = OcvCalibrator.calibrate(samples)
        checkNotNull(result)
        assertThat(result.capacityWh).isWithin(150.0).of(trueCapacity)
    }

    @Test
    fun `capacity comes from level extremes even with a non-linear display`() {
        val trueCapacity = 1400.0
        val trueCurve = OcvCurve.NMC
        val random = java.util.Random(3)
        val samples = ArrayList<OcvCalibrator.RestSample>()
        var energy = 0.0
        while (energy < trueCapacity * 0.92) {
            energy += 50.0
            val soc = 1.0 - energy / trueCapacity
            // Display is badly non-linear: it collapses to 50% after 20% of use.
            val level = (if (soc > 0.8) (50 + (soc - 0.8) * 250) else soc * 62.5).roundToInt().coerceIn(1, 100)
            samples.add(
                OcvCalibrator.RestSample(
                    voltagePerCell = trueCurve.voltageAt(soc) + random.nextGaussian() * 0.005,
                    cumulativeEnergyWh = energy,
                    batteryLevel = level,
                )
            )
        }

        val result = OcvCalibrator.calibrate(samples)
        checkNotNull(result)
        assertThat(result.capacityWh).isWithin(150.0).of(trueCapacity)
    }

    @Test
    fun `too few rest points gives up gracefully`() {
        val samples = listOf(
            OcvCalibrator.RestSample(3.9, 100.0),
            OcvCalibrator.RestSample(3.8, 300.0),
        )
        assertThat(OcvCalibrator.calibrate(samples)).isNull()
    }
}
