package com.bunty.clipsync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Lightweight watchdog that runs ONLY while a transfer is active (zero idle CPU/battery).
 * Distinguishes slow/offline networks from genuine internal stalls:
 *   1. Probes peer over BLE reconciliation first to auto-resolve cancelled/paused peers.
 *   2. Only surfaces InternalStallAlert when connectivity IS available and bytes remain
 *      stuck past the threshold.
 */
object TransferStallDetector {
    private const val TAG = "TransferStallDetector"
    private const val TICK_MS = 2_000L
    private const val STALL_THRESHOLD_MS = 60_000L
    private const val CLOUD_STALL_THRESHOLD_MS = 120_000L
    private const val REQUIRED_PROBE_FAILURES = 3
    private const val SNOOZE_MS = 45_000L
    private const val STALL_NOTIF_ID = 7710
    private const val CHANNEL_ID = "clipsync_file_transfer"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    @Volatile private var snoozedUntilMs: Long = 0L
    @Volatile private var lastProbeAttemptMs: Long = 0L
    @Volatile private var lastReconcileMs: Long = 0L
    @Volatile private var probeFailures: Int = 0
    @Volatile private var observedKey: String? = null
    @Volatile private var lastProgressValue: Float = -1f
    @Volatile private var lastProgressChangeMs: Long = 0L
    @Volatile private var lastByteActivityMs: Long = 0L

    fun ensureStarted(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                try {
                    tick(appCtx)
                } catch (e: Exception) {
                    Log.w(TAG, "Watchdog tick error: ${e.message}")
                }
            }
        }
    }

    fun snooze() {
        snoozedUntilMs = SystemClock.elapsedRealtime() + SNOOZE_MS
    }

    fun reset() {
        observedKey = null
        lastProgressValue = -1f
        lastProgressChangeMs = 0L
        probeFailures = 0
        lastProbeAttemptMs = 0L
        lastByteActivityMs = 0L
    }

    private suspend fun tick(context: Context) {
        val state = LocalSyncManager.state.value
        val activeStreaming = state as? LocalSyncManager.SyncState.Streaming
        if (activeStreaming == null) {
            reset()
            clearStaleAlert(context)
            return
        }

        val now = SystemClock.elapsedRealtime()
        val transferId = activeStreaming.transferId ?: run {
            reset()
            return
        }
        val fileName = activeStreaming.fileName ?: "File"
        val isCloud = activeStreaming.isCloud
        val currentKey = "stream:$transferId:${activeStreaming.direction}:$isCloud"
        val currentProgress = activeStreaming.progress
        val byteActivity = TransferHealthMonitor.getLastByteActivityMs(transferId)

        if (currentKey != observedKey || currentProgress > lastProgressValue ||
            byteActivity > lastByteActivityMs) {
            observedKey = currentKey
            lastProgressValue = currentProgress
            lastByteActivityMs = byteActivity
            lastProgressChangeMs = now
            probeFailures = 0
            if (LocalSyncManager.internalStallAlert.value?.transferId == transferId) {
                clearStaleAlert(context)
            }
            return
        }

        if (MacPushReceiver.isCurrentlySubscribed && now - lastReconcileMs >= 8_000L) {
            lastReconcileMs = now
            TransferReconciliationManager.requestReconciliation(
                context = context,
                transferIds = listOfNotNull(transferId),
                reason = "active_heartbeat"
            )
        }

        if (now < snoozedUntilMs) return

        val net = NetworkStatusMonitor.snapshot.value
        val requiredConnectivityPresent = if (isCloud) net.hasInternet else (net.sameLanAsMac || net.wifiConnected)
        if (!requiredConnectivityPresent) {
            probeFailures = 0
            return
        }

        val stallDurationMs = (now - lastProgressChangeMs).coerceAtLeast(0L)
        val thresholdMs = if (isCloud) CLOUD_STALL_THRESHOLD_MS else STALL_THRESHOLD_MS
        if (stallDurationMs < thresholdMs || !MacPushReceiver.isCurrentlySubscribed) {
            probeFailures = 0
            return
        }

        if (now - lastProbeAttemptMs >= 10_000L && !TransferReconciliationManager.isReconciling) {
            lastProbeAttemptMs = now
            val reconciled = TransferReconciliationManager.requestReconciliation(
                context = context,
                transferIds = listOfNotNull(transferId),
                reason = "stall_probe"
            )
            if (reconciled) {
                probeFailures = 0
                if (LocalSyncManager.state.value !is LocalSyncManager.SyncState.Streaming &&
                    LocalSyncManager.state.value !is LocalSyncManager.SyncState.Processing
                ) {
                    return
                }
            } else if (MacPushReceiver.isCurrentlySubscribed) {
                probeFailures++
            } else {
                probeFailures = 0
            }
        }

        val current = LocalSyncManager.state.value as? LocalSyncManager.SyncState.Streaming ?: return
        if (current.transferId != transferId || current.progress > lastProgressValue ||
            TransferHealthMonitor.getLastByteActivityMs(transferId) > lastByteActivityMs) return

        if (probeFailures >= REQUIRED_PROBE_FAILURES) {
            val summary = if (isCloud) {
                "Internet is connected, but the cloud transfer session stopped responding."
            } else {
                "Network is connected, but the local transfer session stopped responding."
            }
            if (LocalSyncManager.internalStallAlert.value?.transferId != transferId) {
                LocalSyncManager.reportInternalStall(transferId, fileName, summary)
                postStallNotification(context, fileName)
            }
        }
    }

    private fun clearStaleAlert(context: Context) {
        if (LocalSyncManager.internalStallAlert.value == null || LocalSyncManager.isRecoveringSession.value) return
        LocalSyncManager.dismissInternalStallAlert()
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(STALL_NOTIF_ID)
        }
    }

    private fun postStallNotification(context: Context, fileName: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "File Transfers", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            STALL_NOTIF_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Transfer session stopped responding")
            .setContentText("Tap to safely reset the session for $fileName (keeps pairing)")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(STALL_NOTIF_ID, notif)
    }
}
