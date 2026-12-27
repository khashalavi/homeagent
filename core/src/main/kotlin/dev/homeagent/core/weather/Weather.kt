package dev.homeagent.core.weather

data class DayForecast(
    val date: String,
    val condition: String,
    val minCelsius: Double,
    val maxCelsius: Double,
    val rainChancePercent: Int?,
)

data class WeatherReport(
    val place: String,
    val temperatureCelsius: Double,
    val condition: String,
    val windKmh: Double,
    val days: List<DayForecast>,
)

interface WeatherProvider {
    suspend fun report(place: String, days: Int): WeatherReport
}
