package com.wheellog.range

/**
 * Facade of the range engine: consumes telemetry ticks and produces
 * an adaptive remaining-range estimate with a conservative variant.
 */
class RangeEstimator(
    batteryConfig: BatteryModel.Config,
    val consumption: ConsumptionModel = ConsumptionModel(),
    /** rangeSafe = range / safetyMargin — "guaranteed" range. */
    private val safetyMargin: Double = 1.25,
    /** Speed used for prediction when the wheel is standing still. */
    private val fallbackSpeedKmh: Double = 15.0,
) {

    data class RangeEstimate(
        val rangeKm: Double,
        val rangeSafeKm: Double,
        val whPerKm: Double,
        val consumptionSource: ConsumptionModel.Source,
        val socPercent: Int,
        val usableWh: Double,
    )

    val battery = BatteryModel(batteryConfig)

    private var lastSpeedKmh = 0.0
    private var lastTempC: Double? = null

    /** Feed every telemetry tick; returns the fresh estimate. */
    fun onTick(t: Telemetry): RangeEstimate {
        battery.update(t)
        // Learn instantaneous consumption while riding (W / kmh == Wh/km),
        // normalized by the temperature factor of the observation.
        if (t.speedKmh > ConsumptionModel.MIN_LEARN_SPEED_KMH && t.powerW > 0.0) {
            consumption.observe(t.speedKmh, t.powerW / t.speedKmh, t.tempC)
        }
        if (t.speedKmh > 0.0) lastSpeedKmh = t.speedKmh
        if (t.tempC != null) lastTempC = t.tempC
        return estimate()
    }

    fun estimate(): RangeEstimate {
        val speed = if (lastSpeedKmh >= ConsumptionModel.MIN_LEARN_SPEED_KMH) lastSpeedKmh else fallbackSpeedKmh
        val predicted = consumption.predict(speed, lastTempC)
        val usableWh = battery.usableWh(lastTempC)
        val rangeKm = if (predicted.whPerKm > 0) usableWh / predicted.whPerKm else 0.0
        return RangeEstimate(
            rangeKm = rangeKm,
            rangeSafeKm = rangeKm / safetyMargin,
            whPerKm = predicted.whPerKm,
            consumptionSource = predicted.source,
            socPercent = battery.socPercent,
            usableWh = usableWh,
        )
    }
}
