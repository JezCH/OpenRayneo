// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.*

/** Official Kakao Map REST API, explicitly enabled by the user. The key and
 * coordinates never enter logs, exports or the repository. No automatic paid
 * API configuration, retries or redirection to third-party hosts. */
internal object KakaoNativeRouteSettings {
    data class Config(val enabled: Boolean = false, val key: String = "") {
        val configured get() = enabled && key.matches(Regex("[A-Za-z0-9_-]{16,128}"))
        override fun toString() = "KakaoNativeRouteSettings(redacted)"
    }
    private fun store(context: Context) = AppSettings(context, "kakao_native_navigation")
    fun read(context: Context): Config = store(context).readStored().let {
        Config(it.optBoolean("enabled"), it.optString("key"))
    }
    fun save(context: Context, config: Config) {
        require(!config.enabled || config.configured) { "유효한 카카오 REST API 키를 입력하세요." }
        store(context).save(JSONObject().put("enabled", config.enabled).put("key", config.key))
    }
}

internal object KakaoWalkingRoute {
    open class Failure(message: String) : IllegalStateException(message)
    data class Candidate(val id: String, val name: String, val address: String,
                         val point: NaverWalkingCourse.Point, val distanceMeters: Int?) {
        override fun toString() = "Candidate(redacted)"
    }
    class ChoiceRequired(val candidates: List<Candidate>) : Failure("목적지를 확인하고 선택하세요.")
    internal class NoKeywordResults : Failure("목적지 검색 결과가 없습니다. 실제 장소명 또는 좌표를 입력하세요.")

    internal fun fallbackKeyword(destination: String): String? {
        val trimmed = destination.trim().replace(Regex("""\s+"""), " ")
        // Only broaden the same named place. Never invent a different branch.
        val withoutProximity = trimmed.replace(Regex("""^(가장 가까운|제일 가까운|가까운|근처의|근처)\s+"""), "")
        if (withoutProximity.isNotBlank() && withoutProximity != trimmed) return withoutProximity
        val tokens = trimmed.split(" ")
        if (tokens.size >= 2 && tokens.last().length >= 3 && tokens.last().endsWith("점")) {
            return (tokens.dropLast(1) + tokens.last().dropLast(1)).joinToString(" ")
        }
        return null
    }

    internal fun selectKeywordDestination(raw: String, destination: String,
                                          requireChoice: Boolean = false): Candidate {
        val root = JSONObject(raw)
        val docs = root.getJSONArray("documents")
        require(docs.length() <= 15) { "장소 검색 응답 범위 오류" }
        fun safe(value: String, limit: Int) = value.filterNot(Char::isISOControl).trim().take(limit)
        val places = (0 until docs.length()).mapNotNull { i ->
            runCatching {
                val doc = docs.getJSONObject(i)
                val id = doc.optString("id").takeIf { it.length in 1..128 && it.none(Char::isISOControl) } ?: return@mapNotNull null
                val name = safe(doc.optString("place_name"), 120).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val address = safe(doc.optString("road_address_name").ifBlank { doc.optString("address_name") }, 160)
                val x = doc.optString("x").toDoubleOrNull() ?: return@mapNotNull null
                val y = doc.optString("y").toDoubleOrNull() ?: return@mapNotNull null
                Candidate(id, name, address, point(x,y), doc.optString("distance").toIntOrNull()?.takeIf { it >= 0 })
            }.getOrNull()
        }.distinctBy { it.id }
        // Invalid/duplicate rows never turn ambiguous results into automatic selection.
        val meta = root.getJSONObject("meta")
        // is_end only marks the last page, not completeness of the search result.
        // A truncated, capped or malformed result must not auto-select or trigger
        // a second lookup as though the first returned a verified empty result.
        val complete = meta.opt("is_end") == true &&
            (meta.opt("total_count") as? Number)?.toDouble() == docs.length().toDouble() &&
            (meta.opt("pageable_count") as? Number)?.toDouble() == docs.length().toDouble() &&
            places.size == docs.length()
        // A sole fuzzy search hit is not proof of the spoken destination. Normalize only
        // whitespace and canonical Unicode (not syllables, punctuation or branch names).
        fun canonical(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC)
            .filterNot(Char::isWhitespace)
        val requested = canonical(destination)
        val exact = places.filter { requested.isNotBlank() &&
            (requested == canonical(it.name) || requested == canonical(it.address)) }
        if (!requireChoice && complete && exact.size == 1) return exact.single()
        // Reuse the existing bounded candidate/confirmation flow even for one non-exact hit.
        if (places.isNotEmpty()) throw ChoiceRequired(places.take(5))
        if (complete && docs.length() == 0) throw NoKeywordResults()
        fail("목적지 검색 응답을 확인할 수 없습니다. 실제 장소명 또는 좌표를 입력하세요.")
    }
    private fun fail(message: String): Nothing = throw Failure(message)
    private fun number(value: Any?): Double = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?: fail("응답 수치 형식 오류")
    private fun distance(a: NaverWalkingCourse.Point, b: NaverWalkingCourse.Point): Double {
        val lat = Math.toRadians(b.latitude-a.latitude)
        val lon = Math.toRadians(b.longitude-a.longitude)
        return 12_742_000.0 * asin(sqrt((sin(lat/2).pow(2) +
            cos(Math.toRadians(a.latitude))*cos(Math.toRadians(b.latitude))*sin(lon/2).pow(2)).coerceIn(0.0,1.0)))
    }
    private fun point(x: Any?, y: Any?): NaverWalkingCourse.Point {
        val lon = number(x); val lat = number(y)
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) fail("응답 좌표 범위 오류")
        return NaverWalkingCourse.Point(lat, lon)
    }
    /** Kakao documents quota exhaustion as HTTP 400/code -10, not only 429.
     * Never surface the server's free-form message (may contain app identifiers). */
    internal fun failureMessage(status: Int, raw: String?): String {
        val code = runCatching { JSONObject(raw.orEmpty()).opt("code") as? Number }.getOrNull()
            ?.let { n -> n.toInt().takeIf { n.toDouble() == it.toDouble() } }
        val detail = when {
            status == 401 || (status == 400 && code == -903) -> "REST API 키 및 앱 등록 확인"
            status == 403 && code == -3 -> "카카오맵 활성화 및 사용 가능 API 설정 확인"
            status == 403 && code == -5 -> "도보 API 호출 권한 확인"
            status == 403 && code == -12 -> "카카오 앱 또는 개발자 계정 제재 상태 확인"
            status == 403 -> "카카오 API 호출 권한 확인"
            status == 429 || (status == 400 && code == -10) -> "카카오 API 쿼터 소진 또는 호출 제한"
            status == 400 && code == -11 -> "카카오 유료 API 한도 도달 · 추가 결제 설정 없이 중단"
            status == 400 && code == -13 -> "카카오 개발자 앱 장기 미이용 상태 확인"
            status == 400 && code == -2 -> "카카오 API 요청 파라미터 확인"
            status == 503 -> "카카오 서비스 일시 중단"
            else -> "카카오 API 요청 실패"
        }
        return "$detail (HTTP $status" + (code?.let { ", code $it" } ?: "") + ")"
    }
    private fun readErrorCodeBody(connection: HttpURLConnection): String? = runCatching {
        connection.errorStream?.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (output.size() + n > 8192) return@use null
                output.write(buffer, 0, n)
            }
            output.toString("UTF-8")
        }
    }.getOrNull()
    private fun query(key: String, path: String, params: Map<String, String>): String {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        require(key.matches(Regex("[A-Za-z0-9_-]{16,128}")))
        val suffix = params.entries.joinToString("&") { (k,v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
        val connection = URL("https://dapi.kakao.com/$path?$suffix").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = NativeRoutePreparationTiming.HTTP_TIMEOUT_MS
            connection.readTimeout = NativeRoutePreparationTiming.HTTP_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("Authorization", "KakaoAK $key")
            val status = connection.responseCode
            if (status != 200) fail(failureMessage(status, readErrorCodeBody(connection)))
            return connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val bytes = ByteArray(8192)
                while (true) {
                    val n = input.read(bytes)
                    if (n < 0) break
                    if (output.size()+n > 1_048_576) fail("경로 응답 크기 초과")
                    output.write(bytes, 0, n)
                }
                output.toString("UTF-8")
            }
        } catch (error: Failure) { throw error }
        catch (_: Exception) { fail("카카오 API 연결·응답 실패") }
        finally { connection.disconnect() }
    }

    /** The address API has no POI id. Local row IDs are scoped to the existing
     * expiring candidate session; the actual returned coordinate is retained.
     * Null means a verified empty response, not a parse or network failure. */
    internal fun selectAddressDestination(raw: String, destination: String, start: NaverWalkingCourse.Point, requireChoice: Boolean = false): Candidate? {
        val root = JSONObject(raw)
        val docs = root.getJSONArray("documents")
        if (docs.length() > 10) fail("주소 검색 응답 범위 오류")
        val meta = root.getJSONObject("meta")
        val complete = meta.opt("is_end") == true &&
            meta.optInt("total_count", -1) == docs.length() &&
            meta.optInt("pageable_count", -1) == docs.length()
        if (docs.length() == 0) {
            if (complete) return null
            fail("주소 검색 응답을 확인할 수 없습니다.")
        }
        fun safe(value: String) = value.filterNot(Char::isISOControl).trim().take(160)
        val places = (0 until docs.length()).mapNotNull { i ->
            runCatching {
                val doc = docs.getJSONObject(i)
                val address = safe(doc.optString("address_name")).takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val road = safe(doc.optJSONObject("road_address")?.optString("address_name").orEmpty())
                val x = doc.optString("x").toDoubleOrNull() ?: return@mapNotNull null
                val y = doc.optString("y").toDoubleOrNull() ?: return@mapNotNull null
                val target = point(x, y)
                Candidate("address-$i", address, road.ifBlank { address }, target,
                    distance(start, target).roundToInt())
            }.getOrNull()
        }
        if (!requireChoice && complete && docs.length() == 1 && places.size == 1) {
            val only = places.single()
            fun canonical(value: String) = value.filterNot(Char::isWhitespace)
            if (canonical(destination) in setOf(canonical(only.name), canonical(only.address))) return only
        }
        if (places.isNotEmpty()) throw ChoiceRequired(places.take(5))
        fail("주소 좌표를 확인할 수 없습니다. 정확한 주소 또는 좌표를 입력하세요.")
    }

    private fun resolve(key: String, destination: String, start: NaverWalkingCourse.Point, requireChoice: Boolean): NaverWalkingCourse.Point {
        runCatching { OfflineWalkingRoute.coordinate(destination) }.getOrNull()?.let { return it }
        fun search(keyword: String): String = query(key, "v2/local/search/keyword.json", mapOf("query" to keyword,
            "x" to start.longitude.toString(), "y" to start.latitude.toString(), "size" to "15", "sort" to "distance"))
        if (Regex("""(?:로|길|동|리|가)\s+\d""").containsMatchIn(destination)) {
            val raw = query(key, "v2/local/search/address.json", mapOf("query" to destination, "size" to "10"))
            selectAddressDestination(raw, destination, start, requireChoice)?.let { return it.point }
            // Only a well-formed, complete zero-result address search permits
            // one keyword search of the SAME input. Even a singleton requires
            // explicit selection. No fallback on API errors or partial results.
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            return selectKeywordDestination(search(destination), destination, requireChoice = true).point
        }
        val proximity = Regex("""^(가장 가까운|제일 가까운|가까운|근처의|근처)\s+""").containsMatchIn(destination.trim())
        // A proximity qualifier is an instruction, not part of the POI name.
        // Even a singleton broadened result needs explicit selection.
        val primary = if (proximity) fallbackKeyword(destination) ?: destination else destination
        return try {
            selectKeywordDestination(search(primary), destination, requireChoice = requireChoice || primary != destination).point
        } catch (empty: NoKeywordResults) {
            val fallback = fallbackKeyword(primary)?.takeIf { it != primary } ?: throw empty
            if (Thread.currentThread().isInterrupted) throw empty
            // Exactly one additional lookup on a genuine, complete zero-result response.
            // No retry on auth/quota/network/malformed response; no automatic branch choice.
            selectKeywordDestination(search(fallback), destination, requireChoice = true).point
        }
    }

    /** One read-only keyword lookup for a model-proposed spelling correction.
     * Even an exact singleton is presented for selection; never calculates a route. */
    fun correctionCandidates(key: String, start: NaverWalkingCourse.Point, destination: String): List<Candidate> {
        val raw = query(key, "v2/local/search/keyword.json", mapOf("query" to destination,
            "x" to start.longitude.toString(), "y" to start.latitude.toString(), "size" to "15", "sort" to "distance"))
        return try {
            selectKeywordDestination(raw, destination, requireChoice = true)
            emptyList()
        } catch (choice: ChoiceRequired) { choice.candidates }
    }

    fun calculate(key: String, start: NaverWalkingCourse.Point, destination: String, requireChoice: Boolean = false): OfflineWalkingRoute.Route {
        return calculateTo(key, start, resolve(key, destination, start, requireChoice))
    }
    fun calculateTo(key: String, start: NaverWalkingCourse.Point, end: NaverWalkingCourse.Point): OfflineWalkingRoute.Route {
        if (distance(start,end) !in 10.0..50_000.0) fail("도보 경로 요청 범위 10m~50km")
        val raw = query(key, "v2/routing/walk", mapOf(
            "start_x" to start.longitude.toString(), "start_y" to start.latitude.toString(),
            "end_x" to end.longitude.toString(), "end_y" to end.latitude.toString(),
            "input_coord" to "WGS84", "output_coord" to "WGS84"))
        return try { parse(raw,start,end) } catch (error: Failure) { throw error }
        catch (_: Exception) { fail("카카오 도보 경로 응답 규격 오류") }
    }

    // The documented API returns instructions, not BRouter or RayNeo turn codes.
    // Only unambiguous Korean commands map to already verified stock symbols;
    // all other instructions remain text-only (no directional icon).
    internal fun maneuver(text: String): Int {
        val directions = listOf(
            Regex("""(?:^|\s)급좌회전(?:$|[ ,.]|하세요)""") to 5,
            Regex("""(?:^|\s)급우회전(?:$|[ ,.]|하세요)""") to 8,
            Regex("""(?:^|\s)좌회전(?:$|[ ,.]|하세요)""") to 4,
            Regex("""(?:^|\s)우회전(?:$|[ ,.]|하세요)""") to 7,
            Regex("""(?:^|\s)직진(?:$|[ ,.]|하세요)""") to 2
        ).filter { it.first.containsMatchIn(text) }
        return directions.singleOrNull()?.second ?: 0
    }
    private fun instruction(raw: String): String {
        val text = raw.filterNot(Char::isISOControl).trim()
        if (text.isBlank()) return ""
        return buildString {
            var count = 0
            for (cp in text.codePoints().toArray()) {
                val value = String(Character.toChars(cp))
                val n = value.toByteArray(Charsets.UTF_8).size
                if (count + n > 256) break
                append(value); count += n
            }
        }
    }

    /** Documented route.properties/legs/steps/path.points WGS84 contract.
     * Interpolate provider step time only along its own geometry. No invented
     * off-route connection, arrival, maneuver enum or provider identity. */
    fun parse(raw: String, start: NaverWalkingCourse.Point, end: NaverWalkingCourse.Point): OfflineWalkingRoute.Route {
        if(raw.length !in 1..1_048_576) fail("경로 응답 크기 오류")
        val root = JSONObject(raw)
        val status = root.optString("status")
        // Official success example omits status; require a valid full route.
        if ((root.has("status") && status != "OK") || !root.has("route")) fail("경로 없음 또는 요청 거부" + when(status) {
            "SAME_POINT", "START_LINK_NOT_FOUND", "END_LINK_NOT_FOUND", "TOO_MANY_SEARCH_LINK",
            "TOO_FAR_AWAY", "ROUTE_RESULT_NOT_FOUND" -> " ($status)"
            else -> ""
        })
        val route = root.getJSONObject("route")
        val props = route.getJSONObject("properties")
        val total = number(props.opt("totalTime"))
        val declaredDistance = number(props.opt("totalDistance"))
        if (total !in 1.0..604800.0 || declaredDistance !in 1.0..200_000.0) fail("경로 거리·시간 범위 오류")
        val points = ArrayList<NaverWalkingCourse.Point>()
        val times = ArrayList<Double>()
        val turns = ArrayList<OfflineWalkingRoute.Turn>()
        var elapsed = 0.0
        val legs = route.getJSONArray("legs")
        if (legs.length() !in 1..6) fail("경로 구간 수 오류")
        for (i in 0 until legs.length()) {
            val steps = legs.getJSONObject(i).getJSONArray("steps")
            if (steps.length() !in 1..10_000) fail("경로 단계 수 오류")
            for (j in 0 until steps.length()) {
                val step = steps.getJSONObject(j)
                val sp = step.getJSONObject("properties")
                val secs = number(sp.opt("time"))
                val meters = number(sp.opt("distance"))
                if (secs !in 0.0..604800.0 || meters !in 0.0..200_000.0) fail("단계 거리·시간 오류")
                val path = step.getJSONObject("path").getJSONArray("points")
                if (path.length() !in 1..30_000) fail("단계 좌표 수 오류")
                val coords = (0 until path.length()).map { k ->
                    val row = path.getJSONArray(k)
                    if (row.length() != 2) fail("경로 좌표 형식 오류")
                    point(row.opt(0),row.opt(1))
                }
                if (points.isNotEmpty() && distance(points.last(),coords.first()) > 3.0)
                    fail("경로 단계 사이의 좌표가 끊어져 있습니다.")
                val prefix = DoubleArray(coords.size)
                for (k in 1 until coords.size) {
                    val length = distance(coords[k-1], coords[k])
                    if (length > 1000.0) fail("연속 경로 좌표 간격 오류")
                    prefix[k] = prefix[k-1]+length
                }
                val firstIndex = if (points.lastOrNull() == coords.first()) points.lastIndex else points.size
                val guidance = instruction(sp.optString("guidance"))
                if (guidance.isNotBlank())
                    turns.add(OfflineWalkingRoute.Turn(firstIndex, 0, 0, meters, 0, guidance, maneuver(guidance)))
                for(k in coords.indices) {
                    val time = elapsed + if(prefix.last()>0) secs*prefix[k]/prefix.last() else 0.0
                    if(points.lastOrNull()==coords[k]) { times[times.lastIndex] = maxOf(times.last(),time); continue }
                    if(points.size>=30_000) fail("전체 경로 좌표 수 초과")
                    points.add(coords[k]); times.add(time)
                }
                elapsed += secs
                if (elapsed > 604800.0) fail("전체 시간 범위 오류")
                if (times.isNotEmpty()) times[times.lastIndex] = elapsed
            }
        }
        if(points.size<2 || distance(start,points.first())>100.0 || distance(end,points.last())>100.0)
            fail("요청한 출발·도착점과 경로 좌표가 일치하지 않습니다.")
        val course = NaverWalkingCourse.Course(points.toList())
        if(course.lengthMeters !in 1.0..200_000.0) fail("유효하지 않은 경로 길이")
        val timeValues = times.takeIf { elapsed > 0 && abs(elapsed-total)<=maxOf(10.0,total*.05) }
        return OfflineWalkingRoute.Route(course, turns, timeValues, total, "kakao", end)
    }
}


/** Explicit native wake only. Never interpret a standalone number as consent. */
internal object KakaoCandidateVoicePolicy {
    // Only call with the actual candidates of the immediately preceding
    // presented native prompt; this parser cannot authorize a fresh search.
    fun parsePresented(raw: String, candidates: List<KakaoWalkingRoute.Candidate>): Int? {
        if (candidates.isEmpty() || raw.any { it in "?？\"“”‘’" || it.isISOControl() }) return null
        fun compact(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC)
            .filterNot(Char::isWhitespace)
        val text = compact(raw).trimEnd('.', '!', '。', '！')
        if (text.isBlank() || text in setOf("네", "예", "응", "그래", "거기", "거기로", "맞아")) return null
        Regex("^([0-9]{1,2})번(?:으로)?$").matchEntire(text)?.groupValues?.get(1)?.toIntOrNull()?.let {
            return it.takeIf { n -> n in 1..candidates.size } ?: -1
        }
        val ordinal = Regex("^(첫|두|세|네|다섯)번째(?:로)?$").matchEntire(text)?.groupValues?.get(1)
        if (ordinal != null) return (listOf("첫","두","세","네","다섯").indexOf(ordinal) + 1)
            .takeIf { it in 1..candidates.size } ?: -1
        // Exact provider name/address only. No fuzzy guessing or automatic
        // first result when two actual places share the same name.
        val matches = candidates.mapIndexedNotNull { index, candidate ->
            val labels = listOf(candidate.name, candidate.address).map(::compact).filter { it.isNotBlank() }
            if (labels.any { text == it || text == it + "으로" || text == it + "로" ||
                    text == it + "으로가자" || text == it + "로가자" }) index + 1 else null
        }
        return when (matches.size) { 0 -> null; 1 -> matches.single(); else -> 0 }
    }

    fun parse(raw: String): Int? {
        val text = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC)
            .filterNot(Char::isWhitespace).trimEnd('.', '!', '?', '。', '！', '？')
        if (text in setOf("목적지후보알려줘", "목적지후보보여줘", "목적지후보목록")) return 0
        // Reserve the whole explicit index grammar, including invalid indices.
        // An invalid index must not fall through to the general place parser.
        Regex("^([0-9]{1,2})번목적지(?:를)?선택(?:해줘|해주세요)?$").matchEntire(text)
            ?.groupValues?.get(1)?.toIntOrNull()?.let { return it.takeIf { n -> n in 1..5 } ?: -1 }
        // This grammar only returns a candidate index. The caller must
        // validate the current provider, actual candidate ID, link and expiry.
        Regex("^([0-9]{1,2})번으로(?:가자|(?:길)?안내(?:해줘|해주세요))$")
            .matchEntire(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it.takeIf { n -> n in 1..5 } ?: -1 }
        val ordinal = Regex("^(첫|두|세|네|다섯)번째(?:목적지(?:를)?선택(?:해줘|해주세요)?|로(?:가자|안내해줘|길안내해줘|안내해주세요|길안내해주세요))$")
            .matchEntire(text)?.groupValues?.get(1) ?: return null
        return listOf("첫","두","세","네","다섯").indexOf(ordinal).plus(1)
    }
}


/** An AI spelling proposal is only a bounded lookup hint, never execution authority.
 * Preserve the original utterance and reject unrelated destinations before searching. */
internal object KoreanPoiCorrection {
    private fun canonical(value: String): String? {
        val text = java.text.Normalizer.normalize(value.trim(), java.text.Normalizer.Form.NFC)
            .replace(Regex("[ \\t]+"), " ")
        return text.takeIf { it.length in 2..48 && it.matches(Regex("[가-힣]+(?: [가-힣]+)*")) &&
            it.filterNot(Char::isWhitespace).length >= 2 && it !in setOf("집", "회사") }
    }
    fun eligible(original: String): Boolean = canonical(original) != null

    fun proposal(original: String, raw: String): String? {
        val source = canonical(original) ?: return null
        if (raw.length > 512) return null
        val tokener = org.json.JSONTokener(raw.trim())
        val obj = runCatching { tokener.nextValue() }.getOrNull() as? JSONObject ?: return null
        if (obj.keys().asSequence().toSet() != setOf("destination") ||
            runCatching { tokener.nextClean() }.getOrNull() != '\u0000') return null
        val candidate = canonical(obj.opt("destination") as? String ?: return null) ?: return null
        fun jamo(s: String) = java.text.Normalizer.normalize(s.replace(" ", ""), java.text.Normalizer.Form.NFD)
        val a = jamo(source); val b = jamo(candidate)
        if (a == b) return null
        var row = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val next = IntArray(b.length + 1); next[0] = i + 1
            for (j in b.indices) next[j + 1] = minOf(next[j] + 1, row[j + 1] + 1,
                row[j] + if (a[i] == b[j]) 0 else 1)
            row = next
        }
        // Conservative, uncalibrated proposal filter. Actual POI confirmation is still required.
        return candidate.takeIf { row[b.length] <= maxOf(2, maxOf(a.length, b.length) / 3) }
    }
}
