// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WeatherWireTest {
    private fun card(name: String = "강남구", id: Int = 21) = WeatherCard(
        location = name, temp = 21, icon = 100, description = "맑음", tempRange = "24°/13°",
        hourly = listOf(WeatherHour("8am", 17, 100), WeatherHour("9am", 18, 100), WeatherHour("10am", 19, 100),
            WeatherHour("11am", 20, 100), WeatherHour("12pm", 21, 100)),
        fetchedAt = 1_790_000_000_000)

    @Test fun updateCarriesStockFieldOrderAndChronologicalHours() {
        assertEquals(
            "[{\"location\":\"강남구\",\"location_id\":\"7\",\"temp\":21,\"icon\":100,\"des\":\"맑음\"," +
                "\"temp_range\":\"24°/13°\",\"hourly\":{\"8am\":[17,100],\"9am\":[18,100],\"10am\":[19,100]," +
                "\"11am\":[20,100],\"12pm\":[21,100]}}]",
            WeatherWire.weatherUpdate(card(), "7"))
    }

    @Test fun homeUpdateCarriesThreeHomeFields() {
        assertEquals("{\"location\":\"현재 위치\",\"temp\":-3,\"icon\":150}",
            WeatherWire.currentWeatherUpdate(HomeWeather("현재 위치", -3, 150, "맑음", 1)))
    }

    @Test fun stringsAreEscapedAsJson() {
        val text = "a\"b\\c\nd\te\u0001"
        val json = WeatherWire.weatherUpdate(card(name = text).copy(description = text, tempRange = ""), "id")
        val parsed = org.json.JSONArray(json).getJSONObject(0)
        assertEquals(text, parsed.getString("location"))
        assertEquals(text, parsed.getString("des"))
        assertTrue(json.contains("\\u0001"))
    }

    @Test fun duplicateHourLabelsAreRejected() {
        try {
            WeatherWire.weatherUpdate(card().copy(hourly = listOf(WeatherHour("8am", 1, 100), WeatherHour("8am", 2, 100))), "1")
            fail("중복 시간 라벨은 거부되어야 함")
        } catch (expected: IllegalArgumentException) { }
    }

    @Test fun blankIdentityIsRejected() {
        try {
            WeatherWire.weatherUpdate(card(), " ")
            fail("빈 카드 ID는 거부되어야 함")
        } catch (expected: IllegalArgumentException) { }
    }

    @Test fun emptyWeatherEntryMeansNoRegisteredCard() {
        val config = JSONObject("{\"widgets\":[1,2],\"widgets_data\":{\"todo\":{}}}")
        assertEquals(emptyList<String>(), WeatherWire.registeredIds(config))
    }

    @Test fun absentWidgetsDataWithoutWeatherWidgetIsEmpty() {
        assertEquals(emptyList<String>(), WeatherWire.registeredIds(JSONObject("{\"widgets\":[2,3]}")))
    }

    @Test fun registeredIdsKeepDeviceOrderAndStringifyNumbers() {
        val config = JSONObject("{\"widgets\":[1],\"widgets_data\":{\"weather\":{\"location_ids\":[\"9\",7,\"current\"]}}}")
        assertEquals(listOf("9", "7", "current"), WeatherWire.registeredIds(config))
    }

    @Test fun malformedSnapshotIsNotTreatedAsEmpty() {
        try {
            WeatherWire.registeredIds(JSONObject("{\"widgets\":[1]}"))
            fail("위젯이 켜졌는데 cards 데이터가 없으면 읽기 실패여야 함")
        } catch (expected: IllegalStateException) { }
        try {
            WeatherWire.registeredIds(JSONObject("{\"widgets\":[1],\"widgets_data\":{\"weather\":{\"location_ids\":\"x\"}}}"))
            fail("location_ids 형식이 틀리면 읽기 실패여야 함")
        } catch (expected: IllegalStateException) { }
    }

    @Test fun detailIdentityReusesRegisteredCardElseRegistersOwn() {
        assertEquals("5", WeatherWire.detailIdentity(listOf("5", "6")))
        assertEquals(WeatherWire.CURRENT_LOCATION_ID, WeatherWire.detailIdentity(emptyList()))
    }

    @Test fun sendIsConfirmedOnlyByAReReadVectorThatCarriesTheCard() {
        assertTrue(WeatherWire.confirms("5", listOf("5", "6")))
        assertTrue(!WeatherWire.confirms("5", listOf("6")))
        assertTrue(!WeatherWire.confirms(WeatherWire.CURRENT_LOCATION_ID, emptyList()))
    }

    @Test fun cachedCardsRoundTripWithoutLosingHourOrder() {
        val original = card()
        assertEquals(original, WeatherCard.fromCache(JSONObject(original.cache().toString())))
        val home = HomeWeather("현재 위치", 3, 100, "맑음", 42)
        assertEquals(home, HomeWeather.fromCache(JSONObject(home.cache().toString())))
    }
}
