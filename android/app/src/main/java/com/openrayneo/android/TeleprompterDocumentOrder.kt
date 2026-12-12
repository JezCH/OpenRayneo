// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Android port of the ordering contract in Sources/OpenRayneoBridge/TeleprompterRepository.swift. */
internal object TeleprompterDocumentOrder {
    data class Key(val id: String, val pinned: Boolean, val updated: Long)
    private val ranking = compareByDescending<Key> { it.pinned }.thenByDescending { it.updated }.thenBy { it.id }
    fun <T> sort(documents: List<T>, key: (T) -> Key): List<T> = documents.sortedWith(compareBy(ranking, key))
}
