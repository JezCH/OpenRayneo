// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.Instant
import java.time.ZoneId

/**
 * The unit one free budget is spent against (EDITH ledger §12-A, 2026-12-04).
 *
 * A provider does not always hand out one bucket: Google publishes a quota metric per project and
 * model (Flash-Lite 500 RPD beside Hydrogen's 20), Groq counts per model, and OpenRouter charges
 * every `:free` model to one shared pool. Keying the ledger, the cooldown, the learned input
 * ceiling and the fail-closed state by a provider therefore either blocks a model that still has
 * room (the 500 RPD one after the 20 RPD one ran out) or lets a model spend another's budget.
 *
 * A scope is named by data, never by a model name in the core:
 *  - the provider's own pool (`provider`) when the sheet says the provider shares one bucket,
 *  - one model (`provider/model`) when the sheet lists that model,
 *  - an explicit group (`provider#group`) when several listed models declare the same group,
 *  - the provider's declared fallback (`provider`) for a model the sheet does not list.
 *
 * [dayWindow] is where the provider's day actually starts. Google resets at midnight in
 * `America/Los_Angeles`; a rolling 24-hour window (the conservative default, and what the app used
 * before this existed) starts whenever the request does. A calendar window can recover earlier
 * than 24 hours after the last spend, and it recovers at the instant the provider says, not at a
 * guessed hour.
 */
internal data class QuotaScope(
    /** Stable storage key. Opaque: a provider id, `provider/model`, or `provider#group`. */
    val id: String,
    val provider: String,
    /** The listed model this scope belongs to; null for a provider pool, group or fallback. */
    val model: String?,
    val limit: FreeModelAdmission.Limit,
    val dayWindow: DayWindow,
    /** True when more than one model spends this same bucket. */
    val shared: Boolean = false
) {
    /** Until this instant charges still count against the daily window. */
    fun dayStart(now: Long): Long = dayWindow.start(now)

    /** The provider's next daily reset, or 0 when the window simply rolls. */
    fun nextReset(now: Long): Long = dayWindow.nextReset(now)

    /** Diagnostic label with fixed vocabulary: `rolling-24h` or `calendar-day:<zone>`. */
    val dayWindowLabel: String get() = dayWindow.label
}

/**
 * When a provider's daily quota returns. Both kinds are pure arithmetic on the clock the caller
 * supplies, so the same policy can be tested without a device clock or a network.
 */
internal sealed class DayWindow {
    /** Does a charge made at [at] still count against the window that contains [now]? */
    abstract fun counts(at: Long, now: Long): Boolean

    /** First instant of the window that contains [now]. */
    abstract fun start(now: Long): Long

    /** The provider's own reset instant, or 0 when the window has none (it rolls). */
    abstract fun nextReset(now: Long): Long

    abstract val label: String

    /** The default and the pre-existing behaviour: spend older than 24 hours no longer counts. */
    object Rolling24h : DayWindow() {
        override fun counts(at: Long, now: Long): Boolean = at > now - DAY
        override fun start(now: Long): Long = now - DAY
        override fun nextReset(now: Long): Long = 0L
        override val label: String = ROLLING
    }

    /**
     * A calendar day in the provider's own zone. Midnight is resolved through [ZoneId], so a
     * daylight-saving change moves the reset with the provider instead of drifting an hour.
     */
    data class CalendarDay(val zone: String) : DayWindow() {
        private val zoneId: ZoneId = ZoneId.of(zone)

        override fun counts(at: Long, now: Long): Boolean = at >= start(now)

        override fun start(now: Long): Long {
            val day = Instant.ofEpochMilli(now).atZone(zoneId).toLocalDate()
            return day.atStartOfDay(zoneId).toInstant().toEpochMilli()
        }

        override fun nextReset(now: Long): Long {
            val next = Instant.ofEpochMilli(now).atZone(zoneId).toLocalDate().plusDays(1)
            return next.atStartOfDay(zoneId).toInstant().toEpochMilli()
        }

        override val label: String get() = "$CALENDAR$zone"
    }

    companion object {
        const val ROLLING = "rolling-24h"
        const val CALENDAR = "calendar-day:"
        private const val DAY = 86_400_000L

        /**
         * Parses the sheet's reset policy. Anything that is not one of the two documented forms is
         * a programming error: a typo must not silently become the more generous interpretation.
         */
        fun parse(text: String): DayWindow {
            val value = text.trim()
            if (value == ROLLING) return Rolling24h
            if (value.startsWith(CALENDAR)) {
                val zone = value.removePrefix(CALENDAR).trim()
                val parsed = runCatching { ZoneId.of(zone) }.getOrNull()
                    ?: throw IllegalArgumentException("알 수 없는 일일 리셋 시간대: $zone")
                return CalendarDay(parsed.id)
            }
            throw IllegalArgumentException("알 수 없는 일일 리셋 정책: $text")
        }
    }
}
