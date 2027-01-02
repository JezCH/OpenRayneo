// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Exact commands addressed to the glasses during a native wake; no ambient commands. */
internal object LocalDeviceQuery {
    enum class Kind { BATTERY, BRIGHTNESS_READ, BRIGHTNESS_UP, BRIGHTNESS_DOWN, BRIGHTNESS_SET, AUTO_BRIGHTNESS_READ, LED_AUTO_BRIGHTNESS_READ, DISPLAY_HEIGHT_READ, DISPLAY_HEIGHT_SET, DISPLAY_DISTANCE_READ, DISPLAY_DISTANCE_SET, AUTO_LOCK_READ, AUTO_LOCK_SET }
    data class Command(val kind: Kind, val level: Int? = null)
    private const val numeral = KoreanCommandNumbers.TOKEN
    private val subjects = listOf("안경배터리", "안경배터리잔량", "안경의배터리", "레이네오배터리", "레이네오배터리잔량")
    private val endings = listOf("확인", "확인해줘", "알려줘", "얼마야", "얼마남았어", "몇퍼센트야", "몇퍼센트남았어", "몇프로야", "몇프로남았어", "몇%야", "몇%남았어")
    // Read-only, explicitly invoked wake only. Accept common Korean ASR spelling,
    // particles, omitted subject, and ordinary polite forms, not compound tasks.
    private val batteryRead = Regex("^(?:(?:안경|레이네오)(?:의)?(?:배터리|베터리|밧데리)|(?:배터리|베터리|밧데리))(?:잔량)?(?:가|는|를|이|은|을)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|얼마야|얼마예요|얼마에요|얼마인가요|얼마남았어|얼마남았어요|얼마나남았어|얼마나남았어요|얼마남았나요|얼마나남았나요|몇(?:퍼센트|프로|%)(?:야|예요|에요|인가요|남았어|남았어요|남았나요)?|상태|잔량)$")
    private val batteryQueries = subjects.flatMap { subject -> endings.map { subject + it } }.toSet()
    private val brightness = "(?:(?:안경(?:의|화면)?|레이네오(?:의|화면)?)|화면)?밝기(?:를|가|는)?"
    private val read = Regex("^$brightness(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|얼마야|얼마예요|얼마에요|얼마인가요|몇단계야|몇단계예요|몇단계에요|몇단계인가요)$")
    private val up = Regex("^$brightness(?:올려|올려줘|올려주세요|높여|높여줘|높여주세요|한단계올려줘|한단계올려주세요|한단계높여줘|한단계높여주세요)$")
    private val down = Regex("^$brightness(?:내려|내려줘|내려주세요|낮춰|낮춰줘|낮춰주세요|한단계내려줘|한단계내려주세요|한단계낮춰줘|한단계낮춰주세요)$")
    private val set = Regex("^$brightness($numeral)단계(?:로)?(?:설정해|설정해줘|설정해주세요|맞춰|맞춰줘|맞춰주세요|바꿔|바꿔줘|바꿔주세요)$")

    private val device = "(?:안경|레이네오)(?:의)?"
    private val autoBrightness = Regex("^${device}(?:화면)?자동밝기(?:상태|설정)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|켜져있어|켜져있어요|켜져있나요|켜져있니)$")
    private val ledAutoBrightness = Regex("^${device}표시등자동밝기(?:상태|설정)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|켜져있어|켜져있어요|켜져있나요|켜져있니)$")
    private val heightRead = Regex("^${device}화면높이(?:가|는)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|몇단계야|몇단계예요|몇단계에요|몇단계인가요)$")
    private val distanceRead = Regex("^${device}화면거리(?:가|는)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|몇단계야|몇단계예요|몇단계에요|몇단계인가요)$")
    private val lockRead = Regex("^${device}(?:자동절전|자동잠금)(?:시간)?(?:이|은)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|몇초야|몇초예요|몇초에요|몇초인가요)$")
    private val heightSet = Regex("^${device}화면높이(?:를)?($numeral)단계(?:로)?(?:설정해|설정해줘|설정해주세요|맞춰|맞춰줘|맞춰주세요|바꿔|바꿔줘|바꿔주세요)$")
    private val distanceSet = Regex("^${device}화면거리(?:를)?($numeral)단계(?:로)?(?:설정해|설정해줘|설정해주세요|맞춰|맞춰줘|맞춰주세요|바꿔|바꿔줘|바꿔주세요)$")
    private val lockSet = Regex("^${device}(?:자동절전|자동잠금)(?:시간)?(?:을|를)?($numeral)초(?:로)?(?:설정해|설정해줘|설정해주세요|맞춰|맞춰줘|맞춰주세요|바꿔|바꿔줘|바꿔주세요)$")
    val lockSeconds = setOf(5, 10, 15, 25, 40, 60, 120)
    fun validSetting(kind: Kind, value: Int?): Boolean = value != null && when (kind) {
        Kind.DISPLAY_HEIGHT_SET, Kind.DISPLAY_HEIGHT_READ -> value in 1..6
        Kind.DISPLAY_DISTANCE_SET, Kind.DISPLAY_DISTANCE_READ -> value in 1..3
        Kind.AUTO_LOCK_SET, Kind.AUTO_LOCK_READ -> value in lockSeconds
        else -> false
    }

    fun parse(text: String, source: ConversationSource, backfill: Boolean): Command? {
        if (source != ConversationSource.NATIVE || backfill) return null
        return parseExplicit(text)
    }

    /** Only for a separately authorized, bounded software-wake question. */
    fun parseExplicit(text: String): Command? {
        val spoken = KoreanLanguage.normalize(text).trim()
        val question = spoken.any { it == '?' || it == '？' }
        val normalized = spoken.trimEnd('?', '？', '.', '!', '。', '！').filterNot { it.isWhitespace() }
        if (normalized in batteryQueries || batteryRead.matches(normalized)) return Command(Kind.BATTERY)
        if (read.matches(normalized)) return Command(Kind.BRIGHTNESS_READ)
        if (autoBrightness.matches(normalized)) return Command(Kind.AUTO_BRIGHTNESS_READ)
        if (ledAutoBrightness.matches(normalized)) return Command(Kind.LED_AUTO_BRIGHTNESS_READ)
        if (heightRead.matches(normalized)) return Command(Kind.DISPLAY_HEIGHT_READ)
        if (distanceRead.matches(normalized)) return Command(Kind.DISPLAY_DISTANCE_READ)
        if (lockRead.matches(normalized)) return Command(Kind.AUTO_LOCK_READ)
        // A question may read device state but cannot directly change settings.
        // Match the existing focus and clock command admission boundary.
        if (question) return null
        if (up.matches(normalized)) return Command(Kind.BRIGHTNESS_UP)
        if (down.matches(normalized)) return Command(Kind.BRIGHTNESS_DOWN)
        for ((pattern, kind) in listOf(heightSet to Kind.DISPLAY_HEIGHT_SET, distanceSet to Kind.DISPLAY_DISTANCE_SET, lockSet to Kind.AUTO_LOCK_SET)) {
            pattern.matchEntire(normalized)?.let { return Command(kind, KoreanCommandNumbers.parse(it.groupValues[1])) }
        }
        return set.matchEntire(normalized)?.let { Command(Kind.BRIGHTNESS_SET, KoreanCommandNumbers.parse(it.groupValues[1])) }
    }

    fun isBatteryQuery(text: String, source: ConversationSource, backfill: Boolean): Boolean =
        parse(text, source, backfill)?.kind == Kind.BATTERY

    fun validLevel(value: Int?) = value != null && value in 1..17
    fun target(command: Command, current: Int?): Int? = when (command.kind) {
        Kind.BRIGHTNESS_UP -> current?.takeIf(::validLevel)?.let { (it + 1).coerceAtMost(17) }
        Kind.BRIGHTNESS_DOWN -> current?.takeIf(::validLevel)?.let { (it - 1).coerceAtLeast(1) }
        Kind.BRIGHTNESS_SET -> command.level?.takeIf(::validLevel)
        else -> null
    }
    fun batteryAnswer(percent: Int?): String = if (percent != null && percent in 0..100)
        "안경 배터리는 ${percent}%입니다." else "안경 배터리 잔량을 확인하지 못했습니다."
    fun brightnessAnswer(level: Int?): String = if (validLevel(level))
        "안경 밝기는 ${level}단계입니다." else "안경 밝기를 확인하지 못했습니다."
}
