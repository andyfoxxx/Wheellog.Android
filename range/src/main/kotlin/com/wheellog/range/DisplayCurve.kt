package com.wheellog.range

import java.io.StringReader
import java.util.Properties

/**
 * Empirical battery-display curve of a wheel: maps the wheel's own battery
 * level (0..100) to the true state of charge, learned from riding.
 *
 * The display is strongly non-linear (the top of the scale collapses - on an
 * InMotion V14, display 25% can mean ~83% real SOC), so level/100 is NOT the
 * state of charge. The curve is built from the energy consumed between level
 * steps of rides that started near full.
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

    fun toState(): Map<Int, Double> = whFromFull.toMap()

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
        fun fromState(state: Map<Int, Double>, capacityWh: Double): DisplayCurve =
            DisplayCurve(state.toSortedMap().toMap(), capacityWh)
    }
}

/**
 * Streaming learner of the display curve: feeds telemetry ticks per ride and
 * accumulates (level step -> energy consumed) statistics across rides.
 */
class DisplayLearner(private val capacityWh: Double) {

    /** level -> energies (Wh from ride start) at which rides crossed it. */
    private val crossings = HashMap<Int, MutableList<Double>>()

    private var rideStartLevel = -1
    private var lastLevel = -1
    private var cumulativeWh = 0.0
    private var lastTimestampMs = 0L

    /** Feed one telemetry tick of the current ride. */
    fun onTick(level: Int, powerW: Double, timestampMs: Long) {
        if (level !in 0..100 || !powerW.isFinite()) return
        if (rideStartLevel < 0 || lastLevel < 0) {
            rideStartLevel = level
            lastLevel = level
            lastTimestampMs = timestampMs
            return
        }
        val dtS = (timestampMs - lastTimestampMs).coerceIn(0L, 60_000L) / 1000.0
        lastTimestampMs = timestampMs
        cumulativeWh += powerW * dtS / 3600.0

        // Only rides that started near full pin the "0 Wh" point of the axis -
        // their energy is counted from full, so other rides must not pollute it.
        if (rideStartLevel < MIN_START_LEVEL) return

        if (level < lastLevel) {
            for (l in level until lastLevel) {
                crossings.getOrPut(l) { ArrayList() }.let {
                    if (it.size < MAX_SAMPLES_PER_LEVEL) it.add(cumulativeWh)
                }
            }
            lastLevel = level
        }
    }

    /** Called at ride end: energy accounting restarts from the next ride. */
    fun onRideEnd() {
        rideStartLevel = -1
        lastLevel = -1
        cumulativeWh = 0.0
        lastTimestampMs = 0L
    }

    /** The learned curve, or null when there is not enough data yet. */
    fun curve(minRides: Int = 1): DisplayCurve? {
        if (crossings.size < 5) return null

        val sortedLevels = crossings.keys.sortedDescending()
        val result = LinkedHashMap<Int, Double>()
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
        if (result.size < 3) return null
        return DisplayCurve(result, capacityWh)
    }

    fun toState(): Map<Int, List<Double>> =
        crossings.mapValues { (_, v) -> v.toList() }

    fun restore(state: Map<Int, List<Double>>) {
        crossings.clear()
        state.forEach { (level, energies) ->
            crossings[level] = ArrayList(energies.take(MAX_SAMPLES_PER_LEVEL))
        }
        onRideEnd()
    }

    companion object {
        private const val MAX_SAMPLES_PER_LEVEL = 50
        private const val MIN_START_LEVEL = 95
    }
}

/** Dependency-free text codec for [DisplayLearner] state. */
object DisplayModelCodec {
    private const val PREFIX = "display."

    fun encode(state: Map<Int, List<Double>>): String = buildString {
        state.toSortedMap().forEach { (level, energies) ->
            appendLine("$PREFIX$level=${energies.joinToString(",")}")
        }
    }

    fun decode(text: String): Map<Int, List<Double>> = runCatching {
        val props = Properties()
        props.load(StringReader(text))
        val result = HashMap<Int, List<Double>>()
        props.stringPropertyNames()
            .filter { it.startsWith(PREFIX) }
            .forEach { key ->
                val level = key.removePrefix(PREFIX).toIntOrNull() ?: return@forEach
                val energies = props.getProperty(key)
                    ?.split(",")
                    ?.mapNotNull { it.trim().toDoubleOrNull() }
                    ?: return@forEach
                result[level] = energies
            }
        result
    }.getOrDefault(emptyMap())
}
