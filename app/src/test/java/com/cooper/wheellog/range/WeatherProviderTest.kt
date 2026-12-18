package com.cooper.wheellog.range

import com.google.common.truth.Truth.assertThat
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class WeatherProviderTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        WeatherProvider.baseUrl = server.url("/").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `parses open-meteo current weather`() {
        server.enqueue(
            MockResponse().setBody(
                """{"current":{"time":"2026-12-18T12:00","temperature_2m":-3.5,"wind_speed_10m":18.0,"wind_direction_10m":90.0}}"""
            )
        )
        val weather = WeatherProvider.fetchNow(55.75, 37.62)
        assertThat(weather.airTempC).isEqualTo(-3.5)
        assertThat(weather.windSpeedKmh).isEqualTo(18.0)
        assertThat(weather.windDirectionDeg).isEqualTo(90.0)
    }

    @Test
    fun `wind component is headwind or tailwind depending on bearing`() {
        val weather = WeatherProvider.Weather(
            airTempC = 0.0, windSpeedKmh = 20.0, windDirectionDeg = 90.0, fetchedAtMs = 0L
        )
        // Wind from the east (90 deg): riding east -> full headwind.
        assertThat(WeatherProvider.windAlongKmh(weather, 90.0)).isWithin(0.01).of(20.0)
        // Riding west -> full tailwind.
        assertThat(WeatherProvider.windAlongKmh(weather, 270.0)).isWithin(0.01).of(-20.0)
        // Riding north -> pure crosswind.
        assertThat(WeatherProvider.windAlongKmh(weather, 0.0)).isWithin(0.01).of(0.0)
    }
}
