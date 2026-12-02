// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Transient provenance for the current explicit memory question. It contains
 * only source locators, never copied transcript/profile text or credentials.
 * Attachment is request evidence, not proof of delivery or model citation. */
internal data class MemoryAttachmentTrace(
    val sources: List<Source>,
    val profileCount: Int,
    val targetLabel: String,
) {
    data class Source(val recordId: String, val revision: Int, val segmentId: String, val start: Long) {
        fun state(currentRevision: Int?, segmentPresent: Boolean): SourceState = when {
            currentRevision == null -> SourceState.MISSING
            currentRevision != revision -> SourceState.CHANGED
            !segmentPresent -> SourceState.MISSING
            else -> SourceState.CURRENT
        }
    }
    enum class SourceState { CURRENT, CHANGED, MISSING }
}
