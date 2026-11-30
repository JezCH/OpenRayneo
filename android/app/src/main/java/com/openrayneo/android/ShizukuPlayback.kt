// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/** Optional ADB-shell provider. Never starts Shizuku, changes app-ops, or requests root. */
internal object ShizukuPlayback {
    enum class Status(val detail: String) {
        OFFLINE("Shizuku 서비스가 실행되지 않았습니다."),
        UNSUPPORTED("Shizuku v13 이상 ADB(무선 디버깅) 모드만 지원합니다."),
        PERMISSION("별도 오디오 서비스 권한이 필요합니다."),
        READY("별도 오디오 서비스 권한 허용됨 · 자막 시작 가능")
    }
    fun status(): Status = runCatching {
        when {
            !Shizuku.pingBinder() -> Status.OFFLINE
            Shizuku.getVersion() < 13 || Shizuku.getUid() != 2000 -> Status.UNSUPPORTED
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> Status.PERMISSION
            else -> Status.READY
        }
    }.getOrDefault(Status.OFFLINE)
    fun requestPermission() {
        check(status() == Status.PERMISSION) { status().detail }
        Shizuku.requestPermission(7361)
    }
    fun args(context: Context) = Shizuku.UserServiceArgs(ComponentName(context.packageName, PlaybackCaptionUserService::class.java.name))
        .daemon(false).processNameSuffix("caption_pcm").tag("caption_pcm").version(BuildConfig.VERSION_CODE)
}
