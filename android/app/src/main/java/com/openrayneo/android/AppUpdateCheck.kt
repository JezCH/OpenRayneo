// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import org.json.JSONObject

/** Foreground-only metadata checks and local new-version alerts. No automatic APK download, install or user data upload. */
internal class AppUpdateCheck(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("validation_update_check", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var downloadJob: Job? = null
    var downloading by mutableStateOf(false); private set
    var downloadCandidate by mutableStateOf<AppUpdate.Candidate?>(null); private set
    var downloaded by mutableStateOf<File?>(null); private set
    var downloadProgress by mutableStateOf(0L); private set
    var downloadTotal by mutableStateOf(0L); private set
    var downloadStatus by mutableStateOf(""); private set
    var downloadFailed by mutableStateOf(false); private set

    fun startDownload(item: AppUpdate.Candidate, forceFull: Boolean = false) {
        check(!checking && error.isBlank() && candidate == item && downloadJob == null) { "최신 업데이트 정보를 확인하세요" }
        downloadCandidate = item; downloaded = null; downloadProgress = 0L; downloadFailed = false
        downloadTotal = if (forceFull) item.size else item.transferSize
        downloadStatus = if (!forceFull && item.delta != null) "변경 패치 다운로드 및 APK 복원 중" else "APK 확보 및 무결성 확인 중"
        downloading = true
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                downloaded = AppUpdate.download(app, item, forceFull) { count ->
                    kotlinx.coroutines.withContext(Dispatchers.Main) { downloadProgress = count }
                }
                downloadStatus = "다운로드 및 인증서 검증 완료"
            } catch (e: CancellationException) {
                downloadStatus = "다운로드 취소"; throw e
            } catch (e: Exception) {
                downloadFailed = true
                DiagnosticTrace.recordApp(app, DiagnosticIncidentKind.UPDATE_DOWNLOAD_FAILURE)
                downloadStatus = e.message?.take(300) ?: "업데이트 다운로드 실패"
            } finally {
                downloading = false; downloadJob = null
            }
        }
        downloadJob = work; work.start()
    }
    fun cancelDownload() { downloadJob?.cancel() }
    private val period = 6 * 60 * 60 * 1000L
    private val retry = 15 * 60 * 1000L
    var automatic by mutableStateOf(prefs.getBoolean("automatic", true)); private set
    var checking by mutableStateOf(false); private set
    var lastCheckedAt by mutableStateOf(prefs.getLong("successAt", 0L)); private set
    var candidate by mutableStateOf(readCandidate()); private set
    var error by mutableStateOf(prefs.getString("error", "").orEmpty()); private set

    private fun readCandidate(): AppUpdate.Candidate? {
        if (!AppUpdate.supported) return null
        return runCatching {
            val json = JSONObject(prefs.getString("candidate", "").orEmpty())
            val code = json.getLong("code")
            val name = json.getString("name")
            val url = json.getString("url")
            val size = json.getLong("size")
            val digest = json.getString("digest")
            val signer = json.getString("signer")
            require(code > BuildConfig.VERSION_CODE && code <= Int.MAX_VALUE &&
                url == "https://github.com/JezCH/OpenRayneo/releases/download/validation-v$code/OpenRayneo-validation.apk" &&
                size in 1..AppUpdate.MAX_APK && Regex("[0-9a-f]{64}").matches(digest) &&
                Regex("[0-9a-f]{64}").matches(signer) && name.length <= 100)
            AppUpdate.Candidate(code, name, json.getString("notes").take(4000), url, size, digest, signer,
                json.optJSONObject("delta")?.let { runCatching { AppUpdate.parseDelta(it, code, size) }.getOrNull() })
        }.getOrNull()
    }

    val summary: String get() = when {
        checking -> "업데이트 확인 중"
        error.isNotBlank() -> "최근 확인 실패 · 다시 확인 가능"
        candidate != null -> "새 버전 " + candidate!!.name
        lastCheckedAt > 0L -> "마지막 확인 시 공개 업데이트 채널에 새 버전 없음"
        else -> "검증 버전 확인 · 다운로드 · 설치"
    }

    fun lastCheckedLabel(): String = if (lastCheckedAt <= 0L) "확인 기록 없음" else
        DateFormat.getDateFormat(app).format(java.util.Date(lastCheckedAt)) + " " +
            DateFormat.getTimeFormat(app).format(java.util.Date(lastCheckedAt))

    private val notificationTag = "validation-update"
    private val notificationId = 1
    private val channelId = "validation-update-available"

    private fun clearUpdateAlert() {
        runCatching { app.getSystemService(NotificationManager::class.java).cancel(notificationTag, notificationId) }
    }

    private fun notifyAvailable(item: AppUpdate.Candidate?) {
        if (!automatic || item == null || item.code <= BuildConfig.VERSION_CODE) {
            clearUpdateAlert()
            return
        }
        if (item.code <= prefs.getLong("lastNotifiedCode", 0L)) return
        // A denied permission or muted channel must not mark this version notified.
        // Re-evaluate after the user returns from Android settings.
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(channelId, "소프트웨어 업데이트",
                NotificationManager.IMPORTANCE_DEFAULT))
            if (manager.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE) return
            val open = PendingIntent.getActivity(app, 0,
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val alert = Notification.Builder(app, channelId)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("EDITH 새 업데이트 v${item.code}")
                .setContentText("앱에서 업데이트를 확인하고 설치할 수 있습니다.")
                .setContentIntent(open).setAutoCancel(true).build()
            manager.notify(notificationTag, notificationId, alert)
            prefs.edit().putLong("lastNotifiedCode", item.code).apply()
        }
    }

    fun changeAutomatic(enabled: Boolean) {
        automatic = enabled
        prefs.edit().putBoolean("automatic", enabled).apply()
        if (enabled) refresh(false) else clearUpdateAlert()
    }

    fun refresh(force: Boolean) {
        if (!AppUpdate.supported || job != null || (!force && !automatic)) return
        val now = System.currentTimeMillis()
        val last = prefs.getLong("attemptAt", 0L)
        val interval = if (error.isBlank() && lastCheckedAt > 0L) period else retry
        // Manual refresh is allowed, but rapid repeat taps must not spend quota.
        if (last > 0L && now >= last && now - last < (if (force) 30_000L else interval)) {
            if (automatic && error.isBlank() && lastCheckedAt > 0L && now >= lastCheckedAt && now - lastCheckedAt < period)
                notifyAvailable(candidate)
            return
        }
        prefs.edit().putLong("attemptAt", now).apply()
        checking = true
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = AppUpdate.checkLatest(app)
                candidate = result
                error = ""
                lastCheckedAt = System.currentTimeMillis()
                val editor = prefs.edit().putLong("successAt", lastCheckedAt).remove("error")
                if (result == null) editor.remove("candidate") else editor.putString("candidate", JSONObject()
                    .put("code", result.code).put("name", result.name).put("notes", result.notes)
                    .put("url", result.url).put("size", result.size).put("digest", result.digest)
                    .put("signer", result.signer).put("delta", result.delta?.json()).toString())
                editor.apply()
                notifyAvailable(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticTrace.recordApp(app, DiagnosticIncidentKind.UPDATE_CHECK_FAILURE)
                error = e.message?.take(300) ?: "업데이트 확인 실패"
                candidate = null
                prefs.edit().putString("error", error).remove("candidate").apply()
                clearUpdateAlert()
            } finally {
                checking = false
                job = null
            }
        }
        job = work
        work.start()
    }

    fun close() { scope.cancel() }
}
