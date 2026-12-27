package dev.homeagent.adapters.weather

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.request
import dev.homeagent.adapters.http.list
import dev.homeagent.adapters.http.obj
import dev.homeagent.adapters.http.text
import dev.homeagent.core.weather.DayForecast
import dev.homeagent.core.weather.WeatherProvider
import dev.homeagent.core.weather.WeatherReport
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** Open-Meteo: no key needed, free for non-commercial use. */
class OpenMeteoWeather(
    private val http: OkHttpClient,
    private val forecastBase: String = "https://api.open-meteo.com",
    private val geocodingBase: String = "https://geocoding-api.open-meteo.com",
) : WeatherProvider {
    private data class Place(val name: String, val latitude: Double, val longitude: Double)

    private val places = ConcurrentHashMap<String, Place>()

    override suspend fun report(place: String, days: Int): WeatherReport {
        val spot = places[place.lowercase()] ?: locate(place).also { places[place.lowercase()] = it }
        val url = "$forecastBase/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", spot.latitude.toString())
            .addQueryParameter("longitude", spot.longitude.toString())
            .addQueryParameter("current", "temperature_2m,weather_code,wind_speed_10m")
            .addQueryParameter("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max")
            .addQueryParameter("timezone", "auto")
            .addQueryParameter("forecast_days", days.toString())
            .build()
        val answer = Http.send(http, request(url.toString())).requireSuccess().jsonObject()
        val current = answer.obj("current") ?: throw IOException("The weather service returned no current weather")
        val daily = answer.obj("daily")
        val dates = daily.column("time")
        return WeatherReport(
            place = spot.name,
            temperatureCelsius = current.number("temperature_2m"),
            condition = condition(current.number("weather_code").toInt()),
            windKmh = current.number("wind_speed_10m"),
            days = dates.mapIndexed { index, date ->
                DayForecast(
                    date = date.content,
                    condition = condition(daily.column("weather_code").getOrNull(index)?.intOrNull ?: -1),
                    minCelsius = daily.column("temperature_2m_min").getOrNull(index)?.doubleOrNull ?: Double.NaN,
                    maxCelsius = daily.column("temperature_2m_max").getOrNull(index)?.doubleOrNull ?: Double.NaN,
                    rainChancePercent = daily.column("precipitation_probability_max").getOrNull(index)?.intOrNull,
                )
            }.filterNot { it.minCelsius.isNaN() || it.maxCelsius.isNaN() },
        )
    }

    private suspend fun locate(name: String): Place {
        val url = "$geocodingBase/v1/search".toHttpUrl().newBuilder()
            .addQueryParameter("name", name)
            .addQueryParameter("count", "1")
            .addQueryParameter("format", "json")
            .build()
        val hit = Http.send(http, request(url.toString())).requireSuccess().jsonObject().list("results").firstOrNull()
            ?: throw IOException("No place named \"$name\" was found")
        return Place(
            listOfNotNull(hit.text("name"), hit.text("country")).joinToString(),
            hit.number("latitude"),
            hit.number("longitude"),
        )
    }

    private fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.doubleOrNull
        ?: throw IOException("The weather service left out $name")

    private fun JsonObject?.column(name: String) =
        (this?.get(name) as? JsonArray).orEmpty().mapNotNull { it as? JsonPrimitive }

    internal companion object {
        /** WMO weather codes as used by Open-Meteo. */
        fun condition(code: Int): String = when (code) {
            0 -> "clear"
            1 -> "mostly clear"
            2 -> "partly cloudy"
            3 -> "overcast"
            45, 48 -> "fog"
            51, 53, 55 -> "drizzle"
            56, 57 -> "freezing drizzle"
            61 -> "light rain"
            63 -> "rain"
            65 -> "heavy rain"
            66, 67 -> "freezing rain"
            71 -> "light snow"
            73 -> "snow"
            75 -> "heavy snow"
            77 -> "snow grains"
            80, 81 -> "rain showers"
            82 -> "violent rain showers"
            85, 86 -> "snow showers"
            95 -> "thunderstorm"
            96, 99 -> "thunderstorm with hail"
            else -> "unknown"
        }
    }
}
