package com.wheellog.range

/**
 * Open-circuit voltage of a single cell as a function of state of charge.
 * This is what fixes the "linear battery percent" problem of WheelLog:
 * the real Li-ion curve is flat in the middle and steep at the ends.
 *
 * @param points (soc 0..1, voltage per cell) pairs sorted by soc,
 *               with non-decreasing voltage.
 */
class OcvCurve(private val points: List<Pair<Double, Double>>) {

    init {
        require(points.size >= 2) { "at least two (soc, voltage) points required" }
        require(points.zipWithNext().all { (a, b) -> a.first < b.first && a.second <= b.second }) {
            "points must be sorted by soc with non-decreasing voltage"
        }
    }

    val minVoltage: Double get() = points.first().second
    val maxVoltage: Double get() = points.last().second

    /** OCV per cell for the given SOC (0..1). */
    fun voltageAt(soc: Double): Double = interpolate(soc, fromSoc = true)

    /** SOC (0..1) from measured open-circuit voltage per cell. */
    fun socAt(voltagePerCell: Double): Double = interpolate(voltagePerCell, fromSoc = false)

    private fun interpolate(x: Double, fromSoc: Boolean): Double {
        fun Pair<Double, Double>.x() = if (fromSoc) first else second
        fun Pair<Double, Double>.y() = if (fromSoc) second else first
        val v = x.coerceIn(points.first().x(), points.last().x())
        if (v <= points.first().x()) return points.first().y()
        if (v >= points.last().x()) return points.last().y()
        val (lo, hi) = points.zipWithNext().first { (a, b) -> v >= a.x() && v <= b.x() }
        val span = hi.x() - lo.x()
        if (span == 0.0) return lo.y()
        return lo.y() + (v - lo.x()) / span * (hi.y() - lo.y())
    }

    companion object {
        /** Generic NMC pack (most InMotion / Veteran / KingSong wheels). */
        val NMC = OcvCurve(
            listOf(
                0.00 to 3.00,
                0.05 to 3.30,
                0.10 to 3.45,
                0.20 to 3.60,
                0.30 to 3.68,
                0.50 to 3.78,
                0.70 to 3.90,
                0.80 to 3.98,
                0.90 to 4.07,
                0.95 to 4.13,
                1.00 to 4.20,
            )
        )

        /** Generic LFP pack (flatter plateau, sharper ends). */
        val LFP = OcvCurve(
            listOf(
                0.00 to 2.80,
                0.05 to 3.10,
                0.10 to 3.22,
                0.20 to 3.28,
                0.50 to 3.31,
                0.80 to 3.33,
                0.90 to 3.36,
                0.95 to 3.42,
                1.00 to 3.60,
            )
        )
    }
}
