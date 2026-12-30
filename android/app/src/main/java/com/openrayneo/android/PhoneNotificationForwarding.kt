// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.KeyguardManager
import android.app.Notification
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log

/** Only live notifications, explicit per-app opt-in. No content database, AI route or replay queue. */
internal object PhoneNotificationForwarding {
    private fun prefs(context: Context) = context.getSharedPreferences("phone_notification_forwarding", Context.MODE_PRIVATE)
    // Choosing apps is explicit opt-in; no extra master switch is needed unless
    // the user has explicitly set it to off. No selected apps means no forwarding.
    fun enabled(context: Context) = prefs(context).getBoolean("enabled", allowed(context).isNotEmpty())
    fun allowed(context: Context): Set<String> = prefs(context).getStringSet("packages", emptySet()).orEmpty().toSet()
    private fun eligiblePackage(pkg: String) = !pkg.startsWith("com.openrayneo.") && pkg != NavigationFeed.PACKAGE
    data class Setup(val enabled: Boolean, val eligibleCount: Int)
    fun setup(context: Context): Setup {
        val selected = allowed(context)
        return Setup(prefs(context).getBoolean("enabled", selected.isNotEmpty()), selected.count(::eligiblePackage))
    }
    fun lockedMetadata(context: Context) = prefs(context).getBoolean("lockedMetadata", false)
    fun setLockedMetadata(context: Context, value: Boolean) { prefs(context).edit().putBoolean("lockedMetadata", value).apply(); reset() }
    fun previews(context: Context): Set<String> = prefs(context).getStringSet("previews", emptySet()).orEmpty().toSet()
    fun setEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean("enabled", value).apply(); reset() }
    /** One explicit action, never changes app selection or preview consent. */
    fun enableSelectedIncludingLocked(context: Context) {
        if (allowed(context).isEmpty()) return
        prefs(context).edit().putBoolean("enabled", true).putBoolean("lockedMetadata", true).apply()
        reset()
    }
    fun setAllowed(context: Context, packages: Set<String>) {
        prefs(context).edit().putStringSet("packages", packages).putStringSet("previews", previews(context).intersect(packages)).apply()
        reset()
    }
    fun setPreview(context: Context, pkg: String, value: Boolean) {
        if (pkg !in allowed(context)) return
        val previous = previews(context)
        prefs(context).edit().putStringSet("previews", if (value) previous + pkg else previous - pkg).apply()
        reset()
    }

    data class Preview(val title: String, val body: String, val sourceAppId: String, val sourcePostedAt: Long)
    var deliver: ((Preview) -> Boolean)? = null
    private val deliveryGate = NotificationDeliveryGate()

    fun reset(keepRecent: Boolean = false) = deliveryGate.reset(keepRecent)
    fun removed(key: String) = deliveryGate.removed(key)
    fun onPosted(context: Context, item: StatusBarNotification) {
        // A malformed third-party notification must not escape the Android
        // listener callback and interrupt subsequent unrelated notifications.
        try { forward(context, item) }
        catch (failure: Exception) {
            Log.w("OpenRayneo", "휴대폰 알림 처리 실패: ${failure.javaClass.simpleName}")
        }
    }

    private fun forward(context: Context, item: StatusBarNotification) {
        val sink = deliver ?: return
        val pkg = item.packageName
        if (!enabled(context) || pkg !in allowed(context) || !eligiblePackage(pkg)) return
        if (item.user != android.os.Process.myUserHandle()) return
        val notification = item.notification
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 ||
            notification.visibility == Notification.VISIBILITY_SECRET ||
            notification.category == Notification.CATEGORY_NAVIGATION ||
            (notification.flags and Notification.FLAG_ONGOING_EVENT != 0 && notification.category != Notification.CATEGORY_CALL)) return
        val unlocked = !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
            context.getSystemService(PowerManager::class.java).isInteractive
        if (!unlocked && !lockedMetadata(context)) return
        val now = SystemClock.elapsedRealtime()
        if (!deliveryGate.canAttempt(now)) return
        val appName = runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        // Stock Android recognizes additional call-state signals even when CATEGORY_CALL is absent.
        // A hint is sufficient to redact the preview, but never grants forwarding permission.
        val callSignal = CallNotificationSignal.matches(notification.category, pkg, notification.channelId)
        val message = NotificationPreviewPolicy.body(unlocked && pkg in previews(context) && !callSignal) {
            val extras = notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            // Stock 1.0.30's native event allowlist includes bigText and textLines.
            // Keep the existing compact preview first; only fill a missing body.
            // Do not forward an inbox's entire history.
            val body = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                .ifBlank { extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty() }
                .ifBlank {
                    extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                        ?.lastOrNull { !it.isNullOrBlank() }?.toString().orEmpty()
                }
            title to body
        }
        val preview = Preview(NotificationPreviewPolicy.title(appName, pkg), message, pkg, item.postTime)
        // Only digest text already permitted for display, never hidden extras.
        val event = NotificationDeliveryGate.Event(item.key, item.uid, item.id, notification.channelId,
            item.postTime, NotificationDeliveryGate.digest(preview.body), packageName = pkg)
        deliveryGate.deliverIfNew(event, now) { sink(preview) }
    }
}
