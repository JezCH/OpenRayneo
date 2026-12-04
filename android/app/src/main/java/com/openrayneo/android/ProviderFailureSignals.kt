// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Reads what a provider's refusal actually means (EDITH ledger §12-A and §12-D, 2026-12-04).
 *
 * The same HTTP status can mean opposite things. A 429 from a per-minute bucket clears in seconds;
 * a 429 from a daily bucket does not clear until the provider's own reset, and retrying inside that
 * window spends calls the account cannot pay for. A 413 is one request that was too large — it says
 * nothing about the next, smaller request, and nothing at all about another model. Treating all of
 * them the same is what made one model's refusal stop every model of the same provider.
 *
 * Sources of evidence, strongest first:
 *  1. the provider's structured error body (`quotaId`, `reason`, `message`) when it names the
 *     metric — Google publishes `GenerateRequestsPerDay…` / `…PerMinute…`, Groq writes
 *     "requests per day (RPD)", OpenRouter says "free-models-per-day";
 *  2. `Retry-After`, which is the provider's own answer to "how long";
 *  3. nothing at all — then a 429 is treated as a daily bucket, because waiting too long costs one
 *     model's remaining calls while waiting too little spends them.
 *
 * Only fixed tokens are read from [errorBody]. The body is never stored, logged or shown: it can
 * carry a request id or part of a prompt. Anything longer than [MAX_BODY_SCAN] characters is
 * ignored beyond that point.
 */
internal object ProviderFailureSignals {
    enum class Kind {
        /** 413: this one request was above the account's per-request budget. */
        REQUEST_TOO_LARGE,
        /** 429 naming a per-minute metric: RPM/TPM, seconds to a minute. */
        RATE_MINUTE,
        /** 429 naming a per-day metric (or saying nothing): RPD/TPD, until the provider resets. */
        RATE_DAY,
        /** 5xx/408: the provider is momentarily unavailable; a short, bounded cooldown. */
        UNAVAILABLE,
        /** 402: the free route now wants payment. Fail closed. */
        PAYMENT,
        /** 401/403: the stored credential was refused. Fail closed until the user acts. */
        AUTH,
        /** 404/410: the model is gone or retired. Fail closed. */
        RETIRED,
        /** A status this policy does not learn from. */
        UNKNOWN
    }

    data class Signal(val kind: Kind, val retryAfterSeconds: Long? = null)

    /** Enough to hold a structured error document; the app never keeps this text. */
    const val MAX_BODY_SCAN = 2_048

    private val DAY_WORDS = Regex(
        "per[ _-]?day|\\b(rpd|tpd)\\b|daily|requests? per day|tokens? per day|free[ -]models?[ -]per[ -]day")
    private val MINUTE_WORDS = Regex(
        "per[ _-]?minute|\\b(rpm|tpm)\\b|requests? per minute|tokens? per minute")

    fun classify(status: Int, retryAfterSeconds: Long?, errorBody: String?): Signal {
        val retry = retryAfterSeconds?.takeIf { it > 0 }
        return when (status) {
            413 -> Signal(Kind.REQUEST_TOO_LARGE)
            429 -> Signal(rateWindow(errorBody, retry), retry)
            402 -> Signal(Kind.PAYMENT)
            401, 403 -> Signal(Kind.AUTH)
            404, 410 -> Signal(Kind.RETIRED)
            408, in 500..599 -> Signal(Kind.UNAVAILABLE, retry)
            else -> Signal(Kind.UNKNOWN)
        }
    }

    /**
     * A daily bucket wins over a minute one when the body names both: the body of a day error often
     * carries the retry delay too, and waiting a minute there only produces another 429.
     */
    private fun rateWindow(errorBody: String?, retryAfterSeconds: Long?): Kind {
        val text = errorBody?.take(MAX_BODY_SCAN)?.lowercase()
        if (text != null) {
            if (DAY_WORDS.containsMatchIn(text)) return Kind.RATE_DAY
            if (MINUTE_WORDS.containsMatchIn(text)) return Kind.RATE_MINUTE
        }
        // No metric named: a short Retry-After is a minute window, anything else is treated as the
        // conservative daily case rather than hammering the provider.
        return if (retryAfterSeconds != null && retryAfterSeconds <= 60) Kind.RATE_MINUTE else Kind.RATE_DAY
    }
}
