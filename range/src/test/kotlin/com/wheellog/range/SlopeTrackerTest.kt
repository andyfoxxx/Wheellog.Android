package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SlopeTrackerTest {

    private fun climb(tracker: SlopeTracker, fromDist: Double, meters: Double, step: Double = 10.0, slopePct: Double): Double {
        var slope = 0.0
        var d = fromDist
        while (d <= fromDist + meters) {
            val alt = 100.0 + (d) * slopePct / 100.0
            slope = tracker.update(d, alt)
            d += step
        }
        return slope
    }

    @Test
    fun `measures a steady climb over the distance window`() {
        val tracker = SlopeTracker(windowM = 40.0, smoothing = 1.0)
        val slope = climb(tracker, 0.0, 100.0, slopePct = 5.0)
        assertThat(slope).isWithin(0.1).of(5.0)
    }

    @Test
    fun `smooths gps altitude noise`() {
        val tracker = SlopeTracker(windowM = 40.0, smoothing = 0.2)
        var slope = 0.0
        val random = java.util.Random(5)
        for (d in 0..200 step 10) {
            val alt = 100.0 + d * 0.05 + random.nextGaussian() * 2.0 // +-2 m noise
            slope = tracker.update(d.toDouble(), alt)
        }
        // True slope is 5%: noise must not push the smoothed value far away.
        assertThat(slope).isLessThan(12.0)
        assertThat(slope).isGreaterThan(-2.0)
    }

    @Test
    fun `trip restart resets the tracker`() {
        val tracker = SlopeTracker(windowM = 40.0, smoothing = 1.0)
        climb(tracker, 0.0, 100.0, slopePct = 5.0)
        assertThat(tracker.slopePct).isWithin(0.1).of(5.0)
        // Odometer jumps backwards (trip reset).
        val slope = tracker.update(0.0, 200.0)
        assertThat(slope).isEqualTo(0.0)
        assertThat(tracker.slopePct).isEqualTo(0.0)
    }
}
