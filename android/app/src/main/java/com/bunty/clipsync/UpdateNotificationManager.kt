package com.bunty.clipsync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat

/** Posts system notifications for app updates and announcements, and persists pending updates. */
object UpdateNotificationManager {

    private const val CHANNEL_ID = "clipsync_updates"
    private const val CHANNEL_NAME = "App Updates"

    // Updates use 1001; announcements use 1002 so both can coexist in the shade.
    private const val NOTIFICATION_ID = 1001

    private const val PREFS_NAME = "update_prefs"
    private const val KEY_PENDING_VERSION = "pending_version"
    private const val KEY_PENDING_URL = "pending_url"
    private const val KEY_PENDING_NOTES = "pending_notes"
    private const val KEY_HAS_PENDING = "has_pending_update"

    private const val GITHUB_RELEASES_URL =
        "https://github.com/WinShell-Bhanu/Clipsync/releases/latest"

    fun showUpdateNotification(
        context: Context,
        version: String,
        releaseNotes: String,
        downloadUrl: String = GITHUB_RELEASES_URL,
        isTrusted: Boolean = true
    ) {
        createNotificationChannel(context)

        val resolvedUrl = downloadUrl.ifBlank { GITHUB_RELEASES_URL }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val installActionPendingIntent = PendingIntent.getActivity(
            context, 1, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val laterPendingIntent = PendingIntent.getBroadcast(
            context, 2, Intent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title: String
        val shortText: String
        val expandedText: String

        if (isTrusted) {
            title = "ClipSync Update Available 🚀"
            shortText = "Version $version is ready to download!"
            expandedText = "Version $version is ready!\n\n${releaseNotes.take(150)}"
        } else {
            val host = UrlAllowlistManager.extractHost(resolvedUrl)
            title = "⚠️ Update from untrusted source"
            shortText = "Version $version links to $host (not in your trusted domains)"
            expandedText = "⚠️ Version $version links to an untrusted domain: $host\n\n" +
                "This URL was not recognised as a trusted source. " +
                "Proceed only if you trust this domain.\n\n${releaseNotes.take(100)}"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(shortText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)
            .addAction(
                R.drawable.ic_launcher_foreground,
                if (isTrusted) "Install Now" else "Open Anyway",
                installActionPendingIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Later",
                laterPendingIntent
            )
            .build()

        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    fun showAnnouncementNotification(
        context: Context,
        title: String,
        body: String,
        actionLabel: String = "Open",
        actionUrl: String = "",
        isTrusted: Boolean = true
    ) {
        createNotificationChannel(context)

        val parsedActionUri = if (actionUrl.isNotBlank()) {
            runCatching { Uri.parse(actionUrl) }.getOrNull()?.takeIf { uri ->
                val scheme = uri.scheme?.lowercase()
                (scheme == "https" || scheme == "http") && !uri.host.isNullOrBlank()
            }
        } else {
            null
        }
        val openIntent = if (parsedActionUri != null) {
            Intent(Intent.ACTION_VIEW, parsedActionUri).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        } else {
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }

        // Request codes 10–12 keep announcement PendingIntents distinct from update codes (0–2).
        val contentPendingIntent = PendingIntent.getActivity(
            context, 10, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val actionPendingIntent = PendingIntent.getActivity(
            context, 11, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissPendingIntent = PendingIntent.getBroadcast(
            context, 12, Intent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val displayTitle: String
        val displayBody: String

        if (!isTrusted && actionUrl.isNotBlank()) {
            val host = UrlAllowlistManager.extractHost(actionUrl)
            displayTitle = "⚠️ $title"
            displayBody = "Links to untrusted domain: $host\n\n$body"
        } else {
            displayTitle = title
            displayBody = body
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(displayTitle)
            .setContentText(displayBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(displayBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)
            .addAction(
                R.drawable.ic_launcher_foreground,
                if (isTrusted || actionUrl.isBlank()) actionLabel else "Open Anyway",
                actionPendingIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Dismiss",
                dismissPendingIntent
            )
            .build()

        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID + 1, notification)
    }

    private fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications for app updates"
            }

            val notificationManager = context.getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun savePendingUpdate(context: Context, version: String, downloadUrl: String, releaseNotes: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            putString(KEY_PENDING_VERSION, version)
            putString(KEY_PENDING_URL, downloadUrl)
            putString(KEY_PENDING_NOTES, releaseNotes)
            putBoolean(KEY_HAS_PENDING, true)
            apply()
        }
    }

    fun getPendingUpdate(context: Context): UpdateInfo? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasPending = prefs.getBoolean(KEY_HAS_PENDING, false)

        if (!hasPending) return null

        val version = prefs.getString(KEY_PENDING_VERSION, null) ?: return null
        val url = prefs.getString(KEY_PENDING_URL, null) ?: return null
        val notes = prefs.getString(KEY_PENDING_NOTES, "New update available!") ?: "New update available!"

        return UpdateInfo(version, url, notes)
    }

    fun clearPendingUpdate(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            remove(KEY_PENDING_VERSION)
            remove(KEY_PENDING_URL)
            remove(KEY_PENDING_NOTES)
            putBoolean(KEY_HAS_PENDING, false)
            apply()
        }
    }

    data class UpdateInfo(
        val version: String,
        val downloadUrl: String,
        val releaseNotes: String
    )
}
