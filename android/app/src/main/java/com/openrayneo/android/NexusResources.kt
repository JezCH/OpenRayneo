// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Resource activity and the existing admission predicates are separate facts.
 * No inferred exclusive ASR lease, physical microphone/HUD ownership or action. */
internal object NexusResources {
    enum class State { ACTIVE, WAITING, RESTRICTED, NO_ACTIVITY, UNKNOWN, PASS }
    enum class Kind(val label: String, val related: List<String>) {
        VOICE_TRANSPORT("안경 음성 전송 세션", listOf("glasses-audio","recording","native-wake")),
        PAGE_AUDIO("안경 페이지 오디오", listOf("glasses-audio","hud","caption")),
        RECORDER("안경 자체 녹음", listOf("recording","link")),
        PHONE_INPUT("휴대폰 음성 질문", listOf("phone-mic","ai-task")),
        ASR_WORKLOAD("음성 인식 관련 작업", listOf("asr-config","recording","caption","korean-wake")),
        MOBILE_AI("휴대폰 AI", listOf("ai-task","ai-provider")),
        PC_AI("PC 작업", listOf("pc-task","pc-link")),
        TTS("음성 출력", listOf("tts")),
        HUD("HUD 제어", listOf("hud","navigation","teleprompter")),
        RECORD_ENTRY("홈 기록 진입", listOf("recording")),
        MODEL_SWITCH("AI 모델 전환", listOf("ai-provider"));
    }
    data class Input(
        val available: Boolean, val linked: Boolean,
        val voiceSource: String?, val nativeActive: Boolean?, val peerOpen: Boolean?,
        val pagePresent: Boolean, val pageAudio: Boolean, val pagePaused: Boolean,
        val pageClosing: Boolean, val decoderActive: Boolean,
        val recorder: String, val recorderOccupied: Boolean,
        val phoneInput: String, val recordRunning: Boolean, val recordStopping: Boolean,
        val recordReplay: Boolean, val recordResume: Boolean,
        val translator: Boolean, val media: Boolean, val wake: Boolean, val wakePending: Boolean,
        val mobileAi: Boolean, val voiceAi: Boolean, val computerAi: Boolean,
        val tts: Boolean, val yielded: Boolean, val hudIntent: String, val hudError: Boolean,
        val recordConflict: String?, val uiModelSwitch: Boolean, val serviceModelSwitch: Boolean?
    )
    data class Observation(val kind: Kind, val state: State, val reason: String, val facts: String = "")
    fun evaluate(i: Input): List<Observation> {
        fun o(k: Kind, s: State, r: String, f: String = "") = Observation(k,s,r,f)
        val phone = when (i.phoneInput) {
            "CAPTURING" -> o(Kind.PHONE_INPUT, State.ACTIVE, "PHONE_INPUT_ACTIVE")
            "PROCESSING" -> o(Kind.PHONE_INPUT, State.WAITING, "PHONE_INPUT_PROCESSING")
            else -> o(Kind.PHONE_INPUT, State.NO_ACTIVITY, "NO_PHONE_INPUT_REPORTED")
        }
        val switchFacts = "uiAllows=${i.uiModelSwitch} serviceAllows=${i.serviceModelSwitch ?: "unknown"}"
        val switch = when {
            !i.uiModelSwitch -> o(Kind.MODEL_SWITCH, State.RESTRICTED, "UI_SWITCH_GUARD", switchFacts)
            i.available && i.serviceModelSwitch == false -> o(Kind.MODEL_SWITCH, State.RESTRICTED, "SERVICE_SWITCH_GUARD", switchFacts)
            i.available && i.serviceModelSwitch == true -> o(Kind.MODEL_SWITCH, State.PASS, "SWITCH_PREDICATES_PASS", switchFacts)
            else -> o(Kind.MODEL_SWITCH, State.UNKNOWN, "SERVICE_SWITCH_UNKNOWN", switchFacts)
        }
        if (!i.available) return Kind.entries.map { k ->
            when (k) {
                Kind.PHONE_INPUT -> phone
                Kind.MODEL_SWITCH -> switch
                else -> o(k, State.UNKNOWN, "SERVICE_UNAVAILABLE")
            }
        }
        val voiceFacts = "source=${i.voiceSource ?: "none"} nativeActive=${i.nativeActive ?: "unknown"} peerOpen=${i.peerOpen ?: "unknown"}"
        val workloads = buildList {
            if (i.recordRunning) add(if (i.recordReplay) "record-replay" else "record-live")
            if (i.recordStopping) add("record-stopping")
            if (i.recordResume) add("record-resume")
            if (i.translator || i.media || i.wake) {
                if (i.media) add("media-caption")
                else if (i.wake) add("wake")
                else add("translation-caption")
            }
            if (i.wakePending) add("wake-pending")
            if (i.phoneInput != "NONE") add("phone-input")
        }
        val hudFacts = "intent=${i.hudIntent} page=${i.pagePresent} paused=${i.pagePaused} closing=${i.pageClosing} error=${i.hudError} physicalHud=unknown"
        return listOf(
            when {
                !i.linked -> o(Kind.VOICE_TRANSPORT, State.UNKNOWN, "LINK_NOT_CURRENT", voiceFacts)
                i.voiceSource != null -> o(Kind.VOICE_TRANSPORT, State.ACTIVE, "VOICE_SOURCE_PRESENT", voiceFacts)
                i.nativeActive == true -> o(Kind.VOICE_TRANSPORT, State.ACTIVE, "NATIVE_WAKE_ACTIVE", voiceFacts)
                i.peerOpen == true -> o(Kind.VOICE_TRANSPORT, State.WAITING, "PEER_EXIT_UNCONFIRMED", voiceFacts)
                i.nativeActive == false && i.peerOpen == false -> o(Kind.VOICE_TRANSPORT, State.NO_ACTIVITY, "NO_TRANSPORT_SOURCE", voiceFacts)
                else -> o(Kind.VOICE_TRANSPORT, State.UNKNOWN, "TRANSPORT_NOT_READ", voiceFacts)
            },
            when {
                !i.linked -> o(Kind.PAGE_AUDIO, State.UNKNOWN, "LINK_NOT_CURRENT")
                i.pagePresent && i.pageClosing -> o(Kind.PAGE_AUDIO, State.WAITING, "PAGE_CLOSING")
                i.pagePresent && i.pagePaused -> o(Kind.PAGE_AUDIO, State.RESTRICTED, "PAGE_PAUSED")
                i.pagePresent && i.pageAudio -> o(Kind.PAGE_AUDIO, State.WAITING, "PAGE_AUDIO_REQUESTED", "decoderActive=${i.decoderActive} exactLease=unknown")
                i.decoderActive -> o(Kind.PAGE_AUDIO, State.UNKNOWN, "DECODER_OWNER_UNKNOWN", "decoderActive=true exactLease=unknown")
                else -> o(Kind.PAGE_AUDIO, State.NO_ACTIVITY, "NO_PAGE_AUDIO_REQUEST")
            },
            when {
                !i.linked -> o(Kind.RECORDER, State.UNKNOWN, "LINK_NOT_CURRENT")
                i.recorderOccupied -> o(Kind.RECORDER, State.RESTRICTED, "DEVICE_RECORDER_OCCUPIED", "reported=${i.recorder}")
                i.recorder == "IDLE" -> o(Kind.RECORDER, State.NO_ACTIVITY, "DEVICE_RECORDER_IDLE_REPORTED", "reported=IDLE")
                else -> o(Kind.RECORDER, State.UNKNOWN, "DEVICE_RECORDER_UNCONFIRMED", "reported=${i.recorder}")
            },
            phone,
            o(Kind.ASR_WORKLOAD, when {
                workloads.isEmpty() -> State.NO_ACTIVITY
                (i.recordRunning && !i.recordStopping) || i.translator || i.media || i.wake || i.phoneInput == "CAPTURING" -> State.ACTIVE
                else -> State.WAITING
            },
                if (workloads.isEmpty()) "NO_ASR_WORKLOAD_REPORTED" else "ASR_RELATED_WORKLOAD",
                "workloads=${workloads.joinToString(",").ifEmpty { "none" }} exactEngineLease=unknown"),
            o(Kind.MOBILE_AI, if (i.mobileAi) State.ACTIVE else if (i.voiceAi) State.WAITING else State.NO_ACTIVITY,
                if (i.mobileAi) "MOBILE_AI_RUNNING" else if (i.voiceAi) "VOICE_AI_PENDING" else "NO_MOBILE_AI_ACTIVITY",
                "running=${i.mobileAi} voicePending=${i.voiceAi}"),
            o(Kind.PC_AI, if (i.computerAi) State.ACTIVE else State.NO_ACTIVITY, if (i.computerAi) "PC_RUNNING" else "NO_PC_ACTIVITY"),
            o(Kind.TTS, if (i.tts) State.ACTIVE else State.NO_ACTIVITY, if (i.tts) "TTS_PLAYING" else "NO_TTS_ACTIVITY"),
            when {
                !i.linked -> o(Kind.HUD, State.UNKNOWN, "LINK_NOT_CURRENT", hudFacts)
                i.yielded -> o(Kind.HUD, State.RESTRICTED, "HUD_YIELDED", hudFacts)
                i.hudError -> o(Kind.HUD, State.RESTRICTED, "HUD_ERROR_REPORTED", hudFacts)
                i.pageClosing -> o(Kind.HUD, State.WAITING, "PAGE_CLOSING", hudFacts)
                i.pagePaused -> o(Kind.HUD, State.RESTRICTED, "PAGE_PAUSED", hudFacts)
                i.pagePresent || i.hudIntent != "Idle" -> o(Kind.HUD, State.ACTIVE, "APP_DISPLAY_INTENT", hudFacts)
                else -> o(Kind.HUD, State.NO_ACTIVITY, "NO_APP_DISPLAY_INTENT", hudFacts)
            },
            if (!i.linked) o(Kind.RECORD_ENTRY, State.RESTRICTED, "LINK_REQUIRED", "scope=home-entry")
            else if (i.recordConflict != null) o(Kind.RECORD_ENTRY, State.RESTRICTED, "HOME_CONFLICT_ROUTE", "scope=home-entry route=${i.recordConflict}")
            else o(Kind.RECORD_ENTRY, State.UNKNOWN, "NO_HOME_CONFLICT_REPORTED", "scope=home-entry serviceAdmission=unknown"),
            switch
        )
    }
    fun export(rows: List<Observation>, capturedAt: Long): String = buildString {
        appendLine("[Nexus resource activity v1]")
        appendLine("capturedAt=$capturedAt count=${rows.size} scope=phone-observed-activity-and-existing-guards exclusiveLeases=partial physicalHud=unknown")
        rows.forEach { e ->
            appendLine("resource=${e.kind.name} state=${e.state} reason=${e.reason} related=${e.kind.related.joinToString(",")}" + if (e.facts.isEmpty()) "" else " ${e.facts}")
        }
        appendLine("[Nexus resource activity end]")
    }
}
