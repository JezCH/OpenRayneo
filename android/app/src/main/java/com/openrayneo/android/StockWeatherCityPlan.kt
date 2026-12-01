// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** A weather refresh is not permission to change the device's city identities. */
internal object StockWeatherCityPlan {
    fun ordered(existing: List<String>, available: List<String>, authorizedAdditions: Set<String>): List<String> {
        check(existing.distinct().size == existing.size && available.distinct().size == available.size) {
            "중복 날씨 도시 ID · 변경 보류"
        }
        val missing = existing.filter { it !in available }
        check(missing.isEmpty()) { "안경의 기존 도시 ${missing.size}개를 먼저 연결하세요 (기존 카드 보호)" }
        val result = existing + available.filter { it !in existing && it in authorizedAdditions }
        check(result.isNotEmpty()) { "등록된 도시가 없습니다 · 검색 결과에서 새 도시를 선택하세요" }
        return result
    }
}
