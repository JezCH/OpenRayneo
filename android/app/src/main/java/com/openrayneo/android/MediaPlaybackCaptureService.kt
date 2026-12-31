// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Handler
import rikka.shizuku.Shizuku
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import kotlin.math.sqrt

/** Exactly one explicit playback-only capture via a fresh projection or authorized shell service.
 * No video frames, audio files, playback control, or persistent projection token. */
internal class MediaPlaybackCaptureService : Service() {
    companion object {
        private const val ACTION_START = "openrayneo.MEDIA_START"
        private const val ACTION_STOP = "openrayneo.MEDIA_STOP"
        private const val CHANNEL = "media_caption_capture"
        private const val NOTIFICATION = 72
        private const val RATE = 16_000
        private const val CHUNK = 1_600
        const val YOUTUBE = "com.google.android.youtube"

        fun youtubeUid(context: Context): Int = try {
            context.packageManager.getApplicationInfo(YOUTUBE, PackageManager.ApplicationInfoFlags.of(0)).uid
        } catch (_: PackageManager.NameNotFoundException) {
            error("YouTube 앱을 찾지 못했습니다. 허용된 다른 미디어 모드를 선택하세요.")
        }
        fun startIntent(context: Context, id: String, options: MediaCaptionOptions, code: Int?, consent: Intent?) =
            Intent(context, MediaPlaybackCaptureService::class.java).setAction(ACTION_START)
                .putExtra("id", id).putExtra("scope", options.scope.name).putExtra("backend", options.backend.name)
                .putExtra("resultCode", code ?: Activity.RESULT_CANCELED).putExtra("consent", consent)
    }

    private val main = Handler(Looper.getMainLooper())
    private var id: String? = null
    private var scope = MediaCaptionScope.ALL_MEDIA
    private var backend = MediaCaptionBackend.PROJECTION
    private var shellArgs: Shizuku.UserServiceArgs? = null
    private val clientLifetime = Binder()
    private var shellRemoteBinder: IBinder? = null
    private val shellDeath = IBinder.DeathRecipient {
        main.post { requestStop("별도 오디오 Binder 종료") }
    }
    private var stopDeadline: Runnable? = null
    private val shellConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val owner = bridge
            val session = id
            if (stopping || finished || owner == null || session == null || worker != null) return
            try {
                binder.linkToDeath(shellDeath, 0)
                shellRemoteBinder = binder
                val remote = IPlaybackCaptionCapture.Stub.asInterface(binder)
                worker = Thread({ readShellAudio(owner, session, remote) }, "openrayneo-shell-pcm").also { it.start() }
            } catch (_: Exception) {
                requestStop("별도 오디오 Binder 연결 실패")
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = requestStop("별도 오디오 서비스 연결이 종료되었습니다.")
        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = requestStop("별도 오디오 서비스를 연결할 수 없습니다.")
    }
    private var resultCode = Activity.RESULT_CANCELED
    private var consent: Intent? = null
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var bridge: BridgeService? = null
    private var bound = false
    private var worker: Thread? = null
    private var finished = false
    private val pcmProgress = MediaPcmProgress()
    private var pcmWatchdog: Runnable? = null // main only
    @Volatile private var stopping = false
    @Volatile private var stopReason: String? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val owner = (binder as? BridgeService.LocalBinder)?.service
            val session = id
            if (finished || stopping || session == null || owner == null ||
                !owner.attachMediaCapture(session, ::requestStop)) {
                requestStop("캡처 시작 요청이 취소되었거나 안경 상태가 변경되었습니다.")
                return
            }
            bridge = owner
            try {
                if (backend == MediaCaptionBackend.SHIZUKU) {
                    check(ShizukuPlayback.status() == ShizukuPlayback.Status.READY) { ShizukuPlayback.status().detail }
                    val args = ShizukuPlayback.args(this@MediaPlaybackCaptureService)
                    shellArgs = args
                    Shizuku.bindUserService(args, shellConnection)
                    return
                }
                val data = checkNotNull(consent) { "캡처 권한이 만료되었습니다." }
                consent = null
                // Android 14+: the mediaProjection foreground service is already running.
                val token = checkNotNull(getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(resultCode, data)) { "시스템 재생음 수집 권한이 없습니다." }
                projection = token
                val revoked = object : MediaProjection.Callback() {
                    override fun onStop() { requestStop("시스템에서 미디어 캡처를 종료했습니다. 다시 승인해야 합니다.") }
                }
                callback = revoked
                token.registerCallback(revoked, main)
                val capture = AudioPlaybackCaptureConfiguration.Builder(token)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                if (scope == MediaCaptionScope.YOUTUBE) capture.addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .addMatchingUid(youtubeUid(this@MediaPlaybackCaptureService))
                else capture.addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).excludeUid(Process.myUid())
                val config = capture.build()
                worker = Thread({ readAudio(owner, session, config) }, "openrayneo-media-pcm").also { it.start() }
            } catch (failure: Exception) { finish(failure.message ?: "미디어 캡처 시작 실패") }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            // Retain the attempt owner long enough to report its terminal
            // callback; finish() clears it. Old IDs are fenced by BridgeService.
            requestStop("안경 연결 서비스가 종료되었습니다.")
        }
        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = requestStop("안경 연결 서비스를 사용할 수 없습니다.")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (id != null && intent.getStringExtra("id") == id) {
                val owner = bridge
                if (owner != null) owner.stopMediaCaptureByUser(checkNotNull(id))
                else requestStop(null)
            } else if (id == null) stopSelf()
            return START_NOT_STICKY
        }
        if (id != null) return START_NOT_STICKY
        if (intent?.action != ACTION_START) { stopSelf(); return START_NOT_STICKY }
        id = intent.getStringExtra("id")
        resultCode = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED)
        consent = intent.getParcelableExtra("consent", Intent::class.java)
        try {
            backend = MediaCaptionBackend.valueOf(intent.getStringExtra("backend") ?: MediaCaptionBackend.PROJECTION.name)
            check(!id.isNullOrBlank()) { "재생음 세션이 없습니다." }
            if (backend == MediaCaptionBackend.PROJECTION) check(resultCode == Activity.RESULT_OK && consent != null) { "새 시스템 캡처 승인이 필요합니다." }
            else check(consent == null && ShizukuPlayback.status() == ShizukuPlayback.Status.READY) { "별도 오디오 권한이 준비되지 않았습니다." }
            scope = MediaCaptionScope.valueOf(checkNotNull(intent.getStringExtra("scope")))
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "미디어 자막", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, NOTIFICATION,
                Intent(this, BridgeService::class.java).setAction("STOP_MEDIA_CAPTURE")
                    .setData(android.net.Uri.parse("openrayneo-media://stop/" + id)).putExtra("id", id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_pause)
                .setContentTitle("OpenRayneo 미디어 자막")
                .setContentText("휴대폰 내부 재생음 처리 · 음원 저장 안 함")
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "중지", stop).build())
                .build()
            if (backend == MediaCaptionBackend.SHIZUKU && android.os.Build.VERSION.SDK_INT < 34) startForeground(NOTIFICATION, notification, 0)
            else startForeground(NOTIFICATION, notification, if (backend == MediaCaptionBackend.SHIZUKU) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            bound = bindService(Intent(this, BridgeService::class.java), connection, Context.BIND_AUTO_CREATE)
            check(bound) { "안경 연결 서비스에 접근할 수 없습니다." }
        } catch (failure: Exception) { finish(failure.message ?: "미디어 서비스 시작 실패") }
        return START_NOT_STICKY
    }

    private fun readAudio(owner: BridgeService, session: String, config: AudioPlaybackCaptureConfiguration) {
        var recorder: AudioRecord? = null
        var failure: String? = null
        try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "이 기기에서 16kHz 내부 재생음 수집을 준비할 수 없습니다 ($min)." }
            val record = AudioRecord.Builder()
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(min * 2, CHUNK * 2 * 4))
                .setAudioPlaybackCaptureConfig(config).build()
            recorder = record
            check(record.state == AudioRecord.STATE_INITIALIZED && record.sampleRate == RATE && record.channelCount == 1) {
                "내부 재생음 형식이 16kHz 모노와 일치하지 않습니다."
            }
            if (stopping) return
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "내부 재생음 수집 시작 실패" }
            pumpAudio(owner, session) { pcm -> record.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING) }
        } catch (e: Exception) { if (!stopping) failure = e.message ?: "내부 오디오 처리 실패" }
        finally {
            recorder?.let { record ->
                runCatching { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
                runCatching { record.release() }
            }
            val reason = failure ?: stopReason
            main.post { finish(reason) }
        }
    }

    private fun readShellAudio(owner: BridgeService, session: String, remote: IPlaybackCaptionCapture) {
        var failure: String? = null
        try {
            if (stopping) return
            remote.startCapture(clientLifetime)
            var lastCheck = 0L
            pumpAudio(owner, session) { pcm ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastCheck >= 500) {
                    check(ShizukuPlayback.status() == ShizukuPlayback.Status.READY) { "별도 오디오 권한이 종료되었습니다." }
                    lastCheck = now
                }
                val chunk = remote.readPcm()
                check(chunk.size % 2 == 0 && chunk.size <= pcm.size * 2) { "잘못된 별도 오디오 데이터 크기" }
                val count = chunk.size / 2
                for (i in 0 until count) pcm[i] = ((chunk[2 * i].toInt() and 0xff) or (chunk[2 * i + 1].toInt() shl 8)).toShort()
                count
            }
        } catch (e: Exception) {
            if (!stopping) failure = e.message ?: "화면 공유 없는 오디오 수집 실패"
        } finally {
            runCatching { remote.stopCapture() }
            val reason = failure ?: stopReason
            main.post { finish(reason) }
        }
    }

    /** The initial PCM deadline belongs to BridgeService. Once it succeeds,
     * monitor actual positive reads even if the capture worker blocks in Binder.
     * Silent PCM is still progress; no automatic backend/permission fallback. */
    private fun watchPcm(owner: BridgeService, session: String) {
        pcmWatchdog?.let(main::removeCallbacks)
        val task = object : Runnable {
            override fun run() {
                if (pcmWatchdog !== this || finished || stopping ||
                    owner.mediaCaptionState.id != session ||
                    owner.mediaCaptionState.phase != MediaCapturePhase.CAPTURING) {
                    if (pcmWatchdog === this) pcmWatchdog = null
                    return
                }
                if (pcmProgress.stalledAt(SystemClock.elapsedRealtime())) {
                    pcmWatchdog = null
                    // The existing stop path also invalidates ASR/HUD ownership
                    // and has a bounded service teardown if the reader is stuck.
                    owner.stopMediaCaptureAttempt(session, "15초 동안 내부 재생음 PCM 공급 중단 · 재생/캡처 연결 확인 필요")
                    return
                }
                main.postDelayed(this, MediaPcmProgress.CHECK_MS)
            }
        }
        pcmWatchdog = task
        task.run()
    }

    private fun cancelPcmWatchdog() {
        pcmWatchdog?.let(main::removeCallbacks)
        pcmWatchdog = null
    }

    private fun pumpAudio(owner: BridgeService, session: String, read: (ShortArray) -> Int) {
        val started = SystemClock.elapsedRealtime()
        val pcm = ShortArray(CHUNK)
        var samples = 0L
        var dropped = 0L
        var lastReport = 0L
        var firstPcm: Long? = null
        var nonzero = false
        try {
            while (!stopping) {
                val count = read(pcm)
                if (count < 0) error("내부 재생음 읽기 오류 ($count)")
                if (stopping) break
                val now = SystemClock.elapsedRealtime()
                if (count == 0) {
                    if (now - lastReport >= 500) {
                        lastReport = now
                        val total = samples; val lost = dropped; val first = firstPcm; val heard = nonzero
                        main.post { if (!finished) owner.mediaCaptureStats(session, total, lost, 0.0, first, heard) }
                    }
                    Thread.sleep(10); continue
                }
                pcmProgress.received(count, now)
                if (firstPcm == null) {
                    firstPcm = now - started
                    // A running reader is not evidence of receiving audio. The
                    // owner keeps its start watchdog until real PCM arrives.
                    main.post {
                        if (!finished && !stopping) {
                            owner.mediaCaptureStarted(session)
                            watchPcm(owner, session)
                        }
                    }
                }
                samples += count
                var energy = 0.0
                for (i in 0 until count) { val v = pcm[i] / 32768.0; energy += v * v }
                val rms = sqrt(energy / count)
                nonzero = nonzero || rms > 0.0001
                // A consumer exception has not acknowledged this chunk.
                dropped += count
                if (owner.acceptMediaPcm(session, pcm, count, rms > 0.0001)) dropped -= count
                if (now - lastReport >= 500) {
                    lastReport = now
                    val total = samples; val lost = dropped; val first = firstPcm; val heard = nonzero
                    main.post { if (!finished) owner.mediaCaptureStats(session, total, lost, rms, first, heard) }
                }
            }
        } finally {
            // Preserve the attempt's terminal totals on normal stop and read/consumer failure.
            // The same worker posts finish() afterwards; a stuck Binder may still time out.
            val total = samples; val lost = dropped; val first = firstPcm; val heard = nonzero
            main.post { if (!finished) owner.mediaCaptureStats(session, total, lost, 0.0, first, heard, terminal = true) }
        }
    }

    /** Main-thread stop; worker owns AudioRecord teardown, never join it on UI thread. */
    private fun requestStop(reason: String?) {
        if (finished) return
        cancelPcmWatchdog()
        if (reason != null) stopReason = reason
        stopping = true
        consent = null
        if (worker == null) finish(stopReason)
        else if (stopDeadline == null) {
            // A Binder read may never return. Do not depend on its finally
            // block or the host's handler after a revocation/disconnect.
            stopDeadline = Runnable { finish(stopReason ?: "미디어 캡처 종료 확인 시간 초과") }
                .also { main.postDelayed(it, 2_000) }
        }
    }

    private fun finish(reason: String?, stop: Boolean = true) {
        if (finished) return
        finished = true
        stopping = true
        cancelPcmWatchdog()
        stopDeadline?.let(main::removeCallbacks); stopDeadline = null
        shellRemoteBinder?.let { runCatching { it.unlinkToDeath(shellDeath, 0) } }
        shellRemoteBinder = null
        consent = null
        projection?.let { token ->
            callback?.let { runCatching { token.unregisterCallback(it) } }
            runCatching { token.stop() }
        }
        callback = null; projection = null
        shellArgs?.let { args -> runCatching { Shizuku.unbindUserService(args, shellConnection, true) } }
        shellArgs = null
        id?.let { session -> bridge?.mediaCaptureEnded(session, reason) }
        bridge = null
        if (bound) { bound = false; unbindService(connection) }
        if (stop) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }

    override fun onDestroy() {
        finish(stopReason ?: "미디어 캡처 서비스 종료", stop = false)
        super.onDestroy()
    }
}
