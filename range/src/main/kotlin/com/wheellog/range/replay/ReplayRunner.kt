package com.wheellog.range.replay

import com.wheellog.range.BatteryModel
import com.wheellog.range.ConsumptionModel
import com.wheellog.range.DisplayCurve
import com.wheellog.range.RangeEstimator
import com.wheellog.range.SlopeTracker
import com.wheellog.range.Telemetry

/**
 * Replays one ride through the range engine and collects forecast metrics:
 *  - one-segment-ahead consumption forecasts vs actual Wh/km,
 *  - range estimates at battery-level checkpoints vs actual distance covered,
 *  - engine SOC vs the wheel's own battery_level.
 */
class ReplayRunner(
    private val batteryConfig: BatteryModel.Config,
    private val useSlope: Boolean = true,
    /** Empirical display->SOC curve; when null the display level is used as SOC. */
    private val displayCurve: DisplayCurve? = null,
) {

    data class SegmentForecast(
        val predictedWhPerKm: Double,
        val actualWhPerKm: Double,
        val priorWhPerKm: Double,
        val speedKmh: Double,
    )

    data class Checkpoint(
        val batteryLevel: Int,
        val predictedRangeKm: Double,
        val actualRemainingKm: Double,
    )

    data class RideResult(
        val name: String,
        val segments: List<SegmentForecast>,
        val checkpoints: List<Checkpoint>,
        val socErrors: List<Double>,
        val batteryStart: Int,
        val batteryEnd: Int,
        val distanceKm: Double,
        val energyWh: Double,
    ) {
        val consumptionMape: Double
            get() = segments.map { kotlin.math.abs(it.predictedWhPerKm - it.actualWhPerKm) / it.actualWhPerKm }
                .takeIf { it.isNotEmpty() }?.average()?.times(100) ?: Double.NaN

        val priorMape: Double
            get() = segments.map { kotlin.math.abs(it.priorWhPerKm - it.actualWhPerKm) / it.actualWhPerKm }
                .takeIf { it.isNotEmpty() }?.average()?.times(100) ?: Double.NaN

        val rangeMaeKm: Double
            get() = checkpoints.map { kotlin.math.abs(it.predictedRangeKm - it.actualRemainingKm) }
                .takeIf { it.isNotEmpty() }?.average() ?: Double.NaN

        /** Mean absolute error of the model SOC vs the wheel's battery_level. */
        val socMae: Double
            get() = socErrors.map { kotlin.math.abs(it) }
                .takeIf { it.isNotEmpty() }?.average() ?: Double.NaN

        /** Signed bias: positive means the model is optimistic. */
        val socBias: Double
            get() = socErrors.takeIf { it.isNotEmpty() }?.average() ?: Double.NaN

        /** Rides ending with a low battery give honest range statistics. */
        val rangeCheckpointsValid: Boolean get() = batteryEnd <= 12
    }

    fun replay(name: String, ticks: List<RideCsv.RideTick>): RideResult {
        val estimator = RangeEstimator(batteryConfig)
        val slopeTracker = SlopeTracker()
        val segments = ArrayList<SegmentForecast>()
        val checkpoints = ArrayList<Checkpoint>()
        val socErrors = ArrayList<Double>()

        val first = ticks.firstOrNull()
        if (first != null) {
            // Start the model from the wheel's SOC at the ride start -
            // corrected for the non-linear display when the curve is known.
            val initialSoc = displayCurve?.socFor(first.batteryLevel) ?: (first.batteryLevel / 100.0)
            estimator.battery.reset(first.telemetry.timestampMs, initialSoc)
        }

        val distanceEnd = ticks.lastOrNull()?.distanceM ?: 0.0
        var lastTimestampMs = 0L
        var segmentStartDistance = ticks.firstOrNull()?.distanceM ?: 0.0
        var segmentStartEnergyWh = 0.0
        var segmentPredicted = Double.NaN
        var segmentPrior = Double.NaN
        var segmentStartSpeed = 0.0
        var totalEnergyWh = 0.0
        var lastBatteryLevel = -1

        for (tick in ticks) {
            val t = tick.telemetry
            val dtS = if (lastTimestampMs == 0L) 0.0
            else (t.timestampMs - lastTimestampMs).coerceIn(0L, 60_000L) / 1000.0
            lastTimestampMs = t.timestampMs

            val slopePct = if (useSlope && tick.gpsAltitudeM != null) {
                slopeTracker.update(tick.distanceM, tick.gpsAltitudeM)
            } else {
                0.0
            }
            val energyWh = t.powerW * dtS / 3600.0
            totalEnergyWh += energyWh

            val estimate = estimator.onTick(
                Telemetry(
                    timestampMs = t.timestampMs,
                    powerW = t.powerW,
                    voltageV = t.voltageV,
                    currentA = t.currentA,
                    speedKmh = t.speedKmh,
                    tempC = t.tempC,
                    slopePct = slopePct,
                )
            )
            socErrors.add(estimate.socPercent - (displayCurve?.socFor(tick.batteryLevel) ?: tick.batteryLevel / 100.0) * 100.0)

            // Range checkpoints when the wheel's battery level drops past a mark.
            if (lastBatteryLevel >= 0 && tick.batteryLevel < lastBatteryLevel) {
                for (mark in CHECKPOINT_MARKS) {
                    if (tick.batteryLevel < mark && lastBatteryLevel >= mark) {
                        checkpoints.add(
                            Checkpoint(
                                batteryLevel = mark,
                                predictedRangeKm = estimate.rangeKm,
                                actualRemainingKm = (distanceEnd - tick.distanceM) / 1000.0,
                            )
                        )
                    }
                }
            }
            lastBatteryLevel = tick.batteryLevel

            // One 500 m segment ahead: predict now, score when the segment closes.
            if (segmentPredicted.isNaN() && t.speedKmh > ConsumptionModel.MIN_LEARN_SPEED_KMH) {
                segmentPredicted = estimate.whPerKm
                segmentPrior = ConsumptionModel.priorWhPerKm(t.speedKmh)
                segmentStartDistance = tick.distanceM
                segmentStartEnergyWh = totalEnergyWh
                segmentStartSpeed = t.speedKmh
            }
            val segmentKm = (tick.distanceM - segmentStartDistance) / 1000.0
            if (!segmentPredicted.isNaN() && segmentKm >= 0.5) {
                val actualWhPerKm = (totalEnergyWh - segmentStartEnergyWh) / segmentKm
                // Ignore near-zero-activity segments: their Wh/km ratio is noise.
                if (actualWhPerKm > 1.0) {
                    segments.add(SegmentForecast(segmentPredicted, actualWhPerKm, segmentPrior, segmentStartSpeed))
                }
                segmentPredicted = Double.NaN
            }
        }

        return RideResult(
            name = name,
            segments = segments,
            checkpoints = checkpoints,
            socErrors = socErrors,
            batteryStart = ticks.firstOrNull()?.batteryLevel ?: 0,
            batteryEnd = ticks.lastOrNull()?.batteryLevel ?: 0,
            distanceKm = distanceEnd / 1000.0,
            energyWh = totalEnergyWh,
        )
    }

    companion object {
        private val CHECKPOINT_MARKS = listOf(90, 75, 50, 25, 15, 10)
    }
}
