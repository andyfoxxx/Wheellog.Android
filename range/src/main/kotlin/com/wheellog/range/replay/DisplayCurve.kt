package com.wheellog.range.replay

/**
 * Empirical battery-display curve of a wheel: maps the wheel's own battery
 * level (0..100) to the true state of charge, learned from ride logs.
 *
 * Built from the energy consumed between level steps of rides that started
 * near full: the display is strongly non-linear (it collapses at the top),
 * so level/100 is NOT the state of charge.
 */
class DisplayCurve(
    /** level (100..0) -> Wh consumed from full, monotone. */
    private val whFromFull: Map<Int, Double>,
    private val capacityWh: Double,
) {
    /** True SOC (0..1) for the given display level. */
    fun socFor(level: Int): Double {
        if (whFromFull.isEmpty()) return (level / 100.0).coerceIn(0.0, 1.0)
        val known = whFromFull.keys
        val minLevel = known.min()
        val maxLevel = known.max()
        val wh = when {
            // Above the observed range: 0 Wh at a full display.
            level > maxLevel -> {
                val topWh = whFromFull.getValue(maxLevel)
                topWh * (100 - level).coerceAtLeast(0) / (100 - maxLevel).coerceAtLeast(1)
            }
            // Below the observed range: the rest of the energy to empty.
            level < minLevel -> {
                val minWh = whFromFull.getValue(minLevel)
                minWh + (capacityWh - minWh) * (minLevel - level).coerceAtLeast(0) / minLevel.coerceAtLeast(1)
            }
            else -> interpolate(level, known, whFromFull)
        }
        return (1.0 - wh / capacityWh).coerceIn(0.0, 1.0)
    }

    private fun interpolate(level: Int, keys: Set<Int>, values: Map<Int, Double>): Double {
        val lower = keys.filter { it <= level }.maxOrNull() ?: keys.min()
        val upper = keys.filter { it >= level }.minOrNull() ?: keys.max()
        if (lower == upper) return values[lower] ?: 0.0
        val y1 = values[lower] ?: 0.0
        val y2 = values[upper] ?: 0.0
        val t = (level - lower).toDouble() / (upper - lower)
        return y1 + t * (y2 - y1)
    }

    companion object {
        /**
         * Build the curve from rides that started near full: for every level
         * step, the median energy consumed to reach it from the ride start.
         */
        fun fromRides(
            rides: List<List<RideCsv.RideTick>>,
            capacityWh: Double,
            minStartLevel: Int = 95,
            minRides: Int = 1,
        ): DisplayCurve? {
            // Per level: energies at which rides first crossed it.
            val crossings = HashMap<Int, MutableList<Double>>()
            for (ticks in rides) {
                val first = ticks.firstOrNull() ?: continue
                if (first.batteryLevel < minStartLevel) continue
                var energyWh = 0.0
                var lastTs = 0L
                var lastLevel = first.batteryLevel
                for (tick in ticks) {
                    val dt = if (lastTs == 0L) 0.0
                    else (tick.telemetry.timestampMs - lastTs).coerceIn(0L, 60_000L) / 1000.0
                    lastTs = tick.telemetry.timestampMs
                    energyWh += tick.telemetry.powerW * dt / 3600.0
                    val level = tick.batteryLevel
                    if (level < lastLevel) {
                        for (l in level until lastLevel) {
                            crossings.getOrPut(l) { ArrayList() }.add(energyWh)
                        }
                        lastLevel = level
                    }
                }
            }
            if (crossings.size < 5) return null

            // Median energy per level step, forced monotone (energies grow
            // as the level falls), starting from 0 Wh at the top level.
            val sortedLevels = crossings.keys.sortedDescending()
            val result = LinkedHashMap<Int, Double>()
            result[sortedLevels.first()] = 0.0
            var prev = 0.0
            for (level in sortedLevels) {
                val samples = crossings[level] ?: continue
                if (samples.size < minRides) continue
                val median = samples.sorted().let {
                    if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2.0
                }
                prev = maxOf(prev, median)
                result[level] = prev
            }
            return DisplayCurve(result, capacityWh)
        }
    }
}
