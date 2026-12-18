// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * Stock Live Captions / Translation "Auto-clear" is a device-owned timer: the glasses firmware
 * (1.0.7.15 analysis, Rayneo-Original run 48189580103) accepts `settings.display_timeout_sec`
 * on the existing settings-sync request and clears the lens itself. The phone never sends a
 * blank frame. This class only decides when that one request is owed; GlassesDisplay owns the
 * SID/generation/pause fences and the write. 0 keeps the last caption and sends nothing
 * (zero-disable on the device is unverified).
 */
internal class CaptionDisplayTimeout {
    /** Seconds the user chose; refreshed by the service tick. */
    @Volatile var desired = 0
    private var sent = 0

    /** Seconds still owed to the device for this session, or null when nothing is owed. */
    fun pending(): Int? = desired.takeIf { it > 0 && it != sent }

    fun written(seconds: Int) { sent = seconds }

    /** New session, or the peer paused/resumed and may have dropped its settings. */
    fun reset() { sent = 0 }

    companion object {
        const val KEY = "captionClearSeconds"
        const val MAX_SECONDS = 3600
        fun seconds(raw: Int): Int = raw.coerceIn(0, MAX_SECONDS)

        /** Timeout-only request: no mode, no mode_revision, so the layout is never reset. */
        fun request(sid: String, seconds: Int): JSONObject =
            JSONObject().put("sid", sid).put("settings", JSONObject().put("display_timeout_sec", seconds))
    }
}
