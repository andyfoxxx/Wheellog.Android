package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DisplayCurveTest {

    private fun feedRide(
        learner: DisplayLearner,
        startLevel: Int,
        endLevel: Int,
        energyWh: Double,
        stepSeconds: Int = 60,
    ) {
        val steps = startLevel - endLevel
        val powerW = energyWh / steps * 3600.0 / stepSeconds
        for (i in 0..steps) {
            learner.onTick(startLevel - i, powerW, i * stepSeconds * 1000L)
        }
        learner.onRideEnd()
    }

    @Test
    fun `recovers a non-linear display from ride data`() {
        // The display collapses at the top: the first 50 points cost ~300 Wh
        // of a 1000 Wh pack, the rest costs ~700 Wh.
        val learner = DisplayLearner(capacityWh = 1000.0)
        feedRide(learner, 100, 50, 300.0)
        feedRide(learner, 100, 50, 310.0)
        feedRide(learner, 100, 0, 1000.0)

        val curve = learner.curve()
        checkNotNull(curve)
        assertThat(curve.socFor(100)).isWithin(0.01).of(1.0)
        assertThat(curve.socFor(50)).isWithin(0.05).of(0.7) // ~300 Wh used
        assertThat(curve.socFor(0)).isWithin(0.02).of(0.0)
    }

    @Test
    fun `rides not starting near full do not pollute the axis`() {
        val learner = DisplayLearner(capacityWh = 1000.0)
        feedRide(learner, 100, 50, 300.0)
        // This ride starts at 71% - its energy is NOT counted from full.
        feedRide(learner, 71, 40, 50.0)
        val curve = learner.curve()
        checkNotNull(curve)
        assertThat(curve.socFor(50)).isWithin(0.05).of(0.7)
    }

    @Test
    fun `extrapolates below the observed range`() {
        val learner = DisplayLearner(capacityWh = 1000.0)
        feedRide(learner, 100, 80, 100.0)
        val curve = learner.curve()
        checkNotNull(curve)
        assertThat(curve.socFor(80)).isWithin(0.02).of(0.9)
        // Levels never observed still map sensibly towards empty.
        assertThat(curve.socFor(0)).isWithin(0.02).of(0.0)
    }

    @Test
    fun `falls back to the plain level when no data`() {
        assertThat(DisplayLearner(1000.0).curve()).isNull()
    }

    @Test
    fun `state survives the codec roundtrip`() {
        val learner = DisplayLearner(capacityWh = 1000.0)
        feedRide(learner, 100, 40, 550.0)

        val text = DisplayModelCodec.encode(learner.toState())
        val restored = DisplayLearner(1000.0)
        restored.restore(DisplayModelCodec.decode(text))

        val before = learner.curve()
        val after = restored.curve()
        checkNotNull(before)
        checkNotNull(after)
        for (level in listOf(100, 80, 55, 40)) {
            assertThat(after.socFor(level)).isWithin(1e-6).of(before.socFor(level))
        }
    }
}
