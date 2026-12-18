package com.wheellog.range

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * State-of-charge estimation for the traction battery.
 *
 * Primary estimator: energy (Wh) integration of measured power.
 * Correction: OCV-based SOC blended in whenever the wheel is at rest
 * (sag-compensated terminal voltage), which kills the drift of pure
 * coulomb counting and the nonlinearity of WheelLog's linear percent scale.
 */
class BatteryModel(private val config: Config) {

    data class Config(
        val cellCount: Int,
        val capacityWh: Double,
        val ocvCurve: OcvCurve = OcvCurve.NMC,
        val packInternalResistanceOhm: Double = 0.08,
        /** Blend factor of the OCV correction per rest tick (0..1). */
        val ocvCorrectionGain: Double = 0.05,
        /** Below this battery power the pack is considered "at rest". */
        val restPowerThresholdW: Double = 30.0,
        /**
         * Battery-side charging efficiency during regenerative braking.
         * Measured power is already pack-side; only cell charging losses apply.
         */
        val regenEfficiency: Double = 0.9,
    ) {
        init {
            require(cellCount > 0) { "cellCount must be positive" }
            require(capacityWh > 0) { "capacityWh must be positive" }
            require(ocvCorrectionGain in 0.0..1.0) { "ocvCorrectionGain must be 0..1" }
        }
    }

    var remainingWh: Double = config.capacityWh
        private set
    var lastTimestampMs: Long = 0L
        private set
    private var hasBaseline = false

    val socFraction: Double
        get() = (remainingWh / config.capacityWh).coerceIn(0.0, 1.0)

    val socPercent: Int
        get() = (socFraction * 100).roundToInt().coerceIn(0, 100)

    fun reset(timestampMs: Long = 0L, initialSocFraction: Double = socFraction) {
        remainingWh = (initialSocFraction.coerceIn(0.0, 1.0)) * config.capacityWh
        lastTimestampMs = timestampMs
        hasBaseline = false
    }

    /** Integrate one telemetry tick, returns the updated SOC fraction. */
    fun update(t: Telemetry): Double {
        if (!hasBaseline) {
            lastTimestampMs = t.timestampMs
            hasBaseline = true
            return socFraction
        }
        // Guard against clock jumps (app suspend, BLE reconnect): the energy
        // of at most one 15-minute gap per tick is integrated.
        val dtS = (t.timestampMs - lastTimestampMs).coerceIn(0L, 900_000L) / 1000.0
        lastTimestampMs = t.timestampMs
        if (dtS == 0.0) return socFraction

        // Energy integration: discharge reduces remaining energy,
        // regenerative braking adds a part back.
        val energyWh = if (t.powerW >= 0.0) {
            t.powerW * dtS / 3600.0
        } else {
            t.powerW * dtS / 3600.0 * config.regenEfficiency
        }
        remainingWh = (remainingWh - energyWh).coerceIn(0.0, config.capacityWh)

        // OCV correction at rest, compensated for the IR sag under load.
        if (abs(t.powerW) < config.restPowerThresholdW && t.voltageV > 0.0) {
            val ocvCell = (t.voltageV + t.currentA * config.packInternalResistanceOhm) / config.cellCount
            val socFromOcv = config.ocvCurve.socAt(ocvCell)
            val targetWh = socFromOcv * config.capacityWh
            remainingWh += (targetWh - remainingWh) * config.ocvCorrectionGain
        }
        return socFraction
    }

    /**
     * Energy actually deliverable at the given battery temperature:
     * cold cells hide a part of the nominal remaining charge.
     */
    fun usableWh(batteryTempC: Double?): Double =
        remainingWh * temperatureCapacityFactor(batteryTempC)

    companion object {
        fun temperatureCapacityFactor(tempC: Double?): Double {
            if (tempC == null || tempC >= 15.0) return 1.0
            // ~1.2% of capacity lost per degree below +15C, floored at 60%.
            return (1.0 - 0.012 * (15.0 - tempC)).coerceIn(0.6, 1.0)
        }
    }
}
