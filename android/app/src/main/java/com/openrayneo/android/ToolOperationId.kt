// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * B4: the idempotency id a phone-side tool write runs under.
 *
 * The phone used to mint a fresh UUID for every write it handed to the tool runner, so the same
 * intent reached the durable receipt under a new request id each time it was planned: a second
 * round that re-planned the same user task could not be recognised as the same effect, and the
 * write could run twice.
 *
 * The id is derived instead from what actually names the intent — the user task the write belongs
 * to, the tool, and its canonical arguments. Re-planning or retrying inside that task names the
 * same id again, so the receipt answers the repeat instead of executing it; a different intent,
 * or the same intent in a later task, names a different id and is executed on its own.
 *
 * The derivation is deliberately scoped to one task: a user who asks for the same thing again
 * tomorrow must get it done again, so the task id is part of the digest.
 */
internal object ToolOperationId {
    /** 64 hex characters: a valid receipt id, and wide enough that two intents do not collide. */
    fun of(taskId: String, tool: String, args: JSONObject): String =
        TaskReceiptBook.fingerprint(NAMESPACE, taskId, tool,
            ToolTaskReceipts.canonical(args.withoutRequestId()))

    private const val NAMESPACE = "tool-operation"

    /** A model-supplied request id never reaches this code (the decoder refuses it), but it must
     *  also never change the id if it ever did: the id is the app's, not the answer's. */
    private fun JSONObject.withoutRequestId(): JSONObject {
        val copy = JSONObject(toString())
        copy.remove("request_id")
        return copy
    }
}
