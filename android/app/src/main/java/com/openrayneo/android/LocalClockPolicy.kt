// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Phone-service utilities, not firmware timers. All state is monotonic and process-local. */
internal object LocalClockPolicy {
    const val MAX_TIMER_MS = 86_400_000L
    enum class Kind { TIMER_START, TIMER_READ, TIMER_CANCEL, TIMER_PAUSE, TIMER_RESUME, WATCH_START, WATCH_READ, WATCH_STOP, WATCH_RESET }
    enum class TimerPhase { IDLE, RUNNING, PAUSED, COMPLETED }
    data class Readout(val timer: String, val stopwatch: String, val timerPhase: TimerPhase)
    data class Command(val kind: Kind, val durationMs: Long? = null, val name: String? = null)
    data class TimerSnapshot(val id: String?, val name: String?, val phase: TimerPhase, val remainingMs: Long?)
    const val FOCUS_TIMER_MS = 25 * 60_000L
    private val nameDelimiter = Regex("\\s+이름(?:은\\s*|\\s*[:：]\\s*)")
    fun validName(name: String): Boolean = name.length in 1..60 &&
        name.isNotBlank() && name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() ||
            Character.getType(it) == Character.LINE_SEPARATOR.toInt() || Character.getType(it) == Character.PARAGRAPH_SEPARATOR.toInt() } &&
        name == name.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)
    private const val numeral = KoreanCommandNumbers.TOKEN
    private val duration = "(?:($numeral)시간)?(?:($numeral)분)?(?:($numeral)초)?"
    private val before = Regex("^타이머(?:를)?${duration}(?:으?로)?(?:시작해줘|설정해줘|맞춰줘|시작해주세요|설정해주세요|맞춰주세요)$")
    private val after = Regex("^${duration}타이머(?:를)?(?:시작해줘|설정해줘|맞춰줘|시작해주세요|설정해주세요|맞춰주세요)$")
    private val commands = mapOf(
        "타이머남은시간알려줘" to Kind.TIMER_READ, "타이머남은시간얼마야" to Kind.TIMER_READ,
        "타이머남은시간얼마예요" to Kind.TIMER_READ, "타이머남은시간얼마에요" to Kind.TIMER_READ,
        "타이머남은시간얼마인가요" to Kind.TIMER_READ,
        "타이머남은시간알려주세요" to Kind.TIMER_READ,
        "타이머취소해줘" to Kind.TIMER_CANCEL, "타이머중지해줘" to Kind.TIMER_CANCEL,
        "타이머를취소해줘" to Kind.TIMER_CANCEL, "타이머를중지해줘" to Kind.TIMER_CANCEL,
        "타이머취소해주세요" to Kind.TIMER_CANCEL, "타이머중지해주세요" to Kind.TIMER_CANCEL,
        "타이머를취소해주세요" to Kind.TIMER_CANCEL, "타이머를중지해주세요" to Kind.TIMER_CANCEL,
        // Stock delete_countdown intent: explicit deletion uses the existing phone clock.
        "타이머삭제해줘" to Kind.TIMER_CANCEL, "타이머를삭제해줘" to Kind.TIMER_CANCEL,
        "타이머삭제해주세요" to Kind.TIMER_CANCEL, "타이머를삭제해주세요" to Kind.TIMER_CANCEL,
        "타이머일시정지해줘" to Kind.TIMER_PAUSE, "타이머일시정지해주세요" to Kind.TIMER_PAUSE,
        "타이머재개해줘" to Kind.TIMER_RESUME, "타이머재개해주세요" to Kind.TIMER_RESUME,
        "타이머계속해줘" to Kind.TIMER_RESUME, "타이머계속해주세요" to Kind.TIMER_RESUME,
        "스톱워치시작해줘" to Kind.WATCH_START, "스톱워치를시작해줘" to Kind.WATCH_START,
        "스톱워치시작해주세요" to Kind.WATCH_START, "스톱워치를시작해주세요" to Kind.WATCH_START,
        "스톱워치시간알려줘" to Kind.WATCH_READ, "스톱워치시간알려주세요" to Kind.WATCH_READ,
        "스톱워치중지해줘" to Kind.WATCH_STOP, "스톱워치정지해줘" to Kind.WATCH_STOP,
        "스톱워치를중지해줘" to Kind.WATCH_STOP, "스톱워치를정지해줘" to Kind.WATCH_STOP,
        "스톱워치중지해주세요" to Kind.WATCH_STOP, "스톱워치정지해주세요" to Kind.WATCH_STOP,
        "스톱워치를중지해주세요" to Kind.WATCH_STOP, "스톱워치를정지해주세요" to Kind.WATCH_STOP,
        "스톱워치초기화해줘" to Kind.WATCH_RESET, "스톱워치초기화해주세요" to Kind.WATCH_RESET)
    fun parse(text: String, source: ConversationSource, backfill: Boolean): Command? {
        if (source != ConversationSource.NATIVE || backfill) return null
        return parseExplicit(text)
    }
    /** For separately authorized one-shot UI sessions, never ambient records. */
    fun parseExplicit(text: String): Command? {
        if (text.length > 180 || text.any(Char::isISOControl)) return null
        // Separate the optional literal name before normalizing the command grammar.
        val delimiter = nameDelimiter.find(text)
        val commandText = if (delimiter == null) text else text.substring(0, delimiter.range.first)
        val name = delimiter?.let { text.substring(it.range.last + 1).trim() }
        val normalized = KoreanLanguage.normalize(commandText).trim()
        val question = normalized.any { it == '?' || it == '？' }
        val clean = normalized.trimEnd('?', '？', '.', '!', '。', '！').filterNot(Char::isWhitespace)
        val body = when { clean.startsWith("안경") -> clean.removePrefix("안경"); clean.startsWith("레이네오") -> clean.removePrefix("레이네오"); else -> return null }
        commands[body]?.let {
            // Questions can read the clock, never delete, pause, resume or reset it.
            if (question && it != Kind.TIMER_READ && it != Kind.WATCH_READ) return null
            return if (name == null) Command(it) else null
        }
        if (question) return null
        if (body in setOf("집중타이머시작해줘", "포모도로시작해줘", "포모도로타이머시작해줘",
                "집중타이머시작해주세요", "포모도로시작해주세요", "포모도로타이머시작해주세요"))
            return Command(Kind.TIMER_START, FOCUS_TIMER_MS, name ?: "집중")
        val match = before.matchEntire(body) ?: after.matchEntire(body) ?: return null
        val parts = match.groupValues.drop(1).map { if (it.isEmpty()) 0L else KoreanCommandNumbers.parse(it)?.toLong() ?: return Command(Kind.TIMER_START) }
        val ms = if (parts[0] in 0..24 && parts[1] in 0..1440 && parts[2] in 0..86400)
            (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000 else 0L
        return Command(Kind.TIMER_START, ms.takeIf { it in 1000..MAX_TIMER_MS }, name)
    }
    private fun format(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return buildString {
            if (seconds >= 3600) append("${seconds / 3600}시간 ")
            if (seconds >= 60) append("${seconds % 3600 / 60}분 ")
            append("${seconds % 60}초")
        }
    }
    class Clock {
        private var deadline: Long? = null
        private var pausedRemaining: Long? = null
        private var completed = false
        private var timerName: String? = null
        private var timerId: String? = null
        fun timerSnapshot(now: Long): TimerSnapshot = TimerSnapshot(timerId, timerName, timerPhase,
            deadline?.let { (it - now).coerceAtLeast(0) } ?: pausedRemaining ?: if (completed) 0L else null)
        private val timerLabel get() = timerName?.let { "$it 타이머" } ?: "타이머"
        private var watchStart: Long? = null
        private var watchElapsed = 0L
        val timerRunning get() = deadline != null
        val timerActive get() = timerRunning || pausedRemaining != null
        val timerPhase get() = when {
            timerRunning -> TimerPhase.RUNNING
            pausedRemaining != null -> TimerPhase.PAUSED
            completed -> TimerPhase.COMPLETED
            else -> TimerPhase.IDLE
        }
        val watchRunning get() = watchStart != null
        fun poll(now: Long): Boolean {
            val until = deadline ?: return false
            if (now < until) return false
            deadline = null
            completed = true
            return true
        }
        fun clear() { deadline = null; pausedRemaining = null; completed = false; timerName = null; timerId = null; watchStart = null; watchElapsed = 0L }
        private fun elapsed(now: Long) = watchElapsed + (watchStart?.let { (now - it).coerceAtLeast(0) } ?: 0L)
        /** Caller drains poll() first so expiration is delivered exactly once. */
        fun execute(command: Command, now: Long): String = when (command.kind) {
            Kind.TIMER_START -> {
                val duration = command.durationMs
                when {
                    duration == null || duration !in 1000..MAX_TIMER_MS -> "타이머는 1초~24시간으로 지정해 주세요."
                    command.name != null && !validName(command.name) -> "타이머 이름은 올바른 문자로 1~60자까지 입력하세요."
                    timerActive -> "이미 타이머가 설정되어 있습니다. 먼저 취소해 주세요."
                    else -> {
                        completed = false; timerName = command.name; timerId = java.util.UUID.randomUUID().toString(); deadline = now + duration
                        "휴대폰 $timerLabel ${format(duration)} 시작."
                    }
                }
            }
            Kind.TIMER_READ -> when (timerPhase) {
                TimerPhase.RUNNING -> "$timerLabel 남은 시간 ${format((checkNotNull(deadline) - now).coerceAtLeast(0) + 999)}."
                TimerPhase.PAUSED -> "$timerLabel 일시정지 · 남은 시간 ${format(checkNotNull(pausedRemaining) + 999)}."
                TimerPhase.COMPLETED -> "$timerLabel 완료."
                TimerPhase.IDLE -> "실행 중인 타이머가 없습니다."
            }
            Kind.TIMER_PAUSE -> {
                val until = deadline
                when {
                    until == null -> "실행 중인 타이머가 없습니다."
                    now >= until -> "타이머 완료 처리 중입니다."
                    else -> { pausedRemaining = until - now; deadline = null; if (timerName == null) "타이머를 일시정지했습니다." else "$timerLabel 일시정지." }
                }
            }
            Kind.TIMER_RESUME -> {
                val remaining = pausedRemaining
                if (remaining == null) "일시정지된 타이머가 없습니다."
                else { deadline = now + remaining; pausedRemaining = null; if (timerName == null) "타이머를 재개했습니다." else "$timerLabel 재개." }
            }
            Kind.TIMER_CANCEL -> if (timerActive || completed) {
                val cancelled = if (completed) "$timerLabel 완료 상태를 삭제했습니다."
                    else if (timerName == null) "타이머를 취소했습니다." else "$timerLabel 취소."
                deadline = null; pausedRemaining = null; completed = false; timerName = null; timerId = null; cancelled
            } else "실행 중인 타이머가 없습니다."
            Kind.WATCH_START -> if (watchRunning) "이미 스톱워치가 실행 중입니다." else { watchStart = now; "휴대폰 스톱워치 시작." }
            Kind.WATCH_READ -> "스톱워치 ${format(elapsed(now))} (${if (watchRunning) "실행 중" else "정지"})."
            Kind.WATCH_STOP -> { watchElapsed = elapsed(now); watchStart = null; "스톱워치 정지: ${format(watchElapsed)}." }
            Kind.WATCH_RESET -> { watchStart = null; watchElapsed = 0L; "스톱워치를 초기화했습니다." }
        }
    }
}
