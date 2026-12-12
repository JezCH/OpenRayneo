// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray

/**
 * The internal interfaces the EDITH core is allowed to depend on.
 *
 * Everything outside them — a provider URL, a model id, a WebSocket frame, a JSON field — lives in
 * an adapter and in [CapabilityRegistry]. A provider that retires a model or moves an endpoint is
 * then a registry/adapter edit, not a core change (blueprint §8.2).
 */

/** Reads what this build may use. The only implementation today is [CapabilityRegistry]. */
internal interface RegistryPort {
    fun admissionProviders(): Map<String, FreeModelAdmission.Provider>
    fun provider(idOrHost: String): CapabilityRegistry.Provider?
    fun model(providerIdOrHost: String, modelIdOrAlias: String): CapabilityRegistry.Model?
    fun speech(id: String): CapabilityRegistry.Speech?
    fun speech(lane: CapabilityRegistry.Lane): List<CapabilityRegistry.Speech>
    fun defaultSpeech(language: String, installed: Set<String> = emptySet()): CapabilityRegistry.Speech?
}

/** Text generation over the user's selected connection. No implicit fallback (B0/G1). */
internal interface LlmPort {
    data class Answer(val text: String, val reportedModel: String?, val usage: FreeModelAdmission.Usage? = null)
    fun request(profile: AiModelSelection.Profile, messages: JSONArray): Request
    fun read(response: Response): Answer
}

/** One sentence in, one sentence out. The caller cancels when a newer final sentence arrives. */
internal interface TranslationPort {
    data class Request(
        val profile: AiModelSelection.Profile,
        val text: String,
        val from: String,
        val to: String,
        val context: List<Pair<String, String>> = emptyList()
    )

    fun translate(request: Request): String

    /** Stops the request this port is running, if any. Safe to call from another thread. */
    fun cancel()
}

/**
 * One speech round over 16 kHz mono PCM: start, push, finish/cancel, optional timing.
 * Both the on-device rounds and the remote WebSocket round implement this, so the real-time
 * lane never sees a provider-specific type.
 */
internal interface StreamingAsrPort {
    fun start()
    fun canAcceptAudio(): Boolean
    /** An active local worker has hit its live PCM budget. Unlike a terminal
     * or not-yet-open round this is a discontinuity in an admitted stream. */
    fun liveInputOverloaded(): Boolean = false
    /** Stored audio can wait without loss; never fill a live startup buffer by fast replay. */
    fun canAcceptReplayAudio(): Boolean = canAcceptAudio()
    fun append(samples: FloatArray)
    fun finish()
    fun cancel()
    fun timing(): AsrWorkTiming? = null
}

/**
 * The hard split between the real-time lane (subtitles, interpretation, wake words) and the task
 * lane (tools, research, delivery) — blueprint §6.1.
 *
 * A real-time round never writes a durable receipt, never waits for approval and never turns a lost
 * connection into an `OUTCOME_UNKNOWN` task: it keeps the last partial and reconnects. A task lane
 * does all three. Both lanes still pass the 0-won / non-Chinese gate for a remote call.
 */
internal enum class TurnLane { REALTIME, TASK }

internal object LaneContract {
    const val REALTIME_RECEIPT_REFUSAL = "실시간 자막 경로는 작업 영수증을 쓰지 않습니다"

    fun durableReceiptsAllowed(lane: TurnLane) = lane == TurnLane.TASK
    fun approvalRequired(lane: TurnLane) = lane == TurnLane.TASK
    fun automaticRetryAllowed(lane: TurnLane) = lane == TurnLane.TASK
    fun outcomeUnknownOnLoss(lane: TurnLane) = lane == TurnLane.TASK
    /** A lost real-time round is reopened; only a task may be reported as an unknown outcome. */
    fun reportFailureToUser(lane: TurnLane) = lane == TurnLane.TASK
    /** The free budget gate applies to every remote call, on either lane. */
    fun freeAdmissionRequired(remote: Boolean) = remote
}

/** The closed set of transport problems the core understands (blueprint §8.2). */
internal enum class TransportFailure {
    RATE_LIMITED, PAYMENT_REQUIRED, PAYLOAD_TOO_LARGE, UNAUTHORIZED, INELIGIBLE,
    DEPRECATED, TIMEOUT, SERVER, MALFORMED, BLOCKED;

    companion object {
        /** Maps an HTTP status to the closed set; null means "not a refusal we classify here". */
        fun ofHttp(status: Int): TransportFailure? = when (status) {
            413 -> PAYLOAD_TOO_LARGE
            429 -> RATE_LIMITED
            402 -> PAYMENT_REQUIRED
            401, 403 -> UNAUTHORIZED
            408, 504 -> TIMEOUT
            410 -> DEPRECATED
            in 500..599 -> SERVER
            in 400..499 -> MALFORMED
            else -> null
        }

        /** A WebSocket close code is not an HTTP status; only the documented pairs are mapped. */
        fun ofClose(code: Int): TransportFailure? = when (code) {
            1008, 1003 -> MALFORMED
            1011 -> SERVER
            1013 -> RATE_LIMITED
            else -> null
        }
    }
}

/**
 * A refusal named by the closed vocabulary, carrying the free-budget code that produced it when
 * there was one. The message is the same text the user saw before, so every existing caller keeps
 * its behaviour; [quotaExhausted] and [modelGone] are the only new things a caller may act on, and
 * the only move they allow is the next free candidate for the same turn ([ModelRouter.next]).
 */
internal class ModelCallRefusal(
    val failure: TransportFailure,
    val code: String,
    message: String
) : IllegalStateException(message) {
    /** The provider's own limit (429) or this app's own free-budget guard ran out. */
    val quotaExhausted: Boolean
        get() = failure == TransportFailure.RATE_LIMITED || code in QUOTA_CODES

    /**
     * The provider said this model no longer exists (404/410). Nothing was generated and nothing
     * was charged on the attempt, so another free model may take the same turn instead of the
     * user losing it. A refused payment, an auth failure or a rejected payload is not this.
     */
    val modelGone: Boolean
        get() = failure == TransportFailure.DEPRECATED || code in GONE_CODES

    companion object {
        /** The free-budget codes that mean "this provider has no room right now". */
        val QUOTA_CODES = setOf("cooling-down", "requests-minute", "requests-day", "tokens-minute", "tokens-day")

        /** The free-budget codes that mean "the provider does not serve this model any more". */
        val GONE_CODES = setOf("retired")

        /** Maps a [FreeModelAdmission] refusal code to the closed vocabulary. */
        fun of(code: String): TransportFailure = when (code) {
            "blocked" -> TransportFailure.BLOCKED
            "payment" -> TransportFailure.PAYMENT_REQUIRED
            "auth" -> TransportFailure.UNAUTHORIZED
            "too-large" -> TransportFailure.PAYLOAD_TOO_LARGE
            "retired" -> TransportFailure.DEPRECATED
            "unavailable" -> TransportFailure.SERVER
            "cooling-down", "requests-minute", "requests-day", "tokens-minute", "tokens-day" ->
                TransportFailure.RATE_LIMITED
            "ledger", "ledger-write" -> TransportFailure.INELIGIBLE
            else -> TransportFailure.INELIGIBLE
        }
    }
}
