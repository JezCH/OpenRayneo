// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Explicitly selected system calendars; phone data never leaves the local glasses link. */
internal class PhoneCalendarSync(private val context: Context) {
    data class Source(val id: Long, val label: String, val account: String)
    private data class Occurrence(val key: String, val title: String, val start: Long, val end: Long)
    private data class OccurrenceSnapshot(val rows: List<Occurrence>, val fallback: Boolean = false)
    private data class Owned(val key: String, val id: Long, val signatures: Set<String>)

    private val prefs = context.getSharedPreferences("phone-calendar-sync", Context.MODE_PRIVATE)
    val revision = AtomicLong()
    private var observing = false
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { revision.incrementAndGet() }
    }
    fun allowed() = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    fun selected(device: String): Set<Long> =
        prefs.getStringSet("selected:$device", emptySet()).orEmpty().map { it.toLong() }.toSet()
    fun enabled(device: String) = prefs.getBoolean("enabled:$device", false)
    fun configure(device: String, selected: Set<Long>, enabled: Boolean) {
        require(!enabled || allowed() && selected.isNotEmpty())
        check(prefs.edit().putStringSet("selected:$device", selected.map { it.toString() }.toSet())
            .putBoolean("enabled:$device", enabled).commit()) { "일정 동기화 설정 저장 실패" }
        revision.incrementAndGet()
        observe(enabled)
    }
    @Synchronized fun observe(enable: Boolean) {
        val wanted = enable && allowed()
        if (wanted == observing) return
        if (wanted) {
            context.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, observer)
            observing = true
            revision.incrementAndGet()
        } else {
            context.contentResolver.unregisterContentObserver(observer)
            observing = false
        }
    }
    fun sources(): List<Source> {
        check(allowed()) { "휴대폰 일정 읽기 권한이 필요합니다" }
        // Use the platform provider, not an account-specific API or cloud token.
        val projection = arrayOf("_id", CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.ACCOUNT_NAME)
        return checkNotNull(context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI,
            projection, null, null, null)) { "휴대폰 캘린더 목록을 읽지 못했습니다" }.use { rows ->
            buildList {
                while (rows.moveToNext()) add(Source(rows.getLong(0), rows.getString(1).orEmpty().ifBlank { "캘린더" },
                    rows.getString(2).orEmpty()))
            }
        }
    }

    private fun occurrences(selection: Set<Long>, day: LocalDate, zone: ZoneId): OccurrenceSnapshot {
        check(allowed() && selection.isNotEmpty()) { "읽기 권한과 동기화할 캘린더가 필요합니다" }
        check(sources().map { it.id }.containsAll(selection)) { "선택한 캘린더를 다시 확인하세요 · 기존 안경 일정 유지" }
        val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = day.plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
        // All-day provider instances are UTC dates, not instants at local midnight.
        // Widen the query, convert their dates, then clip the local seven-day window.
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, start - 86_400_000L)
            ContentUris.appendId(this, end + 86_400_000L)
        }.build()
        val projection = arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END, CalendarContract.Events.TITLE, CalendarContract.Events.ALL_DAY,
            CalendarContract.Events.CALENDAR_ID, CalendarContract.Events.STATUS)
        val ids = selection.sorted()
        val where = CalendarContract.Events.CALENDAR_ID + " IN (" + ids.joinToString(",") { "?" } + ")"
        val rows = checkNotNull(context.contentResolver.query(uri, projection, where,
            ids.map { it.toString() }.toTypedArray(), CalendarContract.Instances.BEGIN + " ASC")) {
            "휴대폰 일정 조회 실패 · 기존 안경 일정 유지"
        }
        fun occurrence(calendar: Long, event: Long, title: String?, originalStart: Long,
                       originalEnd: Long, allDay: Boolean): Occurrence? {
            fun local(millis: Long): Long = if (allDay)
                Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                    .atStartOfDay(zone).toInstant().toEpochMilli() else millis
            val from = local(originalStart)
            val to = local(originalEnd)
            if (to <= from || from >= end || to <= start) return null
            return Occurrence("$calendar:$event:$originalStart",
                title.orEmpty().ifBlank { "제목 없는 일정" }, from / 1000, to / 1000)
        }
        fun ordered(items: List<Occurrence>) =
            items.distinctBy { it.key }.sortedWith(compareBy({ it.start }, { it.key }))
        val instances = rows.use {
            val empty = it.count == 0
            empty to buildList {
                while (it.moveToNext()) {
                    if (it.getInt(6) == CalendarContract.Events.STATUS_CANCELED) continue
                    occurrence(it.getLong(5), it.getLong(0), it.getString(3), it.getLong(1),
                        it.getLong(2), it.getInt(4) != 0)?.let(::add)
                }
            }
        }
        if (!instances.first) return OccurrenceSnapshot(ordered(instances.second))

        // Stock 1.1.0 jn0/t.u (0x565920) queries Events if Instances is empty.
        // Raw rows are not expanded recurring instances. Import only explicit,
        // non-recurring intervals, and never delete owned rows based on this
        // potentially incomplete fallback snapshot.
        val rawProjection = arrayOf("_id", CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND, CalendarContract.Events.TITLE,
            CalendarContract.Events.ALL_DAY, CalendarContract.Events.CALENDAR_ID, CalendarContract.Events.STATUS, CalendarContract.Events.RRULE,
            CalendarContract.Events.RDATE, CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.EXRULE, CalendarContract.Events.EXDATE,
            CalendarContract.Events.DURATION)
        val low = start - 86_400_000L
        val high = end + 86_400_000L
        // A recurring master may start before the query window and have no DTEND.
        // Its presence makes an empty Instances result ambiguous, not proof of deletion,
        // unless its RRULE UNTIL is provably before the widened window (#726 P3).
        val rawWhere = "$where AND ${CalendarContract.Events.DELETED} = 0 AND " +
            "((${CalendarContract.Events.DTEND} > 0 AND ${CalendarContract.Events.DTSTART} < ? AND ${CalendarContract.Events.DTEND} > ?) OR " +
            "((${CalendarContract.Events.DTEND} IS NULL OR ${CalendarContract.Events.DTEND} = 0) AND ${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} < ?) OR " +
            "(${CalendarContract.Events.DTSTART} < ? AND " +
            "((${CalendarContract.Events.RRULE} IS NOT NULL AND ${CalendarContract.Events.RRULE} <> '') OR " +
            "(${CalendarContract.Events.RDATE} IS NOT NULL AND ${CalendarContract.Events.RDATE} <> ''))))"
        val rawArgs = (ids.map { it.toString() } + listOf(high, low, low, high, high).map { it.toString() }).toTypedArray()
        val fallback = checkNotNull(context.contentResolver.query(CalendarContract.Events.CONTENT_URI, rawProjection,
            rawWhere, rawArgs, "${CalendarContract.Events.DTSTART} ASC")) {
            "휴대폰 일정 보완 조회 실패 · 기존 안경 일정 유지"
        }
        return fallback.use {
            var ambiguous = false
            val items = buildList {
                while (it.moveToNext()) {
                    // Any returned row keeps the fallback ambiguous (existing schedules
                    // preserved) except a non-canceled recurring master whose final
                    // possible occurrence end is provably before the widened window:
                    // it cannot produce an instance here, so it must not block
                    // deletion propagation forever (#726 P3).
                    if (it.getInt(6) != CalendarContract.Events.STATUS_CANCELED &&
                        !recurringMasterExpiredBefore(it.getString(7), it.getString(8), it.getString(12),
                            it.getLong(1), it.getLong(2), low)) ambiguous = true
                    if (it.getInt(6) == CalendarContract.Events.STATUS_CANCELED || it.isNull(2) ||
                        !it.getString(7).isNullOrBlank() || !it.getString(8).isNullOrBlank() ||
                        !it.isNull(9) || !it.getString(10).isNullOrBlank() ||
                        !it.getString(11).isNullOrBlank()) continue
                    val calendar = it.getLong(5)
                    if (calendar !in selection) continue
                    occurrence(calendar, it.getLong(0), it.getString(3), it.getLong(1),
                        it.getLong(2), it.getInt(4) != 0)?.let(::add)
                }
            }
            OccurrenceSnapshot(ordered(items), fallback = ambiguous)
        }
    }
    private fun ledger(device: String): List<Owned> =
        JSONArray(prefs.getString("ledger:$device", "[]")).objects().map { row ->
            val hashes = row.getJSONArray("signatures")
            Owned(row.getString("key"), row.getLong("id"), (0 until hashes.length()).map { hashes.getString(it) }.toSet())
        }
    // Only the current, fully matching row may be locked. An ID alone can be
    // reused by firmware or retained after a manual edit while sync was off.
    fun managedIds(device: String, rows: List<JSONObject>): Set<Long> {
        if (!enabled(device) || !allowed()) return emptySet()
        val claims = ledger(device).groupBy { it.id }.mapValues { (_, entries) ->
            entries.flatMap { it.signatures }.toSet()
        }
        return matchingManagedIds(claims, rows)
    }
    private fun save(device: String, rows: List<Owned>) {
        val value = JSONArray(rows.map { JSONObject().put("key", it.key).put("id", it.id)
            .put("signatures", JSONArray(it.signatures.toList())) })
        check(prefs.edit().putString("ledger:$device", value.toString()).commit()) { "일정 동기화 장부 저장 실패" }
    }
    companion object {
        private fun values(row: JSONObject): List<Any> =
            listOf(row.getString("title"), row.getLong("startTime"), row.getLong("endTime"))
        // A device row carrying a claimed ID but missing fingerprint fields
        // must not fail list reads: signature() returned a throw there, so
        // managedIds()/synchronize() aborted instead of simply not locking
        // that row (#634 review P3). Null means "not fingerprintable":
        // never in a claim hash set, so the row stays foreign/preserved.
        private fun valuesOrNull(row: JSONObject): List<Any>? = try {
            values(row)
        } catch (_: Exception) {
            null
        }
        private fun eventIdOrNull(row: JSONObject): Long? = try {
            row.getLong("eventID")
        } catch (_: Exception) {
            null
        }
        fun signature(row: JSONObject): String? {
            val created = row.optLong("createTime", -1).takeIf { it > 0 } ?: return null
            val normalized = if (created > 100_000_000_000L) created / 1000 else created
            val eventId = eventIdOrNull(row) ?: return null
            val data = JSONArray(listOf(eventId, normalized) + (valuesOrNull(row) ?: return null)).toString()
            return MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        fun matchingManagedIds(claims: Map<Long, Set<String>>, rows: List<JSONObject>): Set<Long> =
            rows.mapNotNull { row ->
                val id = eventIdOrNull(row) ?: return@mapNotNull null
                val hashes = claims[id] ?: return@mapNotNull null
                id.takeIf { signature(row) in hashes }
            }.toSet()
        // Rows whose eventID is missing/unparseable stay foreign and enter
        // no used-ID set: raw getLong("eventID") threw there and aborted
        // the whole sync (#748 review P3). Every parseable ID, owned or
        // foreign, is used so a newly allocated ID cannot collide.
        fun foreignAndUsedIds(actual: List<JSONObject>, ownIds: Set<Long>): Pair<List<JSONObject>, MutableSet<Long>> {
            val used = mutableSetOf<Long>()
            val foreign = actual.filter { row ->
                val id = eventIdOrNull(row)
                if (id != null) used.add(id)
                id == null || id !in ownIds
            }
            return foreign to used
        }
        // Read-back confirmation. Complete rows match on ID + fields, and
        // owned rows additionally on signature. Incomplete rows cannot be
        // field-compared: valuesOrNull null == null used to confirm any
        // changed row spuriously, so only an exactly preserved row counts
        // and everything else stays unconfirmed (#748 review P3).
        // Android org.json has no JSONObject.similar(), so exact
        // preservation is a manual deep comparison over keys/values.
        fun readBackConfirmed(outgoing: List<JSONObject>, observed: List<JSONObject>, ownedIds: Set<Long>): Boolean {
            if (observed.size != outgoing.size) return false
            // Match as a multiset: each observed row can confirm only one
            // outgoing row. The previous all{any} let one preserved copy
            // satisfy both sides when duplicate identical outgoing rows
            // were sent and only one copy changed at the same observed
            // size (#751 review P3). Per-row predicates are unchanged.
            val used = BooleanArray(observed.size)
            return outgoing.all { expected ->
                val expectedId = eventIdOrNull(expected)
                val expectedValues = valuesOrNull(expected)
                val matchIndex = observed.indices.firstOrNull { index ->
                    !used[index] && (if (expectedId == null || expectedValues == null) {
                        jsonValueEquals(observed[index], expected)
                    } else {
                        eventIdOrNull(observed[index]) == expectedId &&
                            valuesOrNull(observed[index]) == expectedValues &&
                            (expectedId !in ownedIds || signature(observed[index]) == signature(expected))
                    })
                }
                if (matchIndex == null) false else {
                    used[matchIndex] = true
                    true
                }
            }
        }
        // Pre-send unchanged shortcut in synchronize(): compare actual and
        // outgoing rows as a multiset, not a set. The set comparison let a
        // duplicate identical owned row on the device (e.g. a double-apply
        // of an uncertain write) collapse away, so sync reported the rows
        // unchanged and never sent the outgoing list that would remove the
        // duplicate -- the same duplicate-row family #753 closed in
        // readBackConfirmed, here in the shortcut that path never reaches.
        // Row equality is exact deep JSON equality: toString() keyed the
        // old counts, so a device returning keys in a different order
        // missed the shortcut and resent an identical list (#754 review
        // P3, fail-safe but wasteful). Deep equality is an equivalence,
        // so consuming each actual row once is exact multiset matching.
        fun sameRowMultiset(actual: List<JSONObject>, outgoing: List<JSONObject>): Boolean {
            if (actual.size != outgoing.size) return false
            val used = BooleanArray(actual.size)
            return outgoing.all { expected ->
                val matchIndex = actual.indices.firstOrNull { index ->
                    !used[index] && jsonValueEquals(actual[index], expected)
                }
                if (matchIndex == null) false else {
                    used[matchIndex] = true
                    true
                }
            }
        }
        private fun jsonValueEquals(a: Any?, b: Any?): Boolean = when {
            a is JSONObject && b is JSONObject -> {
                if (a.length() != b.length()) false else {
                    val keys = mutableSetOf<String>()
                    val it = a.keys()
                    while (it.hasNext()) keys.add(it.next())
                    keys.all { key -> b.has(key) && jsonValueEquals(a.get(key), b.get(key)) }
                }
            }
            a is JSONArray && b is JSONArray ->
                a.length() == b.length() && (0 until a.length()).all { i -> jsonValueEquals(a.get(i), b.get(i)) }
            a is Number && b is Number -> jsonNumberEquals(a, b)
            else -> a == b
        }
        // Numbers compare by value, not notation: a device returning 7.0
        // or 1.7966E12 where the outgoing row has 7 / 1796600000000 is the
        // same row, and the old toString() comparison missed the unchanged
        // shortcut (and incomplete-row exact preservation) on every sync
        // (#755 review P3). BigDecimal.compareTo ignores scale, so value
        // equality stays an equivalence and greedy multiset matching stays
        // exact; values BigDecimal cannot parse (NaN/Infinity spellings)
        // fall back to the old toString() comparison. Type-sensitive
        // branches above/below are unchanged: "7" != 7, true != 1.
        private fun jsonNumberEquals(a: Number, b: Number): Boolean = try {
            BigDecimal(a.toString()).compareTo(BigDecimal(b.toString())) == 0
        } catch (_: Exception) {
            a.toString() == b.toString()
        }
        /**
         * True only when the final possible occurrence end is provably before
         * the widened window [lowMs]. UNTIL bounds recurrence starts, not
         * occurrence ends, so expiry also needs a trustworthy duration bound
         * (Events.DURATION and/or a valid DTEND-DTSTART range). A present but
         * unparseable or negative duration, a missing bound, an RDATE, or a
         * malformed or conflicting RRULE (empty or duplicate keys, COUNT together with
         * UNTIL, strict date violations such as Feb 30) all return false,
         * keeping the conservative fallback (#726 P3, PR #743 P2 correction).
         * The latest plausible UNTIL reading (UTC, floating, or date-only),
         * raised to DTSTART when DTSTART is later, plus the duration bound
         * plus a two-day zone/DST margin must still
         * end before [lowMs].
         */
        fun recurringMasterExpiredBefore(
            rrule: String?, rdate: String?, duration: String?,
            dtStartMs: Long, dtEndMs: Long, lowMs: Long
        ): Boolean {
            if (rrule.isNullOrBlank() || !rdate.isNullOrBlank()) return false
            var until: String? = null
            var hasCount = false
            val keys = HashSet<String>()
            for (part in rrule.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0 || eq == part.length - 1) return false
                val key = part.substring(0, eq).trim().uppercase(Locale.ROOT)
                if (key.isEmpty()) return false
                if (!keys.add(key)) return false
                when (key) {
                    "UNTIL" -> until = part.substring(eq + 1).trim()
                    "COUNT" -> hasCount = true
                }
            }
            if (until.isNullOrEmpty() || hasCount) return false
            val boundMs = durationBoundMs(duration, dtStartMs, dtEndMs) ?: return false
            val latestStartMs = try {
                parseUntilLatestMs(until)
            } catch (_: Exception) {
                return false
            } ?: return false
            // DTSTART itself is the first occurrence, so a contradictory
            // DTSTART after UNTIL cannot be expired on UNTIL alone: the
            // last-start upper bound is the later of the two.
            val effectiveStartMs = maxOf(latestStartMs, dtStartMs)
            return try {
                Math.addExact(Math.addExact(effectiveStartMs, boundMs), 2 * 86_400_000L) < lowMs
            } catch (_: ArithmeticException) {
                false
            }
        }
        private fun parseUntilLatestMs(until: String): Long? = when {
            Regex("""\d{8}T\d{6}Z?""").matches(until) -> LocalDateTime.parse(
                until.removeSuffix("Z"),
                DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss").withResolverStyle(ResolverStyle.STRICT)
            ).toInstant(ZoneOffset.UTC).toEpochMilli()
            Regex("""\d{8}""").matches(until) -> LocalDate.parse(
                until,
                DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT)
            ).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            else -> null
        }
        private fun durationBoundMs(duration: String?, dtStartMs: Long, dtEndMs: Long): Long? {
            // A present but unparseable duration proves nothing, even beside a
            // valid DTEND range: the row's own duration statement is untrusted.
            val parsed = if (duration.isNullOrBlank()) null else parseDurationMs(duration.trim()) ?: return null
            val range = if (dtStartMs > 0 && dtEndMs >= dtStartMs) dtEndMs - dtStartMs else null
            return when {
                parsed != null && range != null -> maxOf(parsed, range)
                else -> parsed ?: range
            }
        }
        private fun parseDurationMs(value: String): Long? {
            if (value.startsWith("-")) return null
            val match = Regex("""\+?P(?:(\d+)W|(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?)""")
                .matchEntire(value) ?: return null
            val weeks = match.groupValues[1]
            val days = match.groupValues[2]
            val hours = match.groupValues[3]
            val minutes = match.groupValues[4]
            val seconds = match.groupValues[5]
            if (weeks.isEmpty() && days.isEmpty() && hours.isEmpty() && minutes.isEmpty() && seconds.isEmpty()) return null
            if (value.contains('T') && hours.isEmpty() && minutes.isEmpty() && seconds.isEmpty()) return null
            fun num(text: String): Long = if (text.isEmpty()) 0L else text.toLong()
            return try {
                var total = 0L
                total = Math.addExact(total, Math.multiplyExact(num(weeks), 604_800_000L))
                total = Math.addExact(total, Math.multiplyExact(num(days), 86_400_000L))
                total = Math.addExact(total, Math.multiplyExact(num(hours), 3_600_000L))
                total = Math.addExact(total, Math.multiplyExact(num(minutes), 60_000L))
                total = Math.addExact(total, Math.multiplyExact(num(seconds), 1_000L))
                total
            } catch (_: ArithmeticException) {
                null
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
    private fun owns(entry: Owned, row: JSONObject): Boolean =
        row.optLong("eventID", -1) == entry.id && signature(row) in entry.signatures

    /** Read first. Reconcile only demonstrably owned rows; never claim pre-existing matching rows.
     * Before sending, retain both old/new fingerprints so an uncertain write is reconciled by
     * the next explicit sync or provider change/reconnection, not blindly replayed. */
    fun synchronize(device: String, selection: Set<Long>, day: LocalDate, zone: ZoneId,
                    read: () -> List<JSONObject>, send: (JSONObject) -> Unit,
                    stillAllowed: () -> Boolean): JSONObject {
        check(stillAllowed())
        val snapshot = occurrences(selection, day, zone)
        val wanted = snapshot.rows
        check(stillAllowed())
        val actual = read()
        val old = ledger(device)
        val recognized = old.mapNotNull { e -> actual.firstOrNull { owns(e, it) }?.let { e to it } }
        val ownIds = recognized.map { it.first.id }.toSet()
        val (foreign, used) = foreignAndUsedIds(actual, ownIds)
        val outgoing = foreign.toMutableList()
        val next = mutableListOf<Owned>()
        if (snapshot.fallback) {
            // A proven ordinary event can move in time (the occurrence key
            // changes). Replace its old owned occurrence, not unrelated rows.
            val wantedEvents = wanted.map { it.key.substringBeforeLast(':') }.toSet()
            for ((entry, row) in recognized) {
                if (entry.key.substringBeforeLast(':') in wantedEvents) continue
                outgoing.add(row)
                next.add(entry.copy(signatures = setOf(checkNotNull(signature(row)))))
            }
        }
        val countMessage = if (snapshot.fallback)
            "휴대폰 일정 ${wanted.size}건 보완 조회 · 미확인 기존 일정 유지"
        else "휴대폰 일정 ${wanted.size}건 동기화"
        var id = System.currentTimeMillis()
        val now = id
        for (item in wanted) {
            val fields = listOf(item.title, item.start, item.end)
            if (outgoing.any { valuesOrNull(it) == fields }) continue
            val prior = recognized.firstOrNull { it.first.key == item.key }
            val row = if (prior != null && values(prior.second) == fields &&
                prior.second.optInt("localTimeOffset") == zone.rules.getOffset(Instant.ofEpochSecond(item.start)).totalSeconds &&
                prior.second.optBoolean("isTomorrowSchedule") == (Instant.ofEpochSecond(item.start).atZone(zone).toLocalDate() == day.plusDays(1)))
                prior.second
            else {
                val nextId = prior?.first?.id ?: run {
                    while (id in used) id++
                    id.also { used.add(it); id++ }
                }
                JSONObject().put("eventType", 0).put("eventID", nextId).put("status", 0).put("eventSource", 0)
                    .put("createTime", prior?.second?.getLong("createTime") ?: now)
                    .put("title", item.title).put("startTime", item.start).put("endTime", item.end)
                    .put("localTimeOffset", zone.rules.getOffset(Instant.ofEpochSecond(item.start)).totalSeconds)
                    .put("isTomorrowSchedule", Instant.ofEpochSecond(item.start).atZone(zone).toLocalDate() == day.plusDays(1))
                    .put("lastModifiedTime", now)
            }
            outgoing.add(row)
            next.add(Owned(item.key, checkNotNull(eventIdOrNull(row)), setOf(checkNotNull(signature(row)))))
        }
        check(stillAllowed())
        // The unchanged shortcut needs no transmission, so it precedes the
        // 65,000-byte send-size gate below: a device list already holding
        // these exact rows (e.g. many manually created foreign rows) must
        // report "unchanged" instead of failing a send that will not happen.
        if (sameRowMultiset(actual, outgoing)) {
            save(device, next)
            return JSONObject().put("readBack", true).put("message", "$countMessage · 기존 안경 일정 유지")
        }
        val body = JSONObject().put("scheduleTotal", outgoing.size).put("isLastBatch", true)
            .put("eventList", JSONArray(outgoing))
        check(body.toString().toByteArray(Charsets.UTF_8).size <= 65_000) {
            "안경 일정 전송 한도 초과 · 동기화할 캘린더를 줄이세요"
        }
        val pending = (recognized.map { it.first } + next).groupBy { it.id }.values.map { entries ->
            entries.last().copy(signatures = entries.flatMap { it.signatures }.toSet())
        }
        save(device, pending)
        check(stillAllowed())
        send(body)
        val observed = read()
        check(stillAllowed())
        val confirmed = readBackConfirmed(outgoing, observed, next.map { it.id }.toSet())
        if (confirmed) save(device, next)
        return JSONObject().put("readBack", confirmed).put("message", if (confirmed)
            "$countMessage · 안경 목록 재조회 확인" else
            "일정 전송 결과 미확인 · 다시 동기화하기 전 안경 목록을 확인하세요")
    }
}
