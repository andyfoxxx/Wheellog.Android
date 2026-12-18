package com.wheellog.range.replay

import com.wheellog.range.BatteryModel
import com.wheellog.range.DisplayLearner
import com.wheellog.range.OcvCalibrator
import com.wheellog.range.OcvCurve
import com.wheellog.range.PackPresets
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Extract rest points of the pack from the rides: sustained standstill with
 * near-zero power gives an open-circuit voltage at a known cumulative energy.
 * Returned samples carry the raw PACK voltage - scaling to per-cell happens
 * after the cell count is known.
 */
private fun extractRestSamples(
    rides: List<Pair<String, List<RideCsv.RideTick>>>,
): List<OcvCalibrator.RestSample> {
    val samples = ArrayList<OcvCalibrator.RestSample>()
    var cumulativeWh = 0.0
    var lastTs = 0L
    var restStartTs = 0L
    var restEnergySum = 0.0
    var restVoltSum = 0.0
    var restLevelSum = 0.0
    var restCount = 0

    fun flush() {
        if (restCount > 0 && lastTs - restStartTs >= REST_MIN_MS) {
            samples.add(
                OcvCalibrator.RestSample(
                    voltagePerCell = restVoltSum / restCount,
                    cumulativeEnergyWh = restEnergySum / restCount,
                    batteryLevel = (restLevelSum / restCount).roundToInt(),
                )
            )
        }
        restCount = 0
        restVoltSum = 0.0
        restEnergySum = 0.0
        restLevelSum = 0.0
    }

    for ((_, ticks) in rides) {
        for (tick in ticks) {
            val dt = if (lastTs == 0L) 0.0
            else (tick.telemetry.timestampMs - lastTs).coerceIn(0L, 60_000L) / 1000.0
            lastTs = tick.telemetry.timestampMs
            cumulativeWh += tick.telemetry.powerW * dt / 3600.0

            val isRest = tick.telemetry.speedKmh <= 1.0 && abs(tick.telemetry.powerW) <= REST_MAX_W
            if (isRest) {
                if (restCount == 0) restStartTs = tick.telemetry.timestampMs
                restEnergySum += cumulativeWh
                restVoltSum += tick.telemetry.voltageV
                restLevelSum += tick.batteryLevel
                restCount++
            } else {
                flush()
            }
        }
        flush()
    }
    flush()
    return samples
}

private const val REST_MIN_MS = 15_000L
private const val REST_MAX_W = 30.0

/**
 * CLI: replay WheelLog ride logs through the range engine and print metrics.
 *
 * Usage: gradlew :range:replay -PlogsDir=<folder with WheelLog CSV logs>
 */
fun main(args: Array<String>) {
    val logsDir = File(args.getOrElse(0) { "." })
    require(logsDir.isDirectory) { "not a directory: $logsDir" }

    val ridesByWheel = logsDir.walkTopDown()
        .filter { it.isFile && it.extension.equals("csv", ignoreCase = true) }
        .groupBy { it.parentFile.name }
        .mapValues { (_, files) -> files.sortedBy { it.name } }

    println("Wheels found: ${ridesByWheel.keys.joinToString()}")
    for ((wheel, files) in ridesByWheel.toSortedMap()) {
        val rides = files.mapNotNull { file ->
            runCatching { file.name to RideCsv.load(file) }.getOrNull()
                ?.takeIf { it.second.isNotEmpty() }
        }
        if (rides.isEmpty()) continue

        // Only real rides: skip charging/stationary sessions.
        val moving = rides.filter { (_, ticks) -> ticks.maxOf { it.telemetry.speedKmh } > 5.0 }

        // Calibrate usable capacity from the rides: least-squares slope through
        // the origin of discharge energy vs battery level consumed.
        var energyLevelDot = 0.0
        var levelSq = 0.0
        var calibrations = 0
        for ((_, ticks) in moving) {
            val levelDelta = (ticks.first().batteryLevel - ticks.last().batteryLevel) / 100.0
            if (levelDelta < 0.05) continue
            var dischargeWh = 0.0
            var lastTs = 0L
            for (tick in ticks) {
                val dt = if (lastTs == 0L) 0.0
                else (tick.telemetry.timestampMs - lastTs).coerceIn(0L, 60_000L) / 1000.0
                lastTs = tick.telemetry.timestampMs
                if (tick.telemetry.powerW > 0) dischargeWh += tick.telemetry.powerW * dt / 3600.0
            }
            energyLevelDot += dischargeWh * levelDelta
            levelSq += levelDelta * levelDelta
            calibrations++
        }
        val capacityFitWh = if (calibrations >= 2 && levelSq > 0) {
            (energyLevelDot / levelSq).coerceIn(100.0, 5000.0)
        } else {
            1200.0
        }

        // Cell count from the highest RESTING voltage (~4.2 V per cell):
        // regen spikes corrupt a raw maximum.
        val restRaw = extractRestSamples(rides)
        val maxRestVoltage = restRaw.maxOfOrNull { it.voltagePerCell } ?: 0.0
        val maxVoltage = moving.maxOfOrNull { (_, ticks) -> ticks.maxOf { it.telemetry.voltageV } } ?: 0.0
        val cellRef = if (maxRestVoltage > 10.0) maxRestVoltage else maxVoltage
        val cellCount = if (cellRef > 10.0) (cellRef / 4.2).roundToInt().coerceIn(10, 40) else 20

        // True OCV-SOC curve + capacity from rest points (no trust in %).
        // NOTE: the cross-ride energy axis is only valid when charge sessions
        // are logged too - otherwise net energy accumulates over unlogged
        // charges and capacity is overestimated. Kept as advisory until then.
        val restSamples = restRaw.map { it.copy(voltagePerCell = it.voltagePerCell / cellCount) }
        val calibration = OcvCalibrator.calibrate(restSamples)
        val preset = PackPresets.byCellCount(cellCount)
        val capacityWh = preset?.capacityWh ?: capacityFitWh
        val ocvCurve = OcvCurve.NMC

        println("\n=== $wheel ===")
        println(
            String.format(
                Locale.US,
                "rides: %d (%d moving), capacity: %.0f Wh (level-fit %.0f Wh), cells: %d, pack: %s",
                rides.size, moving.size, capacityWh, capacityFitWh, cellCount,
                preset?.name ?: "unknown - level-fit used"
            )
        )
        if (calibration != null) {
            println(
                String.format(
                    Locale.US,
                    "OCV calibration (advisory, needs logged charges): %d rest points -> capacity %.0f Wh",
                    calibration.restPointsUsed, calibration.capacityWh
                )
            )
        } else {
            println("OCV calibration: not enough rest points")
        }

        // Empirical display->SOC curve from the logs (rides starting near full).
        val displayLearner = DisplayLearner(capacityWh)
        for ((_, ticks) in moving) {
            for (tick in ticks) {
                displayLearner.onTick(tick.batteryLevel, tick.telemetry.powerW, tick.telemetry.timestampMs)
            }
            displayLearner.onRideEnd()
        }
        val displayCurve = displayLearner.curve()
        if (displayCurve != null) {
            val points = listOf(100, 90, 75, 50, 25, 15, 10, 5).joinToString(", ") { level ->
                String.format(Locale.US, "%d%%=%.0f%%", level, displayCurve.socFor(level) * 100)
            }
            println("display curve (level=true SOC): $points")
        } else {
            println("display curve: not enough full-start rides - level used as SOC")
        }

        val runner = ReplayRunner(
            BatteryModel.Config(cellCount = cellCount, capacityWh = capacityWh, ocvCurve = ocvCurve),
            useSlope = true,
            displayCurve = displayCurve,
        )
        val results = moving.map { (name, ticks) -> runner.replay(name, ticks) }

        val segments = results.flatMap { it.segments }
        val socCount = results.sumOf { it.socErrors.size }
        val valid = results.filter { it.rangeCheckpointsValid && it.checkpoints.isNotEmpty() }
        val checkpoints = valid.flatMap { it.checkpoints }

        println(
            String.format(
                Locale.US,
                "consumption forecast over %d segments (500 m): engine MAPE %.1f%% (median %.1f%%) | prior baseline %.1f%%",
                segments.size,
                if (segments.isEmpty()) Double.NaN
                else segments.map { abs(it.predictedWhPerKm - it.actualWhPerKm) / it.actualWhPerKm }
                    .average() * 100,
                if (segments.isEmpty()) Double.NaN
                else segments.map { abs(it.predictedWhPerKm - it.actualWhPerKm) / it.actualWhPerKm }
                    .sorted().let { it[it.size / 2] } * 100,
                if (segments.isEmpty()) Double.NaN
                else segments.map { abs(it.priorWhPerKm - it.actualWhPerKm) / it.actualWhPerKm }
                    .average() * 100,
            )
        )
        val worst = segments
            .sortedByDescending { abs(it.predictedWhPerKm - it.actualWhPerKm) / it.actualWhPerKm }
            .take(5)
        if (worst.isNotEmpty()) {
            println("worst segments (predicted | actual | prior Wh/km at speed):")
            for (s in worst) {
                println(
                    String.format(
                        Locale.US, "  %.2f | %.2f | %.2f @ %.1f km/h",
                        s.predictedWhPerKm, s.actualWhPerKm, s.priorWhPerKm, s.speedKmh
                    )
                )
            }
        }
        println(
            String.format(
                Locale.US,
                "SOC model vs %s: MAE %.1f%%, bias %+.1f%% (%d ticks)",
                if (displayCurve != null) "true SOC (display-corrected)" else "wheel battery_level",
                if (socCount == 0) Double.NaN else results.sumOf { it.socMae * it.socErrors.size } / socCount,
                if (socCount == 0) Double.NaN else results.sumOf { it.socBias * it.socErrors.size } / socCount,
                socCount,
            )
        )
        if (checkpoints.isNotEmpty()) {
            println(
                String.format(
                    Locale.US,
                    "range estimate at %d checkpoints (%d rides ending <=12%%): MAE %.2f km, bias %+.2f km",
                    checkpoints.size,
                    valid.size,
                    checkpoints.map { abs(it.predictedRangeKm - it.actualRemainingKm) }.average(),
                    checkpoints.map { it.predictedRangeKm - it.actualRemainingKm }.average(),
                )
            )
        } else {
            println("range estimate: no rides ended with a low battery - skipped")
        }
    }
}
