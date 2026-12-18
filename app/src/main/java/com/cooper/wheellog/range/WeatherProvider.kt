package com.cooper.wheellog.range

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Ambient weather (air temperature, wind) from Open-Meteo (no API key).
 *
 * The last known weather is cached and used offline; refreshes run in the
 * background at most every [REFRESH_MS] so telemetry ticks never block.
 */
object WeatherProvider {

    data class Weather(
        val airTempC: Double,
        val windSpeedKmh: Double,
        val windDirectionDeg: Double,
        val fetchedAtMs: Long,
    )

    private const val REFRESH_MS = 10 * 60 * 1000L

    /** Overridable for tests. */
    internal var baseUrl = "https://api.open-meteo.com"

    private val client: OkHttpClient by lazy { OkHttpClient() }
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "range-weather") }
    private val cached = AtomicReference<Weather?>(null)
    @Volatile
    private var lastFetchMs = 0L

    /**
     * Last known weather (possibly stale, possibly null when never fetched);
     * triggers a background refresh when older than [REFRESH_MS].
     */
    fun current(latitude: Double, longitude: Double): Weather? {
        val now = System.currentTimeMillis()
        if (latitude != 0.0 && longitude != 0.0 && now - lastFetchMs > REFRESH_MS) {
            lastFetchMs = now
            executor.execute {
                runCatching { cached.set(fetchNow(latitude, longitude)) }
                    .onFailure { Timber.w(it, "[range] weather fetch failed") }
            }
        }
        return cached.get()
    }

    /** Blocking fetch (also the test seam). */
    internal fun fetchNow(latitude: Double, longitude: Double): Weather {
        val query = listOf(
            "latitude=$latitude",
            "longitude=$longitude",
            "current=temperature_2m,wind_speed_10m,wind_direction_10m",
        ).joinToString("&")
        val url = "$baseUrl/v1/forecast?$query"
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body?.string() ?: error("empty body")
            val current = JSONObject(body).getJSONObject("current")
            return Weather(
                airTempC = current.getDouble("temperature_2m"),
                windSpeedKmh = current.getDouble("wind_speed_10m"),
                windDirectionDeg = current.getDouble("wind_direction_10m"),
                fetchedAtMs = System.currentTimeMillis(),
            )
        }
    }

    /** Wind component along the ride direction, positive = headwind. */
    fun windAlongKmh(weather: Weather, bearingDeg: Double): Double {
        val diffRad = Math.toRadians(weather.windDirectionDeg - bearingDeg)
        return weather.windSpeedKmh * kotlin.math.cos(diffRad)
    }
}
