package com.wheellog.range.replay

import com.wheellog.range.BatteryModel
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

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
        val capacityWh = if (calibrations >= 2 && levelSq > 0) {
            (energyLevelDot / levelSq).coerceIn(100.0, 5000.0)
        } else {
            1200.0
        }

        // Infer cell count from the highest seen pack voltage (~4.2 V per cell).
        val maxVoltage = moving.maxOfOrNull { (_, ticks) -> ticks.maxOf { it.telemetry.voltageV } } ?: 0.0
        val cellCount = if (maxVoltage > 10.0) (maxVoltage / 4.2).roundToInt().coerceIn(10, 40) else 20

        println("\n=== $wheel ===")
        println(
            String.format(
                Locale.US,
                "rides: %d (%d moving), capacity: %.0f Wh (fitted over %d rides), cells: %d",
                rides.size, moving.size, capacityWh, calibrations, cellCount
            )
        )

        val runner = ReplayRunner(BatteryModel.Config(cellCount = cellCount, capacityWh = capacityWh))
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
                "SOC model vs wheel battery_level: MAE %.1f%%, bias %+.1f%% (%d ticks)",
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
