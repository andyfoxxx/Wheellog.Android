package com.wheellog.range.replay

import com.wheellog.range.Telemetry
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * WheelLog ride CSV loader.
 *
 * Header (columns vary per log, GPS is optional):
 * date,time[,latitude,longitude,gps_speed,gps_alt,gps_heading,gps_distance],
 * speed,voltage,phase_current,current,power,torque,pwm,battery_level,distance,
 * totaldistance,system_temp,temp2,tilt,roll,mode,alert
 */
object RideCsv {

    data class RideTick(
        val telemetry: Telemetry,
        val batteryLevel: Int,
        val distanceM: Double,
        val gpsAltitudeM: Double?,
    )

    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    fun load(file: File): List<RideTick> {
        val ticks = ArrayList<RideTick>()
        file.bufferedReader().useLines { lines ->
            val iterator = lines.iterator()
            if (!iterator.hasNext()) return ticks
            val header = iterator.next().split(",").map { it.trim() }
            val idx = HashMap<String, Int>()
            header.forEachIndexed { i, name -> idx[name] = i }

            fun col(row: List<String>, name: String): Double =
                idx[name]?.let { row.getOrNull(it)?.trim()?.toDoubleOrNull() } ?: 0.0

            fun colStr(row: List<String>, name: String): String =
                idx[name]?.let { row.getOrNull(it)?.trim() } ?: ""

            for (line in iterator) {
                if (line.isBlank()) continue
                val row = line.split(",")
                val timestampMs = runCatching {
                    LocalDateTime.parse("${colStr(row, "date")} ${colStr(row, "time")}", timeFormat)
                        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }.getOrNull() ?: continue

                val speed = col(row, "speed")
                val distanceM = col(row, "distance")
                val gpsAlt = if (idx.containsKey("gps_alt")) col(row, "gps_alt") else null
                ticks.add(
                    RideTick(
                        telemetry = Telemetry(
                            timestampMs = timestampMs,
                            powerW = col(row, "power"),
                            voltageV = col(row, "voltage"),
                            currentA = col(row, "current"),
                            speedKmh = speed,
                            tempC = col(row, "system_temp"),
                        ),
                        batteryLevel = col(row, "battery_level").toInt(),
                        distanceM = distanceM,
                        gpsAltitudeM = gpsAlt,
                    )
                )
            }
        }
        return ticks
    }
}
