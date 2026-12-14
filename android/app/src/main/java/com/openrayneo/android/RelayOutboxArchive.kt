// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * What happened the last time the encrypted Agent outbox was opened.
 *
 * The outbox is one file (`agent-outbox.enc`), so it has one verdict per open. [quarantined] keeps
 * every file still under `outbox-quarantine/`, so the phone can say what was set aside even after a
 * restart; [recovered], [unreadable] and [keyUnavailable] belong to this open only.
 */
internal data class RelayOutboxRecovery(
    val quarantined: List<String> = emptyList(),
    val recovered: Boolean = false,
    val unreadable: Boolean = false,
    val keyUnavailable: Boolean = false,
    val skippedRows: Int = 0,
) {
    val needsAttention: Boolean
        get() = quarantined.isNotEmpty() || recovered || unreadable || keyUnavailable || skippedRows > 0

    /**
     * Whether saving this session would replace bytes this open could not read. The previous file is
     * the only copy of the tasks it holds, so it stays untouched and the next start tries again.
     */
    val writeBlocked: Boolean
        get() = keyUnavailable || unreadable

    /** One line for the phone screen; it never claims a task was deleted or will run again. */
    fun notice(): String = buildList {
        if (keyUnavailable)
            add("AI 작업 대기열의 암호 키가 맞지 않아 이번에는 열지 못했습니다 · 파일은 삭제하지 않았습니다")
        if (recovered) add("이전 저장본에서 AI 작업 대기열을 복구했습니다")
        if (quarantined.isNotEmpty()) {
            add("손상된 AI 작업 대기열 파일 " + quarantined.size + "개는 삭제하지 않고 격리 폴더에 보관했습니다")
            if (!recovered) add("화면에 남아 있던 작업은 다시 실행하지 않습니다 · 필요하면 다시 요청하세요")
        }
        if (unreadable) add("AI 작업 대기열을 읽지 못해 다음 시작 때 다시 시도합니다")
        if (skippedRows > 0) add("읽을 수 없는 작업 " + skippedRows + "건은 그대로 보관했습니다")
        if (writeBlocked) add("이번에는 대기열을 새로 저장하지 않습니다")
    }.joinToString(" · ")
}

/**
 * Opens `agent-outbox.enc` without letting the file decide whether the phone service starts (A11).
 *
 * The relay used to read the outbox in one expression inside its constructor: `read()` threw out of
 * the repository for a file that no longer decrypted, and a row without its fields threw out of the
 * restore loop. Either way [DshRelay] was never built, [MobileAgent] was never built, and
 * `BridgeService.onCreate` died with it — glasses link, captions, navigation and every AI path with
 * it, until the app's data was cleared. Now:
 * - the previous save (`agent-outbox.enc.bak`, the copy `android.util.AtomicFile` keeps) is tried
 *   first and the outbox comes back one save old;
 * - a file that still cannot be decoded is moved under `outbox-quarantine/` with its bytes intact;
 * - a plain I/O failure leaves the file where it is, and both reading and writing wait for the next
 *   start so the only copy of its tasks is never replaced;
 * - when the record archive reports that its key fits no file at all, the same key wrote this
 *   outbox, so nothing is moved: the fault is the key, not this file.
 */
internal class RelayOutboxArchive(
    private val folder: File,
    private val read: (String) -> JSONObject?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal class Loaded(val items: JSONArray, val recovery: RelayOutboxRecovery)

    /**
     * [keyFitsNothing] is true when the conversation archive could not open any file because the key
     * does not fit the stored data. The outbox is written with the same key from the same folder.
     */
    fun load(keyFitsNothing: () -> Boolean): Loaded = when (val first = readOutcome()) {
        is ReadOutcome.Ok -> Loaded(first.items, RelayOutboxRecovery(keptAside()))
        ReadOutcome.Absent -> Loaded(JSONArray(), RelayOutboxRecovery(keptAside(), keyUnavailable = keyFitsNothing()))
        ReadOutcome.KeyUnavailable -> Loaded(JSONArray(), RelayOutboxRecovery(keptAside(), keyUnavailable = true))
        // Listed a moment ago and now gone, or storage refused the read: leave it for the next open.
        is ReadOutcome.Retry -> Loaded(JSONArray(), RelayOutboxRecovery(keptAside(), unreadable = true))
        is ReadOutcome.Damaged -> {
            if (keyFitsNothing())
                Loaded(JSONArray(), RelayOutboxRecovery(keptAside(), keyUnavailable = true))
            // Keep the damaged bytes first, then let the previous save stand in for them.
            else if (!setAside()) Loaded(JSONArray(), RelayOutboxRecovery(keptAside(), unreadable = true))
            else when (val second = promoteThenRead()) {
                is ReadOutcome.Ok -> Loaded(second.items, RelayOutboxRecovery(keptAside(), recovered = true))
                is ReadOutcome.Absent -> Loaded(JSONArray(), RelayOutboxRecovery(keptAside()))
                else -> Loaded(JSONArray(), RelayOutboxRecovery(keptAside(), unreadable = true))
            }
        }
    }

    private fun promoteThenRead(): ReadOutcome {
        val saved = backup()
        if (!saved.exists()) return ReadOutcome.Absent
        // A surviving backup that could not be promoted is not an empty outbox.
        // Keep writes blocked so the only readable copy can be retried on the next start.
        if (!saved.renameTo(file())) return ReadOutcome.Retry
        val second = readOutcome()
        // A previous save that is damaged as well is set aside too, so neither copy is overwritten.
        if (second is ReadOutcome.Damaged) setAside()
        return second
    }

    private fun readOutcome(): ReadOutcome = try {
        val value = read(NAME)
        when {
            value == null -> if (exists()) ReadOutcome.Retry else ReadOutcome.Absent
            // A file that opens but no longer holds a task list is damage, not an empty outbox.
            else -> value.optJSONArray("items")?.let { ReadOutcome.Ok(it) }
                ?: ReadOutcome.Damaged
        }
    } catch (_: ArchiveKeyUnavailableException) { ReadOutcome.KeyUnavailable }
    catch (error: IOException) { ReadOutcome.Retry }
    catch (error: Exception) { ReadOutcome.Damaged }

    private fun exists() = file().exists() || backup().exists()

    private fun file() = File(folder, NAME + SUFFIX)

    private fun backup() = File(folder, NAME + SUFFIX + BACKUP)

    /** Moves the damaged file under `outbox-quarantine/` without touching its bytes. */
    private fun setAside(): Boolean {
        val source = file()
        if (!source.exists()) return true
        return move(source, freeName())
    }

    private fun freeName(): File {
        val directory = File(folder, QUARANTINE).apply { mkdirs() }
        val stamp = clock()
        var attempt = 1
        while (true) {
            val candidate = File(directory, "$NAME.$stamp" + if (attempt == 1) DAMAGED else "-$attempt$DAMAGED")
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

    private fun keptAside(): List<String> = File(folder, QUARANTINE).listFiles().orEmpty().map { it.name }.sorted()

    private sealed interface ReadOutcome {
        class Ok(val items: JSONArray) : ReadOutcome
        object Damaged : ReadOutcome
        object KeyUnavailable : ReadOutcome
        object Retry : ReadOutcome
        object Absent : ReadOutcome
    }

    private companion object {
        const val NAME = "agent-outbox"
        const val SUFFIX = ".enc"
        const val BACKUP = ".bak"
        const val QUARANTINE = "outbox-quarantine"
        const val DAMAGED = ".damaged"
    }
}

/**
 * Turns the rows of the outbox file into task rows without letting one of them take the relay down.
 *
 * A row is used only when it carries the fields a task is made of. Anything else — a row without an
 * id or its text, a value that is not an object, a second row with an id already seen — is counted,
 * kept in [carried] and written back unchanged, so the bytes stay and a later build can still read
 * them; nothing is deleted and nothing is executed.
 */
internal object RelayOutboxRestore {
    class Restored(val rows: List<JSONObject>, val carried: List<Any>, val skipped: Int)

    fun rows(items: JSONArray): Restored {
        val rows = mutableListOf<JSONObject>()
        val carried = mutableListOf<Any>()
        val seen = mutableSetOf<String>()
        var skipped = 0
        for (index in 0 until items.length()) {
            val element = items.opt(index)
            val row = element as? JSONObject
            if (row == null || !usable(row) || !seen.add(row.getString("id"))) {
                skipped++
                carried += element ?: JSONObject.NULL
            } else rows += row
        }
        return Restored(rows, carried, skipped)
    }

    private fun usable(row: JSONObject): Boolean =
        row.opt("id") is String && row.optString("id").isNotBlank() &&
            row.opt("text") is String && row.opt("context") is String
}
