// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Binder
import android.os.IBinder
import android.os.Process
import androidx.annotation.Keep

/** One lease per successful start attempt, even when Android reuses a client binder.
 * All access is serialized by the service monitor. A retired death callback
 * cannot acquire authority over a later capture. */
internal class PlaybackCaptureOwner<T : Any> {
    class Lease<T : Any>(val client: T)
    var current: Lease<T>? = null
        private set

    fun claim(client: T): Lease<T> {
        check(current == null) { "Playback capture already owned" }
        return Lease(client).also { current = it }
    }

    fun owns(lease: Lease<T>): Boolean = current === lease
    fun retire(): Lease<T>? = current.also { current = null }
}

/**
 * Narrow, explicitly approved shell-only PCM service. Architecture reference:
 * scrcpy AudioPlaybackCapture (Apache-2.0) and AOSP AudioPolicyMix::mixMatch.
 * LOOP_BACK_RENDER with privileged media capture disabled honors capture opt-outs.
 * Shell attribution pattern: android-realtime-voice-isolation (MIT) research.
 * No DSP, arbitrary shell commands, pure loopback, or app-op changes.
 */
@Keep
@SuppressLint("PrivateApi", "MissingPermission")
class PlaybackCaptionUserService @Keep constructor(private val context: Context) : IPlaybackCaptionCapture.Stub() {
    private val appUid = context.applicationInfo.uid
    private val owners = PlaybackCaptureOwner<IBinder>()
    private var ownerDeath: IBinder.DeathRecipient? = null
    private var record: AudioRecord? = null
    private var policy: Any? = null
    private var unregister: java.lang.reflect.Method? = null
    private val buffer = ShortArray(1600)

    private fun checkApp() {
        check(Process.myUid() == 2000 && Binder.getCallingUid() == appUid && appUid in 10000..99999) {
            "승인된 기본 사용자 앱의 ADB 오디오 서비스만 허용됩니다."
        }
    }

    @Synchronized override fun startCapture(clientLifetime: IBinder) {
        checkApp()
        check(record == null && owners.current == null) { "오디오 수집이 이미 실행 중입니다." }
        val identity = Binder.clearCallingIdentity()
        try {
            val lease = owners.claim(clientLifetime)
            val death = IBinder.DeathRecipient {
                synchronized(this) {
                    if (owners.owns(lease)) releaseLocked()
                }
            }
            ownerDeath = death
            clientLifetime.linkToDeath(death, 0)
            installShellAttribution()
            val next = openRecord()
            record = next
            check(next.state == AudioRecord.STATE_INITIALIZED && next.sampleRate == 16000 &&
                next.channelCount == 1 && next.audioFormat == AudioFormat.ENCODING_PCM_16BIT) { "16kHz mono PCM 미지원" }
            next.startRecording()
            check(next.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "별도 오디오 시작 실패" }
        } catch (failure: Throwable) {
            releaseLocked()
            throw IllegalStateException("별도 재생음 수집 실패: " + (failure.cause?.message ?: failure.message ?: failure.javaClass.simpleName))
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun readPcm(): ByteArray {
        checkApp()
        val next = checkNotNull(record) { "오디오 세션 종료" }
        val identity = Binder.clearCallingIdentity()
        try {
            val count = next.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            check(count >= 0) { "별도 PCM 읽기 실패 ($count)" }
            return ByteArray(count * 2).also { bytes ->
                for (i in 0 until count) {
                    val sample = buffer[i].toInt()
                    bytes[2 * i] = sample.toByte()
                    bytes[2 * i + 1] = (sample shr 8).toByte()
                }
            }
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun stopCapture() {
        checkApp()
        val identity = Binder.clearCallingIdentity()
        try { releaseLocked() } finally { Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun destroy() {
        check(Process.myUid() == 2000 && Binder.getCallingUid() in setOf(appUid, 2000)) { "잘못된 종료 요청" }
        val identity = Binder.clearCallingIdentity()
        try { releaseLocked() } finally { Binder.restoreCallingIdentity(identity) }
        Process.killProcess(Process.myPid())
    }

    private fun releaseLocked() {
        // Revoke before unlinking or touching resources: unlink may race a
        // queued death notification, including one for the same binder.
        val lease = owners.retire()
        val death = ownerDeath
        ownerDeath = null
        if (lease != null && death != null)
            runCatching { lease.client.unlinkToDeath(death, 0) }
        record?.let { next ->
            runCatching { if (next.recordingState == AudioRecord.RECORDSTATE_RECORDING) next.stop() }
            runCatching { next.release() }
        }
        record = null
        val current = policy
        policy = null
        if (current != null) {
            val released = runCatching { checkNotNull(unregister).invoke(null, current) }.isSuccess
            if (!released) Process.killProcess(Process.myPid())
        }
        unregister = null
    }

    private fun openRecord(): AudioRecord {
        val rules = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val rbType = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val rb = rbType.getConstructor().newInstance()
        val intType = Int::class.javaPrimitiveType!!
        val boolType = Boolean::class.javaPrimitiveType!!
        rbType.getMethod("setTargetMixRole", intType).invoke(rb, rules.getField("MIX_ROLE_PLAYERS").getInt(null))
        val usageRule = rules.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
        val uidRule = rules.getField("RULE_MATCH_UID").getInt(null)
        val add = rbType.getMethod("addMixRule", intType, Any::class.java)
        for (usage in intArrayOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)) {
            add.invoke(rb, usageRule, AudioAttributes.Builder().setUsage(usage).build())
        }
        // Primary Android user only; reject work-profile or other-user audio.
        add.invoke(rb, rules.getField("RULE_MATCH_USERID").getInt(null), 0)
        rbType.getMethod("excludeMixRule", intType, Any::class.java).invoke(rb, uidRule, appUid)
        rbType.getMethod("excludeMixRule", intType, Any::class.java).invoke(rb, uidRule, Process.myUid())
        rbType.getMethod("allowPrivilegedPlaybackCapture", boolType).invoke(rb, false)
        rbType.getMethod("voiceCommunicationCaptureAllowed", boolType).invoke(rb, false)
        val rule = rbType.getMethod("build").invoke(rb)
        val mixType = Class.forName("android.media.audiopolicy.AudioMix")
        val mbType = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mb = mbType.getConstructor(rules).newInstance(rule)
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        mbType.getMethod("setFormat", AudioFormat::class.java).invoke(mb, format)
        mbType.getMethod("setRouteFlags", intType).invoke(mb, mixType.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null))
        val mix = mbType.getMethod("build").invoke(mb)
        val policyType = Class.forName("android.media.audiopolicy.AudioPolicy")
        val pbType = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val pb = pbType.getConstructor(Context::class.java).newInstance(context)
        pbType.getMethod("addMix", mixType).invoke(pb, mix)
        val created = checkNotNull(pbType.getMethod("build").invoke(pb))
        val register = AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", policyType).apply { isAccessible = true }
        unregister = AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyType).apply { isAccessible = true }
        check(register.invoke(null, created) == 0) { "AudioPolicy 등록 거절" }
        policy = created
        return policyType.getMethod("createAudioRecordSink", mixType).invoke(created, mix) as AudioRecord
    }

    /** Attribution is the actual shell process identity, not a changed app permission. */
    private fun installShellAttribution() {
        val source = AttributionSource.Builder(Process.myUid()).setPackageName("com.android.shell").build()
        val application = runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
        for (wrapper in listOfNotNull(context, application)) {
            var base = wrapper
            while (base is ContextWrapper && base.baseContext !== base) base = base.baseContext
            var type: Class<*>? = base.javaClass
            var field: java.lang.reflect.Field? = null
            while (type != null && field == null) {
                val candidate = type
                field = runCatching { candidate.getDeclaredField("mAttributionSource") }.getOrNull()
                type = candidate.superclass
            }
            checkNotNull(field) { "ADB 오디오 attribution 미지원" }.apply { isAccessible = true }.set(base, source)
        }
    }
}
