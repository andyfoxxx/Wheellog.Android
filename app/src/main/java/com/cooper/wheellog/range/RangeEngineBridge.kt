package com.cooper.wheellog.range

import android.content.Context
import com.cooper.wheellog.WheelData
import com.wheellog.range.BatteryModel
import com.wheellog.range.RangeEngine
import com.wheellog.range.RangeEstimator
import com.wheellog.range.SlopeTracker
import com.wheellog.range.Telemetry
import org.koin.java.KoinJavaComponent
import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * App-side glue between [WheelData] and the pure-Kotlin range engine:
 * feeds telemetry ticks, keeps one session per wheel serial number and
 * persists the learned consumption profile to app storage.
 */
object RangeEngineBridge {

    private const val MODELS_DIR = "range_models"
    private const val DEFAULT_CAPACITY_WH = 1200.0
    private const val DEFAULT_CELL_COUNT = 20

    private val engine = RangeEngine(FileProfileStore())
    private val lastEstimate = AtomicReference<RangeEstimator.RangeEstimate?>(null)
    private val slopeTracker = SlopeTracker()

    @Volatile
    private var slopePct = 0.0
    @Volatile
    private var windAlongKmh = 0.0
    @Volatile
    private var airTempC: Double? = null

    private class FileProfileStore : RangeEngine.ProfileStore {
        override fun load(key: String): String? = runCatching {
            val file = modelFile(key) ?: return null
            if (file.exists()) file.readText() else null
        }.getOrNull()

        override fun save(key: String, modelState: String) {
            runCatching {
                val file = modelFile(key) ?: return
                file.parentFile?.mkdirs()
                file.writeText(modelState)
            }.onFailure { Timber.e(it, "[range] failed to save model for $key") }
        }

        private fun modelFile(key: String): File? = runCatching {
            val context: Context = KoinJavaComponent.get(Context::class.java)
            val safe = key.replace(Regex("[^A-Za-z0-9._-]"), "_")
            File(File(context.filesDir, MODELS_DIR), "$safe.properties")
        }.getOrNull()
    }

    /** Feed one telemetry tick. Safe to call from any thread. */
    @JvmStatic
    fun onTelemetry(wd: WheelData, cellCount: Int, capacityWh: Int) {
        val serial = wd.serial.orEmpty()
        if (serial.isEmpty()) return
        runCatching {
            val config = BatteryModel.Config(
                cellCount = if (cellCount > 0) cellCount else DEFAULT_CELL_COUNT,
                capacityWh = if (capacityWh > 0) capacityWh.toDouble() else DEFAULT_CAPACITY_WH,
            )
            val estimate = engine.onTick(
                serial,
                config,
                Telemetry(
                    timestampMs = System.currentTimeMillis(),
                    powerW = wd.powerDouble,
                    voltageV = wd.voltageDouble,
                    currentA = wd.currentDouble,
                    speedKmh = wd.speedDouble,
                    tempC = wd.temperature.takeIf { it != 0 }?.toDouble(),
                    airTempC = airTempC,
                    slopePct = slopePct,
                    windAlongKmh = windAlongKmh,
                ),
            )
            lastEstimate.set(estimate)
        }.onFailure { Timber.e(it, "[range] telemetry update failed") }
    }

    /**
     * GPS fix from the logging service: road gradient (from altitude over
     * wheel distance) and weather-based wind/air temperature.
     */
    @JvmStatic
    fun onLocation(latitude: Double, longitude: Double, altitude: Double, bearingDeg: Float, distanceM: Double) {
        runCatching {
            slopePct = slopeTracker.update(distanceM, altitude)
            val weather = WeatherProvider.current(latitude, longitude)
            if (weather != null) {
                airTempC = weather.airTempC
                windAlongKmh = WeatherProvider.windAlongKmh(weather, bearingDeg.toDouble())
            }
        }.onFailure { Timber.w(it, "[range] location update failed") }
    }

    /** Wheel disconnected or data reset: persist the learned profile. */
    @JvmStatic
    fun onReset(wd: WheelData) {
        val serial = wd.serial.orEmpty()
        lastEstimate.set(null)
        slopeTracker.reset()
        slopePct = 0.0
        if (serial.isEmpty()) return
        runCatching { engine.detach(serial) }
            .onFailure { Timber.e(it, "[range] detach failed") }
    }

    /** Last estimated remaining range in km, or null before the first tick. */
    @JvmStatic
    fun getRemainingDistanceKm(): Double? = lastEstimate.get()?.rangeKm

    /** Conservative ("guaranteed") remaining range in km. */
    @JvmStatic
    fun getRemainingDistanceSafeKm(): Double? = lastEstimate.get()?.rangeSafeKm

    /** Lower bound of the 95% range interval in km. */
    @JvmStatic
    fun getRemainingDistanceMinKm(): Double? = lastEstimate.get()?.rangeMinKm

    /** Upper bound of the 95% range interval in km. */
    @JvmStatic
    fun getRemainingDistanceMaxKm(): Double? = lastEstimate.get()?.rangeMaxKm

    /** Current consumption estimate in Wh/km. */
    @JvmStatic
    fun getWhPerKm(): Double? = lastEstimate.get()?.whPerKm

    /** Battery SOC of the model in percent (energy-based), -1 when no estimate. */
    @JvmStatic
    fun getEngineSocPercent(): Int = lastEstimate.get()?.socPercent ?: -1

    /** Deliverable energy left in Wh. */
    @JvmStatic
    fun getUsableWh(): Double? = lastEstimate.get()?.usableWh

    /** Where the consumption estimate comes from: PRIOR or LEARNED. */
    @JvmStatic
    fun getConsumptionSourceName(): String =
        lastEstimate.get()?.consumptionSource?.name ?: "NONE"
}
