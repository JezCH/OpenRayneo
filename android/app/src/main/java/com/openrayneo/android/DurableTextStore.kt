// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A durable home for one small piece of app state, written whole (roadmap G1-A2, B4).
 *
 * Two users today: the free-model budget ledger in [FreeModelAdmission] and the task receipts in
 * [TaskReceiptBook]. A store never decides anything: it hands back the last payload and accepts a
 * whole new one. Corruption and write failures are reported as exceptions so the policy can fail
 * closed instead of silently starting from zero - a fresh free bucket, or a task that already ran
 * looking new.
 */
internal interface DurableTextStore {
    /** Last stored payload, or null when nothing was ever stored. Throws when it cannot be read. */
    fun read(): String?

    /** Replaces the stored payload. Throws when the new payload did not land. */
    fun write(payload: String)

    /** The in-memory policy keeps today's shape when no durable home has been chosen yet. */
    object None : DurableTextStore {
        override fun read(): String? = null
        override fun write(payload: String) = Unit
    }
}

/**
 * One small file in the app's private storage, replaced atomically.
 *
 * A crash or power loss leaves either the previous ledger or the new one, never a half-written
 * file: the payload is written to a sibling temp file, flushed to disk, then renamed over the
 * ledger. Android's data directory is a single filesystem, so the rename is atomic there; if a
 * platform refuses an atomic move the plain rename is still a single directory operation.
 */
internal class FileDurableTextStore(private val file: File) : DurableTextStore {
    override fun read(): String? = if (file.isFile) file.readText(Charsets.UTF_8) else null

    override fun write(payload: String) {
        val directory = file.parentFile ?: throw IOException("예산 장부 경로에 폴더가 없습니다")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
            throw IOException("예산 장부 폴더를 만들 수 없습니다")
        val temp = File(directory, file.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(payload.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        try {
            Files.move(temp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (refused: AtomicMoveNotSupportedException) {
            if (!temp.renameTo(file)) throw IOException("예산 장부를 교체하지 못했습니다")
        }
    }
}

/**
 * Text form of the free budget ledger. Deliberately line based and strict: every line is either a
 * known field or the whole payload is rejected, so a truncated or edited file can never be read
 * as "no spend yet". Nothing here holds a key, a conversation, a URL with credentials or a person:
 * only an opaque provider id, timestamps, token counts, request counts, a request-per-day number a
 * provider's own header stated, and the fixed failure codes.
 */
internal object FreeBudgetLedgerCodec {
    const val HEADER = "openrayneo-free-budget/1"
    const val MAX_CHARGES = 4_096
    const val MAX_PROVIDERS = 64
    private const val MAX_TOKENS = 100_000_000
    /**
     * A key is now a quota scope (`provider`, `provider/model` or `provider#group`), so it carries
     * a model id too. Widening the limit keeps a payload written by an earlier build readable.
     */
    private const val MAX_PROVIDER_LENGTH = 196
    /** The fixed states a model can be closed on. Only these three may be written. */
    private val INELIGIBLE = setOf("auth", "payment", "retired")

    /** One reserved or settled request inside a provider's sliding day window. */
    data class Record(val at: Long, val tokens: Int, val requests: Int)

    /**
     * [dailyLimit] is the request-per-day number a provider's own reply header published below the
     * sheet, per quota scope. It is empty for a payload written before this field existed, so an
     * older ledger decodes exactly as it did and no `daily=` line is written for it.
     */
    data class State(
        val writtenAt: Long,
        val records: Map<String, List<Record>>,
        val coolingUntil: Map<String, Long>,
        val inputCeiling: Map<String, Int>,
        val ineligible: Map<String, String>,
        val usageUnknown: Map<String, Int>,
        val dailyLimit: Map<String, Int> = emptyMap()
    )

    fun encode(state: State): String = buildString {
        append(HEADER).append('\n')
        append("written=").append(state.writtenAt).append('\n')
        for ((provider, rows) in state.records) {
            require(validProvider(provider))
            for (row in rows) {
                append("charge=").append(provider).append(',')
                    .append(row.at).append(',').append(row.tokens).append(',').append(row.requests).append('\n')
            }
        }
        for ((provider, until) in state.coolingUntil) {
            require(validProvider(provider))
            append("cool=").append(provider).append(',').append(until).append('\n')
        }
        for ((provider, ceiling) in state.inputCeiling) {
            require(validProvider(provider))
            append("ceiling=").append(provider).append(',').append(ceiling).append('\n')
        }
        for ((provider, code) in state.ineligible) {
            require(validProvider(provider))
            require(code in INELIGIBLE)
            append("ineligible=").append(provider).append(',').append(code).append('\n')
        }
        for ((provider, count) in state.usageUnknown) {
            require(validProvider(provider))
            append("unknown=").append(provider).append(',').append(count).append('\n')
        }
        for ((provider, limit) in state.dailyLimit) {
            require(validProvider(provider))
            require(limit > 0)
            append("daily=").append(provider).append(',').append(limit).append('\n')
        }
    }

    /** Throws [IllegalArgumentException] for anything that is not exactly a ledger we wrote. */
    fun decode(payload: String): State {
        val lines = payload.split('\n')
        require(lines.firstOrNull() == HEADER) { "알 수 없는 예산 장부 형식" }
        var writtenAt = -1L
        val records = mutableMapOf<String, MutableList<Record>>()
        val cooling = mutableMapOf<String, Long>()
        val ceilings = mutableMapOf<String, Int>()
        val ineligible = mutableMapOf<String, String>()
        val unknown = mutableMapOf<String, Int>()
        val daily = mutableMapOf<String, Int>()
        var total = 0
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val separator = line.indexOf('=')
            require(separator > 0) { "예산 장부 줄이 손상되었습니다" }
            val key = line.substring(0, separator)
            val value = line.substring(separator + 1)
            when (key) {
                "written" -> {
                    require(writtenAt < 0) { "written 항목이 중복되었습니다" }
                    writtenAt = value.toLongOrNull() ?: throw IllegalArgumentException("written 값이 손상되었습니다")
                    require(writtenAt >= 0)
                }
                "charge" -> {
                    val parts = value.split(',')
                    require(parts.size == 4) { "charge 항목이 손상되었습니다" }
                    val provider = providerOf(parts[0])
                    val at = parts[1].toLongOrNull() ?: throw IllegalArgumentException("charge 시각이 손상되었습니다")
                    val tokens = parts[2].toIntOrNull() ?: throw IllegalArgumentException("charge 토큰이 손상되었습니다")
                    val requests = parts[3].toIntOrNull() ?: throw IllegalArgumentException("charge 요청 수가 손상되었습니다")
                    require(at >= 0 && tokens in -MAX_TOKENS..MAX_TOKENS && requests in 0..1)
                    records.getOrPut(provider) { mutableListOf() }.add(Record(at, tokens, requests))
                    total++
                    require(total <= MAX_CHARGES) { "예산 장부 항목이 너무 많습니다" }
                }
                "cool" -> {
                    val parts = value.split(',')
                    require(parts.size == 2) { "cool 항목이 손상되었습니다" }
                    val until = parts[1].toLongOrNull() ?: throw IllegalArgumentException("cool 시각이 손상되었습니다")
                    require(until >= 0)
                    cooling[providerOf(parts[0])] = until
                }
                "ceiling" -> {
                    val parts = value.split(',')
                    require(parts.size == 2) { "ceiling 항목이 손상되었습니다" }
                    val ceiling = parts[1].toIntOrNull() ?: throw IllegalArgumentException("ceiling 값이 손상되었습니다")
                    require(ceiling >= 0)
                    ceilings[providerOf(parts[0])] = ceiling
                }
                "ineligible" -> {
                    val parts = value.split(',')
                    require(parts.size == 2) { "ineligible 항목이 손상되었습니다" }
                    require(parts[1] in INELIGIBLE)
                    ineligible[providerOf(parts[0])] = parts[1]
                }
                "unknown" -> {
                    val parts = value.split(',')
                    require(parts.size == 2) { "unknown 항목이 손상되었습니다" }
                    val count = parts[1].toIntOrNull() ?: throw IllegalArgumentException("unknown 값이 손상되었습니다")
                    require(count in 0..MAX_CHARGES)
                    unknown[providerOf(parts[0])] = count
                }
                "daily" -> {
                    val parts = value.split(',')
                    require(parts.size == 2) { "daily 항목이 손상되었습니다" }
                    val limit = parts[1].toIntOrNull() ?: throw IllegalArgumentException("daily 값이 손상되었습니다")
                    require(limit > 0)
                    daily[providerOf(parts[0])] = limit
                }
                else -> throw IllegalArgumentException("알 수 없는 예산 장부 항목: $key")
            }
        }
        require(writtenAt >= 0) { "예산 장부에 기록 시각이 없습니다" }
        require(records.size + cooling.size + ceilings.size + ineligible.size + unknown.size + daily.size <= MAX_PROVIDERS * 4) {
            "예산 장부 공급자가 너무 많습니다"
        }
        return State(writtenAt, records, cooling, ceilings, ineligible, unknown, daily)
    }

    private fun providerOf(raw: String): String {
        require(validProvider(raw)) { "예산 장부 공급자 이름이 손상되었습니다" }
        return raw
    }

    private fun validProvider(provider: String) = provider.isNotBlank() && provider.length <= MAX_PROVIDER_LENGTH &&
        provider.none { it == ',' || it == '=' || it == '\n' || it == '\r' }
}
