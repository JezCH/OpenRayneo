// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * Stock 1.0.7.15 launcher weather wire format.
 *
 * `payload.data` is a JSON **string**: `weather_update` carries an ordered array of complete cards
 * (location, location_id, temp, icon, des, temp_range, hourly) whose identity vector is the array
 * itself, and `current_weather_update` carries the three home fields. Hourly keys are display labels
 * in chronological order; dictionary encoding was observed to render out of order, so the text is
 * built in order here rather than relying on a JSON object implementation.
 */
internal object WeatherWire {
    /**
     * Identity this app registers for the current-location detail card on glasses that carry no
     * detail card. A card the glasses already registered keeps its own identity, which is the
     * display path the stock app already proved on that device; see [detailIdentity].
     */
    const val CURRENT_LOCATION_ID = "current"

    /** Launcher `weather_update` data for one card under the identity the glasses know. */
    fun weatherUpdate(card: WeatherCard, identity: String): String {
        require(identity.isNotBlank()) { "안경 날씨 카드 ID가 비어 있습니다" }
        require(card.hourly.map { it.label }.distinct().size == card.hourly.size) { "중복된 시간별 예보 시각" }
        return buildString {
            append("[{\"location\":").append(quote(card.location))
            append(",\"location_id\":").append(quote(identity))
            append(",\"temp\":").append(card.temp)
            append(",\"icon\":").append(card.icon)
            append(",\"des\":").append(quote(card.description))
            append(",\"temp_range\":").append(quote(card.tempRange))
            append(",\"hourly\":{")
            card.hourly.forEachIndexed { index, hour ->
                if (index > 0) append(',')
                append(quote(hour.label)).append(":[").append(hour.temp).append(',').append(hour.icon).append(']')
            }
            append("}}]")
        }
    }

    /** Launcher `current_weather_update` data: the home widget shows temperature and icon only. */
    fun currentWeatherUpdate(home: HomeWeather): String =
        "{\"location\":${quote(home.location)},\"temp\":${home.temp},\"icon\":${home.icon}}"

    /**
     * Detail-card identities the glasses registered, in device order.
     * Empty only when the device itself reports no weather entry.
     */
    fun registeredIds(config: JSONObject): List<String> {
        val data = config.optJSONObject("widgets_data")
        val weather = data?.optJSONObject("weather")
        val ids = weather?.optJSONArray("location_ids")
        if (ids == null) {
            // Stock 1.0.7.15 serializer 0x107a12d0 omits the whole widget entry when its identity
            // vector is empty (0x107a12e6..0x107a130e). A valid widgets_data object with no weather
            // key is therefore an empty identity list. A missing or malformed snapshot stays
            // unreadable rather than being taken for an empty one, which would let a later send
            // erase cards the device still holds.
            val widgets = config.optJSONArray("widgets")
            val widgetListed = widgets != null && (0 until widgets.length()).any { widgets.optInt(it) == 1 }
            check(widgets != null && (data != null && !data.has("weather") || !config.has("widgets_data") && !widgetListed)) {
                "안경의 상세 날씨 카드 ID를 읽지 못했습니다"
            }
            return emptyList()
        }
        return List(ids.length()) { index ->
            val raw = ids.get(index)
            check(raw is String || raw is Number) { "안경 날씨 카드 ID 형식 미확인" }
            raw.toString().also { check(it.isNotBlank()) { "안경 날씨 카드 ID가 비어 있음" } }
        }
    }

    /** A card renders on an identity the glasses know; a device with none gets this app's own. */
    fun detailIdentity(registered: List<String>): String = registered.firstOrNull() ?: CURRENT_LOCATION_ID

    /** The send is confirmed when the re-read identity vector carries the card that was sent. */
    fun confirms(identity: String, registered: List<String>): Boolean = identity in registered

    private fun quote(value: String): String = buildString {
        append('"')
        for (character in value) when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (character < ' ') append("\\u").append(character.code.toString(16).padStart(4, '0'))
            else append(character)
        }
        append('"')
    }
}
