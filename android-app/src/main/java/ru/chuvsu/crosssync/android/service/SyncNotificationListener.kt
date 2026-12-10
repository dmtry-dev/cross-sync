package ru.chuvsu.crosssync.android.service

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.chuvsu.crosssync.android.data.TrustedServerStore
import ru.chuvsu.crosssync.protocol.NotificationEvent
import java.util.concurrent.ConcurrentHashMap

class SyncNotificationListener : NotificationListenerService() {

    private data class ForwardedEntry(
        val notificationId: Int,
        val packageName: String,
        val appName: String,
        val title: String,
        val text: String,
    )

    private val forwardedNotifications = ConcurrentHashMap<String, ForwardedEntry>()
    private val appNameCache = ConcurrentHashMap<String, String>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        Log.i(TAG, "NotificationListener connected")
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        Log.w(TAG, "NotificationListener disconnected")
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return

        if (shouldIgnore(sbn)) {
            Log.d(TAG, "Ignored notification: pkg=${sbn.packageName}, id=${sbn.id}")
            return
        }

        if (!TrustedServerStore.getInstance(this).isPaired()) {
            return
        }

        val (title, text) = extractContent(sbn.notification)
        if (title.isEmpty() && text.isEmpty()) {
            return
        }

        val notificationId = stableNotificationId(sbn)
        val appName = resolveAppName(sbn.packageName)

        val previous = forwardedNotifications[sbn.key]
        if (previous != null && previous.title == title && previous.text == text) {
            return
        }

        if (forwardedNotifications.size >= MAX_TRACKED_NOTIFICATIONS) {
            forwardedNotifications.clear()
        }

        val entry = ForwardedEntry(
            notificationId = notificationId,
            packageName = sbn.packageName,
            appName = appName,
            title = title,
            text = text,
        )
        forwardedNotifications[sbn.key] = entry

        val event = NotificationEvent.newBuilder()
            .setNotificationId(notificationId)
            .setPackageName(sbn.packageName)
            .setAppName(appName)
            .setTitle(title)
            .setText(text)
            .setIsRemoved(false)
            .build()

        val enqueued = SyncRuntime.enqueueNotification(event)
        Log.i(
            TAG,
            "Posted -> queued=$enqueued: app='$appName' (${sbn.packageName}), " +
                    "id=$notificationId, title='${title.take(40)}'",
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return

        val removed = forwardedNotifications.remove(sbn.key) ?: return
        if (!TrustedServerStore.getInstance(this).isPaired()) {
            return
        }

        val event = NotificationEvent.newBuilder()
            .setNotificationId(removed.notificationId)
            .setPackageName(removed.packageName)
            .setAppName(removed.appName)
            .setTitle(removed.title)
            .setText(removed.text)
            .setIsRemoved(true)
            .build()

        val enqueued = SyncRuntime.enqueueNotification(event)
        Log.i(
            TAG,
            "Removed -> queued=$enqueued: app='${removed.appName}', id=${removed.notificationId}",
        )
    }

    private fun shouldIgnore(sbn: StatusBarNotification): Boolean {
        val notification = sbn.notification ?: return true
        val flags = notification.flags

        // Собственное постоянное уведомление SyncForegroundService
        if (sbn.packageName == packageName &&
            (sbn.id == SyncForegroundService.NOTIFICATION_ID ||
                    notification.channelId == SyncForegroundService.CHANNEL_ID)
        ) {
            return true
        }

        if (sbn.packageName in IGNORED_PACKAGES) return true
        if (sbn.isOngoing) return true
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return true
        if ((flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return true
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return true

        val category = notification.category
        if (category != null && category in IGNORED_CATEGORIES) {
            return true
        }

        val extras = notification.extras
        if (extras != null) {
            val hasProgress = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0 ||
                    extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
            if (hasProgress) return true
        }

        return false
    }

    private fun extractContent(notification: Notification): Pair<String, String> {
        val extras = notification.extras

        val rawTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)
            ?: extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)
            ?: ""

        val rawText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                ?.takeLast(3)
                ?.joinToString("\n")
            ?: extras?.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)
            ?: extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)
            ?: notification.tickerText
            ?: ""

        val title = rawTitle.toString().trim().take(MAX_TITLE_LENGTH)
        val text = rawText.toString().trim().take(MAX_TEXT_LENGTH)
        return title to text
    }

    private fun resolveAppName(pkg: String): String {
        return appNameCache.computeIfAbsent(pkg) { targetPkg ->
            runCatching {
                val appInfo = packageManager.getApplicationInfo(targetPkg, 0)
                packageManager.getApplicationLabel(appInfo).toString().trim()
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: targetPkg
        }
    }

    private fun stableNotificationId(sbn: StatusBarNotification): Int {
        return sbn.key?.hashCode() ?: sbn.id
    }

    companion object {
        private const val TAG = "CrossSyncNotif"
        private const val MAX_TITLE_LENGTH = 200
        private const val MAX_TEXT_LENGTH = 1000
        private const val MAX_TRACKED_NOTIFICATIONS = 500

        private val IGNORED_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.providers.downloads",
            "com.android.bluetooth",
            "com.android.nfc",
        )

        private val IGNORED_CATEGORIES = setOf(
            Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_SYSTEM,
            Notification.CATEGORY_TRANSPORT,
            Notification.CATEGORY_NAVIGATION,
        )

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        fun isPermissionGranted(context: Context): Boolean {
            return NotificationManagerCompat
                .getEnabledListenerPackages(context)
                .contains(context.packageName)
        }
    }
}