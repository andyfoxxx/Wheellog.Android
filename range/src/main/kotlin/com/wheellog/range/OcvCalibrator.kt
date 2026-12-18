package com.wheellog.range

import java.util.TreeMap
import kotlin.math.abs

/**
 * Fits the usable capacity and the OCV-SOC curve of a real battery pack from
 * ride-log data, without trusting the *scale* of the wheel's battery percent.
 *
 * Method (convergent, no circular iteration):
 *  1. Capacity is anchored on the extremes of the display: the state of charge
 *     of a full and an empty pack is physically meaningful (100% / 0%) even
 *     when the middle of the scale is badly non-linear. Capacity = net energy
 *     between those states / their level distance.
 *  2. The curve shape (voltage -> SOC) is then built from rest voltages mapped
 *     on the energy axis with that capacity - i.e. the empirical replacement
 *     for the non-linear display.
 *  When no level extremes are available, a robust median over energy/SOC
 *  pairs of the prior curve is used instead.
 *
 *  IMPORTANT: the cumulative-energy axis assumes charge sessions are part of
 *  the data. If charges are not logged, cross-ride pairs overestimate the
 *  capacity - within-ride pairs stay valid.
 */
object OcvCalibrator {

    /** One resting observation of the pack. */
    data class RestSample(
        val voltagePerCell: Double,
        /** Net energy in Wh consumed since the start of the timeline (can be negative). */
        val cumulativeEnergyWh: Double,
        /** The wheel's own battery level (0..100) - only extremes are trusted. */
        val batteryLevel: Int? = null,
    )

    data class CalibrationResult(
        val capacityWh: Double,
        val ocvCurve: OcvCurve,
        /** (soc, voltagePerCell) points of the fitted curve. */
        val points: List<Pair<Double, Double>>,
        val restPointsUsed: Int,
        val pairsUsed: Int,
    )

    fun calibrate(
        samples: List<RestSample>,
        prior: OcvCurve = OcvCurve.NMC,
    ): CalibrationResult? {
        val clean = samples
            .filter { it.voltagePerCell in 2.5..4.5 && it.cumulativeEnergyWh.isFinite() }
            .sortedBy { it.cumulativeEnergyWh }
        if (clean.size < 8) return null

        // 1) Capacity.
        var pairsUsed = 0
        val capacityWh: Double = capacityFromLevelExtremes(clean)
            ?: capacityFromPairs(clean, prior)?.also { pairsUsed = it.second }?.first
            ?: return null

        // 2) Curve shape from the energy axis. The anchor is the state with the
        //    highest battery level (an extreme of the display - trustworthy).
        val anchor = withLevelAnchor(clean)
        val anchorSoc = if (anchor.batteryLevel != null) {
            (anchor.batteryLevel / 100.0).coerceIn(0.0, 1.0)
        } else {
            prior.socAt(anchor.voltagePerCell)
        }
        val socPoints = clean.map { sample ->
            (anchorSoc - (sample.cumulativeEnergyWh - anchor.cumulativeEnergyWh) / capacityWh)
                .coerceIn(0.0, 1.0) to sample.voltagePerCell
        }
        val curve = buildCurve(socPoints, prior)

        return CalibrationResult(
            capacityWh = capacityWh,
            ocvCurve = curve,
            points = socPoints,
            restPointsUsed = clean.size,
            pairsUsed = pairsUsed,
        )
    }

    /**
     * Capacity from the full/empty anchors of the display: energy between the
     * highest-level and lowest-level rest states over their level distance.
     */
    private fun capacityFromLevelExtremes(clean: List<RestSample>): Double? {
        val withLevel = clean.filter { it.batteryLevel != null }
        if (withLevel.size < 8) return null
        val hi = withLevel.maxBy { it.batteryLevel!! }
        val lo = withLevel.minBy { it.batteryLevel!! }
        val dLevel = (hi.batteryLevel!! - lo.batteryLevel!!) / 100.0
        if (dLevel < MIN_LEVEL_SPAN) return null
        val capacity = abs(lo.cumulativeEnergyWh - hi.cumulativeEnergyWh) / dLevel
        return capacity.takeIf { it in 100.0..20_000.0 }
    }

    private fun withLevelAnchor(clean: List<RestSample>): RestSample =
        clean.filter { it.batteryLevel != null }.maxByOrNull { it.batteryLevel!! }
            ?: clean.maxBy { it.voltagePerCell }

    /** Robust fallback: median of energy/SOC ratios of well-separated pairs. */
    private fun capacityFromPairs(clean: List<RestSample>, prior: OcvCurve): Pair<Double, Int>? {
        val ratios = ArrayList<Double>()
        for (i in clean.indices) {
            for (j in i + 1 until clean.size) {
                val dEnergy = clean[j].cumulativeEnergyWh - clean[i].cumulativeEnergyWh
                val dSoc = prior.socAt(clean[i].voltagePerCell) - prior.socAt(clean[j].voltagePerCell)
                if (abs(dEnergy) < MIN_PAIR_ENERGY_WH || abs(dSoc) < MIN_PAIR_SOC) continue
                val ratio = dEnergy / dSoc
                if (ratio in 50.0..20_000.0) ratios.add(ratio)
            }
        }
        if (ratios.size < 10) return null
        return median(ratios) to ratios.size
    }

    /** Binned monotone curve from the (soc, voltage) cloud. */
    private fun buildCurve(points: List<Pair<Double, Double>>, prior: OcvCurve): OcvCurve {
        val bins = TreeMap<Int, MutableList<Double>>()
        for ((soc, voltage) in points) {
            bins.getOrPut((soc * CURVE_BINS).toInt().coerceIn(0, CURVE_BINS - 1)) { ArrayList() }
                .add(voltage)
        }
        val averaged = bins.map { (bin, voltages) ->
            ((bin + 0.5) / CURVE_BINS) to voltages.average()
        }.sortedBy { it.first }

        // Enforce monotone voltage with rising SOC, then extend to 0/1 edges.
        val monotone = ArrayList<Pair<Double, Double>>()
        for (point in averaged) {
            val last = monotone.lastOrNull()
            if (last == null || point.second > last.second) {
                monotone.add(point)
            }
        }
        if (monotone.size < 4) return prior
        val full = ArrayList<Pair<Double, Double>>()
        full.add(0.0 to (monotone.first().second - 0.25).coerceAtLeast(2.8))
        full.addAll(monotone)
        full.add(1.0 to (monotone.last().second + 0.15).coerceAtMost(4.2))
        return OcvCurve(full)
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
    }

    private const val MIN_LEVEL_SPAN = 0.2
    private const val MIN_PAIR_ENERGY_WH = 150.0
    private const val MIN_PAIR_SOC = 0.03
    private const val CURVE_BINS = 20
}
