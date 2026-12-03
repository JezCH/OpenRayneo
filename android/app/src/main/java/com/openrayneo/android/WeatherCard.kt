// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** One hourly column of a detailed card: the label the glasses render and its [temp, icon] pair. */
internal data class WeatherHour(val label: String, val temp: Int, val icon: Int)

/** A detailed weather card with exactly the fields the stock launcher renders on a city card. */
internal data class WeatherCard(
    val location: String, val temp: Int, val icon: Int, val description: String,
    val tempRange: String, val hourly: List<WeatherHour>, val fetchedAt: Long,
) {
    fun cache(): JSONObject = JSONObject().put("location", location).put("temp", temp).put("icon", icon)
        .put("des", description).put("temp_range", tempRange)
        .put("hours", JSONArray(hourly.map {
            JSONObject().put("label", it.label).put("temp", it.temp).put("icon", it.icon)
        }))
        .put("fetchedAt", fetchedAt)

    companion object {
        fun fromCache(json: JSONObject): WeatherCard {
            val hours = json.getJSONArray("hours")
            return WeatherCard(
                location = json.getString("location"), temp = json.getInt("temp"), icon = json.getInt("icon"),
                description = json.getString("des"), tempRange = json.getString("temp_range"),
                hourly = List(hours.length()) { index ->
                    val hour = hours.getJSONObject(index)
                    WeatherHour(hour.getString("label"), hour.getInt("temp"), hour.getInt("icon"))
                },
                fetchedAt = json.getLong("fetchedAt"))
        }
    }
}

/** The stock home widget card: current temperature and icon for the phone's position. */
internal data class HomeWeather(
    val location: String, val temp: Int, val icon: Int, val description: String, val fetchedAt: Long,
) {
    fun cache(): JSONObject = JSONObject().put("location", location).put("temp", temp).put("icon", icon)
        .put("des", description).put("fetchedAt", fetchedAt)

    companion object {
        fun fromCache(json: JSONObject): HomeWeather = HomeWeather(
            json.getString("location"), json.getInt("temp"), json.getInt("icon"), json.getString("des"),
            json.getLong("fetchedAt"))
    }
}
