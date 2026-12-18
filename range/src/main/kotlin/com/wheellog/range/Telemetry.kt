package com.wheellog.range

/**
 * One telemetry tick from the wheel (as provided by WheelData).
 * All units are metric and unambiguous:
 * powerW — battery-side power, positive when discharging;
 * currentA — positive when discharging.
 */
data class Telemetry(
    val timestampMs: Long,
    val powerW: Double = 0.0,
    val voltageV: Double = 0.0,
    val currentA: Double = 0.0,
    val speedKmh: Double = 0.0,
    val tempC: Double? = null,
)
