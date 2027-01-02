// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Missing-key defaults only. Never silently enable capture or external inference. */
internal object FeatureDefaults {
    val safe = mapOf(
        "nativeSeparateChannels" to "false", "nativeMultiClassic" to "false",
        "answerLanguage" to "ko-KR", "phoneSpeechLanguage" to "ko-KR",
        "asrEngine" to SpeechEnginePolicy.KOREAN_STREAM, "asrLanguage" to "ko",
        "ttsOutput" to "headphones", "ttsRate" to "1.0", "ttsPitch" to "1.0",
        "asrKeepLoaded" to "true", "glassesVoiceGate" to "true",
        // The existing realtime request is unchanged; only its preview delivery is faster.
        "fastRealtimeHints" to "true", "voiceAlwaysOnStart" to "false", "nativeDualCaptions" to "false", NativeLiveRewind.CONSENT_KEY to "false",
        ReplyCoachPolicy.KEY to "false", ReplyCoachPolicy.SCENE_KEY to "auto", ReplyCoachPolicy.COUNT_KEY to "2",
        "memorySuggestOnSend" to "true", "memorySuggestionDays" to "30",
        "memorySuggestionLimit" to "3", "memoryAutoSummary" to "false",
        "audioRetention" to "transcript_only"
    )
    /** Requires explicit confirmation. Existing explicit boolean values, even false, win. Legacy blank booleans are unset. */
    val recommended = mapOf(
        "nativeAutoAnswer" to "true", "ambientWakeEnabled" to "true",
        "ambientWakeContext" to "true"
    )
    // An explicit activation screen can also offer disabled choices; never apply this map on read.
    val activationTargets = recommended + mapOf(
        "fastRealtimeHints" to "true", "memorySuggestOnSend" to "true",
        "asrKeepLoaded" to "true", "memoryAutoSummary" to "true", "voiceAlwaysOnStart" to "true"
    )
    fun activationChanges(value: (String) -> String?): Map<String, String> =
        activationTargets.filterKeys { key ->
            val saved = value(key).orEmpty()
            when (key) {
                "memoryAutoSummary" -> !SummaryDispatchPolicy.autoEnabled(saved)
                "asrKeepLoaded" -> saved == "false"
                else -> saved != "true"
            }
        }
    fun missingDefaults(has: (String) -> Boolean): Map<String, String> =
        safe.filterKeys { !has(it) }
    fun recommendedChanges(value: (String) -> String?): Map<String, String> =
        recommended.filterKeys { value(it).isNullOrBlank() }
    fun changedDrafts(keys: List<String>, baseline: Map<String, String>, drafts: Map<String, String>): Map<String, String> =
        keys.mapNotNull { key -> drafts[key]?.let { value ->
            if (value != baseline[key]) key to value else null
        } }.toMap()
}
