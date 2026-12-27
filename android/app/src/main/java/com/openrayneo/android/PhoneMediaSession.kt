// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore

/** A single explicitly selected Android session, shared by phone controls and local wake
 * commands. Never choose another player on failure, broadcast a media key, or retry a write.
 * Tokens and metadata are process-local, never persisted or included in AI context. */
internal object PhoneMediaSession {
    data class Track(val token: MediaSession.Token, val pkg: String, val app: String,
                     val title: String, val artist: String, val mediaId: String,
                     val playback: Int, val actions: Long, val position: Long, val duration: Long) {
        val status: String get() = when (playback) {
            PlaybackState.STATE_PLAYING -> "재생 중"
            PlaybackState.STATE_PAUSED -> "일시 정지"
            PlaybackState.STATE_STOPPED -> "정지"
            PlaybackState.STATE_BUFFERING -> "버퍼링"
            PlaybackState.STATE_CONNECTING -> "연결 중"
            else -> "재생 상태 미확인"
        }
        fun supports(action: LocalMediaPolicy.Action): Boolean {
            val mask = when (action) {
                LocalMediaPolicy.Action.READ -> return true
                LocalMediaPolicy.Action.PLAY -> PlaybackState.ACTION_PLAY
                LocalMediaPolicy.Action.PAUSE -> PlaybackState.ACTION_PAUSE
                LocalMediaPolicy.Action.NEXT -> PlaybackState.ACTION_SKIP_TO_NEXT
                LocalMediaPolicy.Action.PREVIOUS -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
                LocalMediaPolicy.Action.SEARCH -> PlaybackState.ACTION_PLAY_FROM_SEARCH
            }
            return actions and mask != 0L
        }
        fun label(): String = listOf(title.ifBlank { "제목 미확인" }, artist).filter { it.isNotBlank() }.joinToString(" · ")
    }
    data class Snapshot(val tracks: List<Track> = emptyList(), val selected: MediaSession.Token? = null,
                        val status: String = "미디어 세션 미확인", val authorized: Boolean = false) {
        val current get() = tracks.singleOrNull { it.token == selected }
    }
    /** One optional readback of a successfully submitted transport command.
     * No authority to dispatch another command or choose a different session. */
    data class Readback internal constructor(val before: Track, val action: LocalMediaPolicy.Action,
                                             val revision: Long)
    data class Result(val message: String, val dispatched: Boolean = false, val observed: Boolean = false,
                      val readback: Readback? = null)
    /** Provider-exposed queue entries, not inferred catalog search results. */
    data class QueueEntry(val id: Long, val mediaId: String, val title: String, val subtitle: String)
    data class ReviewedQueue(val token: MediaSession.Token, val entries: List<QueueEntry>,
                             val activeId: Long, val total: Int, val revision: Long)
    private const val MAX_QUEUE = 50
    const val READBACK_DELAY_MS = 750L
    private var selected: MediaSession.Token? = null
    // All command entrypoints share the main-thread owner. A later write
    // (including an uncertain submission) or selection change retires old receipts.
    private var commandRevision = 0L
    private fun changeSelection(token: MediaSession.Token?) {
        if (selected != token) {
            selected = token
            commandRevision++
        }
    }
    private val voiceRequests = linkedSetOf<String>()

    private fun mainThread() = check(Looper.myLooper() == Looper.getMainLooper()) { "미디어 작업은 현재 휴대폰 서비스에서 처리합니다." }
    // A cached MediaController is not proof of current listener authorization.
    // Retire the selected token and its receipts whenever loss is observed.
    private fun permitted(context: Context): Boolean {
        val granted = runCatching {
            context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(
                ComponentName(context, NavigationNotifications::class.java))
        }.getOrDefault(false)
        if (!granted) changeSelection(null)
        return granted
    }

    private fun controllers(context: Context): List<MediaController> {
        check(permitted(context)) { "알림 접근 권한 필요" }
        return context.getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(context, NavigationNotifications::class.java))
            .filter { it.packageName != context.packageName && !it.packageName.startsWith("com.android.server.telecom") }
            .distinctBy { it.sessionToken }
    }
    private fun safe(value: CharSequence?): String =
        value?.toString().orEmpty().take(180).map { if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it }
            .joinToString("").trim().let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }

    private fun track(context: Context, controller: MediaController): Track {
        val metadata = controller.metadata
        val playback = controller.playbackState
        val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0L } ?: -1L
        val position = LocalMediaPolicy.playbackPosition(playback?.position ?: -1L, duration,
            playback?.state == PlaybackState.STATE_PLAYING, playback?.lastPositionUpdateTime ?: 0L,
            SystemClock.elapsedRealtime(), playback?.playbackSpeed ?: 0f)
        val pkg = controller.packageName
        val app = runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        return Track(controller.sessionToken, pkg, safe(app), safe(metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
            .ifBlank { safe(metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)) },
            safe(metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)).ifBlank { safe(metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)) },
            safe(metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)),
            playback?.state ?: PlaybackState.STATE_NONE, playback?.actions ?: 0L, position, duration)
    }
    fun snapshot(context: Context): Snapshot {
        mainThread()
        if (!permitted(context)) {
            changeSelection(null)
            return Snapshot(status = "알림 접근 권한 필요")
        }
        val rows = try { controllers(context).map { track(context, it) } }
        catch (error: Exception) {
            changeSelection(null)
            return if (permitted(context)) Snapshot(status = "미디어 세션 조회 실패 · 권한과 재생 앱 확인", authorized = true)
                else Snapshot(status = "알림 접근 권한 필요")
        }
        if (!permitted(context)) return Snapshot(status = "알림 접근 권한 필요")
        if (rows.none { it.token == selected }) changeSelection(null)
        return Snapshot(rows, selected, when {
            rows.isEmpty() -> "휴대폰 재생 앱을 먼저 여세요"
            selected == null -> "제어할 재생 세션 선택"
            else -> "선택 세션 연결"
        }, authorized = true)
    }
    fun select(context: Context, token: MediaSession.Token) {
        mainThread()
        check(snapshot(context).tracks.any { it.token == token }) { "재생 세션이 변경되었습니다. 다시 선택하세요." }
        changeSelection(token)
    }
    fun clear() { mainThread(); changeSelection(null); voiceRequests.clear() }

    private fun queueOwner(context: Context, expected: MediaSession.Token): MediaController {
        check(permitted(context) && selected == expected) { "선택한 재생 세션 또는 권한이 변경되었습니다." }
        return checkNotNull(controllers(context).singleOrNull { it.sessionToken == expected }) {
            "선택한 재생 세션이 종료되었습니다."
        }
    }
    private fun queueSnapshot(owner: MediaController): ReviewedQueue {
        val revision = commandRevision
        val playback = checkNotNull(owner.playbackState) { "재생 앱의 상태를 확인하세요." }
        check(playback.actions and PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM != 0L) {
            "선택한 앱은 재생 목록에서 곡 선택을 지원하지 않습니다."
        }
        val rows = owner.queue.orEmpty()
        check(rows.isNotEmpty()) { "재생 앱이 공개한 재생 목록이 없습니다." }
        val ids = rows.map { it.queueId }
        check(ids.none { it == -1L } && ids.distinct().size == ids.size) { "재생 목록의 항목 식별자가 불명확합니다." }
        val entries = rows.take(MAX_QUEUE).map { row ->
            val description = row.description
            QueueEntry(row.queueId, safe(description.mediaId), safe(description.title), safe(description.subtitle))
        }
        check(entries.any { it.title.isNotBlank() }) { "재생 목록의 곡 정보를 확인할 수 없습니다." }
        return ReviewedQueue(owner.sessionToken, entries, playback.activeQueueItemId, rows.size, revision)
    }
    fun readQueue(context: Context, expected: MediaSession.Token): ReviewedQueue {
        mainThread()
        val revision = commandRevision
        val reviewed = queueSnapshot(queueOwner(context, expected))
        check(permitted(context) && selected == expected && reviewed.revision == revision && commandRevision == revision) {
            "선택한 재생 세션 또는 권한이 변경되었습니다. 재생 목록을 다시 읽으세요."
        }
        return reviewed
    }
    fun selectQueueItem(context: Context, reviewed: ReviewedQueue, entry: QueueEntry): Result {
        mainThread()
        check(entry.title.isNotBlank() && entry in reviewed.entries) { "검토한 재생 목록에서 곡을 선택하세요." }
        // A prior review must not revive when a token is selected again, or after another write.
        fun reviewCurrent() = permitted(context) && selected == reviewed.token && reviewed.revision == commandRevision
        check(reviewCurrent()) { "재생 목록 확인이 만료되었습니다. 다시 읽으세요." }
        val owner = queueOwner(context, reviewed.token)
        val current = queueSnapshot(owner)
        check(reviewCurrent()) { "재생 목록 확인이 만료되었습니다. 다시 읽으세요." }
        check(current.entries == reviewed.entries && current.total == reviewed.total) {
            "재생 목록이 변경되었습니다. 다시 읽으세요."
        }
        if (current.activeId == entry.id) return Result("이미 선택된 재생 목록 항목입니다.", observed = true)
        val controls = owner.transportControls
        check(reviewCurrent()) { "재생 목록 확인이 만료되었습니다. 다시 읽으세요." }
        val revision = ++commandRevision
        try { controls.skipToQueueItem(entry.id) }
        catch (_: Exception) { return Result("곡 선택 결과 미확인 · 자동 재전송하지 않음", dispatched = true) }
        val observed = runCatching {
            val after = queueSnapshot(queueOwner(context, reviewed.token))
            permitted(context) && selected == reviewed.token && commandRevision == revision &&
                after.activeId == entry.id && after.entries.singleOrNull { it.id == entry.id } == entry
        }.getOrDefault(false)
        return if (observed) Result("재생 목록 선택 확인 · 실제 음원 재생은 재생 앱에서 확인하세요.", true, true)
            else Result("곡 선택 요청 전달 · 실제 선택 결과 미확인", true)
    }

    fun execute(context: Context, action: LocalMediaPolicy.Action, allowed: () -> Boolean = { true },
                requestId: String? = null, expected: MediaSession.Token? = selected, searchTarget: String? = null): Result {
        mainThread()
        if (!allowed()) return Result("미디어 요청 만료 · 실행하지 않음")
        val search = if (action == LocalMediaPolicy.Action.SEARCH)
            searchTarget?.let(LocalMediaPolicy::searchSpec) ?: return Result("곡 또는 가수 검색어를 확인하세요.")
        else null
        if (requestId != null) {
            if (!voiceRequests.add(requestId)) return Result("이미 처리한 음성 요청 · 다시 실행하지 않음")
            while (voiceRequests.size > 32) voiceRequests.remove(voiceRequests.first())
        }
        val before = snapshot(context)
        val item = before.current ?: return Result(before.status)
        if (!allowed()) return Result("미디어 요청 만료 · 실행하지 않음")
        if (expected != item.token || !permitted(context) || selected != item.token)
            return Result("선택 세션 또는 권한 변경 · 실행하지 않음")
        if (action == LocalMediaPolicy.Action.READ)
            return Result("${item.app} · ${item.status}\n${item.label()}", observed = true)
        if (!item.supports(action)) return Result("선택 앱이 ${action.label} 동작을 제공하지 않습니다.")
        if ((action == LocalMediaPolicy.Action.PLAY && item.playback == PlaybackState.STATE_PLAYING) ||
            (action == LocalMediaPolicy.Action.PAUSE && item.playback == PlaybackState.STATE_PAUSED))
            return Result("이미 ${item.status}입니다.", observed = true)

        // Re-resolve the exact token before dispatch, never another app/session.
        val owner = try { controllers(context).singleOrNull { it.sessionToken == item.token } }
        catch (error: Exception) { null }
        if (!permitted(context) || owner == null || !allowed() || selected != item.token)
            return Result("선택 세션 또는 권한 변경 · 실행하지 않음")
        val live = try { track(context, owner) } catch (error: Exception) { return Result("선택 세션 상태 미확인 · 실행하지 않음") }
        if (!live.supports(action)) return Result("지원 동작 변경 · 실행하지 않음")
        if (action in setOf(LocalMediaPolicy.Action.NEXT, LocalMediaPolicy.Action.PREVIOUS) &&
            (item.mediaId != live.mediaId || item.title != live.title || item.artist != live.artist))
            return Result("현재 곡이 변경되었습니다. 다시 확인하세요.")
        val controls = try { owner.transportControls } catch (error: Exception) {
            return Result("선택 세션 상태 미확인 · 실행하지 않음")
        }
        if (!allowed()) return Result("미디어 요청 만료 · 실행하지 않음")
        if (!permitted(context) || selected != item.token)
            return Result("선택 세션 또는 권한 변경 · 실행하지 않음")
        val revision = ++commandRevision
        try {
            when (action) {
                LocalMediaPolicy.Action.PLAY -> controls.play()
                LocalMediaPolicy.Action.PAUSE -> controls.pause()
                LocalMediaPolicy.Action.NEXT -> controls.skipToNext()
                LocalMediaPolicy.Action.PREVIOUS -> controls.skipToPrevious()
                LocalMediaPolicy.Action.SEARCH -> {
                    val spec = checkNotNull(search)
                    val extras = android.os.Bundle().apply {
                        spec.artist?.let { putString(MediaStore.EXTRA_MEDIA_ARTIST, it) }
                        spec.title?.let { putString(MediaStore.EXTRA_MEDIA_TITLE, it) }
                        when {
                            spec.title != null -> putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
                            spec.artist != null -> putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
                            else -> Unit
                        }
                    }
                    controls.playFromSearch(spec.query, extras)
                }
                LocalMediaPolicy.Action.READ -> error("read is not a command")
            }
        } catch (error: Exception) { return Result("${action.label} 결과 미확인 · 자동 재전송하지 않음", dispatched = true) }
        // A search callback has no correlation to the actual matched song. Never
        // claim it played the requested song even if metadata changes immediately.
        if (action == LocalMediaPolicy.Action.SEARCH)
            return Result("선택한 재생 앱에 검색 재생 요청 전달 · 곡 일치 및 재생 결과 미확인. 재생 정보를 확인하세요.", dispatched = true)
        val receipt = Readback(live, action, revision)
        val after = snapshot(context)
        if (!allowed() || !after.authorized || selected != item.token)
            return Result("${action.label} 요청 전달 · 실제 변경 미확인", dispatched = true)
        val observed = observeReadback(receipt, after)
        return if (observed != null) Result(observed, true, true)
            else Result("${action.label} 요청 전달 · 실제 변경 미확인. 재생 정보를 다시 확인하세요.", true,
                readback = receipt)
    }

    /** Use the one-shot phone or voice refresh; never retry playback.
     * A state observed after the request is not proof that this command caused it. */
    fun observeReadback(receipt: Readback, snapshot: Snapshot): String? {
        mainThread()
        if (receipt.revision != commandRevision || selected != receipt.before.token) return null
        val before = receipt.before
        val after = snapshot.current?.takeIf { snapshot.authorized && it.token == before.token } ?: return null
        val observed = when (receipt.action) {
            LocalMediaPolicy.Action.PLAY -> after.playback == PlaybackState.STATE_PLAYING
            LocalMediaPolicy.Action.PAUSE -> after.playback == PlaybackState.STATE_PAUSED
            LocalMediaPolicy.Action.NEXT, LocalMediaPolicy.Action.PREVIOUS ->
                (before.mediaId.isNotBlank() && after.mediaId.isNotBlank() && before.mediaId != after.mediaId) ||
                    (before.title.isNotBlank() && after.title.isNotBlank() && (before.title != after.title || before.artist != after.artist))
            LocalMediaPolicy.Action.READ, LocalMediaPolicy.Action.SEARCH -> false
        }
        return if (observed) "${receipt.action.label} 요청 후 선택 세션 상태 확인\n${after.status} · ${after.label()}" else null
    }
}
