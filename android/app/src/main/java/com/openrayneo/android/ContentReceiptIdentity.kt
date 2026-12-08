// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Local correlation only. A reference is not approval, proof of a current effect or a retry key. */
internal object ContentReceiptIdentity {
    data class Target(val device: String, val linkRevision: Long)
    data class Item(val type: Int, val id: Long, val createdAt: Long, val title: String, val unresolved: Boolean, val state: String? = null)
    fun type(name: String): Int? = when (name) {
        "todo_add", "todo_update" -> 1
        "schedule_add", "schedule_update" -> 0
        else -> null
    }
    private fun reference(taskId: String, device: String, item: Item): String? {
        if (taskId.isBlank() || device.isBlank() || item.type !in 0..1 || item.id < 0 ||
            item.createdAt <= 0 || item.title.isBlank() || item.unresolved) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (part in listOf("content-receipt-v1", taskId, device, item.type.toString(), item.id.toString(), item.createdAt.toString())) {
            digest.update(part.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
    fun bind(taskId: String, name: String, before: Target?, after: Target?, readBack: Boolean,
             duplicate: Boolean, id: Long?, items: List<Item>): String? {
        val type = type(name) ?: return null
        if (before == null || before != after || !readBack || duplicate || id == null) return null
        val item = items.filter { it.type == type && it.id == id }.singleOrNull() ?: return null
        return reference(taskId, before.device, item)
    }
    // A prepared reference retains both identity and requested value fingerprints.
    // The 128-bit value suffix fits the existing receipt codec; no raw item data is added.
    private val intentPattern = Regex("(c2|s2)_[a-f0-9]{64}_[a-f0-9]{32}")
    fun isIntent(ref: String?): Boolean = ref != null && intentPattern.matches(ref)
    fun isScheduleObservation(ref: String?): Boolean = isIntent(ref) && ref!!.startsWith("s2_")

    // Strix OS 1.0.6.11 full schedule response does not serialize createTime.
    // This domain-separated reference is a device-scoped ID locator, NOT item identity.
    private fun scheduleLocator(taskId: String, device: String, item: Item): String? {
        if (taskId.isBlank() || device.isBlank() || item.type != 0 || item.id < 0 ||
            item.title.isBlank() || item.unresolved) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (part in listOf("schedule-observation-v2", taskId, device, item.id.toString())) {
            digest.update(part.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
    private fun stateHash(identity: String, state: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(("content-state-v2:" + identity + ":" + state).toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    fun prepare(taskId: String, name: String, target: Target, item: Item): String? {
        if (type(name) != item.type) return null
        val schedule = item.type == 0
        val identity = (if (schedule) scheduleLocator(taskId, target.device, item)
            else reference(taskId, target.device, item)) ?: return null
        val state = item.state ?: return null
        return (if (schedule) "s2_" else "c2_") + identity + "_" + stateHash(identity, state)
    }
    fun find(taskId: String, name: String, target: Target, ref: String, items: List<Item>): Item? {
        val type = type(name) ?: return null
        val identity = if (isIntent(ref)) ref.substring(3, 67) else ref
        val schedule = isScheduleObservation(ref)
        if (schedule && type != 0) return null
        val item = items.filter { it.type == type &&
            (if (schedule) scheduleLocator(taskId, target.device, it) else reference(taskId, target.device, it)) == identity
        }.singleOrNull() ?: return null
        return item.takeIf { items.count { candidate -> candidate.type == type && candidate.id == item.id } == 1 }
    }
    // A confirmed write must concern the exact requested item and all requested values.
    // An incomplete row or a reused event ID is not sufficient, even when the title matches.
    fun confirmsWrite(expected: Item?, actual: Item?): Boolean {
        if (expected == null || actual == null || expected.type !in 0..1 ||
            expected.id < 0 || expected.createdAt <= 0 || expected.title.isBlank() ||
            expected.unresolved || actual.unresolved || expected.state == null || actual.state == null) return false
        return expected.type == actual.type && expected.id == actual.id &&
            expected.createdAt == actual.createdAt && expected.title == actual.title &&
            expected.state == actual.state
    }

    // A schedule readback can establish current requested values, but not necessarily
    // creation identity. If both creation timestamps are supplied, reject a conflict.
    fun confirmsScheduleValues(expected: Item?, actual: Item?): Boolean {
        if (expected == null || actual == null || expected.type != 0 || actual.type != 0 ||
            expected.id < 0 || expected.id != actual.id || expected.title.isBlank() ||
            expected.unresolved || actual.unresolved || expected.state == null || actual.state == null) return false
        if (expected.createdAt > 0 && actual.createdAt > 0 && expected.createdAt != actual.createdAt) return false
        return expected.title == actual.title && expected.state == actual.state
    }

    // Null means requested values were not captured or cannot be read strictly.
    fun requestedStateMatches(ref: String, item: Item): Boolean? {
        if (!isIntent(ref)) return null
        val state = item.state ?: return null
        return stateHash(ref.substring(3, 67), state) == ref.substring(68)
    }
}

// Only order reports on the existing seconds/milliseconds boundary. Neither
// an ID-only report nor a cached status constitutes a full write readback.
internal object TodoStatusObservation {
    data class Stamp(val id: Long, val created: Long, val modified: Long?, val offlineModified: Long?, val unresolved: Boolean)
    data class Report(val id: Long, val modified: Long, val status: Int?, val important: Boolean?)
    // Existing macOS TodoOwnershipStore documents ms firmware reports and s app fields.
    // Compare at common second precision; equal-second conflicting reports are ambiguous.
    fun seconds(value: Long): Long? = if (value <= 0) null else
        if (value > 100_000_000_000L) value / 1000 else value
    private fun latest(stamp: Stamp): Long? {
        val created = seconds(stamp.created) ?: return null
        return maxOf(created, stamp.modified?.let(::seconds) ?: created,
            stamp.offlineModified?.let(::seconds) ?: created)
    }
    fun accepts(stamp: Stamp, report: Report): Boolean {
        if (stamp.id < 0 || stamp.id != report.id || stamp.unresolved ||
            (report.status == null && report.important == null) ||
            (report.status != null && report.status !in 0..1)) return false
        val incoming = seconds(report.modified) ?: return false
        return incoming > (latest(stamp) ?: return false)
    }
    fun retainStatus(cached: Stamp, fresh: Stamp): Boolean =
        !cached.unresolved && !fresh.unresolved && cached.id >= 0 && cached.id == fresh.id &&
            cached.created > 0 && cached.created == fresh.created &&
            (latest(cached) ?: 0) > (latest(fresh) ?: Long.MAX_VALUE)
}
