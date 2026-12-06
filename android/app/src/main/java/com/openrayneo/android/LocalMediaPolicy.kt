// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.Normalizer

/** Explicit current media command, not an inferred action from ordinary conversation. */
internal object LocalMediaPolicy {
    enum class Action(val label: String) { READ("재생 정보"), PLAY("재생"), PAUSE("일시 정지"), NEXT("다음 곡"), PREVIOUS("이전 곡") }
    private val subject = Regex("^(?:휴대폰(?:의)?)?(?:음악|미디어)(?:을|를|의)?")
    private val queries = setOf("현재곡", "현재곡알려줘", "현재곡알려주세요", "지금곡알려줘", "재생정보", "재생정보알려줘", "재생상태확인", "재생상태알려줘", "지금뭐듣고있어", "지금무슨곡이야")
    private val actions = mapOf(
        Action.PLAY to setOf("재생", "재생해줘", "재생해주세요", "계속재생해줘", "다시재생해줘", "재생재개"),
        Action.PAUSE to setOf("일시정지", "일시정지해줘", "일시정지해주세요", "멈춰", "멈춰줘", "멈춰주세요"),
        Action.NEXT to setOf("다음곡", "다음곡으로", "다음곡재생해줘", "다음곡으로넘겨줘", "다음곡틀어줘"),
        Action.PREVIOUS to setOf("이전곡", "이전곡으로", "이전곡재생해줘", "이전곡으로돌려줘", "이전곡틀어줘"))
    fun parse(text: String): Action? {
        if (text.length > 160 || text.any { it.isISOControl() }) return null
        val compact = Normalizer.normalize(text, Normalizer.Form.NFC).trim().filterNot(Char::isWhitespace)
        val head = subject.find(compact) ?: return null
        val tail = compact.substring(head.range.last + 1)
        if (tail.trimEnd('?', '？', '.', '。', '!', '！') in queries) return Action.READ
        if (tail.endsWith('?') || tail.endsWith('？')) return null
        val command = tail.trimEnd('.', '。', '!', '！')
        return actions.entries.firstOrNull { command in it.value }?.key
    }
}
