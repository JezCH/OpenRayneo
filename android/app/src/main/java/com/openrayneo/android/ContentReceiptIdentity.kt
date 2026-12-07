// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Local correlation only. A reference is not approval, proof of a current effect or a retry key. */
internal object ContentReceiptIdentity {
    data class Target(val device: String, val linkRevision: Long)
    data class Item(val type: Int, val id: Long, val createdAt: Long, val title: String, val unresolved: Boolean)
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
    fun find(taskId: String, name: String, target: Target, ref: String, items: List<Item>): Item? {
        val type = type(name) ?: return null
        val item = items.filter { it.type == type && reference(taskId, target.device, it) == ref }.singleOrNull() ?: return null
        return item.takeIf { items.count { candidate -> candidate.type == type && candidate.id == item.id } == 1 }
    }
}
