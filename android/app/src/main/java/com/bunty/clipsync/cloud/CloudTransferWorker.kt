package com.bunty.clipsync.cloud

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.bunty.clipsync.CancelTransferReceiver
import com.bunty.clipsync.LocalSyncManager
import kotlinx.coroutines.CancellationException
import java.io.IOException

class CloudTransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val KEY_TRANSFER_ID = "transfer_id"
        const val KEY_MODE = "mode"
        const val MODE_REQUEST_RECEIVER_CONTINUE = "request_receiver_continue"
        const val MODE_REQUEST_SENDER_CONTINUE = "request_sender_continue"
        const val MODE_CONFIRM_OFFSET = "confirm_offset"
        const val MODE_UPLOAD = "upload"
        const val MODE_DOWNLOAD = "download"
        private const val CHANNEL_ID = "clipsync_file_transfer"

        fun notificationIdFor(transferId: String): Int = 7800 + (transferId.hashCode() and 0x7F)
    }

    override suspend fun doWork(): Result {
        val transferId = inputData.getString(KEY_TRANSFER_ID) ?: return Result.failure()
        val mode = inputData.getString(KEY_MODE) ?: return Result.failure()

        if (LocalSyncManager.isTransferCancelled(transferId)) {
            android.util.Log.i("CloudTransferWorker", "Skipping cancelled transfer=$transferId mode=$mode")
            return Result.success()
        }

        val direction = if (mode == MODE_DOWNLOAD || mode == MODE_REQUEST_RECEIVER_CONTINUE || mode == MODE_CONFIRM_OFFSET) {
            "receive"
        } else {
            "send"
        }

        runCatching {
            setForeground(createForegroundInfo(transferId, direction, "Continuing over Internet…", 0))
        }

        var lastNotifMs = 0L
        var lastNotifPct = -1
        val throttledProgress: (Int, String) -> Unit = { pct, text ->
            val now = System.currentTimeMillis()
            if (pct >= 100 || pct != lastNotifPct && (now - lastNotifMs >= 250L)) {
                lastNotifMs = now
                lastNotifPct = pct
                setForegroundAsync(createForegroundInfo(transferId, direction, text, pct))
            }
        }

        var willRetry = false
        return try {
            when (mode) {
                MODE_REQUEST_RECEIVER_CONTINUE ->
                    CloudTransferCoordinator.executeRequestReceiverContinue(applicationContext, transferId)
                MODE_REQUEST_SENDER_CONTINUE ->
                    CloudTransferCoordinator.executeRequestSenderContinue(applicationContext, transferId, throttledProgress)
                MODE_CONFIRM_OFFSET ->
                    CloudTransferCoordinator.executeConfirmOffset(applicationContext, transferId)
                MODE_UPLOAD ->
                    CloudTransferCoordinator.executeUpload(applicationContext, transferId, throttledProgress)
                MODE_DOWNLOAD ->
                    CloudTransferCoordinator.executeDownload(applicationContext, transferId, throttledProgress)
                else -> return Result.failure()
            }
            Result.success()
        } catch (e: CancellationException) {
            // Never swallow coroutine cancellation into WorkManager retries.
            android.util.Log.i("CloudTransferWorker", "Cloud worker cancelled transfer=$transferId mode=$mode")
            throw e
        } catch (e: CloudApiException) {
            android.util.Log.e("CloudTransferWorker", "API error mode=$mode code=${e.code} status=${e.status}: ${e.message}", e)
            if (LocalSyncManager.isTransferCancelled(transferId) || e.code == "TRANSFER_CANCELLED") {
                return Result.success()
            }
            val nonRetryable = e.status in 400..499 && e.status != 408 && e.status != 429
            if (nonRetryable || e.code == "QUOTA_EXCEEDED" || e.code == "OFFSET_MISMATCH") {
                LocalSyncManager.onCloudTransferFailed(applicationContext, transferId, e.message)
                Result.failure()
            } else if (runAttemptCount < 4) {
                willRetry = true
                Result.retry()
            } else {
                // Keep progress intact and prompt / auto-resume once internet connectivity stabilizes.
                CloudTransferCoordinator.markWaitingForReconnect(applicationContext, transferId, mode)
                Result.failure()
            }
        } catch (e: IOException) {
            android.util.Log.e("CloudTransferWorker", "Network error mode=$mode attempt=$runAttemptCount: ${e.message}", e)
            if (LocalSyncManager.isTransferCancelled(transferId)) {
                return Result.success()
            }
            if (runAttemptCount < 4) {
                willRetry = true
                Result.retry()
            } else {
                CloudTransferCoordinator.markWaitingForReconnect(applicationContext, transferId, mode)
                Result.failure()
            }
        } catch (e: Exception) {
            android.util.Log.e("CloudTransferWorker", "Unexpected error mode=$mode attempt=$runAttemptCount: ${e.message}", e)
            if (LocalSyncManager.isTransferCancelled(transferId)) {
                return Result.success()
            }
            if (runAttemptCount < 4) {
                willRetry = true
                Result.retry()
            } else {
                LocalSyncManager.onCloudTransferFailed(
                    applicationContext,
                    transferId,
                    e.message ?: "Internet transfer failed"
                )
                Result.failure()
            }
        } finally {
            if (!willRetry) CloudTransferCoordinator.onWorkerFinished(transferId, mode)
            if (LocalSyncManager.isTransferCancelled(transferId)) {
                CloudTransferCoordinator.cleanupTransferStaging(applicationContext, transferId)
                LocalSyncManager.deletePersistentTransferSourceById(applicationContext, transferId)
            }
        }
    }

    private fun createForegroundInfo(
        transferId: String,
        direction: String,
        status: String,
        progress: Int
    ): ForegroundInfo {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "File Transfers", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val cancelAction = if (direction == "receive") {
            CancelTransferReceiver.ACTION_CANCEL_RECEIVE
        } else {
            CancelTransferReceiver.ACTION_CANCEL_SEND
        }
        val cancelIntent = Intent(applicationContext, CancelTransferReceiver::class.java).apply {
            action = cancelAction
            putExtra(LocalSyncManager.EXTRA_TRANSFER_ID, transferId)
            putExtra(LocalSyncManager.EXTRA_TRANSFER_DIRECTION, direction)
        }
        val cancelPi = PendingIntent.getBroadcast(
            applicationContext,
            transferId.hashCode(),
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(if (direction == "receive") android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_upload)
            .setContentTitle("ClipSync Internet Transfer")
            .setContentText(status)
            .setOngoing(true)
            .setProgress(100, progress.coerceIn(0, 100), progress <= 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
            .build()
        val notifId = notificationIdFor(transferId)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notif)
        }
    }
}
