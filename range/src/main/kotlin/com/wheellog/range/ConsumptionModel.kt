package com.wheellog.range

/**
 * Energy consumption model in Wh/km.
 *
 * Slice 1: physics-flavoured prior + per-speed-bin EWMA learning from
 * real ride data (temperature penalty for cold battery/air).
 * The rider/route adaptation (RLS multipliers) lands in a later slice.
 */
class ConsumptionModel(
    private val ewmaAlpha: Double = 0.05,
    private val minObservationsPerBin: Int = 3,
) {

    enum class Source { PRIOR, LEARNED }

    data class Estimate(val whPerKm: Double, val source: Source)

    private class Bin {
        var value: Double = 0.0
        var observations: Int = 0
    }

    private val bins = HashMap<Int, Bin>()

    /** Feed one observed Wh/km sample (e.g. powerW / speedKmh). */
    fun observe(speedKmh: Double, whPerKm: Double) {
        if (speedKmh < MIN_LEARN_SPEED_KMH || whPerKm <= 0.0 || !whPerKm.isFinite()) return
        val bin = bins.getOrPut(binIndex(speedKmh)) { Bin() }
        if (bin.observations == 0) {
            bin.value = whPerKm
        } else {
            bin.value += ewmaAlpha * (whPerKm - bin.value)
        }
        bin.observations++
    }

    fun predict(speedKmh: Double, tempC: Double? = null): Estimate {
        val bin = bins[binIndex(speedKmh)]
        val learned = bin?.takeIf { it.observations >= minObservationsPerBin }?.value
        val base = learned ?: priorWhPerKm(speedKmh)
        return Estimate(base * temperatureConsumptionFactor(tempC), if (learned != null) Source.LEARNED else Source.PRIOR)
    }

    fun observationsInBin(speedKmh: Double): Int = bins[binIndex(speedKmh)]?.observations ?: 0

    companion object {
        const val MIN_LEARN_SPEED_KMH = 5.0
        private const val BIN_WIDTH_KMH = 5.0

        fun binIndex(speedKmh: Double): Int =
            (speedKmh.coerceAtLeast(0.0) / BIN_WIDTH_KMH).toInt()

        /**
         * Baseline consumption prior: rolling losses + quadratic air drag.
         * At 20 km/h ~ 17 Wh/km, at 40 km/h ~ 34 Wh/km (typical mid-size EUC).
         */
        fun priorWhPerKm(speedKmh: Double): Double {
            val v = speedKmh.coerceIn(0.0, 100.0)
            return 7.0 + 0.35 * v + 0.008 * v * v
        }

        /** Cold air/battery penalty: ~1.5% per degree below +15C, capped. */
        fun temperatureConsumptionFactor(tempC: Double?): Double {
            if (tempC == null || tempC >= 15.0) return 1.0
            return (1.0 + 0.015 * (15.0 - tempC)).coerceIn(1.0, 1.5)
        }
    }
}
