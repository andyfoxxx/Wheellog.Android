package com.wheellog.range

import java.io.StringReader
import java.util.Properties
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Energy consumption model in Wh/km.
 *
 * Three prediction layers for the flat/calm baseline, most specific first:
 *  1. speed-bin EWMA learned from real riding (local truth),
 *  2. RLS-fitted quadratic (1, v, v^2) adapted to the rider over time,
 *  3. physics-flavoured prior for cold start.
 *
 * Grade and wind are additive corrections, either learned (RLS features
 * slope, v*wind, wind^2) or taken from physics priors. Learned samples are
 * temperature-normalized: the cold penalty is a property of the prior and of
 * unseen conditions, not an extra multiplier on measured data.
 */
class ConsumptionModel(
    private val ewmaAlpha: Double = 0.05,
    private val minObservationsPerBin: Int = 3,
    private val minRlsSamples: Int = 30,
    forgettingFactor: Double = 0.995,
) {

    /** Road conditions for one observation / prediction. */
    data class Conditions(
        /** Signed road gradient in percent, positive uphill. */
        val slopePct: Double = 0.0,
        /** Wind component along the ride direction in km/h, positive headwind. */
        val windAlongKmh: Double = 0.0,
    )

    enum class Source { PRIOR, LEARNED }

    data class Estimate(val whPerKm: Double, val source: Source)

    data class BinState(val value: Double, val observations: Int)

    data class State(
        val theta: DoubleArray,
        val rlsSamples: Int,
        val bins: Map<Int, BinState>,
        val errorSq: Double = 0.0625,
    )

    private class Bin {
        var value: Double = 0.0
        var observations: Int = 0
    }

    private val bins = HashMap<Int, Bin>()
    private val rls = RlsFitter(doubleArrayOf(7.0, 10.5, 7.2, 25.0, 4.8, 0.8), lambda = forgettingFactor)

    /** EWMA of squared relative prediction error (for the confidence band). */
    private var errorSqEwma: Double = DEFAULT_SIGMA * DEFAULT_SIGMA

    /** Relative 1-sigma prediction error, clamped to a sane band. */
    val relativeErrorSigma: Double
        get() = sqrt(errorSqEwma).coerceIn(0.02, 0.5)

    /**
     * Feed one observed Wh/km sample at [speedKmh] in conditions [tempC] and
     * [conditions] (temperature in Celsius, null when unknown).
     */
    fun observe(speedKmh: Double, whPerKm: Double, tempC: Double? = null, conditions: Conditions = Conditions()) {
        if (speedKmh < MIN_LEARN_SPEED_KMH || !whPerKm.isFinite()) return
        if (whPerKm <= 0.0) {
            // Energy flowing back into the battery: meaningful only when
            // actually descending (regen without a descent is a bad tick).
            if (conditions.slopePct > -2.0) return
        }
        // Regen-dominated samples can legitimately be tiny or negative; the
        // sign matters for the fit (the slope feature explains the terrain).
        val normalized = (whPerKm / temperatureConsumptionFactor(tempC))
            .coerceIn(-MAX_WH_PER_KM, MAX_WH_PER_KM)
        if (!normalized.isFinite()) return

        // Track the prediction error of the model *before* it learns this sample.
        val predicted = predict(speedKmh, tempC, conditions).whPerKm
        if (predicted > 0.0) {
            val relErr = (whPerKm - predicted) / predicted
            errorSqEwma += ewmaAlpha * (relErr * relErr - errorSqEwma)
        }

        // Speed bins are the flat/calm baseline: learn them only from
        // near-flat, non-regen samples so descents don't pollute them.
        val flatTarget = normalized - conditionsExtra(conditions, speedKmh)
        if (abs(conditions.slopePct) <= MAX_LEARN_SLOPE_PCT &&
            whPerKm >= MIN_LEARN_WH_PER_KM &&
            flatTarget.isFinite()
        ) {
            val bin = bins.getOrPut(binIndex(speedKmh)) { Bin() }
            if (bin.observations == 0) {
                bin.value = flatTarget
            } else {
                bin.value += ewmaAlpha * (flatTarget - bin.value)
            }
            bin.observations++
        }

        // RLS learns the full model: baseline + grade + wind, jointly.
        rls.update(features(speedKmh, conditions), normalized)
    }

    fun predict(speedKmh: Double, tempC: Double? = null, conditions: Conditions = Conditions()): Estimate {
        val tempFactor = temperatureConsumptionFactor(tempC)
        val v = speedKmh.coerceIn(0.0, 100.0)
        val extra = conditionsExtra(conditions, v)
        val bin = bins[binIndex(speedKmh)]
        val learnedBin = bin?.takeIf { it.observations >= minObservationsPerBin }?.value
        val base = when {
            learnedBin != null -> learnedBin
            rls.samples >= minRlsSamples -> rls.predict(flatFeatures(v)).coerceAtLeast(1.0)
            else -> priorWhPerKm(v)
        }
        val source = if (learnedBin != null || rls.samples >= minRlsSamples) Source.LEARNED else Source.PRIOR
        val whPerKm = (base + extra).coerceIn(1.0, MAX_WH_PER_KM) * tempFactor
        return Estimate(whPerKm, source)
    }

    fun observationsInBin(speedKmh: Double): Int = bins[binIndex(speedKmh)]?.observations ?: 0

    fun toState(): State = State(
        theta = rls.theta.copyOf(),
        rlsSamples = rls.samples,
        bins = bins.mapValues { (_, b) -> BinState(b.value, b.observations) },
        errorSq = errorSqEwma,
    )

    fun restore(state: State) {
        require(state.theta.size == rls.theta.size) { "theta size mismatch" }
        rls.restore(state.theta.copyOf(), state.rlsSamples)
        errorSqEwma = state.errorSq.takeIf { it.isFinite() && it > 0.0 } ?: errorSqEwma
        bins.clear()
        state.bins.forEach { (i, s) ->
            bins[i] = Bin().also { it.value = s.value; it.observations = s.observations }
        }
    }

    /** Grade + wind correction in Wh/km (learned when the fit is warm). */
    private fun conditionsExtra(conditions: Conditions, speedKmh: Double): Double {
        val slope = conditions.slopePct.coerceIn(-30.0, 30.0)
        val w = conditions.windAlongKmh.coerceIn(-100.0, 100.0)
        return if (rls.samples >= minRlsSamples) {
            rls.predict(doubleArrayOf(0.0, 0.0, 0.0, slope / SLOPE_SCALE, speedKmh * w / VW_SCALE, w * w / WW_SCALE))
        } else {
            PRIOR_SLOPE * slope + PRIOR_WIND_CROSS * speedKmh * w + PRIOR_WIND_SQ * w * w
        }
    }

    private fun flatFeatures(speedKmh: Double): DoubleArray = features(speedKmh, Conditions())

    /**
     * RLS feature vector. Components are scaled to comparable magnitudes
     * (O(1..10)) — unscaled v^2 in the thousands makes the fit numerically
     * unstable over long rides.
     */
    private fun features(speedKmh: Double, conditions: Conditions): DoubleArray {
        val v = speedKmh.coerceIn(0.0, 100.0)
        val w = conditions.windAlongKmh.coerceIn(-100.0, 100.0)
        val slope = conditions.slopePct.coerceIn(-30.0, 30.0)
        val vScaled = v / SPEED_SCALE
        return doubleArrayOf(
            1.0,
            vScaled,
            vScaled * vScaled,
            slope / SLOPE_SCALE,
            v * w / VW_SCALE,
            w * w / WW_SCALE,
        )
    }

    companion object {
        const val MIN_LEARN_SPEED_KMH = 5.0
        private const val BIN_WIDTH_KMH = 5.0
        private const val DEFAULT_SIGMA = 0.25

        /** Hard sanity cap for Wh/km values (low-speed power spikes excluded). */
        const val MAX_WH_PER_KM = 300.0

        // Bins only learn from near-flat, non-regen samples.
        private const val MAX_LEARN_SLOPE_PCT = 5.0
        private const val MIN_LEARN_WH_PER_KM = 3.0

        // Feature scaling factors (see features()).
        private const val SPEED_SCALE = 30.0
        private const val SLOPE_SCALE = 10.0
        private const val VW_SCALE = 300.0
        private const val WW_SCALE = 100.0

        // Physics priors for the grade/wind corrections (Wh/km per unit).
        private const val PRIOR_SLOPE = 2.5          // per 1% gradient (~90 kg rider)
        private const val PRIOR_WIND_CROSS = 0.016   // 2 * drag coefficient
        private const val PRIOR_WIND_SQ = 0.008      // drag coefficient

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

/**
 * Dependency-free text codec for [ConsumptionModel.State]
 * (java.util.Properties format, human-readable and diff-friendly).
 */
object RangeModelCodec {
    private const val THETA = "theta"
    private const val RLS_SAMPLES = "rls_samples"
    private const val ERROR_SQ = "error_sq"
    private const val BIN_PREFIX = "bin."
    private const val BIN_VALUE = ".value"
    private const val BIN_OBS = ".obs"

    fun encode(state: ConsumptionModel.State): String = buildString {
        appendLine("$THETA=${state.theta.joinToString(",")}")
        appendLine("$RLS_SAMPLES=${state.rlsSamples}")
        appendLine("$ERROR_SQ=${state.errorSq}")
        state.bins.forEach { (i, b) ->
            appendLine("$BIN_PREFIX$i$BIN_VALUE=${b.value}")
            appendLine("$BIN_PREFIX$i$BIN_OBS=${b.observations}")
        }
    }

    fun decode(text: String): ConsumptionModel.State? = runCatching {
        val props = Properties()
        props.load(StringReader(text))
        val theta = props.getProperty(THETA)?.split(",")?.map { it.trim().toDouble() }?.toDoubleArray()
            ?: return@runCatching null
        val samples = props.getProperty(RLS_SAMPLES)?.toInt() ?: 0
        val errorSq = props.getProperty(ERROR_SQ)?.toDouble() ?: 0.0625
        val bins = HashMap<Int, ConsumptionModel.BinState>()
        props.stringPropertyNames()
            .filter { it.startsWith(BIN_PREFIX) && it.endsWith(BIN_VALUE) }
            .forEach { key ->
                val index = key.removePrefix(BIN_PREFIX).removeSuffix(BIN_VALUE).toIntOrNull() ?: return@forEach
                val value = props.getProperty(key)?.toDoubleOrNull() ?: return@forEach
                val obs = props.getProperty("$BIN_PREFIX$index$BIN_OBS")?.toIntOrNull() ?: 0
                bins[index] = ConsumptionModel.BinState(value, obs)
            }
        ConsumptionModel.State(theta, samples, bins, errorSq)
    }.getOrNull()
}
