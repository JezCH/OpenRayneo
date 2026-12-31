// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Consent is checked by the caller before reading any preview fields. A bad
 * parcel or malformed text must not kill the listener or leak a partial preview. */
internal object NotificationPreviewPolicy {
    private const val GENERIC = "새 알림"
    private val sensitive = Regex("인증|인증번호|보안코드|일회용|비밀번호|승인\\s*번호|확인\\s*코드|핀\\s*번호|verification|passcode|password|one.time|\\botp\\b|\\bpin\\b|security code|sign.in code", RegexOption.IGNORE_CASE)

    // Normalize only the screening copy; preserve the authorized display text.
    private fun sensitiveText(text: String): String =
        java.text.Normalizer.normalize(text.filterNot { Character.getType(it) == Character.FORMAT.toInt() },
            java.text.Normalizer.Form.NFKC)
            .map { if (it.isWhitespace() || Character.isSpaceChar(it)) ' ' else it }.joinToString("")

    // Keep the existing UTF-16 budget without emitting half a surrogate pair.
    private fun bounded(text: String, limit: Int): String? {
        if (text.indices.any { i ->
            (text[i].isHighSurrogate() && (i == text.lastIndex || !text[i+1].isLowSurrogate())) ||
                (text[i].isLowSurrogate() && (i == 0 || !text[i-1].isHighSurrogate()))
        }) return null
        val clean = text.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        var end = minOf(clean.length, limit)
        if (end < clean.length && end > 0 && clean[end-1].isHighSurrogate()) end--
        return clean.substring(0, end).takeIf { it.isNotBlank() }
    }

    fun title(label: String, packageName: String): String =
        bounded(label, 32) ?: bounded(packageName, 32) ?: GENERIC

    /** Do not attempt alternate fields after a failed read: the unobserved
     * part may contain a verification code. Check sensitivity before clipping. */
    fun body(previewAllowed: Boolean, read: () -> Pair<String, String>): String {
        if (!previewAllowed) return GENERIC
        return try {
            val (title, body) = read()
            if (sensitive.containsMatchIn(sensitiveText(title + " " + body))) GENERIC
            else bounded(listOf(title, body).filter { it.isNotBlank() }.distinct().joinToString(" · "), 100) ?: GENERIC
        } catch (_: Exception) {
            GENERIC
        }
    }
}
