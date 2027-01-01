package com.bunty.clipsync

import android.content.Intent
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Handles incoming FCM data messages (updates, announcements, cloud wakes, clipboard sync). */
class MyFirebaseMessagingService : FirebaseMessagingService() {

    private val TAG = "FCMService"

    // SupervisorJob keeps a failure in one task from cancelling sibling coroutines.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        serviceScope.launch {
            FCMTokenManager.storeFCMToken(applicationContext, token)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        if (remoteMessage.data.isNotEmpty()) {
            val messageType = remoteMessage.data["type"]

            when (messageType) {
                "update" -> {
                    val version = remoteMessage.data["version"] ?: "Unknown"
                    val downloadUrl = remoteMessage.data["downloadUrl"] ?: ""
                    val releaseNotes = remoteMessage.data["releaseNotes"] ?: "New update available!"
                    val isTrusted = downloadUrl.isNotBlank() &&
                        UrlAllowlistManager.isUrlTrusted(applicationContext, downloadUrl)

                    if (isTrusted) {
                        UpdateNotificationManager.savePendingUpdate(
                            applicationContext,
                            version,
                            downloadUrl,
                            releaseNotes
                        )
                    } else {
                        Log.w(TAG, "Refusing to persist untrusted update URL from FCM push")
                    }

                    UpdateNotificationManager.showUpdateNotification(
                        applicationContext,
                        version,
                        releaseNotes,
                        downloadUrl,
                        isTrusted = isTrusted
                    )
                }

                "announcement" -> {
                    val title       = remoteMessage.data["title"]       ?: "ClipSync"
                    val body        = remoteMessage.data["body"]        ?: ""
                    val actionLabel = remoteMessage.data["actionLabel"] ?: "Open"
                    val actionUrl   = remoteMessage.data["actionUrl"]   ?: ""

                    if (body.isNotEmpty()) {
                        val isTrusted = UrlAllowlistManager.isUrlTrusted(applicationContext, actionUrl)
                        UpdateNotificationManager.showAnnouncementNotification(
                            applicationContext,
                            title,
                            body,
                            actionLabel,
                            actionUrl,
                            isTrusted = isTrusted
                        )
                    }
                }

                "cloud_transfer_update" -> {
                    val transferId = remoteMessage.data["transferId"]
                    val action = remoteMessage.data["action"]
                    com.bunty.clipsync.cloud.CloudTransferCoordinator.handlePushWakeup(
                        context = applicationContext,
                        transferId = transferId,
                        action = action
                    )
                }

                "wake_up" -> {
                    if (!DeviceManager.isSyncFromMacEnabled(applicationContext)) {
                        return
                    }
                    FirestoreManager.fetchLatestClipboard(applicationContext) { decryptedContent ->
                        ClipboardGhostActivity.copyToClipboard(applicationContext, decryptedContent)
                        
                        val isOtp = HelperUtils.isOTP(decryptedContent)
                        if (isOtp) {
                            NotificationHelper(applicationContext).showClipboardNotification(decryptedContent, isOtp)
                        }

                        LocalSyncManager.startDiscovery(applicationContext)
                    }
                }

                else -> {
                    val clipboardContent = remoteMessage.data["content"]
                    if (!clipboardContent.isNullOrEmpty()) {
                        val isOtp = HelperUtils.isOTP(clipboardContent)
                        NotificationHelper(applicationContext).showClipboardNotification(clipboardContent, isOtp)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
