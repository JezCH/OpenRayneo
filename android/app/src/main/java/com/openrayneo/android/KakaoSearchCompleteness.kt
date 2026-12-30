// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** A last page is not proof of a complete search. Only exact JSON integer
 * counts and fully decoded rows authorize automatic selection or empty-result
 * fallback. Never use JSONObject.optInt coercion for this admission decision. */
internal object KakaoSearchCompleteness {
    private fun matchesCount(value: Any?, count: Int): Boolean = when (value) {
        is Int -> value == count
        is Long -> value == count.toLong()
        else -> false
    }

    fun complete(isEnd: Any?, total: Any?, pageable: Any?, documents: Int, validRows: Int): Boolean =
        isEnd == true && documents in 0..15 && validRows == documents &&
            matchesCount(total, documents) && matchesCount(pageable, documents)
}
