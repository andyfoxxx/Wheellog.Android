package com.wheellog.range

import java.io.StringReader
import java.util.Properties
import kotlin.math.sqrt

/**
 * Energy consumption model in Wh/km.
 *
 * Three prediction layers, most specific first:
 *  1. speed-bin EWMA learned from real riding (local truth),
 *  2. RLS-fitted quadratic (1, v, v^2) adapted to the rider over time,
 *  3. physics-flavoured prior for cold start.
 *
 * Learned samples are temperature-normalized: the cold penalty is a property
 * of the prior (unknown conditions), not an extra multiplier on measured data.
 */
class ConsumptionModel(
    private val ewmaAlpha: Double = 0.05,
    private val minObservationsPerBin: Int = 3,
    private val minRlsSamples: Int = 30,
    forgettingFactor: Double = 0.995,
) {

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
    private val rls = RlsFitter(doubleArrayOf(7.0, 0.35, 0.008), lambda = forgettingFactor)

    /** EWMA of squared relative prediction error (for the confidence band). */
    private var errorSqEwma: Double = DEFAULT_SIGMA * DEFAULT_SIGMA

    /** Relative 1-sigma prediction error, clamped to a sane band. */
    val relativeErrorSigma: Double
        get() = sqrt(errorSqEwma).coerceIn(0.02, 0.5)

    /**
     * Feed one observed Wh/km sample at [speedKmh] in conditions [tempC]
     * (battery/air temperature in Celsius, null when unknown).
     */
    fun observe(speedKmh: Double, whPerKm: Double, tempC: Double? = null) {
        if (speedKmh < MIN_LEARN_SPEED_KMH || whPerKm <= 0.0 || !whPerKm.isFinite()) return
        val normalized = whPerKm / temperatureConsumptionFactor(tempC)
        if (!normalized.isFinite()) return

        // Track the prediction error of the model *before* it learns this sample.
        val predicted = predict(speedKmh, tempC).whPerKm
        if (predicted > 0.0) {
            val relErr = (whPerKm - predicted) / predicted
            errorSqEwma += ewmaAlpha * (relErr * relErr - errorSqEwma)
        }

        val bin = bins.getOrPut(binIndex(speedKmh)) { Bin() }
        if (bin.observations == 0) {
            bin.value = normalized
        } else {
            bin.value += ewmaAlpha * (normalized - bin.value)
        }
        bin.observations++

        val v = speedKmh.coerceIn(0.0, 100.0)
        rls.update(doubleArrayOf(1.0, v, v * v), normalized)
    }

    fun predict(speedKmh: Double, tempC: Double? = null): Estimate {
        val tempFactor = temperatureConsumptionFactor(tempC)
        val bin = bins[binIndex(speedKmh)]
        val learnedBin = bin?.takeIf { it.observations >= minObservationsPerBin }?.value
        if (learnedBin != null) {
            return Estimate(learnedBin * tempFactor, Source.LEARNED)
        }
        if (rls.samples >= minRlsSamples) {
            val v = speedKmh.coerceIn(0.0, 100.0)
            val fitted = rls.predict(doubleArrayOf(1.0, v, v * v)).coerceAtLeast(1.0)
            return Estimate(fitted * tempFactor, Source.LEARNED)
        }
        return Estimate(priorWhPerKm(speedKmh) * tempFactor, Source.PRIOR)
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

    companion object {
        const val MIN_LEARN_SPEED_KMH = 5.0
        private const val BIN_WIDTH_KMH = 5.0
        private const val DEFAULT_SIGMA = 0.25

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
