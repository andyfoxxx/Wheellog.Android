package com.wheellog.range.replay

import com.google.common.truth.Truth.assertThat
import com.wheellog.range.Telemetry
import org.junit.Test

class DisplayCurveTest {

    private fun ride(startLevel: Int, endLevel: Int, energyWh: Double): List<RideCsv.RideTick> {
        val ticks = ArrayList<RideCsv.RideTick>()
        val steps = startLevel - endLevel
        for (i in 0..steps) {
            val level = startLevel - i
            ticks.add(
                RideCsv.RideTick(
                    telemetry = Telemetry(
                        timestampMs = i * 60_000L,
                        powerW = energyWh / steps * 60.0, // Wh per level step per minute
                        speedKmh = 20.0,
                    ),
                    batteryLevel = level,
                    distanceM = i * 500.0,
                    gpsAltitudeM = null,
                )
            )
        }
        return ticks
    }

    @Test
    fun `recovers a non-linear display from ride data`() {
        // Display collapses at the top: the first 50 points of the display
        // only cost 300 Wh of a 1000 Wh pack, the rest costs 700 Wh.
        val rides = listOf(
            ride(100, 50, 300.0),
            ride(100, 50, 310.0),
            ride(100, 0, 1000.0),
        )
        val curve = DisplayCurve.fromRides(rides, capacityWh = 1000.0)
        checkNotNull(curve)
        assertThat(curve.socFor(100)).isWithin(0.01).of(1.0)
        assertThat(curve.socFor(50)).isWithin(0.05).of(0.7)   // 300 Wh used
        assertThat(curve.socFor(0)).isWithin(0.02).of(0.0)
    }

    @Test
    fun `extrapolates below the observed range`() {
        val rides = listOf(ride(100, 80, 100.0))
        val curve = DisplayCurve.fromRides(rides, capacityWh = 1000.0)
        checkNotNull(curve)
        assertThat(curve.socFor(80)).isWithin(0.02).of(0.9)
        // Levels never observed still map sensibly towards empty.
        assertThat(curve.socFor(0)).isWithin(0.02).of(0.0)
    }

    @Test
    fun `falls back to the plain level when no data`() {
        val curve = DisplayCurve.fromRides(emptyList(), capacityWh = 1000.0)
        assertThat(curve).isNull()
    }
}
