package com.openrayneo.android

import java.security.MessageDigest

/**
 * Decides what to do when the system "save as TXT" picker returns. The picker can outlive the
 * screen item (or the Activity) that opened it, so only a tiny ticket (record id + SHA-256 of the
 * exact text) is kept in saved state; the text itself is regenerated from the stored record on
 * return and written only if it is byte-identical to what the user agreed to save.
 */
object TranscriptExportGate {
    enum class Outcome { WRITE, CANCELLED, RETRY }

    private const val SEP = '\u0000'

    fun ticket(recordId: String, text: String): String = recordId + SEP + hash(text)

    fun decide(ticket: String?, pickedUri: Boolean, currentRecordId: String, currentText: String?): Outcome {
        if (!pickedUri) return Outcome.CANCELLED
        if (ticket == null || currentText == null) return Outcome.RETRY
        return if (ticket == ticket(currentRecordId, currentText)) Outcome.WRITE else Outcome.RETRY
    }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
