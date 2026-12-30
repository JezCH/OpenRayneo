// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Deterministic per-utterance tool admission over the fixed tool allowlist ("deferred tool loading").
 *
 * Why this exists (measured 2026-12-03, EDITH ledger · Global AI run #3 finding; re-measured
 * 2026-12-04 on the current policy): sending all 28 admitted definitions costs 8,369 characters,
 * about 4,851 tokens by [FreeModelAdmission]'s conservative estimate. The free Groq route allows
 * 8,000 tokens per minute for `openai/gpt-oss-120b`, and a tool turn sends the prefix again after
 * the tool result, so the full set cannot complete one round trip. [ToolSchemaScope] already
 * trimmed the prompt to the intent's group, about 2,000 tokens per group; this index also defers
 * the individual domain tools inside that group, so a request carries the read-only core plus the
 * tools its own wording names - about 1,000-1,330 tokens, leaving most of the per-minute budget
 * for the result.
 *
 * Design (the Anthropic tool-search pattern with no extra model call):
 *  - The catalog is data: one [Entry] per allowlisted tool with the Korean and English wording an
 *    utterance uses to ask for it. [search] is a pure function over that data, so the same question
 *    can never be answered with a different tool set and no model call is spent looking tools up.
 *  - Wording comes in two shapes. [Entry.aliases] are phrases that name the tool on their own
 *    ("할일추가", "도시날씨"); [Entry.subjects] with [Entry.verbs] handle Korean agglutination, where
 *    the object and the action are separated ("할 일에 우유 사기 추가해줘"): such a hit needs both a
 *    subject and a verb of the same entry. Nouns alone ("할일") belong to the read-only core and
 *    never select a write.
 *  - [plan] maps an utterance to an admitted name set. A tool is admitted when its own wording
 *    matched, or when its group was recalled but no specific tool in that group matched - the
 *    previous whole-group contract, kept as the fallback so silence is never read as a decision.
 *    [ToolSchemaScope.CORE] is admitted on every request: the policy tells the model to read device
 *    state before guessing.
 *  - [repair] is the one bounded correction: a tool the model proposed but this plan deferred is
 *    added by exact name together with its [Entry.companions] - the follow-up tools one request
 *    needs in sequence (a city search needs the forecast for the city it found) - so the turn
 *    continues instead of failing. A name outside the allowlist is never repaired, so deferring a
 *    schema cannot widen authority.
 *  - Only the utterance is classified; history, reference data and tool results never reach [plan].
 *    A command-shaped sentence inside remembered text therefore cannot enlarge the tool set.
 *
 * Nothing here writes: it is queried by [DirectModelInference] and asserted by tests.
 */
internal object ToolCatalogIndex {
    /**
     * One allowlisted tool. Declaration order is the canonical prompt order, and it is the same
     * order the prompt used before deferring, so a narrower plan is a byte prefix of a wider one and
     * the constant head stays cacheable for the provider.
     *
     * [aliases], [subjects] and [verbs] are already normalized by [normalize] (lowercase, letters and
     * digits only) so the matcher never has to guess at spacing or punctuation; a test holds every
     * entry to that. They name the tool, not its domain: `weather_push` carries "날씨동기화", not
     * "날씨", because "날씨" also belongs to the always-on `weather_current` and would re-admit the
     * whole weather chain. [companions] are the allowlisted tools one user request needs after this
     * one; they are added together with it on repair so a single widening completes a two-step
     * action.
     */
    internal data class Entry(
        val name: String,
        val group: ToolSchemaScope.Group,
        val aliases: List<String>,
        val subjects: List<String> = emptyList(),
        val verbs: List<String> = emptyList(),
        val alwaysOn: Boolean = false,
        val companions: List<String> = emptyList()
    )

    /** One tool whose wording matched the utterance. [score] orders candidates, [term] explains them. */
    internal data class Hit(val name: String, val term: String, val score: Int)

    /**
     * The tools one utterance may call. [names] is the prompt order; [admitted] is what
     * [SelectedModelToolTransport.decode] accepts. [signature] is a short log-safe description
     * ("core+organizer 6/28") recorded on the answer's route line.
     */
    internal class Plan internal constructor(
        internal val groups: List<ToolSchemaScope.Group>,
        val admitted: Set<String>
    ) {
        val names: List<String> = ToolSchemaScope.order(admitted)

        val signature: String =
            groups.joinToString("+") { it.name.lowercase() } + " " + admitted.size + "/" + ToolSchemaScope.ALL.size
    }

    /**
     * Strongest 12 matches are enough for one utterance; past that the group fallback is both
     * cheaper and less surprising than inlining most of the catalog.
     */
    private const val MAX_MATCHES = 12

    private const val EXACT = 100
    private const val CONTAINED = 40
    private const val SUBJECT_AND_VERB = 30

    /**
     * A city name is the argument of `weather_search_cities`, so the names users actually say are
     * part of its index: without them "부산 날씨" would need a repair round even though its tool is
     * unambiguous.
     */
    private val CITY_NAMES = listOf(
        "서울", "부산", "대구", "인천", "광주", "대전", "울산", "세종", "수원", "제주",
        "춘천", "청주", "전주", "창원", "포항", "김해", "여수", "목포", "강릉", "안동",
        "도쿄", "오사카", "런던", "파리", "뉴욕", "싱가포르", "시드니", "방콕", "하노이", "두바이",
        "tokyo", "osaka", "london", "paris", "newyork", "singapore", "sydney", "bangkok", "hanoi", "dubai"
    )

    private val ORTODO = listOf("할일", "투두", "todo")
    private val SCHEDULE = listOf("일정", "스케줄", "약속", "미팅", "회의", "예약", "schedule", "meeting")

    val entries: List<Entry> = listOf(
        Entry("device_read", ToolSchemaScope.Group.DEVICE, alwaysOn = true, aliases = listOf(
            "안경상태", "기기상태", "안경설정", "배터리", "연결상태", "glassesstatus", "devicestatus", "battery"
        )),
        Entry("todo_read", ToolSchemaScope.Group.ORGANIZER, alwaysOn = true, aliases = listOf(
            "할일", "투두", "todo", "할일목록", "todolist", "오늘할일", "미완료"
        )),
        Entry("schedule_read", ToolSchemaScope.Group.ORGANIZER, alwaysOn = true, aliases = listOf(
            "일정", "스케줄", "캘린더", "schedule", "calendar", "약속목록", "오늘일정"
        )),
        Entry("weather_current", ToolSchemaScope.Group.CONTEXT, alwaysOn = true, aliases = listOf(
            "날씨", "기온", "온도", "미세먼지", "공기", "습도", "바람", "비와", "비가", "비오",
            "비올", "우산", "더워", "추워", "눈이", "눈와", "weather", "temperature", "forecast"
        )),
        Entry("location_current", ToolSchemaScope.Group.CONTEXT, alwaysOn = true, aliases = listOf(
            "위치", "어디", "근처", "주변", "location", "whereami", "nearby"
        )),
        Entry("get_phone_status", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "휴대폰상태", "휴대폰전체상태", "핸드폰상태", "스마트폰상태", "폰상태", "폰전체상태", "휴대폰현황", "폰현황", "갤럭시상태", "갤럭시전체상태", "휴대폰배터리", "phonestatus", "phonebattery"
        )),
        Entry("device_brightness", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "밝기", "밝게", "밝아", "어둡게", "어두워", "brightness", "dimmer", "brighter"
        ), subjects = listOf("밝기", "brightness"), verbs = listOf("올려", "높여", "낮춰", "내려", "up", "down")),
        Entry("device_display", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "화면높", "화면거리", "화면크기", "화면위치", "디스플레이높", "displayheight", "displaydistance"
        ), subjects = listOf("화면", "디스플레이", "display"), verbs = listOf("높여", "낮춰", "거리", "크기", "멀게", "가깝")),
        Entry("dashboard_read", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "위젯", "홈화면", "홈모드", "대시보드", "dashboard", "widget", "homescreen"
        )),
        Entry("dashboard_update", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "위젯순서", "위젯설정", "위젯바꿔", "홈모드변경", "홈화면설정", "dashboardupdate", "reorderwidgets"
        ), subjects = listOf("위젯", "홈화면", "홈모드", "dashboard", "widget"),
            verbs = listOf("바꿔", "변경", "설정", "순서", "옮겨", "reorder", "change"), companions = listOf("dashboard_read")),
        Entry("system_status_read", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "시스템상태", "자기진단", "이디스상태", "네상태", "자체상태", "systemstatus", "selfdiagnostics"
        )),
        Entry("navigation_status", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "내비상태", "내비게이션상태", "길안내상태", "경로상태", "navigationstatus", "navstatus"
        )),
        Entry("native_navigation_start", ToolSchemaScope.Group.DEVICE,
            aliases = listOf(
                "내비시작", "내비켜", "내비안내", "길안내시작", "경로안내", "안내시작", "navigateto",
                "startnavigation", "navigationstart"
            ).plus(NavigationIntentPolicy.commandForms()).distinct(),
            subjects = listOf("내비", "네비", "길안내", "길안해", "경로", "도보", "걸어서", "데려다", "가는길", "navigation"),
            verbs = listOf("시작", "켜", "안내", "찾아", "데려", "start", "go")),
        Entry("stop_navigation_mirroring", ToolSchemaScope.Group.DEVICE, aliases = listOf(
            "내비중지", "내비꺼", "추종중지", "안내중지", "stopnavigation", "stopmirroring"
        ), subjects = listOf("내비", "네비", "추종", "길안내", "안내", "mirroring"),
            verbs = listOf("중지", "꺼", "멈", "stop")),
        Entry("todo_add", ToolSchemaScope.Group.ORGANIZER, aliases = listOf(
            "할일추가", "할일등록", "할일넣", "할일만들", "투두추가", "새할일", "addtodo", "newtodo",
            "createtodo", "addatodo"
        ), subjects = ORTODO, verbs = listOf("추가", "등록", "넣", "만들", "add", "create", "new")),
        Entry("todo_update", ToolSchemaScope.Group.ORGANIZER, aliases = listOf(
            "할일수정", "할일완료", "완료처리", "투두수정", "할일변경", "completetodo", "updatetodo", "donetodo"
        ), subjects = ORTODO, verbs = listOf("완료", "수정", "변경", "바꿔", "complete", "update", "done")),
        Entry("todo_delete", ToolSchemaScope.Group.ORGANIZER, aliases = listOf(
            "할일삭제", "할일지워", "투두삭제", "deletetodo", "removetodo"
        ), subjects = ORTODO, verbs = listOf("삭제", "지워", "지우", "빼", "delete", "remove")),
        Entry("schedule_add", ToolSchemaScope.Group.ORGANIZER, aliases = listOf(
            "일정추가", "일정등록", "일정잡", "약속잡", "스케줄추가", "일정만들", "일정넣", "미팅잡",
            "회의잡", "미팅추가", "회의추가", "addschedule", "newschedule", "newevent", "addevent"
        ), subjects = SCHEDULE, verbs = listOf("추가", "등록", "잡", "넣", "만들", "add", "create")),
        Entry("schedule_update", ToolSchemaScope.Group.ORGANIZER, aliases = listOf(
            "일정수정", "일정변경", "일정바꿔", "스케줄수정", "약속변경", "updateschedule", "reschedule"
        ), subjects = SCHEDULE, verbs = listOf("수정", "변경", "바꿔", "옮겨", "update", "reschedule")),
        Entry("schedule_delete", ToolSchemaScope.Group.ORGANIZER, aliases = listOf(
            "일정삭제", "일정지워", "약속취소", "스케줄삭제", "deleteschedule", "cancelevent"
        ), subjects = SCHEDULE, verbs = listOf("삭제", "지워", "지우", "취소", "비워", "없애", "delete", "cancel")),
        Entry("timer_status", ToolSchemaScope.Group.CLOCK, aliases = listOf(
            "타이머상태", "타이머남은시간", "타이머얼마나", "타이머몇분", "timerstatus", "timerremaining"
        ), subjects = listOf("타이머", "카운트다운", "timer"), verbs = listOf("남은", "남았", "얼마", "조회", "remaining")),
        Entry("timer_start", ToolSchemaScope.Group.CLOCK, aliases = listOf(
            "타이머시작", "타이머설정", "타이머맞춰", "포모도로", "집중타이머", "starttimer", "settimer", "pomodoro"
        ), subjects = listOf("타이머", "카운트다운", "timer"), verbs = listOf("시작", "설정", "맞춰", "start", "set")),
        Entry("timer_control", ToolSchemaScope.Group.CLOCK, aliases = listOf(
            "타이머취소", "타이머중지", "타이머일시정지", "타이머재개", "타이머계속", "canceltimer", "pausetimer", "resumetimer"
        ), subjects = listOf("타이머", "카운트다운", "timer"), verbs = listOf("취소", "중지", "정지", "재개", "계속", "cancel", "pause", "resume"),
            companions = listOf("timer_status")),
        Entry("weather_search_cities", ToolSchemaScope.Group.CONTEXT, aliases = listOf(
            "도시검색", "도시찾", "도시이름", "어느도시", "지역검색", "citysearch", "searchcity", "findcity"
        ) + CITY_NAMES, subjects = listOf("도시", "지역", "city"), verbs = listOf("검색", "찾", "추가", "설정", "search", "find", "add"),
            companions = listOf("weather_get")),
        Entry("weather_get", ToolSchemaScope.Group.CONTEXT, aliases = listOf(
            "도시날씨", "지정도시", "그도시", "도시설정", "cityweather", "weatherforcity", "setcityweather"
        ), companions = listOf("weather_search_cities")),
        Entry("weather_push", ToolSchemaScope.Group.CONTEXT, aliases = listOf(
            "날씨동기화", "날씨새로", "홈날씨", "새로고침", "날씨업데이트", "pushweather", "syncweather", "refreshweather"
        ), subjects = listOf("날씨", "weather"), verbs = listOf("동기화", "새로", "업데이트", "refresh", "sync", "update")),
        Entry("memory_reference", ToolSchemaScope.Group.CONTEXT, aliases = listOf(
            "기억나", "지난번", "저번", "이전대화", "지난대화", "예전에", "기억해줘", "rememberwhen",
            "previouschat", "lasttimewetalked"
        )),
        Entry("about_you_read", ToolSchemaScope.Group.CONTEXT, aliases = listOf(
            "내정보", "내프로필", "프로필", "취향", "좋아하는", "내이름", "aboutme", "myprofile", "aboutyou"
        )),
        Entry("show_notification", ToolSchemaScope.Group.DISPLAY, aliases = listOf(
            "알림보내", "알림띄", "알림줘", "notification", "notify", "sendnotification"
        ), subjects = listOf("알림", "notification"), verbs = listOf("보내", "띄", "send", "show")),
        Entry("display_clear", ToolSchemaScope.Group.DISPLAY, aliases = listOf(
            "화면지", "답변지", "지워", "지우", "치워", "cleardisplay", "clearscreen", "cleartext"
        ), subjects = listOf("화면", "답변", "hud", "display"), verbs = listOf("지워", "지우", "치워", "clear")),
        Entry("teleprompter_start", ToolSchemaScope.Group.DISPLAY, aliases = listOf(
            "대본", "원고", "프롬프터", "텔레프롬프터", "스크립트", "teleprompter", "script",
            "startteleprompter"
        ), subjects = listOf("대본", "원고", "프롬프터", "스크립트", "script"),
            verbs = listOf("띄워", "보여", "시작", "읽", "start", "show"), companions = listOf("teleprompter_control")),
        Entry("teleprompter_control", ToolSchemaScope.Group.DISPLAY, aliases = listOf(
            "대본멈", "대본재생", "대본중지", "프롬프터멈", "프롬프터중지", "스크롤멈", "스크롤재생",
            "pauseteleprompter", "stopteleprompter"
        ), subjects = listOf("대본", "원고", "프롬프터", "스크립트", "script"),
            verbs = listOf("멈", "중지", "재생", "스크롤", "pause", "stop", "resume")),
        Entry("record_annotate", ToolSchemaScope.Group.DISPLAY, aliases = listOf(
            "녹음메모", "기록메모", "메모남", "태그달", "기록에", "annotate", "addnote", "tagrecord"
        ), subjects = listOf("녹음", "기록", "recording"), verbs = listOf("메모", "태그", "남겨", "note", "tag", "annotate")),
        Entry("realtime_caption_control", ToolSchemaScope.Group.DISPLAY, aliases = listOf(
            "실시간자막", "자막켜", "자막꺼", "자막시작", "자막중지", "번역자막", "realtimecaption", "startcaption", "stopcaption"
        ), subjects = listOf("자막", "실시간자막", "번역", "caption", "subtitle"), verbs = listOf("켜", "꺼", "시작", "중지", "멈", "start", "stop"))
    )

    private val byName: Map<String, Entry> = entries.associateBy { it.name }

    private val orderIndex: Map<String, Int> = entries.mapIndexed { index, entry -> entry.name to index }.toMap()

    fun entry(name: String): Entry? = byName[name]

    /** Lowercase, letters and digits only: "할 일 추가" and "할일추가!" become the same query. */
    fun normalize(text: String): String = buildString {
        for (character in text.lowercase()) if (character.isLetterOrDigit()) append(character)
    }

    /**
     * Tools whose own wording appears in [text], strongest first, at most [limit]. A phrase that
     * names the tool wins; a subject with an action verb from the same entry comes next; equal
     * scores keep declaration order, so the result does not depend on map iteration or hash order.
     */
    fun search(text: String, limit: Int = MAX_MATCHES): List<Hit> {
        val query = normalize(text)
        if (query.isEmpty()) return emptyList()
        val hits = ArrayList<Hit>()
        // A city is an argument, not an intent. Keep a standalone/ambiguous city available
        // for follow-up weather questions, but do not attach weather schemas to an otherwise
        // recognized non-weather request merely because it mentions a city.
        var cityHit: Hit? = null
        for (entry in entries) {
            var best: Hit? = null
            for (alias in entry.aliases) {
                val score = when {
                    query == alias -> EXACT
                    query.contains(alias) -> CONTAINED + minOf(alias.length, 20)
                    else -> continue
                }
                val hit = Hit(entry.name, alias, score)
                if (entry.name == "weather_search_cities" && alias in CITY_NAMES) {
                    if (score > (cityHit?.score ?: -1)) cityHit = hit
                    continue
                }
                if (best == null || score > best.score) best = hit
            }
            val subject = entry.subjects.firstOrNull { query.contains(it) }
            val verb = entry.verbs.firstOrNull { query.contains(it) }
            if (subject != null && verb != null) {
                val score = SUBJECT_AND_VERB + minOf(subject.length + verb.length, 20)
                if (best == null || score > best.score) best = Hit(entry.name, subject + "+" + verb, score)
            }
            if (best != null) hits.add(best)
        }
        cityHit?.let { city ->
            // Explicit weather wording (including an explicit city search) wins over any
            // competing intent. Unknown wording stays conservative, as before.
            if (hits.isEmpty() || hits.any { it.name.startsWith("weather_") }) {
                val existing = hits.indexOfFirst { it.name == city.name }
                if (existing < 0) hits.add(city)
                else if (city.score > hits[existing].score) hits[existing] = city
            }
        }
        return hits.sortedWith(
            compareByDescending<Hit> { it.score }.thenBy { orderIndex[it.name] ?: Int.MAX_VALUE }
        ).take(limit)
    }

    /**
     * The admitted set for [question]. Group recall ([ToolSchemaScope.scopeFor]) decides which
     * domains the utterance can touch; inside a recalled group a specific tool is admitted only when
     * its own wording matched. A recalled group with no specific match keeps the whole group, which
     * is exactly the previous contract for utterances the index cannot place.
     */
    fun plan(question: String): Plan {
        val hits = search(question)
        val groups = LinkedHashSet<ToolSchemaScope.Group>()
        groups.addAll(ToolSchemaScope.scopeFor(question))
        for (hit in hits) byName[hit.name]?.let { groups.add(it.group) }
        val matched = hits.groupBy { hit -> byName.getValue(hit.name).group }
        val admitted = LinkedHashSet(ToolSchemaScope.CORE)
        for (group in groups) {
            if (group == ToolSchemaScope.Group.CORE) continue
            val specific = matched[group].orEmpty()
            if (specific.isEmpty()) admitted.addAll(ToolSchemaScope.names(listOf(group)))
            else for (hit in specific) {
                admitted.add(hit.name)
                admitted.addAll(byName.getValue(hit.name).companions)
            }
        }
        return Plan(ToolSchemaScope.Group.entries.filter { it in groups }, admitted)
    }

    /**
     * One bounded widening after the model proposed a deferred tool, or null when [name] is not on
     * the allowlist at all. The companions come with it: a single widening has to be enough for the
     * two-step actions in the catalog, because the inference loop allows one repair per turn.
     */
    fun repair(plan: Plan, name: String): Plan? {
        val target = entry(name) ?: return null
        if (name in plan.admitted) return null
        val added = LinkedHashSet<String>()
        added.add(name)
        added.addAll(target.companions)
        return Plan(plan.groups, plan.admitted + added)
    }
}
