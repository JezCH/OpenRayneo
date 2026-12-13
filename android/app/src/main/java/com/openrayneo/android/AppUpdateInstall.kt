// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

internal object AppUpdateInstall {
    const val ACTION = "com.openrayneo.android.validation.UPDATE_RESULT"

    // One authoritative record of where the install really is. AppUpdateInstallPolicy
    // decides what each move means and what the screen may claim from it.
    var state by mutableStateOf(UpdateInstallState()); private set
    var confirmation by mutableStateOf<Intent?>(null); private set

    val sessionId: Int? get() = state.sessionId
    val status: String get() = state.status
    val stage: UpdateInstallStage? get() = state.stage
    val view: UpdateInstallView get() = UpdateInstallPolicy.view(state)
    // Android owns a committed session; abandoning it from here no longer works.
    val canCancel: Boolean get() = state.sessionId != null && state.stage != UpdateInstallStage.COMMITTING

    private var confirmationLaunched = false
    // Application context only; used by the installer callback that outlives a screen.
    private var app: Context? = null
    private var installer: PackageInstaller? = null

    private val sessionCallback = object : PackageInstaller.SessionCallback() {
        override fun onCreated(sessionId: Int) = Unit
        override fun onBadgingChanged(sessionId: Int) = Unit
        override fun onActiveChanged(sessionId: Int, active: Boolean) = Unit
        override fun onProgressChanged(sessionId: Int, progress: Float) {
            state = UpdateInstallPolicy.sessionProgress(state, sessionId, progress)
        }
        override fun onFinished(sessionId: Int, success: Boolean) {
            if (sessionId != state.sessionId) return
            val next = UpdateInstallPolicy.sessionFinished(state, sessionId, success)
            if (next != state && !success) app?.let { DiagnosticTrace.recordApp(it, DiagnosticIncidentKind.UPDATE_INSTALL_UNSUCCESSFUL) }
            state = next
            unregister()
            if (success) persistInstalled()
        }
    }

    private fun remember(context: Context) { app = context.applicationContext }

    private fun prefs(context: Context) = context.getSharedPreferences("validation_update_install", Context.MODE_PRIVATE)

    // Track the real session instead of guessing: Android reports the copy progress here
    // and the commit result through onFinished.
    private fun register(context: Context) {
        val current = context.packageManager.packageInstaller
        if (installer === current) return
        unregister()
        runCatching { current.registerSessionCallback(sessionCallback, Handler(Looper.getMainLooper())) }
            .onSuccess { installer = current }
    }

    private fun unregister() {
        val current = installer ?: return
        installer = null
        runCatching { current.unregisterSessionCallback(sessionCallback) }
    }

    private fun persistInstalled() {
        val context = app ?: return
        val stored = prefs(context)
        val target = stored.getLong("targetVersion", -1L)
        val editor = stored.edit().remove("session")
        if (target > 0) editor.putLong("lastInstalledVersion", target)
        editor.apply()
    }

    private fun clear(context: Context) {
        prefs(context).edit().remove("session").remove("targetVersion").apply()
        confirmation = null; confirmationLaunched = false
        unregister()
        state = UpdateInstallState()
    }

    // Consume a confirmation once per session, even if the user taps while the
    // automatic approval effect is also scheduled. Restore only on launch failure.
    fun launchConfirmation(context: Context, intent: Intent) {
        if (confirmation !== intent || confirmationLaunched) return
        confirmationLaunched = true
        confirmation = null
        try {
            context.startActivity(intent)
            state = UpdateInstallPolicy.awaitingApproval(state)
        } catch (e: Exception) {
            confirmationLaunched = false
            confirmation = intent
            DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_CONFIRMATION_LAUNCH_FAILURE)
            throw e
        }
    }

    // Explicit recovery route for a verified cached APK. Let the system installer
    // own its session, instead of committing another app-managed session.
    suspend fun openSystemInstaller(context: Context, candidate: AppUpdate.Candidate, idle: () -> Boolean) {
        check(AppUpdate.supported && context.packageName == AppUpdate.PACKAGE)
        check(sessionId == null && idle()) { "진행 중인 설치나 기능을 먼저 종료하세요" }
        check(context.packageManager.canRequestPackageInstalls()) { "이 앱의 외부 APK 설치 허용이 필요합니다" }
        val apk = AppUpdate.verifiedCachedApk(context, candidate)
        currentCoroutineContext().ensureActive()
        check(sessionId == null && idle()) { "새 작업이 시작되어 설치를 보류합니다" }
        val uri = Uri.Builder().scheme("content").authority(context.packageName + ".update-apk")
            .appendPath(apk.name).build()
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("OpenRayneo update", uri)
        try { context.startActivity(intent) } catch (error: Exception) {
            DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_SYSTEM_HANDOFF_FAILURE)
            throw error
        }
        state = UpdateInstallState(status = "시스템 설치 화면을 열었습니다 · 설치 승인 후 앱을 다시 열어 버전을 확인하세요")
    }

    // Restore only our own install request; verify the running version separately from installer callbacks.
    fun restore(context: Context) {
        remember(context)
        if (!AppUpdate.supported || sessionId != null || state.busy) return
        val stored = prefs(context)
        val target = stored.getLong("targetVersion", -1L)
        val current = BuildConfig.VERSION_CODE.toLong()
        if (target > 0 && current == target) {
            stored.edit().putLong("lastInstalledVersion", target).remove("session").remove("targetVersion").apply()
            unregister()
            state = UpdateInstallPolicy.installed(UpdateInstallState(), current)
            return
        }
        val id = stored.getInt("session", -1)
        if (id < 0) {
            // The installed version is confirmed once; the next launch starts clean.
            if (stored.getLong("lastInstalledVersion", -1L) == current) {
                stored.edit().remove("lastInstalledVersion").apply()
                if (state.stage == null) state = UpdateInstallPolicy.installed(UpdateInstallState(), current)
            }
            return
        }
        val session = runCatching { context.packageManager.packageInstaller.getSessionInfo(id) }.getOrNull()
        if (session == null) {
            stored.edit().remove("session").remove("targetVersion").apply()
            state = UpdateInstallPolicy.interrupted(UpdateInstallState(), null, null, current)
            DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_INSTALL_INTERRUPTED)
            return
        }
        if (session.appPackageName != context.packageName) { clear(context); return }
        // A committed session belongs to Android until it reports a result.
        state = if (session.isActive) UpdateInstallPolicy.resuming(UpdateInstallState(), id, session.progress, current)
            else UpdateInstallPolicy.interrupted(UpdateInstallState(), id, session.progress, current)
        if (state.stage == UpdateInstallStage.INTERRUPTED) DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_INSTALL_INTERRUPTED)
        register(context)
    }

    suspend fun install(context: Context, candidate: AppUpdate.Candidate, apk: File, idle: () -> Boolean) {
        check(AppUpdate.supported && context.packageName == AppUpdate.PACKAGE)
        check(sessionId == null && idle()) { "진행 중인 기능을 먼저 종료하세요" }
        remember(context)
        val pm = context.packageManager
        check(pm.canRequestPackageInstalls()) { "이 앱의 외부 APK 설치 허용이 필요합니다" }
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(candidate.size)
            // A verified self-update needs no extra 업데이트/취소 sheet. Android installs it
            // without user action when the installer holds REQUEST_INSTALL_PACKAGES (checked
            // above), the APK targets a current API level (this build targets 36, above the
            // 29/31/33/34 thresholds of Android 13..16) and the installer updates itself.
            // Platforms or OEM policies that still want a tap answer with
            // STATUS_PENDING_USER_ACTION, which keeps the manual approval path working.
            // setRequestUpdateOwnership is not requested: the platform accepts it only on an
            // initial installation (a no-op on updates) and requires ENFORCE_UPDATE_OWNERSHIP.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = try { installer.createSession(params) } catch (error: Exception) {
            DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_SESSION_CREATE_FAILURE)
            state = UpdateInstallPolicy.failure(UpdateInstallState(), "Android 설치 세션 생성 실패")
            throw error
        }
        if (!prefs(context).edit().putInt("session", id).putLong("targetVersion", candidate.code.toLong()).commit()) {
            DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_SESSION_SAVE_FAILURE)
            state = UpdateInstallPolicy.failure(UpdateInstallState(), "설치 요청 상태 저장 실패")
            installer.abandonSession(id)
            error("설치 요청 상태 저장 실패")
        }
        confirmation = null
        confirmationLaunched = false
        state = UpdateInstallPolicy.verifying(id)
        register(context)
        var committed = false
        var deferred = false
        var precommitFailure: DiagnosticIncidentKind? = null
        try {
            withContext(Dispatchers.IO) {
                AppUpdate.verifyArchive(context, candidate, apk)
                withContext(Dispatchers.Main) { state = UpdateInstallPolicy.copied(UpdateInstallPolicy.staging(state), 0f) }
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                installer.openSession(id).use { session ->
                    apk.inputStream().use { input ->
                        session.openWrite("base.apk", 0, candidate.size).use { out ->
                            val bytes = ByteArray(64 * 1024)
                            var size = 0L
                            var lastUpdate = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(bytes)
                                if (n < 0) break
                                size += n
                                check(size <= candidate.size)
                                digest.update(bytes, 0, n)
                                out.write(bytes, 0, n)
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastUpdate >= 200L || size == candidate.size) {
                                    val copied = UpdateInstallPolicy.fraction(size, candidate.size)
                                    withContext(Dispatchers.Main) { state = UpdateInstallPolicy.copied(state, copied) }
                                    lastUpdate = now
                                }
                            }
                            check(size == candidate.size && digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == candidate.digest) { "설치 파일 해시 불일치" }
                            withContext(Dispatchers.Main) { if (state.stage == UpdateInstallStage.STAGING) state = state.copy(status = "설치 파일 저장 완료 · 설치 세션 마무리 중") }
                            session.fsync(out)
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            deferred = !idle()
            check(!deferred) { "새 작업이 시작되어 설치를 보류합니다" }
            val callback = PendingIntent.getBroadcast(context, id,
                Intent(context, AppUpdateInstallReceiver::class.java).setAction(ACTION).putExtra("updateSessionId", id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            withContext(Dispatchers.Main) { state = UpdateInstallPolicy.beginCommit(state) }
            installer.openSession(id).use { session -> session.commit(callback.intentSender); committed = true }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!deferred && !committed) {
                val kind = if (state.stage == UpdateInstallStage.COMMITTING) DiagnosticIncidentKind.UPDATE_SUBMIT_FAILURE
                    else DiagnosticIncidentKind.UPDATE_VERIFY_STAGE_FAILURE
                precommitFailure = kind
                DiagnosticTrace.recordApp(context, kind)
            }
            throw error
        } finally {
            if (!committed) {
                runCatching { installer.abandonSession(id) }
                clear(context)
                precommitFailure?.let { state = UpdateInstallPolicy.failure(UpdateInstallState(), it.label) }
            }
        }
    }

    fun result(context: Context, intent: Intent) {
        val id = intent.getIntExtra("updateSessionId", -1)
        if (id < 0 || intent.action != ACTION || prefs(context).getInt("session", -1) != id) return
        remember(context)
        if (sessionId == null) state = state.copy(sessionId = id)
        if (id != sessionId) return
        val resultStatus = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (resultStatus) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirmationLaunched) return
                confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirmation == null && state.stage != UpdateInstallStage.FAILED)
                    DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_CONFIRMATION_MISSING)
                state = UpdateInstallPolicy.pendingConfirmation(state, confirmation != null)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val target = prefs(context).getLong("targetVersion", -1L)
                val running = BuildConfig.VERSION_CODE.toLong()
                persistInstalled()
                unregister()
                confirmation = null
                state = UpdateInstallPolicy.installed(state, if (target > 0) target else running)
            }
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty().take(240)
                prefs(context).edit().remove("session").remove("targetVersion").apply()
                unregister()
                confirmation = null
                DiagnosticTrace.recordApp(context, if (resultStatus == PackageInstaller.STATUS_FAILURE_ABORTED)
                    DiagnosticIncidentKind.UPDATE_INSTALL_ABORTED else DiagnosticIncidentKind.UPDATE_INSTALL_RESULT_FAILURE)
                state = UpdateInstallPolicy.failure(state, message)
            }
        }
    }

    fun cancel(context: Context) {
        val id = sessionId ?: return
        runCatching { context.packageManager.packageInstaller.abandonSession(id) }
            .onSuccess {
                prefs(context).edit().remove("session").remove("targetVersion").apply()
                unregister()
                confirmation = null
                state = UpdateInstallPolicy.cancelled(state)
            }
            .onFailure {
                DiagnosticTrace.recordApp(context, DiagnosticIncidentKind.UPDATE_CANCEL_FAILURE)
                state = state.copy(status = "설치 요청을 취소할 수 없습니다. Android 설치 상태를 확인하세요.")
            }
    }
}

class AppUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.packageName == AppUpdate.PACKAGE) AppUpdateInstall.result(context, intent)
    }
}


// Non-exported, grant-only, read-only provider. It exposes exactly a named
// verified-update cache file, never records, models or arbitrary private paths.
class AppUpdateApkProvider : ContentProvider() {
    override fun onCreate() = true

    private fun apk(uri: Uri): File {
        val app = context ?: throw FileNotFoundException()
        val name = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        if (app.packageName != AppUpdate.PACKAGE ||
            uri.authority != app.packageName + ".update-apk" ||
            !name.matches(Regex("validation-[0-9]+-[0-9a-f]{64}\\.apk"))) throw FileNotFoundException()
        val dir = File(app.noBackupFilesDir, "verified-app-update").canonicalFile
        val file = File(dir, name)
        if (file.canonicalFile != file || !file.isFile || file.length() !in 1..AppUpdate.MAX_APK)
            throw FileNotFoundException()
        return file
    }

    override fun getType(uri: Uri) = "application/vnd.android.package-archive"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = apk(uri)
        val columns = projection?.toList()?.toTypedArray() ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    OpenableColumns.DISPLAY_NAME -> file.name
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        return ParcelFileDescriptor.open(apk(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
