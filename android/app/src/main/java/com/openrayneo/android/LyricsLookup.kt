// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import java.text.Normalizer
import java.util.Locale
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/** Explicit, bounded public LRCLIB search. No automatic playback, account,
 * audio, identifiers, fallback host, or background metadata collection. */
internal object LyricsLookup {
    private const val MAX_RESPONSE = 2 * 1024 * 1024
    private const val MAX_RESULTS = 8
    data class Query(val title: String, val artist: String, val durationMs: Long? = null)
    data class Candidate(val id: Long, val title: String, val artist: String, val album: String,
                         val durationMs: Long?, val lrc: String, val exactMetadata: Boolean)
    fun query(title: String, artist: String, durationMs: Long? = null): Query {
        fun clean(value: String): String {
            require(value.length <= 180 && value.none { it.isISOControl() ||
                Character.getType(it) == Character.FORMAT.toInt() } &&
                value.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == value) { "곡명·가수 입력 형식을 확인하세요." }
            return value.trim()
        }
        val t = clean(title); val a = clean(artist)
        require(t.isNotBlank() && a.isNotBlank()) { "곡명과 가수를 입력하세요." }
        return Query(t, a, durationMs?.takeIf { it in 1..86_400_000L })
    }
    private fun key(value: String) = Normalizer.normalize(value, Normalizer.Form.NFC)
        .lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    fun endpoint(q: Query): String {
        val verified = query(q.title, q.artist, q.durationMs)
        fun encode(s: String) = URLEncoder.encode(s, "UTF-8")
        return "https://lrclib.net/api/search?track_name=" + encode(verified.title) + "&artist_name=" + encode(verified.artist)
    }
    fun matchesMetadata(candidate: Candidate, q: Query): Boolean =
        key(candidate.title) == key(q.title) && key(candidate.artist) == key(q.artist)
    fun durationDifference(candidate: Candidate, expectedMs: Long?): Long? =
        expectedMs?.takeIf { it in 1..86_400_000L }?.let { expected ->
            candidate.durationMs?.let { abs(expected - it) }
        }
    fun parse(body: String, q: Query): List<Candidate> {
        require(body.length <= MAX_RESPONSE && body.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE) { "가사 검색 응답 크기 초과" }
        val rows = JSONArray(body)
        require(rows.length() <= 100) { "가사 후보 수 초과" }
        fun field(row: JSONObject, name: String): String? = (row.opt(name) as? String)?.takeIf {
            it.length <= 180 && it.none { c -> c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() } &&
                it.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == it
        }?.trim()
        val seen = mutableSetOf<Long>()
        val candidates = mutableListOf<Candidate>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val id = (row.opt("id") as? Number)?.toLong()?.takeIf { it > 0 } ?: continue
            if (row.opt("instrumental") != false) continue
            val title = field(row, "trackName")?.takeIf { it.isNotBlank() } ?: continue
            val artist = field(row, "artistName")?.takeIf { it.isNotBlank() } ?: continue
            val album = field(row, "albumName").orEmpty()
            val raw = row.opt("syncedLyrics") as? String ?: continue
            if (raw.isBlank() || raw.length > 65_536 || raw.toByteArray(Charsets.UTF_8).size > 65_536) continue
            val timeline = runCatching { TimedLyrics.parse(raw) }.getOrNull() ?: continue
            if (timeline.text.any { it.isSurrogate() || Character.getType(it) == Character.FORMAT.toInt() ||
                it in '\uFE00'..'\uFE0F' || it in '\u2028'..'\u2029' }) continue
            val seconds = (row.opt("duration") as? Number)?.toDouble()
            val duration = seconds?.takeIf { it.isFinite() && it > 0 && it <= 86_400 }?.let { (it * 1000).toLong() }
            if (!seen.add(id)) continue
            candidates.add(Candidate(id, title, artist, album, duration, raw,
                key(title) == key(q.title) && key(artist) == key(q.artist)))
        }
        // Full title/artist (including version suffixes) before similar metadata.
        // Duration is a ranking hint only; a person must choose even an exact candidate.
        return candidates.sortedWith(compareByDescending<Candidate> { it.exactMetadata }
            .thenBy { c -> durationDifference(c, q.durationMs) ?: Long.MAX_VALUE }
            .thenBy { it.id }).take(MAX_RESULTS)
    }
    fun search(q: Query): List<Candidate> {
        val connection = URL(endpoint(q)).openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 6_000
            connection.readTimeout = 6_000
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "OpenRayneo/EDITH (https://github.com/JezCH/OpenRayneo)")
            connection.setRequestProperty("Accept", "application/json")
            val code = connection.responseCode
            check(code != 429) { "LRCLIB 호출 제한 · 나중에 직접 다시 검색하세요." }
            check(code == 200) { "LRCLIB 응답 실패 ($code) · 직접 원고 입력 가능" }
            val out = ByteArrayOutputStream()
            val started = android.os.SystemClock.elapsedRealtime()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    check(android.os.SystemClock.elapsedRealtime() - started <= 12_000) { "가사 응답 시간 초과" }
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(n > 0 && n <= MAX_RESPONSE - out.size()) { "가사 검색 응답 크기 초과" }
                    out.write(buffer, 0, n)
                }
            }
            val body = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
            return parse(body, q)
        } finally { connection.disconnect() }
    }
}
