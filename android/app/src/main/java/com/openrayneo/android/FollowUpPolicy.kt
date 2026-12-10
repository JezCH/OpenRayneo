// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** Candidate text is untrusted; only a reviewed, explicit UI action may reserve a device write. */
internal object FollowUpPolicy {
    const val PREFIX = "followup:"
    const val MAX_ITEMS = 40
    const val PAGE_SIZE = 20
    const val MAX_TITLE = 120
    enum class Kind { TODO, SCHEDULE }
    enum class Status { PENDING, ATTEMPTED, CONFIRMED, UNKNOWN, DISMISSED }
    // Read-only list projection; it never authorizes a pending or uncertain write.
    enum class InboxGroup(val label: String) { REVIEW("검토 대기"), RECHECK("재확인"), CONFIRMED("등록 확인") }
    fun inboxGroup(status: Status, stale: Boolean): InboxGroup? = when (status) {
        Status.PENDING -> if (stale) InboxGroup.RECHECK else InboxGroup.REVIEW
        Status.ATTEMPTED, Status.UNKNOWN -> InboxGroup.RECHECK
        Status.CONFIRMED -> InboxGroup.CONFIRMED
        Status.DISMISSED -> null
    }
    data class Candidate(val segmentId: String, val kind: Kind, val title: String)
    data class Approval(val title: String, val start: Long? = null, val end: Long? = null)
    fun title(value: String): String = value.trim().also {
        require(it.length in 1..MAX_TITLE && it.none(Char::isISOControl)) { "제목은 1~120자여야 합니다" }
    }
    fun id(recordId: String, candidate: Candidate): String {
        val values = listOf(recordId, candidate.segmentId, candidate.kind.name, title(candidate.title))
        val raw = values.joinToString("") { "${it.length}:$it" }
        return PREFIX + MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun validate(candidates: List<Candidate>, allowedIds: Set<String>): List<Candidate> {
        require(candidates.size <= 5) { "구간당 후보는 최대 5개입니다" }
        return candidates.map {
            require(it.segmentId in allowedIds) { "요청한 원문 구간에 없는 출처입니다" }
            it.copy(title = title(it.title))
        }.distinct()
    }
    fun approval(kind: Kind, title: String, start: String, end: String, zone: ZoneId): Approval {
        val name = title(title)
        if (kind == Kind.TODO) {
            require(start.isBlank() && end.isBlank())
            return Approval(name)
        }
        val formatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT)
        fun seconds(value: String): Long {
            val local = LocalDateTime.parse(value.trim(), formatter)
            require(local.year in 2000..2099) { "일정 연도는 2000~2099년이어야 합니다" }
            val offsets = zone.rules.getValidOffsets(local)
            require(offsets.size == 1) { "시간대에서 존재하지 않거나 모호한 시각입니다" }
            return local.toEpochSecond(offsets.single())
        }
        val from = seconds(start); val to = seconds(end)
        require(to > from) { "종료 시각은 시작 이후여야 합니다" }
        return Approval(name, from, to)
    }
    fun mayAttempt(status: Status, stale: Boolean, sourceExists: Boolean) =
        status == Status.PENDING && !stale && sourceExists
    fun outcome(readBack: Boolean, eventId: Long?) =
        if (readBack && eventId != null && eventId > 0) Status.CONFIRMED else Status.UNKNOWN
}

// Stock AP 1.0.7.15 notification business 0x15, types 0x21/22/23.
// Calendar cards use suggestType 1 (AP 0x107efec8). Do not interpret
// arbitrary gesture events as approvals, or infer other suggestion types.
internal object NativeScheduleSuggestion {
    const val BUSINESS = 0x15
    const val OFFER = 0x21
    const val ACTION = 0x22
    const val RESULT = 0x23
    const val CALENDAR = 1
    const val ADD = 1
    const val IGNORE = 2
    const val LIFETIME_MS = 45_000L // Host approval lifetime, not firmware display duration.
    private val uidPattern = Regex("[a-f0-9]{32}")
    data class Action(val uid: String, val command: Int)
    fun offer(uid: String, approval: FollowUpPolicy.Approval, zone: ZoneId): JSONObject {
        require(uidPattern.matches(uid))
        val from = checkNotNull(approval.start)
        val to = checkNotNull(approval.end)
        require(to > from)
        val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withZone(zone)
        return JSONObject().put("type", 1).put("suggestUID", uid).put("suggestType", CALENDAR)
            .put("title", FollowUpPolicy.title(approval.title)).put("source", "EDITH")
            .put("content", "일정 등록").put("timeRange", format.format(java.time.Instant.ofEpochSecond(from)) +
                " ~ " + format.format(java.time.Instant.ofEpochSecond(to)))
    }
    // Stock AP 1.0.7.15 (0x107f0b02 -> 0x107e8f70) removes a
    // queued suggestion by UID. This is not an active HUD dismissal ACK.
    fun withdraw(uid: String): JSONObject {
        require(uidPattern.matches(uid))
        return JSONObject().put("type", 2).put("suggestUID", uid).put("suggestType", CALENDAR)
    }
    fun parse(message: ProtocolCodec.Message): Action? {
        if (message.version != 1 || message.type != ACTION || message.audio?.isNotEmpty() == true ||
            message.mode != 0L || message.sequence != 0L) return null
        val json = runCatching { JSONObject(message.json ?: "") }.getOrNull() ?: return null
        val uid = (json.opt("suggestUID") as? String)?.takeIf(uidPattern::matches) ?: return null
        if (json.deviceInt("suggestType") != CALENDAR || (json.opt("suggestType") as? Number)?.toDouble() != CALENDAR.toDouble()) return null
        val cmd = (json.opt("cmd") as? Number)?.toDouble() ?: return null
        if (cmd != ADD.toDouble() && cmd != IGNORE.toDouble()) return null
        return Action(uid, cmd.toInt())
    }
    fun matches(expected: String, action: Action, now: Long, expiresAt: Long): Boolean =
        expected == action.uid && now < expiresAt
    // A matching expired/invalid action is not an unknown card: stock waits
    // for a type 0x23 result (AP 0x107e9a70, 0x107f2fa0). Never execute it.
    enum class Disposition { IGNORE, REJECT, ACCEPT }
    fun disposition(expected: String, action: Action, now: Long, expiresAt: Long,
                    sameLink: Boolean, ready: Boolean): Disposition = when {
        expected != action.uid || !sameLink -> Disposition.IGNORE
        !matches(expected, action, now, expiresAt) || !ready -> Disposition.REJECT
        else -> Disposition.ACCEPT
    }
    fun result(uid: String, success: Boolean): JSONObject {
        require(uidPattern.matches(uid))
        return JSONObject().put("suggestUID", uid).put("suggestType", CALENDAR).put("code", if (success) 0 else 1)
    }
}
