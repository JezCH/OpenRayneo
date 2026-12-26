// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.SystemClock
import android.content.Context
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.*

/** Explicit TMAP walking requests using user-provided credentials. No implicit fallback,
 * automatic retry or provider impersonation. Route lives in memory for <= 1h.
 * Official schema: tmap-skopenapi.readme.io/reference/보행자-경로안내 */
internal object TmapWalkingRoute {
    const val MAX_AGE_MS = 3_600_000L
    private const val MAX_BYTES = 1_048_576
    internal class Failure(message: String): IllegalStateException(message)
    private fun fail(message: String): Nothing = throw Failure(message)
    // Fixed messages only: error responses may echo secrets or personal query data.
    internal fun failureMessage(status: Int, operation: String): String {
        val detail = when(status) {
            204 -> "검색 결과 없음 또는 경로 미지원"
            400 -> "요청 파라미터·좌표 오류 또는 지원하지 않는 경로"
            401,403 -> "App Key 또는 API 상품 이용 권한 확인"
            429 -> "호출 한도 또는 요청 빈도 제한"
            in 500..599 -> "TMAP 서버 오류"
            else -> "예상하지 못한 응답"
        }
        return "TMAP $operation · $detail (HTTP $status)"
    }
    internal fun validKey(key: String) = key.length in 8..128 &&
        key.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }
    private fun meters(a: NaverWalkingCourse.Point, b: NaverWalkingCourse.Point): Double {
        val lat = Math.toRadians(b.latitude-a.latitude)
        val lon = Math.toRadians(b.longitude-a.longitude)
        val h = sin(lat/2).pow(2)+cos(Math.toRadians(a.latitude))*cos(Math.toRadians(b.latitude))*sin(lon/2).pow(2)
        return 12_742_000.0*asin(sqrt(h.coerceIn(0.0,1.0)))
    }
    private fun point(a: JSONArray): NaverWalkingCourse.Point {
        if (a.length()!=2) fail("TMAP 좌표 규격 오류")
        val lon=a.optDouble(0); val lat=a.optDouble(1)
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0)
            fail("TMAP 좌표 범위 오류")
        return NaverWalkingCourse.Point(lat,lon)
    }
    // Explicit stock symbols already verified in OfflineNativeRoute. Pedestrian
    // crossings, stairs, generic U-turn and clock-angle directions stay text-only.
    internal fun maneuver(code: Int): Int = when(code) { 11 -> 2; 12 -> 4; 13 -> 7; else -> 0 }
    private fun instruction(raw: String): String = buildString {
        var bytes=0
        for(cp in raw.trim().codePoints().toArray()) {
            if(Character.isISOControl(cp)) continue
            val s=String(Character.toChars(cp))
            val n=s.toByteArray(Charsets.UTF_8).size
            if(bytes+n>256) break
            append(s); bytes+=n
        }
    }
    // The pedestrian API documents LineString.properties.name as a road
    // name. Point names are guidance points, not street names. Omit rather
    // than truncate or guess conflicting, invalid or oversized labels.
    internal fun segmentRoadName(properties: JSONObject): String {
        val raw = properties.opt("name") as? String ?: return ""
        if (raw.length > 192 || raw.any(Char::isISOControl)) return ""
        val name = raw.trim()
        if (name.isEmpty() || name in setOf("null", "0") ||
            name.toByteArray(Charsets.UTF_8).size > 192 ||
            name.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) != name) return ""
        val alias = properties.opt("roadName")
        if (alias != null && alias != JSONObject.NULL &&
            (alias !is String || (alias.isNotBlank() && alias.trim() != name))) return ""
        return name
    }
    // Always require explicit selection for named POIs, even when one row is returned.
    internal fun candidates(raw: String): List<KakaoWalkingRoute.Candidate> {
        val info = JSONObject(raw).getJSONObject("searchPoiInfo")
        val rows = info.optJSONObject("pois")?.optJSONArray("poi") ?: return emptyList()
        if (rows.length() > 20) fail("TMAP 장소 응답 범위 오류")
        fun clean(s: String, limit: Int) = s.filterNot(Char::isISOControl).trim().take(limit)
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val id = row.optString("pkey").takeIf { it.length in 1..128 && it.none(Char::isISOControl) }
                ?: row.optString("id").takeIf { it.length in 1..128 && it.none(Char::isISOControl) } ?: return@mapNotNull null
            val name = clean(row.optString("name"),120).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            fun coordinate(latKey: String, lonKey: String): NaverWalkingCourse.Point? {
                val lat = row.optDouble(latKey); val lon = row.optDouble(lonKey)
                if (!lat.isFinite() || !lon.isFinite() || lat !in 33.0..39.0 || lon !in 124.0..132.0) return null
                return NaverWalkingCourse.Point(lat,lon)
            }
            // Official integrated POI contract: frontLat/frontLon are entrance coordinates.
            // Do not substitute an undocumented field or facility centroid.
            val pos = coordinate("frontLat","frontLon") ?: return@mapNotNull null
            fun field(k: String) = row.optString(k).takeUnless { it == "null" || it == "0" }.orEmpty()
            val district = listOf("upperAddrName","middleAddrName").map(::field)
            val road = field("roadName")
            val building = listOf(field("firstBuildNo"),field("secondBuildNo")).filter { it.isNotBlank() }.joinToString("-")
            val lot = listOf(field("firstNo"),field("secondNo")).filter { it.isNotBlank() }.joinToString("-")
            val address = clean((district + if(road.isNotBlank()) listOf(road,building) else listOf(field("lowerAddrName"),lot,field("detailAddrname"))).filter { it.isNotBlank() }.joinToString(" "),160)
            KakaoWalkingRoute.Candidate(id,name,address,pos,null)
        }.distinctBy { it.id }.take(5)
    }

    fun calculate(key: String, start: NaverWalkingCourse.Point, destination: String): OfflineWalkingRoute.Route {
        runCatching { OfflineWalkingRoute.coordinate(destination) }.getOrNull()?.let { return calculate(key,start,it) }
        val places = searchCandidates(key, destination)
        if(places.isEmpty()) fail("TMAP 장소 검색 결과 없음 · 정확한 목적지 또는 좌표 입력")
        throw KakaoWalkingRoute.ChoiceRequired(places)
    }

    fun searchCandidates(key: String, destination: String): List<KakaoWalkingRoute.Candidate> {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (!validKey(key) || destination.length !in 1..120 || destination.any(Char::isISOControl)) fail("TMAP 키 또는 목적지 확인")
        val params = mapOf("version" to "1", "searchKeyword" to destination,
            "page" to "1", "count" to "20", "searchType" to "all", "searchtypCd" to "A",
            "reqCoordType" to "WGS84GEO", "resCoordType" to "WGS84GEO",
            "multiPoint" to "N", "poiGroupYn" to "N", "radius" to "0")
        val suffix = params.entries.joinToString("&") { (k,v) -> "$k=" + URLEncoder.encode(v,"UTF-8").replace("+","%20") }
        val conn = URL("https://apis.openapi.sk.com/tmap/pois?$suffix").openConnection() as HttpURLConnection
        val places = try {
            conn.instanceFollowRedirects=false
            conn.connectTimeout=NativeRoutePreparationTiming.HTTP_TIMEOUT_MS
            conn.readTimeout=NativeRoutePreparationTiming.HTTP_TIMEOUT_MS
            conn.requestMethod="GET"
            conn.setRequestProperty("appKey",key)
            conn.setRequestProperty("Accept","application/json")
            val status = conn.responseCode
            if(status != 200) fail(failureMessage(status, "장소 검색"))
            val raw = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf); if(n<0) break
                    if(n==0 || out.size()+n>MAX_BYTES) fail("TMAP 장소 응답 크기 오류")
                    out.write(buf,0,n)
                }
                out.toString("UTF-8")
            }
            candidates(raw)
        } catch(e: Failure) { throw e }
        catch(_: Exception) { fail("TMAP 장소 연결 또는 응답 규격 오류") }
        finally { conn.disconnect() }
        return places
    }

    fun calculate(key: String, start: NaverWalkingCourse.Point, end: NaverWalkingCourse.Point): OfflineWalkingRoute.Route {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if(!validKey(key)) fail("TMAP App Key 형식을 확인하세요.")
        if(meters(start,end) !in 10.0..50_000.0) fail("도보 요청 범위 10m~50km")
        val deadline=SystemClock.elapsedRealtime()+MAX_AGE_MS
        val request=JSONObject().put("startX",start.longitude).put("startY",start.latitude)
            .put("endX",end.longitude).put("endY",end.latitude)
            .put("startName",URLEncoder.encode("출발","UTF-8")).put("endName",URLEncoder.encode("도착","UTF-8")).put("reqCoordType","WGS84GEO")
            .put("resCoordType","WGS84GEO").put("searchOption","0").put("sort","index")
            .toString().toByteArray(Charsets.UTF_8)
        val conn=URL("https://apis.openapi.sk.com/tmap/routes/pedestrian?version=1").openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects=false
            conn.connectTimeout=NativeRoutePreparationTiming.HTTP_TIMEOUT_MS
            conn.readTimeout=NativeRoutePreparationTiming.HTTP_TIMEOUT_MS
            conn.requestMethod="POST"; conn.doOutput=true
            conn.setRequestProperty("appKey",key)
            conn.setRequestProperty("Content-Type","application/json; charset=UTF-8")
            conn.setRequestProperty("Accept","application/json")
            conn.setFixedLengthStreamingMode(request.size)
            conn.outputStream.use { it.write(request) }
            val status = conn.responseCode
            if(status != 200) fail(failureMessage(status, "도보 경로"))
            val raw=conn.inputStream.use { input ->
                val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(8192)
                while(true) {
                    val n=input.read(buf); if(n<0) break
                    if(n==0 || out.size()+n>MAX_BYTES) fail("TMAP 응답 크기 오류")
                    out.write(buf,0,n)
                }
                out.toString("UTF-8")
            }
            return parse(raw,start,end,deadline)
        } catch(e: Failure) { throw e }
        catch(_: Exception) { fail("TMAP 연결 또는 응답 규격 오류") }
        finally { conn.disconnect() }
    }

    /** Ordered Point/LineString geometry; guide points must coincide with an
     * existing boundary. Reject missing endpoints, gaps, unsupported shape.
     * No fabricated time or arrival, no road geometry from guide points. */
    internal fun parse(raw: String,start: NaverWalkingCourse.Point,end: NaverWalkingCourse.Point,
                       expiresAtMs: Long): OfflineWalkingRoute.Route {
        if(raw.toByteArray(Charsets.UTF_8).size !in 1..MAX_BYTES) fail("TMAP 응답 크기 오류")
        val root=JSONObject(raw)
        if(root.optString("type")!="FeatureCollection") fail("TMAP 경로 응답 없음")
        val features=root.getJSONArray("features")
        if(features.length() !in 3..30_000) fail("TMAP 경로 단계 수 오류")
        val points=ArrayList<NaverWalkingCourse.Point>()
        val times=ArrayList<Double>()
        val turns=ArrayList<OfflineWalkingRoute.Turn>()
        val segmentRoadNames=ArrayList<String>()
        var elapsed=0.0
        var allTimes=true
        var total:Double?=null
        var declaredDistance:Double?=null
        var lastIndex=-1
        var startPoint:NaverWalkingCourse.Point?=null
        var startSnap:NaverWalkingCourse.Point?=null
        var endSeen=false
        for(i in 0 until features.length()) {
            val f=features.getJSONObject(i)
            if(f.optString("type")!="Feature" || endSeen) fail("TMAP 경로 순서 오류")
            val p=f.getJSONObject("properties"); val g=f.getJSONObject("geometry")
            val index=p.optInt("index",-1)
            if(index<0 || index<=lastIndex) fail("TMAP 경로 인덱스 오류")
            lastIndex=index
            val coordinates=g.getJSONArray("coordinates")
            when(g.optString("type")) {
                "Point" -> {
                    val coord=point(coordinates)
                    when(p.optString("pointType")) {
                        "SP" -> {
                            if(i!=0 || startPoint!=null) fail("TMAP 출발점 순서 오류")
                            if(meters(start,coord)>100.0) fail("TMAP 요청 출발점 불일치")
                            startPoint=coord
                            total=p.optDouble("totalTime").takeIf { it.isFinite() && it in 1.0..604800.0 }
                            declaredDistance=p.optDouble("totalDistance").takeIf { it.isFinite() && it in 1.0..200_000.0 }
                        }
                        "EP" -> {
                            if(points.size<2 || meters(points.last(),coord)>3.0 || i!=features.length()-1) fail("TMAP 도착점 불일치")
                            endSeen=true
                        }
                        "GP" -> {
                            val code=p.optInt("turnType",-1)
                            // Official example may include a second start marker before the first line.
                            // Accept only a bounded provider snap; never draw an invented connector.
                            if(points.isEmpty()) {
                                val sp=startPoint ?: fail("TMAP 출발점 없음")
                                if(code!=200 || startSnap!=null || meters(sp,coord)>30.0) fail("TMAP 출발 안내점 오류")
                                startSnap=coord
                                continue
                            }
                            if(meters(points.last(),coord)>3.0) fail("TMAP 안내점과 경로 불일치")
                            val text=instruction(p.optString("description"))
                            if(text.isNotBlank() && code !in 1..7 && code !in 200..201) {
                                turns.add(OfflineWalkingRoute.Turn(points.lastIndex,0,0,0.0,0,text,maneuver(code)))
                            }
                        }
                        else -> fail("TMAP 미지원 안내점")
                    }
                }
                "LineString" -> {
                    val sp=startPoint ?: fail("TMAP 출발점 없음")
                    if(coordinates.length() !in 2..30_000) fail("TMAP 구간 형상 오류")
                    val coords=(0 until coordinates.length()).map { point(coordinates.getJSONArray(it)) }
                    val prior=points.lastOrNull() ?: startSnap ?: sp
                    if(meters(prior,coords.first())>3.0) fail("TMAP 경로 단절")
                    val prefix=DoubleArray(coords.size)
                    for(j in 1 until coords.size) {
                        val length=meters(coords[j-1],coords[j])
                        if(!length.isFinite() || length>1000.0) fail("TMAP 구간 좌표 간격 오류")
                        prefix[j]=prefix[j-1]+length
                    }
                    if(prefix.last()<=0.0) fail("TMAP 길이 없는 구간")
                    val secs=p.optDouble("time").takeIf { it.isFinite() && it in 0.0..604800.0 }
                    if(secs==null) allTimes=false
                    val roadName = segmentRoadName(p)
                    for(j in coords.indices) {
                        val coord=coords[j]
                        // A shared endpoint (within source precision) is not a new segment.
                        if(points.lastOrNull()==coord) {
                            times[times.lastIndex]=maxOf(times.last(),elapsed+(secs?:0.0)*prefix[j]/prefix.last())
                            continue
                        }
                        if(points.size>=30_000) fail("TMAP 경로 좌표 수 초과")
                        // A provider snap can leave a small accepted gap
                        // between consecutive LineStrings; its connector is
                        // not a named segment of either feature.
                        if (points.isNotEmpty()) segmentRoadNames.add(
                            if (j > 0 && points.last() == coords[j-1]) roadName else "")
                        points.add(coord)
                        times.add(elapsed+(secs?:0.0)*prefix[j]/prefix.last())
                    }
                    elapsed+=secs?:0.0
                    if(times.isNotEmpty()) times[times.lastIndex]=elapsed
                }
                else -> fail("TMAP 미지원 경로 형상")
            }
        }
        if(!endSeen || points.size<2 || meters(start,points.first())>100.0 || meters(end,points.last())>100.0)
            fail("TMAP 전체 경로/요청 좌표 불일치")
        val course=NaverWalkingCourse.Course(points.toList())
        if(course.lengthMeters !in 1.0..200_000.0) fail("TMAP 전체 경로 길이 오류")
        if(declaredDistance!=null && abs(course.lengthMeters-declaredDistance)>maxOf(100.0,declaredDistance*0.15))
            fail("TMAP 전체 거리와 형상 불일치")
        val validTimes=allTimes && elapsed in 1.0..604800.0 &&
            (total==null || abs(elapsed-total)<=maxOf(10.0,total*0.05))
        return OfflineWalkingRoute.Route(course,turns.toList(),times.takeIf { validTimes }?.toList(),
            (total ?: elapsed).takeIf { validTimes }, "tmap",end,expiresAtMs,segmentRoadNames.toList())
    }
}

/** A selected GPX is geometry only, not a routing engine. Sparse waypoint
 * chains may still be previewed, but not followed as a verified continuous course. */
internal object GpxCourseRoute {
    fun from(course: NaverWalkingCourse.Course): OfflineWalkingRoute.Route? {
        if(course.points.size !in 2..30_000 || course.lengthMeters !in 1.0..200_000.0) return null
        if(course.points.zipWithNext().any { (a,b) ->
            NaverWalkingCourse.Course(listOf(a,b)).lengthMeters > 100.0
        }) return null
        return OfflineWalkingRoute.Route(course,emptyList(),null,null,"gpx",course.points.last())
    }
}

/** User-selected TMAP override. Other provider settings remain intact. */
internal object TmapNativeRouteSettings {
    data class Config(val enabled: Boolean = false, val key: String = "") {
        val configured get() = enabled && TmapWalkingRoute.validKey(key)
        override fun toString() = "TmapNativeRouteSettings(redacted)"
    }
    private fun store(context: Context) = AppSettings(context,"tmap_native_navigation")
    fun read(context: Context): Config = store(context).readStored().let {
        Config(it.optBoolean("enabled"),it.optString("key"))
    }
    fun save(context: Context, config: Config) {
        require(!config.enabled || config.configured) { "유효한 TMAP App Key를 입력하세요." }
        store(context).save(JSONObject().put("enabled",config.enabled).put("key",config.key))
    }
}
