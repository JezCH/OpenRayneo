// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * One tool result, kept inside what the free model can still take.
 *
 * A read tool answers with a whole list — a record query returns every matching record, a
 * search returns every hit — and the turn then has to send that result back for the answer
 * round. Until now the app refused a result over 80,000 characters outright and sent anything
 * below that unchanged, so a 15,000-character result that did not fit the model's remaining
 * input budget ended the whole turn in the second round even after the reference data had been
 * given up entirely: the tool had run, the effect was real, and the user got an error instead
 * of an answer.
 *
 * This shrinks the result itself, structurally, and only as far as it must:
 *
 *  1. entries are dropped from the end of a list. The head of a query result is what was asked
 *     for; the tail is the oldest or most repetitive part. The largest list gives way first.
 *  2. long text inside the result is abbreviated with an ellipsis, its beginning kept.
 *  3. the receipt of the call — `isError`, `code`, `message`, `id`, `taskId`, `receiptId`,
 *     `status` — and every other scalar the tool returned stay exactly as they were.
 *
 * Nothing is ever cut inside the JSON text: every step edits the parsed object, so the model
 * receives valid JSON. What was removed is recorded on the result itself
 * (`truncated: true`, `truncation.<list>.keptCount`/`totalCount`, `truncation.abbreviated`), so
 * an answer built from 12 of 240 records cannot read as if it saw all 240, and the caller
 * reports the reduction in the turn's route line and in the answer.
 *
 * [budget] and [measure] are in the same unit — the input a free request may carry, measured on
 * the whole turn this result is inserted into. A null budget is an endpoint the free policy does
 * not manage; there only [MAX_RESULT_CHARS] applies, as before.
 */
internal object ToolResultBudget {
    /** The largest single result the app has ever put in a request. */
    const val MAX_RESULT_CHARS = 80_000

    /** Fields that are the call's own receipt: never removed, never abbreviated, at any depth. */
    private val receiptFields = setOf("isError", "code", "message", "id", "taskId", "receiptId", "status")

    private const val ELLIPSIS = "\u2026"

    /** One list that lost entries, and how many of it the model actually saw. */
    data class ArrayTrim(val path: String, val keptCount: Int, val totalCount: Int)

    data class Fitted(
        val result: JSONObject,
        val arrays: List<ArrayTrim>,
        val abbreviated: Int,
        /** True when even the reduced result does not fit: the caller must fail closed. */
        val overflow: Boolean,
    ) {
        val trimmed: Boolean get() = arrays.isNotEmpty() || abbreviated > 0

        /** Fixed vocabulary for the answer's route line, e.g. `result=records-12/240,abbr-3`. */
        val summary: String
            get() = if (!trimmed) "" else "result=" + buildList {
                arrays.forEach { add(it.path + "-" + it.keptCount + "/" + it.totalCount) }
                if (abbreviated > 0) add("abbr-" + abbreviated)
            }.joinToString(",")

        /** What the user is told when the answer was built from a reduced result. */
        val notice: String?
            get() = if (!trimmed) null else "참고: 무료 모델 한도에 맞춰 도구 결과를 줄여 보냈습니다 · " + buildList {
                arrays.forEach { add(it.path + " " + it.keptCount + "/" + it.totalCount + "건") }
                if (abbreviated > 0) add("긴 문장 " + abbreviated + "개 축약")
            }.joinToString(" · ")
    }

    private class ListRef(val path: String, val array: JSONArray)
    private class Built(val result: JSONObject, val arrays: List<ArrayTrim>, val abbreviated: Int)

    /** Hands out the planned entry count to each list in the same order the plan was collected. */
    private class Plan(private val counts: List<Int>) {
        private var index = 0
        fun next(fallback: Int): Int = counts.getOrElse(index++) { fallback }
        fun skip(count: Int) { index += count }
    }

    fun fit(value: JSONObject, budget: Int?, measure: (JSONObject) -> Int): Fitted {
        fun fits(candidate: JSONObject) = candidate.toString().length <= MAX_RESULT_CHARS &&
            (budget == null || measure(candidate) <= budget)
        if (fits(value)) return Fitted(value, emptyList(), 0, overflow = false)
        val original = JSONObject(value.toString())
        // MemoryReferenceSearch.json supplies already-ranked, bounded verbatim excerpts.
        // A shortened ID or an excerpt missing its query evidence cannot be re-resolved.
        // Keep these evidence rows whole rather than apply generic string abbreviation.
        val preserveEvidence = original.opt("sourceType") == "transcript" &&
            original.optJSONArray("items") != null && original.opt("more") is Boolean
        val lists = listsOf(original)
        val kept = lists.map { it.array.length() }.toMutableList()
        fun built(counts: List<Int> = kept, cap: Int? = null, allText: Boolean = false) =
            assemble(original, counts, cap, allText, preserveEvidence)
        fun capAt(counts: List<Int>, allText: Boolean): Int =
            largestCap(fits = ::fits) { candidate -> built(counts, cap = candidate, allText = allText).result }

        // The largest list is the bulk of the result, so it gives way first: a query that
        // returned 240 records and 3 hits keeps the hits. Its head is never dropped while the
        // text inside it can still be shortened instead - one long record is worth more kept
        // whole than every record kept with no text at all.
        fun trimLists(minKeep: Int, cap: Int? = null, allText: Boolean = false) {
            fun fitsCounts(counts: List<Int>) = fits(built(counts, cap, allText).result)
            for (index in lists.indices.sortedByDescending { lists[it].array.length() }) {
                if (fitsCounts(kept)) return
                val low = minKeep.coerceAtMost(kept[index])
                var high = kept[index]
                if (low >= high) continue
                if (!fitsCounts(kept.toMutableList().also { it[index] = low })) {
                    // Several large arrays may have to shrink together. Preserve this
                    // reduction so the next array is measured against the smaller result.
                    kept[index] = low
                    continue
                }
                var current = low
                while (current < high) {
                    val middle = (current + high + 1) / 2
                    val trial = kept.toMutableList().also { it[index] = middle }
                    if (fitsCounts(trial)) current = middle else high = middle - 1
                }
                kept[index] = current
            }
        }

        val fullCounts = kept.toList()
        trimLists(1)
        if (preserveEvidence) {
            // Prefer the strongest complete rows. If even one will not fit, the
            // empty, explicitly incomplete result is safer than a misleading citation.
            if (!fits(built().result)) trimLists(0)
            val selected = built()
            return Fitted(selected.result, selected.arrays, selected.abbreviated, overflow = !fits(selected.result))
        }
        // If reducing lists without shortening text cannot fit, prefer retaining all
        // entries with abbreviated text when possible. A failed reduction is provisional,
        // not permission to drop otherwise affordable results.
        var cap: Int? = null
        var allText = false
        if (!fits(built().result)) {
            if (fits(built(fullCounts, cap = 0).result) ||
                fits(built(fullCounts, cap = 0, allText = true).result)) {
                fullCounts.forEachIndexed { index, count -> kept[index] = count }
            }
            val counts = kept.toList()
            if (fits(built(counts, cap = 0).result)) {
                cap = capAt(counts, allText = false)
            } else if (fits(built(counts, cap = 0, allText = true).result)) {
                allText = true
                cap = capAt(counts, allText = true)
            }
        }
        // Only when even an empty text cannot fit does a list give up its head as well.
        if (!fits(built(kept.toList(), cap, allText).result)) {
            // Even the shortest text could not fit with every list head retained.
            // Measure further list reductions with that same shortest-text candidate.
            allText = true
            cap = 0
            trimLists(0, cap, allText)
            if (fits(built(kept.toList(), cap, allText).result)) {
                cap = capAt(kept.toList(), allText)
            }
        }
        val last = built(kept.toList(), cap, allText)
        return Fitted(last.result, last.arrays, last.abbreviated, overflow = !fits(last.result))
    }

    /** The longest text that may still be kept whole: every longer text is abbreviated to it. */
    private fun largestCap(fits: (JSONObject) -> Boolean, candidateAt: (Int) -> JSONObject): Int {
        var low = 0
        var high = MAX_RESULT_CHARS
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (fits(candidateAt(middle))) low = middle else high = middle - 1
        }
        return low
    }

    /**
     * The original result with [kept] entries left in each list (heads kept), and every eligible
     * text longer than [cap] abbreviated. The copy is walked in the same order [listsOf] collected
     * the plan, so a list nested in an entry that was already dropped is never re-indexed.
     */
    private fun assemble(original: JSONObject, kept: List<Int>, cap: Int?, allText: Boolean,
                         preserveEvidence: Boolean): Built {
        val candidate = JSONObject(original.toString())
        val trims = ArrayList<ArrayTrim>()
        trim(candidate, Plan(kept), "", trims)
        val abbreviated = if (cap == null || preserveEvidence) 0 else abbreviate(candidate, cap, allText)
        // The source's own contract already tells the model to narrow its search
        // when more=true. Preserve that recovery signal even if only the budget,
        // rather than retrieval itself, excluded matching items.
        if (preserveEvidence && trims.any { it.path == "items" }) candidate.put("more", true)
        if (trims.isNotEmpty() || abbreviated > 0) {
            candidate.put("truncated", true)
            val truncation = JSONObject()
            trims.forEach { truncation.put(it.path, JSONObject().put("keptCount", it.keptCount).put("totalCount", it.totalCount)) }
            if (abbreviated > 0) truncation.put("abbreviated", abbreviated)
            candidate.put("truncation", truncation)
        }
        return Built(candidate, trims, abbreviated)
    }

    /** Cuts every list of [source] to its planned length, in [listsOf]'s document order. */
    private fun trim(source: JSONObject, plan: Plan, prefix: String, trims: MutableList<ArrayTrim>) {
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val path = if (prefix.isEmpty()) key else prefix + "." + key
            when (val value = source.opt(key)) {
                is JSONArray -> {
                    val total = value.length()
                    val keep = plan.next(total)
                    if (keep < total) trims += ArrayTrim(path, keep, total)
                    // Consume plan entries for omitted subtrees too. Otherwise the next
                    // sibling list receives the removed child's entry count.
                    for (index in 0 until total) {
                        val child = value.opt(index) as? JSONObject ?: continue
                        if (index < keep) trim(child, plan, path + "[" + index + "]", trims)
                        else plan.skip(listsOf(child).size)
                    }
                    while (value.length() > keep) value.remove(value.length() - 1)
                }
                is JSONObject -> trim(value, plan, path, trims)
            }
        }
    }

    /**
     * Every list in the result, the ones nearest the root first: a top-level `records` list is
     * the result's own shape, while a list nested in one of its entries is part of an entry.
     */
    private fun listsOf(root: JSONObject): List<ListRef> {
        val out = ArrayList<ListRef>()
        fun walk(source: JSONObject, prefix: String) {
            val keys = source.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val path = if (prefix.isEmpty()) key else prefix + "." + key
                when (val value = source.opt(key)) {
                    is JSONArray -> {
                        out.add(ListRef(path, value))
                        for (index in 0 until value.length())
                            (value.opt(index) as? JSONObject)?.let { walk(it, path + "[]") }
                    }
                    is JSONObject -> walk(value, path)
                }
            }
        }
        walk(root, "")
        return out
    }

    /** Collapses every eligible text longer than [cap] to its first [cap] characters plus an ellipsis. */
    private fun abbreviate(container: JSONObject, cap: Int, allText: Boolean, prefix: String = ""): Int {
        var count = 0
        val keys = container.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (val value = container.opt(key)) {
                is JSONArray -> count += abbreviateList(value, cap, prefix + key)
                is JSONObject -> count += abbreviate(value, cap, true, prefix + key + ".")
                is String -> if ((allText || prefix.isNotEmpty()) && key !in receiptFields && value.length > cap) {
                    container.put(key, value.take(cap) + ELLIPSIS)
                    count++
                }
            }
        }
        return count
    }

    private fun abbreviateList(array: JSONArray, cap: Int, prefix: String): Int {
        var count = 0
        for (index in 0 until array.length()) {
            when (val value = array.opt(index)) {
                is JSONObject -> count += abbreviate(value, cap, true, prefix + "[].")
                is JSONArray -> count += abbreviateList(value, cap, prefix + "[]")
                is String -> if (value.length > cap) {
                    array.put(index, value.take(cap) + ELLIPSIS)
                    count++
                }
            }
        }
        return count
    }
}
