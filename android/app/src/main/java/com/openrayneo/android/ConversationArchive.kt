// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.io.File
import java.io.IOException

/** A missing/unusable archive key is not evidence of damaged ciphertext. */
internal class ArchiveKeyUnavailableException(cause: Throwable? = null) :
    IOException("기존 기록 암호화 키를 확인할 수 없습니다 · 원본 파일 보존", cause)

/**
 * What happened to the encrypted archive while it was opened.
 *
 * [quarantined] lists every file still kept under `quarantine/`, so the phone can say what was set
 * aside even after a restart. [recovered] and [unreadable] belong to this open only.
 */
internal data class ConversationRecovery(
    val quarantined: List<String> = emptyList(),
    val recovered: List<String> = emptyList(),
    val unreadable: List<String> = emptyList(),
    val keyUnavailable: Boolean = false,
) {
    val needsAttention: Boolean
        get() = quarantined.isNotEmpty() || recovered.isNotEmpty() || unreadable.isNotEmpty() || keyUnavailable

    /** One line for the phone screen; it never claims a file was deleted. */
    fun notice(): String = buildList {
        if (keyUnavailable) add("기록 암호 키가 맞지 않아 이번에는 기록을 열지 못했습니다 · 파일은 삭제하지 않았습니다")
        if (recovered.isNotEmpty()) add("${recovered.size}개는 이전 저장본에서 복구했습니다")
        if (quarantined.isNotEmpty()) add("손상된 파일 ${quarantined.size}개는 삭제하지 않고 격리 폴더에 보관 중입니다")
        if (unreadable.isNotEmpty()) add("${unreadable.size}개는 읽지 못해 다음 시작 때 다시 시도합니다")
    }.joinToString(" · ")
}

/**
 * Opens the conversation folder one file at a time (A11).
 *
 * The archive used to load every encrypted file in one expression, so a single file that failed to
 * decrypt or no longer fit [ConversationRecord] threw out of the repository constructor and took the
 * bridge service down with it. Now each file is settled on its own:
 * - the previous save (`*.enc.bak`, the copy `android.util.AtomicFile` keeps) is tried first and the
 *   record comes back one save old;
 * - a file that still cannot be decoded or parsed is moved into `quarantine/` with its bytes intact;
 * - a plain I/O failure leaves the file where it is and the next open retries it;
 * - when every record file fails together the key or the format is wrong, not those files, so nothing
 *   is moved and the phone reports the key problem instead of pretending the records are damaged.
 */
internal class ConversationArchive(
    private val folder: File,
    private val read: (String) -> JSONObject?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal class Loaded(
        val people: List<VoicePerson>?,
        val records: List<ConversationRecord>,
        val recovery: ConversationRecovery,
    )

    fun load(parsePeople: (JSONObject) -> List<VoicePerson>, parseRecord: (JSONObject) -> ConversationRecord): Loaded {
        val sessions = sessionNames()
        val firstPeople = readOutcome("people", parsePeople)
        val firstRecords = sessions.map { it to readOutcome(it, parseRecord) }
        // A definite key lookup failure applies even to a single record or
        // people-only archive. Do not move or promote any unread ciphertext.
        if (firstPeople is ReadOutcome.KeyUnavailable || firstRecords.any { it.second is ReadOutcome.KeyUnavailable })
            return Loaded(null, emptyList(), ConversationRecovery(keyUnavailable = true, quarantined = keptAside()))
        val damagedRecords = firstRecords.count { it.second is ReadOutcome.Damaged }
        // The same key and the same writer produced people and every session, so a uniform failure
        // across more than one record points at the key, not at those files.
        if (damagedRecords >= 2 && damagedRecords == sessions.size && firstPeople !is ReadOutcome.Ok)
            return Loaded(null, emptyList(), ConversationRecovery(keyUnavailable = true, quarantined = keptAside()))

        val recovered = mutableListOf<String>()
        val unreadable = mutableListOf<String>()
        val records = mutableListOf<ConversationRecord>()
        val people = settle("people", firstPeople, parsePeople, recovered, unreadable)
        firstRecords.forEach { (name, first) ->
            settle(name, first, parseRecord, recovered, unreadable)?.let { records += it }
        }
        return Loaded(people, records,
            ConversationRecovery(keptAside(), recovered, unreadable))
    }

    /** Returns the decoded value, or records why this file could not be used. */
    private fun <T> settle(name: String, first: ReadOutcome<T>, parse: (JSONObject) -> T,
                           recovered: MutableList<String>, unreadable: MutableList<String>): T? = when (first) {
        is ReadOutcome.Ok -> first.value
        ReadOutcome.Absent -> null
        is ReadOutcome.Retry, ReadOutcome.KeyUnavailable -> { unreadable += name; null }
        is ReadOutcome.Damaged -> {
            // Keep the damaged bytes first, then let the previous save stand in for them.
            if (!setAside(name)) { unreadable += name; null }
            else if (!promoteBackup(name)) null
            else when (val second = readOutcome(name, parse)) {
                is ReadOutcome.Ok -> { recovered += name; second.value }
                is ReadOutcome.Damaged -> { setAside(name); null }
                else -> { unreadable += name; null }
            }
        }
    }

    private fun <T> readOutcome(name: String, parse: (JSONObject) -> T): ReadOutcome<T> = try {
        val value = read(name)
        when {
            value != null -> try { ReadOutcome.Ok(parse(value)) } catch (error: Exception) { ReadOutcome.Damaged(reason(error)) }
            // Listed a moment ago and now gone: leave the name alone rather than report it as damaged.
            exists(name) -> ReadOutcome.Retry("파일을 읽지 못함")
            else -> ReadOutcome.Absent
        }
    } catch (_: ArchiveKeyUnavailableException) { ReadOutcome.KeyUnavailable }
    catch (error: IOException) { ReadOutcome.Retry(reason(error)) }
    catch (error: Exception) { ReadOutcome.Damaged(reason(error)) }

    private fun reason(error: Exception) = error.message ?: error.javaClass.simpleName

    private fun sessionNames(): List<String> = folder.listFiles().orEmpty().map { it.name }
        .filter { it.startsWith("session-") && (it.endsWith(SUFFIX) || it.endsWith(SUFFIX + BACKUP)) }
        .map { it.removeSuffix(BACKUP).removeSuffix(SUFFIX) }.distinct().sorted()

    private fun exists(name: String) = file(name).exists() || backup(name).exists()

    private fun file(name: String) = File(folder, name + SUFFIX)

    private fun backup(name: String) = File(folder, name + SUFFIX + BACKUP)

    /** Moves the damaged file under `quarantine/` without touching its bytes. */
    private fun setAside(name: String): Boolean {
        val source = file(name)
        if (!source.exists()) return true
        return move(source, freeName(name))
    }

    private fun freeName(name: String): File {
        val directory = File(folder, QUARANTINE).apply { mkdirs() }
        val stamp = clock()
        var attempt = 1
        while (true) {
            val candidate = File(directory, "$name.$stamp" + if (attempt == 1) DAMAGED else "-$attempt$DAMAGED")
            if (!candidate.exists()) return candidate
            attempt++
        }
    }

    private fun move(source: File, target: File): Boolean {
        if (source.renameTo(target)) return true
        return runCatching {
            source.copyTo(target, overwrite = false)
            target.length() == source.length() && source.delete()
        }.getOrDefault(false)
    }

    /** Puts the previous save in place of the file that was just set aside. */
    private fun promoteBackup(name: String): Boolean {
        val saved = backup(name)
        return saved.exists() && saved.renameTo(file(name))
    }

    private fun keptAside(): List<String> = File(folder, QUARANTINE).listFiles().orEmpty().map { it.name }.sorted()

    private sealed interface ReadOutcome<out T> {
        class Ok<T>(val value: T) : ReadOutcome<T>
        class Damaged(val reason: String) : ReadOutcome<Nothing>
        class Retry(val reason: String) : ReadOutcome<Nothing>
        object KeyUnavailable : ReadOutcome<Nothing>
        object Absent : ReadOutcome<Nothing>
    }

    private companion object {
        const val SUFFIX = ".enc"
        const val BACKUP = ".bak"
        const val QUARANTINE = "quarantine"
        const val DAMAGED = ".damaged"
    }
}
