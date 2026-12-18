package com.wheellog.range

import kotlin.math.abs

/**
 * Smoothed road gradient from distance/altitude samples (GPS).
 *
 * Slope is measured over a distance window, not point-to-point (GPS altitude
 * is far too noisy for that), then exponentially smoothed.
 */
class SlopeTracker(
    private val windowM: Double = 40.0,
    private val smoothing: Double = 0.2,
) {
    private data class Sample(val distanceM: Double, val altitudeM: Double)

    private val samples = ArrayDeque<Sample>()
    private var lastDistanceM = Double.NaN
    private var smoothedPct = 0.0

    val slopePct: Double get() = smoothedPct

    /**
     * Feed the current wheel odometer distance (m) and GPS altitude (m).
     * Returns the smoothed slope in percent (positive uphill).
     * Distance going backwards resets the tracker (trip restart).
     */
    fun update(distanceM: Double, altitudeM: Double): Double {
        if (!distanceM.isFinite() || !altitudeM.isFinite()) return smoothedPct
        if (lastDistanceM.isNaN() || distanceM < lastDistanceM - 1.0) {
            samples.clear()
            smoothedPct = 0.0
        }
        lastDistanceM = distanceM
        if (samples.isNotEmpty() && distanceM - samples.last().distanceM < 1.0) {
            return smoothedPct // one sample per meter is enough
        }
        samples.addLast(Sample(distanceM, altitudeM))
        while (samples.size > 2 && distanceM - samples.first().distanceM > windowM) {
            samples.removeFirst()
        }
        val first = samples.first()
        val span = distanceM - first.distanceM
        if (span >= windowM / 2) {
            val rawPct = (altitudeM - first.altitudeM) / span * 100.0
            smoothedPct += smoothing * (rawPct.coerceIn(-30.0, 30.0) - smoothedPct)
        }
        return smoothedPct
    }

    fun reset() {
        samples.clear()
        lastDistanceM = Double.NaN
        smoothedPct = 0.0
    }

    companion object {
        /** Pitch-based fallback slope when no GPS altitude is available. */
        fun slopeFromPitch(pitchDeg: Double): Double =
            if (abs(pitchDeg) > 25.0) 0.0 else pitchDeg.coerceIn(-25.0, 25.0)
    }
}
