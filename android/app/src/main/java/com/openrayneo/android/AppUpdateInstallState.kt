// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * What the update screen may say while an APK is installed in place.
 *
 * Every value here comes from evidence: bytes this app actually wrote into the
 * PackageInstaller session, the progress Android reports back for that session,
 * and the commit result. There is no timer, extrapolation or synthetic
 * percentage, so a stage is only shown while it is really happening.
 */
internal enum class UpdateInstallStage {
    // Verification and copying happen inside this app before the session is committed.
    VERIFYING, STAGING,
    // COMMITTING is the point where Android itself installs the staged APK.
    // CONFIRMING means the platform asked for a tap (first install or OEM policy).
    COMMITTING, CONFIRMING,
    // Terminal states; Android's own result is the only way to reach them.
    INSTALLED, FAILED, CANCELLED,
    // A session survived the process that created it and no result reached us yet.
    INTERRUPTED,
}

internal data class UpdateInstallState(
    val stage: UpdateInstallStage? = null,
    val sessionId: Int? = null,
    // 0..1 bytes copied into the installer session (measured here or reported by Android).
    val copied: Float? = null,
    // 0..1 progress Android reports for the session after commit, when it reports any.
    val installing: Float? = null,
    val status: String = "",
) {
    val busy: Boolean
        get() = stage == UpdateInstallStage.VERIFYING || stage == UpdateInstallStage.STAGING ||
            stage == UpdateInstallStage.COMMITTING || stage == UpdateInstallStage.CONFIRMING
}

/** One row of the update progress panel: what is happening and what the bar shows. */
internal data class UpdateInstallView(
    val step: Int,
    val headline: String,
    val detail: String,
    val fraction: Float?,
    val indeterminate: Boolean,
    val finished: Boolean = false,
    val error: Boolean = false,
)

internal object UpdateInstallPolicy {
    const val STEPS = 4

    private val terminal = setOf<UpdateInstallStage?>(
        UpdateInstallStage.INSTALLED, UpdateInstallStage.FAILED, UpdateInstallStage.CANCELLED)

    fun fraction(copied: Long, total: Long): Float? =
        if (copied < 0L || total <= 0L) null else (copied.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)

    private fun percent(value: Float) = (value.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100).toString() + "%"

    // Android can report the same percentage twice or briefly step back while it
    // rewrites a block; a progress bar that jumps backwards reads as a restart.
    fun newer(incoming: Float?, previous: Float?): Float? {
        if (incoming == null || incoming.isNaN() || incoming < 0f) return previous
        val clamped = incoming.coerceAtMost(1f)
        return if (previous == null) clamped else maxOf(previous, clamped)
    }

    fun verifying(sessionId: Int): UpdateInstallState = UpdateInstallState(
        stage = UpdateInstallStage.VERIFYING, sessionId = sessionId, status = "설치 파일 서명·해시 검증 중")

    fun staging(state: UpdateInstallState): UpdateInstallState =
        if (state.sessionId == null) state else state.copy(
            stage = UpdateInstallStage.STAGING, copied = null, installing = null,
            status = "설치 파일을 Android 설치 세션으로 복사 중")

    fun copied(state: UpdateInstallState, fraction: Float?): UpdateInstallState =
        if (state.stage != UpdateInstallStage.STAGING) state
        else state.copy(copied = newer(fraction, state.copied))

    // Reached only after the whole APK was written and fsynced into the session, so the copy is complete here.
    fun beginCommit(state: UpdateInstallState): UpdateInstallState =
        if (state.stage != UpdateInstallStage.STAGING) state
        else state.copy(
            stage = UpdateInstallStage.COMMITTING, copied = 1f, installing = null,
            status = "Android가 설치를 진행 중입니다")

    /**
     * PackageInstaller.SessionCallback.onProgressChanged. The callback is delivered for
     * every session this app created, so anything but the tracked session is dropped.
     */
    fun sessionProgress(state: UpdateInstallState, sessionId: Int, progress: Float?): UpdateInstallState {
        if (state.sessionId != sessionId) return state
        return when (state.stage) {
            UpdateInstallStage.STAGING -> state.copy(copied = newer(progress, state.copied))
            UpdateInstallStage.COMMITTING -> state.copy(installing = newer(progress, state.installing))
            else -> state
        }
    }

    /** PackageInstaller.SessionCallback.onFinished(sessionId, success). */
    fun sessionFinished(state: UpdateInstallState, sessionId: Int, success: Boolean): UpdateInstallState {
        if (state.sessionId != sessionId || state.stage in terminal) return state
        return if (success) state.copy(
            stage = UpdateInstallStage.INSTALLED, installing = null,
            status = "설치 완료 · 앱이 다시 시작되면 실행 버전을 확인합니다")
        else state.copy(
            stage = UpdateInstallStage.FAILED, installing = null,
            status = "Android가 설치를 완료하지 못했습니다 · 기존 앱 유지")
    }

    /** commit() returned STATUS_PENDING_USER_ACTION: the platform wants a tap after all. */
    fun pendingConfirmation(state: UpdateInstallState, hasIntent: Boolean): UpdateInstallState = when {
        !hasIntent -> state.copy(
            stage = UpdateInstallStage.FAILED,
            status = "설치 확인 정보를 받지 못했습니다 · 취소 후 다시 시도하세요")
        else -> state.copy(
            stage = UpdateInstallStage.CONFIRMING, installing = null,
            status = "Android 설치 확인이 필요합니다 · 확인을 누르면 설치가 진행됩니다")
    }

    /** The approval activity was actually opened; Android owns the install from here. */
    fun awaitingApproval(state: UpdateInstallState): UpdateInstallState = state.copy(
        stage = UpdateInstallStage.COMMITTING, installing = null,
        status = "Android 설치 확인 화면을 열었습니다 · 승인 후 Android가 설치를 진행합니다")

    fun installed(state: UpdateInstallState, version: Long): UpdateInstallState = state.copy(
        stage = UpdateInstallStage.INSTALLED, sessionId = null, copied = null, installing = null,
        status = "설치 완료 · 실행 버전 " + version + " 확인")

    fun failure(state: UpdateInstallState, message: String): UpdateInstallState {
        if (state.stage == UpdateInstallStage.CANCELLED) return state
        return state.copy(
            stage = UpdateInstallStage.FAILED, sessionId = null, copied = null, installing = null,
            status = "설치 실패 · " + (message.ifBlank { "Android가 설치를 완료하지 못했습니다" }))
    }

    fun cancelled(state: UpdateInstallState): UpdateInstallState = state.copy(
        stage = UpdateInstallStage.CANCELLED, sessionId = null, copied = null, installing = null,
        status = "설치 요청 취소 · 설치된 앱은 그대로입니다")

    /** A stored session exists but Android already dropped it (or the copy never finished). */
    fun interrupted(state: UpdateInstallState, sessionId: Int?, progress: Float?, current: Long): UpdateInstallState =
        if (progress != null && progress > 0f) state.copy(
            stage = UpdateInstallStage.INTERRUPTED, sessionId = sessionId, copied = progress, installing = null,
            status = "이전 설치 요청이 남아 있습니다 · 취소 후 다시 시도하세요 (현재 " + current + ")")
        else state.copy(
            stage = UpdateInstallStage.INTERRUPTED, sessionId = sessionId, copied = null, installing = null,
            status = "이전 설치 세션이 끝났지만 실행 버전 확인 전입니다 · 다시 시도하세요 (현재 " + current + ")")

    /** A committed session is still being installed by Android when the app restarts. */
    fun resuming(state: UpdateInstallState, sessionId: Int, progress: Float?, current: Long): UpdateInstallState =
        state.copy(
            stage = UpdateInstallStage.COMMITTING, sessionId = sessionId,
            copied = if (progress != null) 1f else null, installing = progress,
            status = "Android가 이전 설치 요청을 진행 중입니다 · 실행 버전 " + current + " 확인 대기")

    fun download(fraction: Float?): UpdateInstallView = UpdateInstallView(
        step = 1, headline = "다운로드 중",
        detail = if (fraction == null) "업데이트 파일을 받는 중입니다" else "수신 " + percent(fraction),
        fraction = fraction, indeterminate = fraction == null)

    fun view(state: UpdateInstallState): UpdateInstallView = when (state.stage) {
        null -> UpdateInstallView(step = 0, headline = "", detail = "", fraction = null, indeterminate = false)
        UpdateInstallStage.VERIFYING -> UpdateInstallView(
            step = 2, headline = "설치 파일 검증 중", detail = state.status, fraction = null, indeterminate = true)
        UpdateInstallStage.STAGING -> {
            val copied = state.copied
            UpdateInstallView(
                step = 2, headline = "설치 파일 복사 중",
                detail = if (copied == null) "Android 설치 세션에 APK를 쓰는 중입니다" else "복사 " + percent(copied),
                fraction = copied, indeterminate = copied == null)
        }
        UpdateInstallStage.COMMITTING -> {
            val progress = state.installing
            UpdateInstallView(
                step = 3, headline = "설치 중",
                detail = if (progress != null) "Android 설치 진행 " + percent(progress) else state.status,
                fraction = progress, indeterminate = progress == null)
        }
        UpdateInstallStage.CONFIRMING -> UpdateInstallView(
            step = 3, headline = "설치 확인 대기", detail = state.status, fraction = null, indeterminate = false)
        UpdateInstallStage.INSTALLED -> UpdateInstallView(
            step = 4, headline = "설치 완료", detail = state.status, fraction = null, indeterminate = false,
            finished = true)
        UpdateInstallStage.FAILED -> UpdateInstallView(
            step = 3, headline = "설치 실패", detail = state.status, fraction = null, indeterminate = false,
            error = true)
        UpdateInstallStage.CANCELLED -> UpdateInstallView(
            step = 0, headline = "설치 취소", detail = state.status, fraction = null, indeterminate = false)
        UpdateInstallStage.INTERRUPTED -> UpdateInstallView(
            step = 2, headline = "설치 결과 미확인", detail = state.status, fraction = null, indeterminate = false,
            error = true)
    }
}
