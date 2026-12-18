package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RangeEstimatorTest {

    private fun estimator() = RangeEstimator(
        batteryConfig = BatteryModel.Config(
            cellCount = 20,
            capacityWh = 1000.0,
            ocvCorrectionGain = 0.0,
        )
    )

    @Test
    fun `estimate falls back to the prior before any ride data`() {
        val estimate = estimator().estimate()
        // prior(15 km/h) = 7 + 0.35*15 + 0.008*225 = 14.05 Wh/km -> 71.2 km.
        assertThat(estimate.consumptionSource).isEqualTo(ConsumptionModel.Source.PRIOR)
        assertThat(estimate.whPerKm).isWithin(0.01).of(14.05)
        assertThat(estimate.rangeKm).isWithin(0.2).of(71.2)
        assertThat(estimate.rangeSafeKm).isWithin(0.2).of(56.9)
    }

    @Test
    fun `learning real consumption adapts the range`() {
        val engine = estimator()
        var last: RangeEstimator.RangeEstimate? = null
        for (i in 0 until 10) {
            // Riding 20 km/h at 400 W == observed 20 Wh/km.
            last = engine.onTick(
                Telemetry(
                    timestampMs = i * 1_000L,
                    powerW = 400.0,
                    voltageV = 75.0,
                    currentA = 5.3,
                    speedKmh = 20.0,
                )
            )
        }
        checkNotNull(last)
        assertThat(last.consumptionSource).isEqualTo(ConsumptionModel.Source.LEARNED)
        assertThat(last.whPerKm).isWithin(0.2).of(20.0)
        // ~999 Wh usable at 20 Wh/km == ~50 km, safe range is 50/1.25 == 40 km.
        assertThat(last.rangeKm).isWithin(0.5).of(50.0)
        assertThat(last.rangeSafeKm).isWithin(0.5).of(40.0)
    }

    @Test
    fun `estimate exposes a confidence interval around the prediction`() {
        val engine = estimator()
        for (i in 0..20) {
            engine.onTick(Telemetry(timestampMs = i * 1_000L, powerW = 400.0, speedKmh = 20.0))
        }
        val e = engine.estimate()
        assertThat(e.rangeMinKm).isLessThan(e.rangeKm)
        assertThat(e.rangeKm).isLessThan(e.rangeMaxKm)
        assertThat(e.rangeSafeKm).isLessThan(e.rangeKm)
    }

    @Test
    fun `uphill riding shortens the range estimate`() {
        val flatEngine = estimator()
        val hillEngine = estimator()
        for (i in 0..10) {
            flatEngine.onTick(Telemetry(timestampMs = i * 1_000L, powerW = 400.0, speedKmh = 20.0))
            hillEngine.onTick(Telemetry(timestampMs = i * 1_000L, powerW = 600.0, speedKmh = 20.0, slopePct = 5.0))
        }
        // Climbing at 20 km/h costs 600 W == 30 Wh/km vs 20 Wh/km on the flat.
        assertThat(hillEngine.estimate().rangeKm).isLessThan(flatEngine.estimate().rangeKm)
        assertThat(hillEngine.estimate().whPerKm).isWithin(0.5).of(30.0)
    }

    @Test
    fun `cold weather derates usable battery energy`() {
        val engine = estimator()
        for (i in 0..10) {
            engine.onTick(Telemetry(timestampMs = i * 1_000L, powerW = 400.0, speedKmh = 20.0, tempC = 0.0))
        }
        val cold = engine.estimate()
        val warmEngine = estimator()
        for (i in 0..10) {
            warmEngine.onTick(Telemetry(timestampMs = i * 1_000L, powerW = 400.0, speedKmh = 20.0, tempC = 20.0))
        }
        val warm = warmEngine.estimate()
        assertThat(cold.rangeKm).isLessThan(warm.rangeKm)
        // Measured consumption is temperature-normalized, so after learning
        // the cold hit is the battery derating factor (0.82 at 0C).
        assertThat(cold.rangeKm / warm.rangeKm).isWithin(0.03).of(0.82)
    }
}
