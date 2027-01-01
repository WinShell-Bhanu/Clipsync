package com.bunty.clipsync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import android.os.ParcelFileDescriptor
import org.json.JSONObject

data class SharedFile(
    val fileName: String,
    val fileSize: Long,
    val pfd: ParcelFileDescriptor? = null,
    val uri: Uri? = null,
    val file: File? = null,
    val transferId: String? = null
)

/**
 * LocalSyncManager — the brain of the WiFi+BLE transfer engine.
 *
 * Responsibilities:
 * 1. Discover the Mac's LAN IP via NSD/mDNS (service type: `_clipsync._tcp.`).
 * 2. Probe reachability (500 ms TCP probe).
 * 3. If reachable → send BLE wakeup ping → open TCP → stream encrypted payload.
 * 4. If not reachable → start LocalOnlyHotspot → send fresh BLE ping → stream.
 * 5. If hotspot also fails (or sync mode ≠ hybrid):
 *      - hybrid mode  → prompt user for cloud (Firestore) transfer
 *      - local mode   → notify user; no cloud fallback
 */
object LocalSyncManager {

    private const val TAG                  = "LocalSync"
    const val TCP_PORT                     = 8765
    const val ACTION_CHOICE_LATER = "com.bunty.clipsync.CHOICE_LATER"
    const val ACTION_CHOICE_CONTINUE = "com.bunty.clipsync.CHOICE_CONTINUE"
    const val EXTRA_TRANSFER_ID = "com.bunty.clipsync.EXTRA_TRANSFER_ID"
    const val EXTRA_TRANSFER_DIRECTION = "com.bunty.clipsync.EXTRA_TRANSFER_DIRECTION"
    private const val PAUSED_NOTIF_ID = 7705

    private const val TCP_PORT_FALLBACK    = 8765
    private const val LAN_PROBE_MS         = 1500
    /** How long to wait for BLE IP resolution before falling back to cached IP (ms). */
    private const val BLE_IP_RESOLVE_MS    = 8_000L
    private const val NOTIF_CHANNEL        = "clipsync_file_transfer"
    private const val SEND_NOTIF_ID        = 7702
    private const val PENDING_TRANSFER_PREFS = "clipsync_pending_transfer"
    private const val PENDING_OUTGOING_KEY = "outgoing_v1"
    private const val PENDING_OUTGOING_LIST_KEY = "outgoing_list_v2"
    private const val PENDING_INCOMING_TRAY_KEY = "incoming_tray_v1"
    private const val PENDING_SHARED_FILES_KEY = "shared_files_v1"
    private const val CANCELLED_TRANSFER_IDS_KEY = "cancelled_transfer_ids_v1"
    private const val ACCEPTED_TRANSFER_IDS_KEY = "accepted_transfer_ids_v1"
    private const val MAX_PERSISTED_CANCELLED_IDS = 256

    // ── State ─────────────────────────────────────────────────────────────────

    private data class AwaitingChoiceTransfer(
        val transferId: String?,
        val fileName: String,
        val progress: Float,
        val direction: String,
        val pausedAtMs: Long = System.currentTimeMillis()
    )

    private val transferStateLock = Any()
    private val awaitingChoiceTransfers = LinkedHashMap<String, AwaitingChoiceTransfer>()
    private val outgoingTransfers = LinkedHashMap<String, PausedOutgoingFile>()

    internal var peerPingDispatchedHook: ((WakeupPing) -> Boolean)? = null
    internal var routeAttemptOverrideForTesting: (suspend (PausedOutgoingFile) -> Boolean)? = null

    private fun dispatchControlPing(
        context: Context,
        ping: WakeupPing,
        onFailedLog: String
    ) {
        val hook = peerPingDispatchedHook
        if (hook != null && hook(ping)) {
            return
        }
        WakeupPingSender.send(
            context = context,
            ping = ping,
            onSent = { _, _ -> },
            onFailed = { Log.w(TAG, "$onFailedLog: $it") }
        )
    }

    private fun currentAwaitingChoiceLocked(): SyncState.PausedAwaitingChoice? {
        val front = awaitingChoiceTransfers.values.firstOrNull() ?: return null
        return SyncState.PausedAwaitingChoice(
            fileName = front.fileName,
            progress = front.progress,
            transferId = front.transferId,
            direction = front.direction
        )
    }

    private fun syncUiWithAwaitingQueue(
        context: Context,
        fallbackState: SyncState = SyncState.Idle,
        reason: String
    ) {
        val nextPrompt = synchronized(transferStateLock) {
            currentAwaitingChoiceLocked()
        }
        if (nextPrompt != null) {
            _state.value = nextPrompt
            showPausedChoiceNotification(
                context,
                nextPrompt.fileName,
                nextPrompt.transferId,
                nextPrompt.direction
            )
        } else {
            dismissPausedNotification(context)
            _state.value = fallbackState
        }
    }

    fun selectPausedTransferOption(
        context: Context,
        choice: String,
        transferId: String? = (_state.value as? SyncState.PausedAwaitingChoice)?.transferId,
        direction: String? = (_state.value as? SyncState.PausedAwaitingChoice)?.direction,
        isAutoTriggered: Boolean = false,
        includeRemainingCloudBatch: Boolean = true
    ) {
        val resolvedId = transferId ?: synchronized(transferStateLock) {
            awaitingChoiceTransfers.keys.firstOrNull()
        } ?: if (choice == "cancel") activeTransferId else null

        val resolvedDirection = direction ?: resolvedId?.let { id ->
            synchronized(transferStateLock) { awaitingChoiceTransfers[id]?.direction }
                ?: _pendingTransferTray.value.firstOrNull { it.transferId == id }?.direction
        }

        if (choice == "continue_cloud") {
            if (resolvedId == null) {
                Log.w(TAG, "Cannot continue over cloud without a transfer ID")
                return
            }
            if ((resolvedDirection ?: "send") == "send") {
                approveRemainingSendBatchForCloud(context, resolvedId, includeRemaining = includeRemainingCloudBatch, isAutoTriggered = isAutoTriggered)
            }
            val awaiting = synchronized(transferStateLock) { awaitingChoiceTransfers[resolvedId] }
            val record = synchronized(transferStateLock) { outgoingTransfers[resolvedId] }
            val fileName = awaiting?.fileName ?: record?.let { pendingFileName(it) } ?: "File"
            val totalSize = record?.payloadSize ?: 0L
            val ping = WakeupPing(
                localIp = "",
                tcpPort = 0,
                payloadSize = 0,
                payloadType = "transfer_choice",
                directPayload = "continue_cloud:$resolvedId"
            )
            dispatchControlPing(context, ping, "BLE cloud choice sync failed")

            com.bunty.clipsync.cloud.CloudTransferCoordinator.continuePausedTransfer(
                context = context.applicationContext,
                transferId = resolvedId,
                direction = resolvedDirection ?: "send",
                fileName = fileName,
                totalFileSize = totalSize,
                hadLocalTransferActivity = (resolvedId in locallyTransmittedTransferIds) || (resolvedDirection == "receive"),
                isAutoTriggered = isAutoTriggered
            )
            return
        }

        if (resolvedId != null && !isAutoTriggered) localSendRetryCounts.remove(resolvedId)

        if (choice == "cancel") {
            _cloudStatusNotice.value = null
            cancelTransfer(context, resolvedId, notifyPeer = true, direction = resolvedDirection)
            return
        }
        if (choice == "later_on_wifi") {
            if (resolvedId == null) {
                Log.w(TAG, "Cannot apply later_on_wifi without a transfer ID")
                return
            }
            _cloudStatusNotice.value = null
            acceptPausedTransfer(context, resolvedId, resolvedDirection)

            val ping = WakeupPing(
                localIp = "",
                tcpPort = 0,
                payloadSize = 0,
                payloadType = "transfer_choice",
                directPayload = "$choice:$resolvedId"
            )
            dispatchControlPing(context, ping, "BLE choice sync failed")

            if ((resolvedDirection ?: "send") == "send") {
                val extraIds = remainingUnacceptedSendIds(resolvedId)
                for (id in extraIds) {
                    val pendingShared = synchronized(pendingSharedFilesLock) {
                        pendingSharedFiles.firstOrNull { it.transferId == id }
                    }
                    if (pendingShared != null) {
                        registerBatchOutgoingRecordIfMissing(context.applicationContext, pendingShared)
                    }
                    acceptPausedTransfer(context, id, "send")
                    dispatchControlPing(
                        context,
                        WakeupPing(
                            localIp = "",
                            tcpPort = 0,
                            payloadSize = 0,
                            payloadType = "transfer_choice",
                            directPayload = "$choice:$id"
                        ),
                        "BLE batch choice sync failed"
                    )
                }
            }
            syncUiWithAwaitingQueue(context, SyncState.Idle, "user selected $choice")
            return
        }
    }

    private fun remainingUnacceptedSendIds(excludedId: String): List<String> {
        val pendingIds = synchronized(pendingSharedFilesLock) { pendingSharedFiles.mapNotNull { it.transferId } }
        return synchronized(transferStateLock) {
            val awaitingIds = awaitingChoiceTransfers.values
                .filter { it.direction == "send" }
                .mapNotNull { it.transferId }
            val waitingIds = pendingIds.filter {
                it !in cancelledTransferIds && it !in acceptedRecoveryIds && !isUserPausedLocked(it)
            }
            (awaitingIds + waitingIds).distinct().filter { it != excludedId }
        }
    }

    private fun approveRemainingSendBatchForCloud(
        context: Context,
        currentId: String,
        includeRemaining: Boolean,
        isAutoTriggered: Boolean = false
    ) {
        val pendingIds = synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.mapNotNull { it.transferId }.filter { it != currentId }
        }
        val batchIdsToApprove = mutableListOf<String>()
        synchronized(transferStateLock) {
            cloudApprovedBatchTransferIds.remove(currentId)
            cloudAutoBatchTransferIds.remove(currentId)
            if (includeRemaining) {
                val awaitingIds = awaitingChoiceTransfers.values
                    .filter { it.direction == "send" && it.transferId != null && it.transferId != currentId }
                    .mapNotNull { it.transferId }
                for (id in (awaitingIds + pendingIds).distinct()) {
                    if (id !in cancelledTransferIds && !isUserPausedLocked(id)) {
                        awaitingChoiceTransfers.remove(id)
                        cloudApprovedBatchTransferIds.add(id)
                        if (isAutoTriggered) cloudAutoBatchTransferIds.add(id)
                        batchIdsToApprove.add(id)
                    }
                }
            }
        }
        for (id in batchIdsToApprove) {
            val pendingShared = synchronized(pendingSharedFilesLock) {
                pendingSharedFiles.firstOrNull { it.transferId == id }
            }
            if (pendingShared != null) {
                registerBatchOutgoingRecordIfMissing(context.applicationContext, pendingShared)
            }
        }
    }

    fun handleRemoteTransferChoice(context: Context, choice: String, applyToBatch: Boolean = false) {
        val parts = choice.split(':', limit = 2)
        val action = parts.first()
        val transferId = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: (_state.value as? SyncState.PausedAwaitingChoice)?.transferId
            ?: synchronized(transferStateLock) { awaitingChoiceTransfers.keys.firstOrNull() }
        if (action == "cancel") {
            cancelTransfer(context, transferId, notifyPeer = false)
            return
        }
        if (action == "continue_cloud") {
            if (transferId != null) {
                val awaiting = synchronized(transferStateLock) { awaitingChoiceTransfers[transferId] }
                val record = synchronized(transferStateLock) { outgoingTransfers[transferId] }
                val fileName = awaiting?.fileName ?: record?.let { pendingFileName(it) } ?: "File"
                val direction = awaiting?.direction ?: if (record != null) "send" else "receive"
                val totalSize = record?.payloadSize ?: 0L
                if (direction == "send") {
                    approveRemainingSendBatchForCloud(context, transferId, includeRemaining = true)
                }
                beginCloudTransferUI(
                    context = context.applicationContext,
                    transferId = transferId,
                    fileName = fileName,
                    direction = direction,
                    totalBytes = totalSize,
                    statusNotice = "Continuing over Internet…"
                )
                com.bunty.clipsync.cloud.CloudTransferCoordinator.handlePushWakeup(
                    context = context.applicationContext,
                    transferId = transferId,
                    action = "continue_cloud"
                )
            }
            return
        }
        if (action == "later_on_wifi" && transferId != null) {
            acceptPausedTransfer(context, transferId)
            if (applyToBatch) {
                remainingUnacceptedSendIds(transferId).forEach { id ->
                    val pendingShared = synchronized(pendingSharedFilesLock) {
                        pendingSharedFiles.firstOrNull { it.transferId == id }
                    }
                    if (pendingShared != null) {
                        registerBatchOutgoingRecordIfMissing(context.applicationContext, pendingShared)
                    }
                    acceptPausedTransfer(context, id, "send")
                }
            }
            syncUiWithAwaitingQueue(context, SyncState.Idle, "remote selected $action")
        }
    }

    fun dismissPausedNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as? NotificationManager
            nm?.cancel(PAUSED_NOTIF_ID)
            nm?.cancel(SEND_NOTIF_ID)
        }
    }

    private fun showPausedChoiceNotification(
        context: Context,
        fileName: String,
        transferId: String?,
        direction: String
    ) {
        runCatching {
            ensureChannel(context)
            val nm = context.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as? NotificationManager ?: return
            nm.cancel(SEND_NOTIF_ID)

            val reqBase = (transferId?.hashCode() ?: 0) and 0x0FFF_FFFF
            val laterIntent = Intent(
                context, CancelTransferReceiver::class.java
            ).apply {
                action = ACTION_CHOICE_LATER
                putExtra(EXTRA_TRANSFER_ID, transferId)
                putExtra(EXTRA_TRANSFER_DIRECTION, direction)
            }
            val laterPi = PendingIntent.getBroadcast(
                context, reqBase xor 21, laterIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val continueIntent = Intent(
                context, CancelTransferReceiver::class.java
            ).apply {
                action = ACTION_CHOICE_CONTINUE
                putExtra(EXTRA_TRANSFER_ID, transferId)
                putExtra(EXTRA_TRANSFER_DIRECTION, direction)
            }
            val continuePi = PendingIntent.getBroadcast(
                context, reqBase xor 22, continueIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelIntent = Intent(
                context, CancelTransferReceiver::class.java
            ).apply {
                action = CancelTransferReceiver.ACTION_CANCEL_SEND
                putExtra(EXTRA_TRANSFER_ID, transferId)
                putExtra(EXTRA_TRANSFER_DIRECTION, direction)
            }
            val cancelPi = PendingIntent.getBroadcast(
                context, reqBase xor 23, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_pause)
                .setContentTitle("Transfer Paused - $fileName")
                .setContentText("Continue over Mobile Data, resume later on Wi-Fi, or cancel")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, "Continue", continuePi)
                .addAction(0, "Later on Wi-Fi", laterPi)
                .addAction(0, "Cancel", cancelPi)
                .build()
            nm.notify(PAUSED_NOTIF_ID, notif)
        }
    }

    /**
     * Transitions an interrupted transfer either:
     * - into [SyncState.PausedAwaitingChoice] (without adding any queued item) if the user has NOT yet chosen, or
     * - back into the pending tray if the user previously accepted "Later on Wi-Fi" for [transferId].
     */
    fun showTransferPaused(
        context: Context,
        fileName: String,
        progress: Float,
        transferId: String? = null,
        direction: String = "receive"
    ) {
        val boundedProgress = progress.coerceIn(0f, 1f)
        val alreadyAccepted: Boolean
        val promptToDisplay: SyncState.PausedAwaitingChoice?
        synchronized(transferStateLock) {
            if (transferId != null && transferId in cancelledTransferIds) {
                Log.i(TAG, "Ignoring pause callback for cancelled transfer=$transferId")
                return
            }
            alreadyAccepted = transferId != null && transferId in acceptedRecoveryIds
            if (alreadyAccepted) {
                awaitingChoiceTransfers.remove(transferId)
                promptToDisplay = currentAwaitingChoiceLocked()
            } else {
                val key = transferId ?: "__unidentified_pause__"
                if (transferId != null) {
                    val anonymous = awaitingChoiceTransfers["__unidentified_pause__"]
                    if (anonymous != null && anonymous.direction == direction) {
                        awaitingChoiceTransfers.remove("__unidentified_pause__")
                    }
                }
                val existing = awaitingChoiceTransfers[key]
                val effectiveProgress = maxOf(boundedProgress, existing?.progress ?: 0f)
                awaitingChoiceTransfers[key] = AwaitingChoiceTransfer(
                    transferId = transferId,
                    fileName = fileName,
                    progress = effectiveProgress,
                    direction = direction,
                    pausedAtMs = existing?.pausedAtMs ?: System.currentTimeMillis()
                )
                promptToDisplay = currentAwaitingChoiceLocked()
            }
        }

        if (alreadyAccepted && transferId != null) {
            _pendingTransferTray.update { items ->
                if (items.any { it.transferId == transferId }) {
                    items.map { item ->
                        if (item.transferId == transferId) {
                            item.copy(
                                progress = maxOf(item.progress, boundedProgress),
                                isRecovering = false,
                                isQueued = false
                            )
                        } else item
                    }
                } else {
                    items + PendingTransferTrayItem(
                        fileName = fileName,
                        progress = boundedProgress,
                        transferId = transferId,
                        direction = direction,
                        isQueued = false
                    )
                }
            }
            persistIncomingTray(context)
            if (promptToDisplay != null) {
                _state.value = promptToDisplay
            } else {
                setState(SyncState.Idle, "accepted transfer remains queued after interruption")
            }
            if (direction == "send" && hasAcceptedPendingOutgoing()) {
                startAutomaticRecovery(context.applicationContext, wakeNow = false)
            }
            return
        }

        val activePrompt = promptToDisplay
            ?: SyncState.PausedAwaitingChoice(fileName, boundedProgress, transferId, direction)
        if (transferId != null) {
            _pendingTransferTray.update { items ->
                items.map { item ->
                    if (item.transferId == transferId) {
                        item.copy(
                            progress = maxOf(item.progress, boundedProgress),
                            isRecovering = false
                        )
                    } else item
                }
            }
        }
        _state.value = activePrompt
        showPausedChoiceNotification(
            context,
            activePrompt.fileName,
            activePrompt.transferId,
            activePrompt.direction
        )

        // Notify Mac over BLE so the Mac UI also surfaces the "Later on WiFi / Continue" prompt
        // (e.g. when Android shares a file with phone Wi-Fi turned off, or Wi-Fi drops mid-send).
        if (direction == "send" && !transferId.isNullOrBlank()) {
            val totalSize = synchronized(transferStateLock) { outgoingTransfers[transferId]?.payloadSize } ?: 0L
            val pauseJson = com.google.gson.Gson().toJson(
                linkedMapOf(
                    "transfer_id" to transferId,
                    "direction" to "receive",
                    "filename" to fileName,
                    "progress" to boundedProgress.toDouble(),
                    "size" to totalSize,
                    "reason" to "choice_required"
                )
            )
            val ping = WakeupPing(
                localIp = "",
                tcpPort = 0,
                payloadSize = totalSize,
                payloadType = "transfer_paused",
                directPayload = pauseJson
            )
            dispatchControlPing(context, ping, "BLE transfer_paused sync failed")
        }
    }

    private fun updateTrayTransferProgress(
        transferId: String?,
        progress: Float,
        isRecovering: Boolean
    ) {
        if (transferId.isNullOrBlank()) return
        val bounded = progress.coerceIn(0f, 1f)
        _pendingTransferTray.update { items ->
            var changed = false
            val mapped = items.map { item ->
                if (item.transferId == transferId) {
                    val nextProgress = maxOf(item.progress, bounded)
                    if (item.progress != nextProgress ||
                        item.isRecovering != isRecovering ||
                        item.isQueued
                    ) {
                        changed = true
                        item.copy(
                            progress = nextProgress,
                            isRecovering = isRecovering,
                            isQueued = false
                        )
                    } else item
                } else item
            }
            if (changed) mapped else items
        }
    }

    fun onIncomingTransferProgress(transferId: String?, progress: Float) {
        if (transferId.isNullOrBlank() || isTransferCancelled(transferId)) return
        updateTrayTransferProgress(transferId, progress, isRecovering = true)
    }

    /** Handles a user-initiated pause from Mac so Android stays in a visible Paused state with exact progress. */
    fun handleMacUserPausedTransfer(
        context: Context,
        transferId: String?,
        direction: String,
        fileName: String,
        progress: Float
    ) {
        if (isTransferCancelled(transferId)) return
        val boundedProgress = progress.coerceIn(0f, 1f)
        if (!transferId.isNullOrBlank()) {
            synchronized(transferStateLock) {
                userPausedTransferIds += transferId
                acceptedRecoveryIds += transferId
                awaitingChoiceTransfers.remove(transferId)
            }
            persistTransferLifecycleSets(context)
            com.bunty.clipsync.cloud.CloudTransferCoordinator.pauseTransferByUser(context, transferId)
        }
        if (direction == "send") {
            AndroidTcpReceiver.pauseActiveTransfer(transferId, userInitiated = true)
        } else if (transferId != null) {
            ClipSyncSender.cancelActiveFileTransfer(transferId)
        }
        val androidDirection = if (direction == "send") "receive" else "send"
        val isCloud = activeCloudTransferId != null && activeCloudTransferId == transferId
        if (!transferId.isNullOrBlank()) {
            _pendingTransferTray.update { items ->
                if (items.any { it.transferId == transferId }) {
                    items.map { item ->
                        if (item.transferId == transferId) {
                            item.copy(
                                progress = if (boundedProgress > 0f) boundedProgress else item.progress,
                                isRecovering = false,
                                isQueued = false
                            )
                        } else item
                    }
                } else {
                    items + PendingTransferTrayItem(
                        fileName = fileName,
                        progress = boundedProgress,
                        transferId = transferId,
                        direction = androidDirection,
                        isRecovering = false,
                        isQueued = false
                    )
                }
            }
            persistIncomingTray(context)
        }
        val displayProgress = if (boundedProgress > 0f) {
            boundedProgress
        } else {
            _pendingTransferTray.value.firstOrNull { it.transferId == transferId }?.progress ?: 0f
        }
        _state.value = SyncState.UserPaused(
            fileName = fileName,
            progress = displayProgress,
            transferId = transferId,
            direction = androidDirection,
            isCloud = isCloud
        )
        Log.i(TAG, "transfer=$transferId user-paused by Mac (direction=$androidDirection, progress=$displayProgress)")
    }

    /** Handles the immediate BLE pause signal emitted by macOS's route monitor. */
    fun handleMacTransferPaused(
        context: Context,
        direction: String,
        fileName: String,
        progress: Float,
        transferId: String? = null
    ) {
        if (isTransferCancelled(transferId)) {
            Log.i(TAG, "Ignoring Mac pause for cancelled transfer=$transferId")
            return
        }
        // Mac left its prior network route; drop any cached Mac IP so Android does
        // not probe stale addresses on an active phone hotspot.
        runCatching { DeviceManager.clearMacLocalEndpoint(context) }
        if (direction == "receive" && transferId != null) {
            val knownOutgoing = synchronized(transferStateLock) {
                outgoingTransfers.containsKey(transferId)
            } || activeTransferId == transferId || synchronized(pendingSharedFilesLock) {
                pendingSharedFiles.any { it.transferId == transferId }
            }
            if (!knownOutgoing) {
                Log.w(TAG, "Ignoring stale Mac pause for unknown outgoing transfer=$transferId")
                return
            }
        }
        if (direction == "receive") {
            // Mac was receiving an Android-originated stream. Close Android's
            // writer now; a Java socket write otherwise may remain blocked after
            // the Mac has already left the hotspot.
            Log.i(TAG, "Mac paused receive; closing active Android file socket transfer=$transferId")
            ClipSyncSender.cancelActiveFileTransfer(transferId)
        } else if (transferId != null) {
            AndroidTcpReceiver.pauseActiveTransfer(transferId)
        }
        val androidDirection = if (direction == "receive") "send" else "receive"
        showTransferPaused(context, fileName, progress, transferId, androidDirection)
    }

    sealed class SyncState {
        object Idle                        : SyncState()
        object CheckingWifi                : SyncState()
        object DiscoveringMac              : SyncState()
        data class Found(val macIp: String): SyncState()
        object SendingWakeup               : SyncState()
        object Connecting                  : SyncState()
        data class Processing(
            val fileName: String,
            val progress: Float = 0f,
            val bytesProcessed: Long = 0L,
            val totalBytes: Long = 0L,
            val indeterminate: Boolean = false
        ) : SyncState()
        data class Streaming(
            val progress: Float,
            val speedString: String = "0 MB/s",
            val transferId: String? = null,
            val fileName: String? = null,
            val direction: String = "send",
            val isCloud: Boolean = false
        ) : SyncState()
        data class UserPaused(
            val fileName: String,
            val progress: Float,
            val transferId: String? = null,
            val direction: String = "send",
            val isCloud: Boolean = false
        ) : SyncState()
        object Success                     : SyncState()
        /** Queued — waiting for user to decide on cloud transfer. */
        data class PendingCloudApproval(val contentSizeBytes: Long) : SyncState()
        data class PausedAwaitingChoice(
            val fileName: String,
            val progress: Float,
            val transferId: String? = null,
            val direction: String = "send"
        ) : SyncState()
        data class Failed(val reason: String) : SyncState()
    }

    data class InternalStallAlert(
        val transferId: String,
        val fileName: String,
        val diagnosticSummary: String
    )

    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val _isCloudTransferActive = MutableStateFlow(false)
    val isCloudTransferActive: StateFlow<Boolean> = _isCloudTransferActive.asStateFlow()

    private val _cloudStatusNotice = MutableStateFlow<String?>(null)
    val cloudStatusNotice: StateFlow<String?> = _cloudStatusNotice.asStateFlow()

    private val _lowSpeedAlert = MutableStateFlow<TransferHealthMonitor.LowSpeedAlert?>(null)
    val lowSpeedAlert: StateFlow<TransferHealthMonitor.LowSpeedAlert?> = _lowSpeedAlert.asStateFlow()

    private val _internalStallAlert = MutableStateFlow<InternalStallAlert?>(null)
    val internalStallAlert: StateFlow<InternalStallAlert?> = _internalStallAlert.asStateFlow()

    private val _isRecoveringSession = MutableStateFlow(false)
    val isRecoveringSession: StateFlow<Boolean> = _isRecoveringSession.asStateFlow()
    private val recoveringSessionGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var activeCloudTransferId: String? = null
    private val previouslyAttemptedTransferIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var lastProcessingNotifMs: Long = 0L
    @Volatile private var activeProcessingTransferId: String? = null
    @Volatile private var processingCancelled: Boolean = false

    fun isProcessingCancelled(): Boolean = processingCancelled

    fun beginSharePreparation() {
        processingCancelled = false
    }

    fun cancelProcessing(context: Context) {
        processingCancelled = true
        val targetId = activeProcessingTransferId ?: activeTransferId
        activeProcessingTransferId = null
        activeJob?.cancel()
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(SEND_NOTIF_ID)
        }
        if (!targetId.isNullOrBlank()) {
            cancelTransfer(context, targetId, notifyPeer = true)
        } else {
            syncUiWithAwaitingQueue(context, SyncState.Idle, "user cancelled processing")
        }
    }

    internal fun formatByteProgress(done: Long, total: Long): String {
        return if (total >= 1_073_741_824L) {
            String.format("%.2f / %.2f GB", done / 1_073_741_824.0, total / 1_073_741_824.0)
        } else {
            String.format("%.1f / %.1f MB", done / 1_048_576.0, total / 1_048_576.0)
        }
    }

    internal fun formatByteSize(total: Long): String {
        return if (total >= 1_073_741_824L) {
            String.format("%.2f GB", total / 1_073_741_824.0)
        } else {
            String.format("%.1f MB", total / 1_048_576.0)
        }
    }

    fun updateFileProcessingProgress(
        context: Context,
        fileName: String,
        bytesProcessed: Long = 0L,
        totalBytes: Long = 0L,
        progressOverride: Float? = null,
        indeterminate: Boolean = false,
        transferId: String? = null,
        preserveAwaitingChoicePrompt: Boolean = true,
        overrideAwaitingChoice: Boolean = false,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        val computedProgress = progressOverride?.coerceIn(0f, 1f)
            ?: if (totalBytes > 0L) (bytesProcessed.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
        val isTerminal = computedProgress >= 1f || (totalBytes > 0L && bytesProcessed >= totalBytes)
        if (!force && !isTerminal && progressOverride == null && (now - lastProcessingNotifMs) < 120L) {
            return
        }
        if (force) {
            processingCancelled = false
        }
        if (processingCancelled && !force) {
            return
        }
        if (transferId != null && isTransferUserPaused(transferId)) {
            return
        }
        if (!transferId.isNullOrBlank()) {
            activeProcessingTransferId = transferId
        }
        lastProcessingNotifMs = now

        setState(
            SyncState.Processing(
                fileName = fileName,
                progress = computedProgress,
                bytesProcessed = bytesProcessed.coerceAtLeast(0L),
                totalBytes = totalBytes.coerceAtLeast(0L),
                indeterminate = indeterminate
            ),
            "processing file=$fileName",
            preserveAwaitingChoicePrompt = preserveAwaitingChoicePrompt,
            overrideAwaitingChoice = overrideAwaitingChoice
        )
        showProcessingProgressNotification(
            context = context,
            filename = fileName,
            percent = (computedProgress * 100).toInt().coerceIn(0, 100),
            bytesProcessed = bytesProcessed,
            totalBytes = totalBytes,
            indeterminate = indeterminate,
            transferId = transferId
        )
    }

    private val locallyTransmittedTransferIds = java.util.Collections.synchronizedSet(HashSet<String>())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transferExecutionMutex = Mutex()
    private val queueMetadataSendMutex = Mutex()
    private val peerQueueMetadataLock = Any()
    private val pendingPeerQueueMetadata = LinkedHashMap<String, Triple<String, Long, Long>>()
    private val localSendRetryCounts = ConcurrentHashMap<String, Int>()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var activeJob: Job? = null
    @Volatile private var sharedQueueJob: Job? = null
    private data class MacResumeInfo(val offset: Long, val supportsCommitAck: Boolean)
    private val macResumeOffsetWaiters =
        ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<MacResumeInfo>>()
    internal data class PausedOutgoingFile(
        val transferId: String,
        val content: String,
        val contentType: String,
        val file: File?,
        val uri: Uri?,
        val sharedFile: SharedFile?,
        val payloadSize: Long = sharedFile?.fileSize ?: file?.length() ?: 0L,
        val createdAtMs: Long = System.currentTimeMillis()
    )
    @Volatile private var automaticRecoveryJob: Job? = null
    @Volatile private var recoveringTransferId: String? = null
    @Volatile private var activeTransferId: String? = null
    @Volatile private var recoveryGeneration = 0L
    @Volatile private var incompatibleRouteSignature: String? = null
    @Volatile private var lastObservedLocalIpsSignature: String? = null
    @Volatile private var networkCallbackRegistered = false
    private val automaticRecoveryLock = Any()
    private val acceptedRecoveryIds = LinkedHashSet<String>()
    private val cloudApprovedBatchTransferIds = LinkedHashSet<String>()
    private val cloudAutoBatchTransferIds = LinkedHashSet<String>()
    private val cancelledTransferIds = LinkedHashSet<String>()
    private val userPausedTransferIds = LinkedHashSet<String>()
    @Volatile private var isUserQueuePausedFlag = false
    private val recoveryWakeups =
        kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val pendingSharedFiles = mutableListOf<SharedFile>()
    private val pendingSharedFilesLock = Any()
    private val inFlightStagingJobs = ConcurrentHashMap<String, Deferred<File?>>()
    data class PendingTransferTrayItem(
        val fileName: String,
        val progress: Float,
        val transferId: String,
        val direction: String = "send",
        val queuedAtMs: Long = System.currentTimeMillis(),
        val isRecovering: Boolean = false,
        val isQueued: Boolean = false
    )
    private val _pendingTransferTray = MutableStateFlow<List<PendingTransferTrayItem>>(emptyList())
    val pendingTransferTray: StateFlow<List<PendingTransferTrayItem>> = _pendingTransferTray.asStateFlow()

    private fun pendingFileName(record: PausedOutgoingFile): String =
        record.sharedFile?.fileName ?: record.file?.name ?: record.uri?.lastPathSegment ?: "File"

    private fun registerOrUpdateOutgoingRecord(
        context: Context,
        record: PausedOutgoingFile
    ): Boolean {
        val recoveryState: String
        synchronized(transferStateLock) {
            if (record.transferId in cancelledTransferIds) {
                return false
            }
            outgoingTransfers[record.transferId] = record
            recoveryState = if (record.transferId in acceptedRecoveryIds) "queued" else "awaiting_choice"
        }
        persistOutgoingTransfers(context)
        val hasSource = (record.sharedFile?.file ?: record.file) != null ||
            record.uri != null ||
            record.sharedFile?.uri != null
        Log.i(
            TAG,
            "transfer=${record.transferId} record saved state=$recoveryState size=${record.payloadSize} source=$hasSource"
        )
        return true
    }

    private fun persistOutgoingTransfers(context: Context) {
        val snapshot: List<Pair<PausedOutgoingFile, String>> = synchronized(transferStateLock) {
            outgoingTransfers.values
                .filter { it.transferId !in cancelledTransferIds }
                .map { record ->
                    val state = if (record.transferId in acceptedRecoveryIds) "queued" else "awaiting_choice"
                    record to state
                }
        }
        val array = org.json.JSONArray()
        snapshot.forEach { (record, recoveryState) ->
            val sourceFile = record.sharedFile?.file ?: record.file
            val source = sourceFile?.absolutePath
                ?: record.uri?.toString()
                ?: record.sharedFile?.uri?.toString()
            array.put(JSONObject().apply {
                put("transferId", record.transferId)
                put("direction", "android_to_mac")
                put("contentType", record.contentType)
                put("fileName", pendingFileName(record))
                put("source", source ?: JSONObject.NULL)
                put("sourceIsFile", sourceFile != null)
                put("size", record.payloadSize)
                put("createdAt", record.createdAtMs)
                put("recoveryState", recoveryState)
            })
        }
        runCatching {
            context.getSharedPreferences(PENDING_TRANSFER_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(PENDING_OUTGOING_LIST_KEY, array.toString())
                .remove(PENDING_OUTGOING_KEY)
                .apply()
        }
    }

    private fun persistIncomingTray(context: Context) {
        val incomingItems = _pendingTransferTray.value.filter { item ->
            item.direction == "receive" && !isTransferCancelled(item.transferId)
        }
        val array = org.json.JSONArray()
        incomingItems.forEach { item ->
            array.put(JSONObject().apply {
                put("transferId", item.transferId)
                put("fileName", item.fileName)
                put("progress", item.progress.toDouble())
                put("queuedAtMs", item.queuedAtMs)
            })
        }
        runCatching {
            context.getSharedPreferences(PENDING_TRANSFER_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(PENDING_INCOMING_TRAY_KEY, array.toString())
                .apply()
        }
    }

    private fun persistTransferLifecycleSets(context: Context) {
        val (acceptedSnapshot, cancelledSnapshot) = synchronized(transferStateLock) {
            while (cancelledTransferIds.size > MAX_PERSISTED_CANCELLED_IDS) {
                val oldest = cancelledTransferIds.firstOrNull() ?: break
                cancelledTransferIds.remove(oldest)
            }
            HashSet(acceptedRecoveryIds) to HashSet(cancelledTransferIds)
        }
        runCatching {
            context.getSharedPreferences(PENDING_TRANSFER_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(ACCEPTED_TRANSFER_IDS_KEY, acceptedSnapshot)
                .putStringSet(CANCELLED_TRANSFER_IDS_KEY, cancelledSnapshot)
                .apply()
        }
    }

    private fun persistPendingSharedFiles(context: Context) {
        val files = synchronized(pendingSharedFilesLock) { pendingSharedFiles.toList() }
        val json = org.json.JSONArray().apply {
            files.forEach { sharedFile ->
                val source = sharedFile.file?.absolutePath ?: sharedFile.uri?.toString()
                put(JSONObject().apply {
                    put("transferId", sharedFile.transferId)
                    put("fileName", sharedFile.fileName)
                    put("size", sharedFile.fileSize)
                    put("source", source ?: JSONObject.NULL)
                    put("sourceIsFile", sharedFile.file != null)
                })
            }
        }
        runCatching {
            context.getSharedPreferences(PENDING_TRANSFER_PREFS, Context.MODE_PRIVATE)
                .edit().putString(PENDING_SHARED_FILES_KEY, json.toString()).apply()
        }
    }

    private fun removePendingSharedFile(context: Context, transferId: String) {
        val removed = synchronized(pendingSharedFilesLock) {
            val index = pendingSharedFiles.indexOfFirst { it.transferId == transferId }
            if (index >= 0) pendingSharedFiles.removeAt(index) else null
        }
        removed?.file?.let { deletePersistentTransferSource(context, it) }
        persistPendingSharedFiles(context)
    }

    private fun deletePersistentTransferSource(context: Context, file: File) {
        runCatching {
            val root = File(context.filesDir, "transfer_sources").canonicalFile
            val source = file.canonicalFile
            if (source.toPath().startsWith(root.toPath())) {
                if (source.exists() && !source.delete()) {
                    Log.w(TAG, "Failed to delete transfer source: ${source.name}")
                }
            }
        }
    }

    internal fun deletePersistentTransferSourceById(context: Context, transferId: String) {
        if (transferId.isBlank()) return
        val sourceDir = File(context.filesDir, "transfer_sources")
        deletePersistentTransferSource(context, File(sourceDir, "$transferId.source"))
        deletePersistentTransferSource(context, File(sourceDir, "$transferId.source.tmp"))
    }

    internal fun getTrackedTransferIds(): Set<String> {
        val ids = LinkedHashSet<String>()
        synchronized(transferStateLock) {
            ids += outgoingTransfers.keys
            ids += awaitingChoiceTransfers.keys
            ids += acceptedRecoveryIds
            ids += userPausedTransferIds
        }
        synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.mapNotNullTo(ids) { it.transferId }
        }
        _pendingTransferTray.value.mapTo(ids) { it.transferId }
        activeTransferId?.let { ids += it }
        activeCloudTransferId?.let { ids += it }
        ids += inFlightStagingJobs.keys
        return ids
    }

    internal fun getInFlightStagingIds(): Set<String> = inFlightStagingJobs.keys.toSet()

    internal fun getCancelledTransferIdsSnapshot(): Set<String> =
        synchronized(transferStateLock) { cancelledTransferIds.toSet() }

    fun hasPendingOutgoingTransfer(): Boolean =
        synchronized(transferStateLock) { outgoingTransfers.isNotEmpty() } ||
            synchronized(pendingSharedFilesLock) { pendingSharedFiles.isNotEmpty() }

    private fun hasAcceptedPendingOutgoing(): Boolean =
        nextPendingOutgoing() != null

    fun hasPendingSharedFiles(): Boolean =
        synchronized(pendingSharedFilesLock) { pendingSharedFiles.isNotEmpty() }

    fun hasUnfinishedSharedTransfers(ids: Collection<String>): Boolean {
        val wanted = ids.toSet()
        if (synchronized(pendingSharedFilesLock) { pendingSharedFiles.any { it.transferId?.let(wanted::contains) == true } }) return true
        return synchronized(transferStateLock) {
            outgoingTransfers.keys.any { it in wanted } ||
                awaitingChoiceTransfers.values.any { it.transferId?.let(wanted::contains) == true }
        }
    }

    fun restorePendingOutgoing(context: Context) {
        val prefs = context.getSharedPreferences(PENDING_TRANSFER_PREFS, Context.MODE_PRIVATE)
        val restoredSharedFiles = mutableListOf<SharedFile>()
        val restoredOutgoing = LinkedHashMap<String, PausedOutgoingFile>()
        val restoredAwaiting = LinkedHashMap<String, AwaitingChoiceTransfer>()
        val restoredAccepted = LinkedHashSet<String>()
        val restoredCancelled = LinkedHashSet<String>()

        prefs.getStringSet(CANCELLED_TRANSFER_IDS_KEY, emptySet())
            ?.let(restoredCancelled::addAll)
        prefs.getStringSet(ACCEPTED_TRANSFER_IDS_KEY, emptySet())
            ?.filterNot { it in restoredCancelled }
            ?.let(restoredAccepted::addAll)

        val savedFiles = prefs.getString(PENDING_SHARED_FILES_KEY, null)
        if (savedFiles != null) {
            runCatching {
                val array = org.json.JSONArray(savedFiles)
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    if (!item.optBoolean("sourceIsFile")) continue
                    val source = item.optString("source").takeIf { it.isNotBlank() } ?: continue
                    val file = File(source).takeIf { it.isFile && it.length() > 0L } ?: continue
                    val id = item.optString("transferId").takeIf { it.isNotBlank() } ?: continue
                    if (id in restoredCancelled) {
                        deletePersistentTransferSource(context, file)
                        continue
                    }
                    restoredSharedFiles += SharedFile(
                        fileName = item.optString("fileName", file.name),
                        fileSize = file.length(),
                        file = file,
                        transferId = id
                    )
                }
            }.onFailure { Log.e(TAG, "Failed to restore pending shared files", it) }
        }
        synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.clear()
            pendingSharedFiles.addAll(restoredSharedFiles)
        }

        fun parseOutgoingItem(json: JSONObject) {
            if (!json.optBoolean("sourceIsFile")) return
            val source = json.optString("source").takeIf { it.isNotBlank() } ?: return
            val file = File(source).takeIf { it.isFile && it.length() > 0L } ?: return
            val transferId = json.optString("transferId").takeIf { it.isNotBlank() } ?: return
            if (transferId in restoredCancelled) {
                deletePersistentTransferSource(context, file)
                return
            }
            val fileName = json.optString("fileName", file.name)
            val createdAt = json.optLong("createdAt", System.currentTimeMillis())
            val sharedFile = SharedFile(
                fileName = fileName,
                fileSize = file.length(),
                file = file,
                transferId = transferId
            )
            val record = PausedOutgoingFile(
                transferId = transferId,
                content = "",
                contentType = "file",
                file = null,
                uri = null,
                sharedFile = sharedFile,
                payloadSize = file.length(),
                createdAtMs = createdAt
            )
            restoredOutgoing[transferId] = record
            if (json.optString("recoveryState") == "queued") {
                restoredAccepted += transferId
            } else if (transferId !in restoredAccepted) {
                restoredAwaiting[transferId] = AwaitingChoiceTransfer(
                    transferId = transferId,
                    fileName = fileName,
                    progress = 0f,
                    direction = "send",
                    pausedAtMs = createdAt
                )
            }
        }

        prefs.getString(PENDING_OUTGOING_LIST_KEY, null)?.let { savedList ->
            runCatching {
                val array = org.json.JSONArray(savedList)
                for (i in 0 until array.length()) {
                    parseOutgoingItem(array.getJSONObject(i))
                }
            }.onFailure { Log.e(TAG, "Failed to restore outgoing transfer list", it) }
        }

        // Legacy v1 single-record migration
        prefs.getString(PENDING_OUTGOING_KEY, null)?.let { legacySingle ->
            runCatching { parseOutgoingItem(JSONObject(legacySingle)) }
                .onFailure { Log.e(TAG, "Failed to restore legacy outgoing transfer", it) }
        }

        restoredSharedFiles.forEach { sharedFile ->
            val id = sharedFile.transferId ?: return@forEach
            if (id !in restoredOutgoing && id !in restoredCancelled) {
                restoredOutgoing[id] = PausedOutgoingFile(
                    transferId = id,
                    content = "",
                    contentType = "file",
                    file = null,
                    uri = null,
                    sharedFile = sharedFile,
                    payloadSize = sharedFile.fileSize
                )
                if (id !in restoredAccepted) {
                    restoredAwaiting[id] = AwaitingChoiceTransfer(
                        transferId = id,
                        fileName = sharedFile.fileName,
                        progress = 0f,
                        direction = "send"
                    )
                }
            }
        }

        val restoredTray = mutableListOf<PendingTransferTrayItem>()
        restoredOutgoing.values.forEach { record ->
            if (record.transferId in restoredAccepted) {
                restoredTray += PendingTransferTrayItem(
                    fileName = pendingFileName(record),
                    progress = 0f,
                    transferId = record.transferId,
                    direction = "send",
                    queuedAtMs = record.createdAtMs
                )
            }
        }
        prefs.getString(PENDING_INCOMING_TRAY_KEY, null)?.let { savedIncoming ->
            runCatching {
                val array = org.json.JSONArray(savedIncoming)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val id = obj.optString("transferId").takeIf { it.isNotBlank() } ?: continue
                    if (id in restoredCancelled || id !in restoredAccepted) continue
                    if (restoredTray.none { it.transferId == id }) {
                        restoredTray += PendingTransferTrayItem(
                            fileName = obj.optString("fileName", "File"),
                            progress = obj.optDouble("progress", 0.0).toFloat().coerceIn(0f, 1f),
                            transferId = id,
                            direction = "receive",
                            queuedAtMs = obj.optLong("queuedAtMs", System.currentTimeMillis())
                        )
                    }
                }
            }
        }

        val initialPrompt: SyncState.PausedAwaitingChoice?
        synchronized(transferStateLock) {
            cancelledTransferIds.clear()
            cancelledTransferIds.addAll(restoredCancelled)
            acceptedRecoveryIds.clear()
            acceptedRecoveryIds.addAll(restoredAccepted)
            outgoingTransfers.clear()
            outgoingTransfers.putAll(restoredOutgoing)
            awaitingChoiceTransfers.clear()
            awaitingChoiceTransfers.putAll(restoredAwaiting)
            initialPrompt = currentAwaitingChoiceLocked()
        }

        _pendingTransferTray.value = restoredTray
        if (initialPrompt != null) {
            _state.value = initialPrompt
        } else {
            _state.value = SyncState.Idle
        }
        if (hasAcceptedPendingOutgoing()) {
            startAutomaticRecovery(context.applicationContext, wakeNow = true)
        }
    }

    fun receiveMacResumeOffset(transferId: String, offset: Long, supportsCommitAck: Boolean) {
        if (isTransferCancelled(transferId)) {
            macResumeOffsetWaiters.remove(transferId)?.cancel()
            return
        }
        macResumeOffsetWaiters.remove(transferId)
            ?.complete(MacResumeInfo(offset, supportsCommitAck))
    }

    fun handleMacRouteReady(context: Context, macIp: String? = null, tcpPort: Int? = null) {
        val validIp = macIp?.takeIf(::isValidIpv4)
        incompatibleRouteSignature = null
        if (validIp != null && tcpPort != null && tcpPort in 1..65535) {
            runCatching { DeviceManager.saveMacLocalEndpoint(context, validIp, tcpPort) }
            Log.i(TAG, "Mac route-ready endpoint=$validIp:$tcpPort; checking TCP reachability")
        } else {
            runCatching { DeviceManager.clearMacLocalEndpoint(context) }
            Log.i(TAG, "Mac route-ready received without a usable endpoint; refreshing via BLE")
        }
        if (hasAcceptedPendingOutgoing()) {
            startAutomaticRecovery(context.applicationContext ?: context, wakeNow = true)
        }
    }

    private sealed class BleEndpointLookup {
        data class Found(val ip: String, val port: Int) : BleEndpointLookup()
        object PeerHasNoLocalIp : BleEndpointLookup()
        object BleUnavailable : BleEndpointLookup()
    }

    internal fun isIpOnLocalSubnet(
        ip: String,
        localIps: List<String> = getLocalIpv4Addresses()
    ): Boolean {
        if (!isValidIpv4(ip) || localIps.isEmpty()) return false
        val prefix = ip.substringBeforeLast('.')
        return localIps.any { it.substringBeforeLast('.') == prefix }
    }

    internal fun isOnSameLanAsMac(context: Context): Boolean {
        val localIps = getLocalIpv4Addresses()
        if (localIps.isEmpty()) return false
        val macIp = DeviceManager.getMacLocalIp(context)
        if (macIp.isNullOrBlank()) return isWifiTransportConnected(context)
        return isIpOnLocalSubnet(macIp, localIps)
    }

    private fun ensureNetworkCallbackRegistered(context: Context) {
        if (networkCallbackRegistered) return
        val appContext = context.applicationContext ?: context
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            lastObservedLocalIpsSignature = getLocalIpv4Addresses().sorted().joinToString(",")
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onNetworkTopologyChanged(appContext)
                override fun onLost(network: Network) = onNetworkTopologyChanged(appContext)
                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: android.net.LinkProperties
                ) = onNetworkTopologyChanged(appContext)
            })
            networkCallbackRegistered = true
        }
    }

    @Volatile private var networkTopologyDebounceJob: Job? = null

    private fun onNetworkTopologyChanged(context: Context) {
        networkTopologyDebounceJob?.cancel()
        networkTopologyDebounceJob = scope.launch {
            kotlinx.coroutines.delay(1_500L)
            val currentSig = getLocalIpv4Addresses().sorted().joinToString(",")
            if (currentSig != lastObservedLocalIpsSignature) {
                lastObservedLocalIpsSignature = currentSig
                incompatibleRouteSignature = null
                if (hasAcceptedPendingOutgoing()) {
                    startAutomaticRecovery(context, wakeNow = true)
                }
            }
        }
    }

    private fun isValidIpv4(value: String): Boolean {
        val octets = value.split('.')
        return octets.size == 4 && octets.all { octet ->
            octet.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun isUserPausedLocked(transferId: String?): Boolean =
        isUserQueuePausedFlag || (transferId != null && transferId in userPausedTransferIds)

    fun isTransferUserPaused(transferId: String?): Boolean =
        synchronized(transferStateLock) { isUserPausedLocked(transferId) }

    private fun nextPendingOutgoing(): PausedOutgoingFile? {
        synchronized(transferStateLock) {
            outgoingTransfers.values.firstOrNull { record ->
                record.transferId in acceptedRecoveryIds &&
                    record.transferId !in cancelledTransferIds &&
                    !isUserPausedLocked(record.transferId)
            }?.let { return it }
        }
        return synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.firstOrNull { sharedFile ->
                val id = sharedFile.transferId
                id != null && synchronized(transferStateLock) {
                    id in acceptedRecoveryIds &&
                        id !in cancelledTransferIds &&
                        !isUserPausedLocked(id)
                }
            }?.let { sharedFile ->
                val transferId = sharedFile.transferId ?: return@let null
                PausedOutgoingFile(
                    transferId = transferId,
                    content = "",
                    contentType = "file",
                    file = null,
                    uri = null,
                    sharedFile = sharedFile,
                    payloadSize = sharedFile.fileSize
                )
            }
        }
    }

    private fun hasRemainingSendableSharedFiles(): Boolean =
        synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.any { candidate ->
                val id = candidate.transferId
                id == null || synchronized(transferStateLock) {
                    id !in cancelledTransferIds &&
                        id !in cloudApprovedBatchTransferIds &&
                        !awaitingChoiceTransfers.containsKey(id) &&
                        id !in acceptedRecoveryIds &&
                        !isUserPausedLocked(id)
                }
            }
        }

    private fun isTransferStillPending(transferId: String): Boolean {
        val inLifecycleAndOutgoing = synchronized(transferStateLock) {
            if (transferId !in acceptedRecoveryIds ||
                transferId in cancelledTransferIds ||
                isUserPausedLocked(transferId)) {
                return false
            }
            outgoingTransfers.containsKey(transferId)
        }
        if (inLifecycleAndOutgoing) return true
        return synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.any { it.transferId == transferId }
        }
    }

    private fun drainRecoveryWakeups() {
        while (recoveryWakeups.tryReceive().isSuccess) {
            // Drain stale conflated wakeup tokens
        }
    }

    private fun startAutomaticRecovery(context: Context, wakeNow: Boolean = false) {
        ensureNetworkCallbackRegistered(context)
        if (!hasAcceptedPendingOutgoing()) return
        if (!wakeNow && incompatibleRouteSignature != null) return
        if (wakeNow) {
            incompatibleRouteSignature = null
        }
        synchronized(automaticRecoveryLock) {
            if (!hasAcceptedPendingOutgoing()) return
            if (automaticRecoveryJob?.isActive == true) {
                if (wakeNow) recoveryWakeups.trySend(Unit)
                return
            }

            if (!wakeNow) {
                drainRecoveryWakeups()
            }
            val generation = ++recoveryGeneration
            val recovery = scope.launch {
                var backoffMs = 1_000L
                try {
                    while (isActive && recoveryGeneration == generation) {
                        val pending = nextPendingOutgoing() ?: break
                        if (isTransferCancelled(pending.transferId)) continue
                        if (incompatibleRouteSignature != null) {
                            Log.i(TAG, "Pausing recovery loop until Mac or local network route changes")
                            break
                        }
                        recoveringTransferId = pending.transferId
                        if (activeJob?.isActive == true) {
                            delay(250)
                            continue
                        }

                        _pendingTransferTray.update { items ->
                            items.map { item ->
                                if (item.transferId == pending.transferId) {
                                    item.copy(isRecovering = true)
                                } else item
                            }
                        }

                        Log.i(TAG, "transfer=${pending.transferId} automatic recovery attempt")
                        var succeeded = false
                        try {
                            val testOverride = routeAttemptOverrideForTesting
                            if (testOverride != null) {
                                succeeded = testOverride(pending)
                            } else {
                                // Never reuse a previous socket. Each attempt performs a fresh
                                // BLE endpoint read and probes TCP before sending.
                                ClipSyncSender.cancelActiveFileTransfer(pending.transferId)
                                succeeded = trySendWithRoute(
                                    context = context,
                                    content = pending.content,
                                    contentType = pending.contentType,
                                    file = pending.file,
                                    uri = pending.uri,
                                    sharedFile = pending.sharedFile,
                                    transferId = pending.transferId,
                                    isBackgroundRecovery = true
                                )
                            }
                        } catch (e: CancellationException) {
                            if (!isActive || recoveryGeneration != generation) {
                                throw e
                            }
                            Log.i(TAG, "transfer=${pending.transferId} recovery attempt aborted after cancellation")
                        } catch (e: Exception) {
                            if (!isTransferCancelled(pending.transferId)) {
                                Log.e(TAG, "transfer=${pending.transferId} automatic recovery attempt failed", e)
                            }
                        }

                        if (succeeded && !isTransferCancelled(pending.transferId)) {
                            completeOutgoingTransfer(context, pending.transferId)
                            backoffMs = 1_000L
                            continue
                        }

                        _pendingTransferTray.update { items ->
                            items.map { item ->
                                if (item.transferId == pending.transferId) {
                                    item.copy(isRecovering = false)
                                } else item
                            }
                        }

                        if (!isTransferStillPending(pending.transferId)) {
                            backoffMs = 1_000L
                            continue
                        }
                        if (incompatibleRouteSignature != null) {
                            Log.i(TAG, "transfer=${pending.transferId} stopping retries on unavailable/mismatched route until route changes")
                            break
                        }

                        Log.i(TAG, "transfer=${pending.transferId} retrying within ${backoffMs}ms unless route event arrives")
                        val routeEvent = withTimeoutOrNull(backoffMs) {
                            recoveryWakeups.receive()
                        } != null
                        if (!isTransferStillPending(pending.transferId)) {
                            backoffMs = 1_000L
                            continue
                        }
                        backoffMs = if (routeEvent) {
                            1_000L
                        } else {
                            (backoffMs * 2).coerceAtMost(30_000L)
                        }
                    }
                } finally {
                    synchronized(automaticRecoveryLock) {
                        if (recoveryGeneration == generation) {
                            recoveringTransferId = null
                            if (automaticRecoveryJob === coroutineContext[Job]) {
                                automaticRecoveryJob = null
                            }
                        }
                    }
                    if (recoveryGeneration == generation &&
                        hasAcceptedPendingOutgoing() &&
                        incompatibleRouteSignature == null
                    ) {
                        startAutomaticRecovery(context.applicationContext, wakeNow = true)
                    } else if (recoveryGeneration == generation &&
                        incompatibleRouteSignature == null &&
                        synchronized(transferStateLock) {
                            !isUserQueuePausedFlag && awaitingChoiceTransfers.isEmpty()
                        } &&
                        hasRemainingSendableSharedFiles() &&
                        activeJob?.isActive != true
                    ) {
                        activeJob = scope.launch {
                            sendPendingSharedFiles(context.applicationContext)
                        }
                    }
                }
            }
            automaticRecoveryJob = recovery
        }
    }

    private fun registerBatchOutgoingRecordIfMissing(context: Context, sharedFile: SharedFile) {
        val id = sharedFile.transferId ?: return
        val exists = synchronized(transferStateLock) { outgoingTransfers.containsKey(id) }
        if (exists) return
        registerOrUpdateOutgoingRecord(
            context,
            PausedOutgoingFile(
                transferId = id,
                content = "",
                contentType = "file",
                file = null,
                uri = null,
                sharedFile = sharedFile.copy(pfd = null),
                payloadSize = sharedFile.fileSize
            )
        )
    }

    private fun completeOutgoingTransfer(context: Context, transferId: String) {
        localSendRetryCounts.remove(transferId)
        synchronized(peerQueueMetadataLock) { pendingPeerQueueMetadata.remove(transferId) }
        inFlightStagingJobs.remove(transferId)?.cancel()
        val removedRecord: PausedOutgoingFile?
        synchronized(transferStateLock) {
            acceptedRecoveryIds.remove(transferId)
            cloudApprovedBatchTransferIds.remove(transferId)
            cloudAutoBatchTransferIds.remove(transferId)
            awaitingChoiceTransfers.remove(transferId)
            removedRecord = outgoingTransfers.remove(transferId)
        }
        persistTransferLifecycleSets(context)
        persistOutgoingTransfers(context)
        removedRecord?.sharedFile?.file?.let { deletePersistentTransferSource(context, it) }
        removedRecord?.file?.let { deletePersistentTransferSource(context, it) }
        deletePersistentTransferSourceById(context, transferId)
        removePendingSharedFile(context, transferId)
        _pendingTransferTray.update { items -> items.filterNot { it.transferId == transferId } }
    }

    private fun acceptPausedTransfer(
        context: Context,
        transferId: String,
        directionHint: String? = null
    ) {
        val record: PausedOutgoingFile?
        val awaitingEntry: AwaitingChoiceTransfer?
        synchronized(transferStateLock) {
            if (transferId in cancelledTransferIds) {
                Log.w(TAG, "Ignoring acceptance for cancelled transfer=$transferId")
                return
            }
            acceptedRecoveryIds += transferId
            cloudApprovedBatchTransferIds.remove(transferId)
            cloudAutoBatchTransferIds.remove(transferId)
            awaitingEntry = awaitingChoiceTransfers.remove(transferId)
            record = outgoingTransfers[transferId]
        }
        persistTransferLifecycleSets(context)
        persistOutgoingTransfers(context)

        val now = System.currentTimeMillis()
        if (record != null) {
            val itemProgress = awaitingEntry?.progress ?: 0f
            _pendingTransferTray.update { items ->
                if (items.any { it.transferId == transferId }) {
                    items.map {
                        if (it.transferId == transferId) it.copy(progress = maxOf(it.progress, itemProgress))
                        else it
                    }
                } else {
                    items + PendingTransferTrayItem(
                        fileName = pendingFileName(record),
                        progress = itemProgress,
                        transferId = transferId,
                        direction = "send",
                        queuedAtMs = now
                    )
                }
            }
            Log.i(TAG, "transfer=$transferId accepted for automatic recovery (send)")
            startAutomaticRecovery(context.applicationContext, wakeNow = true)
        } else {
            val fileName = awaitingEntry?.fileName
                ?: (_state.value as? SyncState.PausedAwaitingChoice)
                    ?.takeIf { it.transferId == transferId }?.fileName
                ?: "File"
            val progress = awaitingEntry?.progress
                ?: (_state.value as? SyncState.PausedAwaitingChoice)
                    ?.takeIf { it.transferId == transferId }?.progress
                ?: 0f
            val effectiveDirection = awaitingEntry?.direction
                ?: directionHint
                ?: (_state.value as? SyncState.PausedAwaitingChoice)
                    ?.takeIf { it.transferId == transferId }?.direction
                ?: "receive"
            _pendingTransferTray.update { items ->
                if (items.any { it.transferId == transferId }) items
                else items + PendingTransferTrayItem(
                    fileName = fileName,
                    progress = progress,
                    transferId = transferId,
                    direction = effectiveDirection,
                    queuedAtMs = now
                )
            }
            persistIncomingTray(context)
            Log.i(TAG, "transfer=$transferId accepted for automatic recovery ($effectiveDirection)")
            if (effectiveDirection == "send" && hasAcceptedPendingOutgoing()) {
                startAutomaticRecovery(context.applicationContext, wakeNow = true)
            }
        }
    }

    fun cancelTransfer(
        context: Context,
        transferId: String? = (_state.value as? SyncState.PausedAwaitingChoice)?.transferId
            ?: synchronized(transferStateLock) { awaitingChoiceTransfers.keys.firstOrNull() }
            ?: activeTransferId,
        notifyPeer: Boolean = true,
        direction: String? = (_state.value as? SyncState.PausedAwaitingChoice)?.direction
    ) {
        if (transferId == null) {
            // Unidentified non-file or pre-ID transfer: cancel active foreground job cleanly.
            activeJob?.cancel()
            ClipSyncSender.cancelActiveFileTransfer(null)
            if (direction == "receive") {
                AndroidTcpReceiver.cancel(null, context.applicationContext)
            }
            syncUiWithAwaitingQueue(context, SyncState.Idle, "cancelled unidentified transfer")
            return
        }

        val outgoing: PausedOutgoingFile?
        val wasAwaitingChoice: Boolean
        inFlightStagingJobs.remove(transferId)?.cancel()
        synchronized(transferStateLock) {
            cancelledTransferIds += transferId
            localSendRetryCounts.remove(transferId)
            ShareTransferService.releaseTransfer(transferId)
            acceptedRecoveryIds.remove(transferId)
            cloudApprovedBatchTransferIds.remove(transferId)
            cloudAutoBatchTransferIds.remove(transferId)
            userPausedTransferIds.remove(transferId)
            wasAwaitingChoice = awaitingChoiceTransfers.remove(transferId) != null
            outgoing = outgoingTransfers.remove(transferId)
        }
        persistTransferLifecycleSets(context)
        persistOutgoingTransfers(context)

        // Invalidate any pending BLE resume-offset callback for this transfer
        macResumeOffsetWaiters.remove(transferId)?.cancel()

        // Close any active sender or receiver socket scoped strictly to this transferId,
        // and clean up staged partial incoming files if any exist.
        ClipSyncSender.cancelActiveFileTransfer(transferId)
        AndroidTcpReceiver.cancel(transferId, context.applicationContext)
        locallyTransmittedTransferIds.remove(transferId)
        previouslyAttemptedTransferIds.remove(transferId)
        TransferHealthMonitor.clearSession(transferId, clearOverride = true)
        com.bunty.clipsync.cloud.CloudTransferCoordinator.cancelTransfer(context.applicationContext, transferId)
        if (_lowSpeedAlert.value?.transferId == transferId) _lowSpeedAlert.value = null
        if (_internalStallAlert.value?.transferId == transferId) _internalStallAlert.value = null

        val wasActiveCloud = (activeCloudTransferId == transferId)
        if (wasActiveCloud) {
            activeCloudTransferId = null
            _isCloudTransferActive.value = false
            _cloudStatusNotice.value = null
        }

        if (activeTransferId == transferId) {
            activeJob?.cancel()
        }

        var shouldRestartRecoveryForRemaining = false
        synchronized(automaticRecoveryLock) {
            if (recoveringTransferId == transferId || !hasAcceptedPendingOutgoing()) {
                recoveryGeneration++
                recoveringTransferId = null
                automaticRecoveryJob?.cancel()
                automaticRecoveryJob = null
                drainRecoveryWakeups()
                shouldRestartRecoveryForRemaining = hasAcceptedPendingOutgoing()
            }
        }

        outgoing?.sharedFile?.file?.let { deletePersistentTransferSource(context, it) }
        outgoing?.file?.let { deletePersistentTransferSource(context, it) }
        deletePersistentTransferSourceById(context, transferId)
        removePendingSharedFile(context, transferId)
        _pendingTransferTray.update { items -> items.filterNot { it.transferId == transferId } }
        persistIncomingTray(context)

        val currentState = _state.value
        val wasPromptingThisTransfer =
            currentState is SyncState.PausedAwaitingChoice && currentState.transferId == transferId
        val wasStreamingThisTransfer =
            currentState is SyncState.Streaming && (currentState.transferId == null || currentState.transferId == transferId)
        val wasUserPausedThisTransfer =
            currentState is SyncState.UserPaused && (currentState.transferId == null || currentState.transferId == transferId)
        if (wasAwaitingChoice || wasPromptingThisTransfer || wasActiveCloud ||
            wasStreamingThisTransfer || wasUserPausedThisTransfer ||
            activeTransferId == transferId || currentState is SyncState.Processing
        ) {
            runCatching {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.apply {
                    cancel(SEND_NOTIF_ID)
                    cancel(PAUSED_NOTIF_ID)
                    cancel(com.bunty.clipsync.cloud.CloudTransferWorker.notificationIdFor(transferId))
                }
            }
            syncUiWithAwaitingQueue(context, SyncState.Idle, "user cancelled transfer=$transferId")
        }

        if (notifyPeer) {
            notifyPeerTransferCancelled(context, transferId)
        }
        val continuedCloudBatch = (wasActiveCloud || (wasAwaitingChoice && activeCloudTransferId == null)) &&
            continueNextCloudBatchTransfer(context)
        if (shouldRestartRecoveryForRemaining) {
            startAutomaticRecovery(context.applicationContext, wakeNow = true)
        }
        if (!continuedCloudBatch) {
            resumeSharedQueueIfIdle(context)
        }
        Log.i(TAG, "transfer=$transferId cancelled; retry state invalidated")
    }

    private fun resumeSharedQueueIfIdle(context: Context) {
        if (activeCloudTransferId != null || isAutomaticRecoveryActive() || recoveringSessionGuard.get()) return
        if (!hasRemainingSendableSharedFiles()) return
        val blocked = synchronized(transferStateLock) {
            isUserQueuePausedFlag || awaitingChoiceTransfers.isNotEmpty()
        }
        if (blocked || activeJob?.isActive == true) return
        processingCancelled = false
        launchSharedQueue(context)
    }

    private fun launchSharedQueue(context: Context) {
        val previous = activeJob
        activeJob = scope.launch {
            previous?.join()
            sendPendingSharedFiles(context.applicationContext ?: context)
        }
    }

    fun handleRemoteTransferCancellation(context: Context, transferId: String) {
        val direction = synchronized(transferStateLock) {
            awaitingChoiceTransfers[transferId]?.direction
        } ?: _pendingTransferTray.value.firstOrNull { it.transferId == transferId }?.direction
        cancelTransfer(
            context = context,
            transferId = transferId,
            notifyPeer = false,
            direction = direction
        )
    }

    fun cancelAllTransfers(context: Context, notifyPeer: Boolean = false) {
        val appContext = context.applicationContext ?: context
        val allIds = LinkedHashSet<String>()
        val removedOutgoing = mutableListOf<PausedOutgoingFile>()
        synchronized(transferStateLock) {
            isUserQueuePausedFlag = false
            userPausedTransferIds.clear()
            allIds += awaitingChoiceTransfers.keys
            allIds += outgoingTransfers.keys
            allIds += acceptedRecoveryIds
            awaitingChoiceTransfers.clear()
            removedOutgoing += outgoingTransfers.values
            outgoingTransfers.clear()
            acceptedRecoveryIds.clear()
            cloudApprovedBatchTransferIds.clear()
            cloudAutoBatchTransferIds.clear()
            allIds.forEach { cancelledTransferIds += it }
        }
        synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.forEach { shared ->
                shared.transferId?.let { id ->
                    allIds += id
                    synchronized(transferStateLock) { cancelledTransferIds += id }
                }
                shared.file?.let { deletePersistentTransferSource(appContext, it) }
            }
            pendingSharedFiles.clear()
        }
        _pendingTransferTray.value.forEach { item ->
            allIds += item.transferId
            synchronized(transferStateLock) { cancelledTransferIds += item.transferId }
        }
        activeTransferId?.let { id ->
            allIds += id
            synchronized(transferStateLock) { cancelledTransferIds += id }
        }

        allIds.forEach { id ->
            macResumeOffsetWaiters.remove(id)?.cancel()
            AndroidTcpReceiver.cancel(id, appContext)
            com.bunty.clipsync.cloud.CloudTransferCoordinator.cancelTransfer(appContext, id)
        }
        AndroidTcpReceiver.cancel(null, appContext)
        ClipSyncSender.cancelActiveFileTransfer(null)
        activeJob?.cancel()
        activeJob = null
        activeCloudTransferId = null
        _isCloudTransferActive.value = false
        _cloudStatusNotice.value = null
        _lowSpeedAlert.value = null
        _internalStallAlert.value = null
        previouslyAttemptedTransferIds.clear()
        localSendRetryCounts.clear()
        synchronized(peerQueueMetadataLock) { pendingPeerQueueMetadata.clear() }
        TransferHealthMonitor.clearAll()
        synchronized(automaticRecoveryLock) {
            recoveryGeneration++
            recoveringTransferId = null
            automaticRecoveryJob?.cancel()
            automaticRecoveryJob = null
            drainRecoveryWakeups()
        }
        removedOutgoing.forEach { record ->
            record.sharedFile?.file?.let { deletePersistentTransferSource(appContext, it) }
            record.file?.let { deletePersistentTransferSource(appContext, it) }
        }
        allIds.forEach { id -> deletePersistentTransferSourceById(appContext, id) }
        _pendingTransferTray.value = emptyList()
        persistTransferLifecycleSets(appContext)
        persistOutgoingTransfers(appContext)
        persistPendingSharedFiles(appContext)
        persistIncomingTray(appContext)
        dismissPausedNotification(appContext)
        runCatching {
            (appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.apply {
                cancel(SEND_NOTIF_ID)
                cancel(PAUSED_NOTIF_ID)
            }
        }
        setState(SyncState.Idle, "all transfers cleared")
        if (notifyPeer) {
            allIds.forEach { notifyPeerTransferCancelled(appContext, it) }
        }
        Log.i(TAG, "Cleared all transfers count=${allIds.size}")
    }

    fun handleRemoteQueueControl(
        context: Context,
        action: String,
        transferId: String? = null,
        authoritativeProgress: Float? = null
    ) {
        val appContext = context.applicationContext ?: context
        when (action) {
            "clear_all" -> cancelAllTransfers(appContext, notifyPeer = false)
            "pause_all" -> pauseAllOutgoingByPeer(appContext, authoritativeProgress)
            "resume_all" -> resumeAllOutgoingByPeer(appContext)
            "pause_one" -> if (!transferId.isNullOrBlank()) pauseOutgoingTransferByPeer(appContext, transferId, authoritativeProgress)
            "resume_one" -> if (!transferId.isNullOrBlank()) resumeOutgoingTransferByPeer(appContext, transferId)
            else -> Log.w(TAG, "Ignoring unknown remote queue control action=$action")
        }
    }

    private fun pauseOutgoingTransferByPeer(
        context: Context,
        transferId: String,
        authoritativeProgress: Float? = null
    ) {
        if (isTransferCancelled(transferId)) return
        synchronized(transferStateLock) {
            userPausedTransferIds += transferId
            acceptedRecoveryIds += transferId
            awaitingChoiceTransfers.remove(transferId)
        }
        persistTransferLifecycleSets(context)
        com.bunty.clipsync.cloud.CloudTransferCoordinator.pauseTransferByUser(context, transferId)

        val record = synchronized(transferStateLock) { outgoingTransfers[transferId] }
        val fileName = record?.let { pendingFileName(it) }
            ?: _pendingTransferTray.value.firstOrNull { it.transferId == transferId }?.fileName
            ?: (state.value as? SyncState.Streaming)?.fileName
            ?: "File"
        val existingProgress = _pendingTransferTray.value.firstOrNull { it.transferId == transferId }?.progress
            ?: (state.value as? SyncState.Streaming)?.progress
            ?: 0f
        val effectiveProgress = (authoritativeProgress ?: existingProgress).coerceIn(0f, 1f)
        val isCloud = activeCloudTransferId == transferId

        _pendingTransferTray.update { items ->
            if (items.any { it.transferId == transferId }) {
                items.map { item ->
                    if (item.transferId == transferId) {
                        item.copy(
                            progress = effectiveProgress,
                            isRecovering = false,
                            isQueued = false
                        )
                    } else item
                }
            } else {
                items + PendingTransferTrayItem(
                    fileName = fileName,
                    progress = effectiveProgress,
                    transferId = transferId,
                    direction = "send",
                    isRecovering = false,
                    isQueued = false
                )
            }
        }
        persistIncomingTray(context)
        if (activeTransferId == transferId || recoveringTransferId == transferId) {
            ClipSyncSender.cancelActiveFileTransfer(transferId)
        }
        inFlightStagingJobs.remove(transferId)?.cancel()
        if (activeProcessingTransferId == transferId) {
            activeProcessingTransferId = null
            runCatching {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                    ?.cancel(SEND_NOTIF_ID)
            }
        }
        _state.value = SyncState.UserPaused(
            fileName = fileName,
            progress = effectiveProgress,
            transferId = transferId,
            direction = "send",
            isCloud = isCloud
        )
        Log.i(TAG, "transfer=$transferId paused by Mac (progress=$effectiveProgress)")
    }

    private fun pauseAllOutgoingByPeer(context: Context, authoritativeProgress: Float? = null) {
        val idsToPause = LinkedHashSet<String>()
        val prevState = _state.value
        processingCancelled = true
        activeProcessingTransferId = null
        synchronized(transferStateLock) {
            isUserQueuePausedFlag = true
            idsToPause += outgoingTransfers.keys
            idsToPause += acceptedRecoveryIds
            val sendAwaiting = awaitingChoiceTransfers.filterValues { it.direction == "send" }.keys.toList()
            sendAwaiting.forEach { id ->
                awaitingChoiceTransfers.remove(id)
                idsToPause += id
            }
            activeTransferId?.let { idsToPause += it }
            activeCloudTransferId?.let { idsToPause += it }
            val validIds = idsToPause.filterNot { it in cancelledTransferIds }
            userPausedTransferIds += validIds
            acceptedRecoveryIds += validIds
        }
        synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.forEach { shared ->
                val id = shared.transferId ?: return@forEach
                synchronized(transferStateLock) {
                    if (id !in cancelledTransferIds) {
                        userPausedTransferIds += id
                        acceptedRecoveryIds += id
                    }
                }
            }
        }
        idsToPause.forEach { id ->
            com.bunty.clipsync.cloud.CloudTransferCoordinator.pauseTransferByUser(context, id)
        }
        persistTransferLifecycleSets(context)
        _pendingTransferTray.update { items ->
            items.map { item ->
                if (item.direction == "send") {
                    item.copy(isRecovering = false, isQueued = false)
                } else item
            }
        }
        ClipSyncSender.cancelActiveFileTransfer(null)
        activeJob?.cancel()
        val stagingToCancel = inFlightStagingJobs.values.toList()
        inFlightStagingJobs.clear()
        stagingToCancel.forEach { it.cancel() }
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.cancel(SEND_NOTIF_ID)
        }
        synchronized(automaticRecoveryLock) {
            recoveryGeneration++
            recoveringTransferId = null
            automaticRecoveryJob?.cancel()
            automaticRecoveryJob = null
            drainRecoveryWakeups()
        }
        val primaryItem = _pendingTransferTray.value.firstOrNull { it.direction == "send" }
        val primaryId = primaryItem?.transferId ?: activeTransferId ?: activeCloudTransferId
        val primaryName = primaryItem?.fileName ?: (prevState as? SyncState.Streaming)?.fileName ?: "File"
        val primaryProgress = (authoritativeProgress ?: primaryItem?.progress ?: (prevState as? SyncState.Streaming)?.progress ?: 0f).coerceIn(0f, 1f)
        if (primaryId != null) {
            _state.value = SyncState.UserPaused(
                fileName = primaryName,
                progress = primaryProgress,
                transferId = primaryId,
                direction = "send",
                isCloud = activeCloudTransferId == primaryId
            )
        } else {
            syncUiWithAwaitingQueue(context, SyncState.Idle, "all outgoing transfers paused by Mac")
        }
        Log.i(TAG, "All outgoing transfers paused by Mac")
    }

    fun resumeUserPausedTransfer(context: Context, transferId: String) {
        if (isTransferCancelled(transferId)) return
        val appContext = context.applicationContext ?: context
        synchronized(transferStateLock) {
            isUserQueuePausedFlag = false
            userPausedTransferIds.remove(transferId)
            acceptedRecoveryIds.remove(transferId)
            awaitingChoiceTransfers.remove(transferId)
        }
        persistTransferLifecycleSets(appContext)
        _pendingTransferTray.update { items ->
            items.map { item ->
                if (item.transferId == transferId) item.copy(isRecovering = true, isQueued = false)
                else item
            }
        }
        // Try resuming Cloud transfer first if one exists; otherwise resume LAN.
        if (com.bunty.clipsync.cloud.CloudTransferCoordinator.resumeUserPausedTransfer(appContext, transferId)) {
            Log.i(TAG, "Resumed user-paused cloud transfer=$transferId")
        } else {
            resumeOutgoingTransferByPeer(appContext, transferId)
        }
        dispatchControlPing(
            appContext,
            WakeupPing(
                localIp = "", tcpPort = 0, payloadSize = 0,
                payloadType = "transfer_queue_control",
                directPayload = """{"action":"resume_one","transfer_id":"$transferId"}"""
            ),
            "Failed to notify Mac of user resume"
        )
    }

    private fun resumeOutgoingTransferByPeer(context: Context, transferId: String) {
        if (isTransferCancelled(transferId)) return
        processingCancelled = false
        val hasOutgoingRecord: Boolean
        synchronized(transferStateLock) {
            isUserQueuePausedFlag = false
            userPausedTransferIds.remove(transferId)
            acceptedRecoveryIds += transferId
            awaitingChoiceTransfers.remove(transferId)
            hasOutgoingRecord = outgoingTransfers.containsKey(transferId)
        }
        persistTransferLifecycleSets(context)
        persistOutgoingTransfers(context)
        syncUiWithAwaitingQueue(context, SyncState.Idle, "transfer=$transferId resumed by Mac")
        if (hasOutgoingRecord) {
            startAutomaticRecovery(context, wakeNow = true)
        } else if (hasRemainingSendableSharedFiles()) {
            activeJob?.cancel()
            activeJob = scope.launch {
                sendPendingSharedFiles(context)
            }
        } else if (hasAcceptedPendingOutgoing()) {
            startAutomaticRecovery(context, wakeNow = true)
        }
        Log.i(TAG, "transfer=$transferId resumed by Mac")
    }

    private fun resumeAllOutgoingByPeer(context: Context) {
        processingCancelled = false
        synchronized(transferStateLock) {
            isUserQueuePausedFlag = false
            userPausedTransferIds.clear()
            outgoingTransfers.keys.forEach { id ->
                if (id !in cancelledTransferIds) {
                    acceptedRecoveryIds += id
                    awaitingChoiceTransfers.remove(id)
                }
            }
            val sendAwaiting = awaitingChoiceTransfers.filterValues { it.direction == "send" }.keys.toList()
            sendAwaiting.forEach { id ->
                awaitingChoiceTransfers.remove(id)
                if (id !in cancelledTransferIds) {
                    acceptedRecoveryIds += id
                }
            }
        }
        persistTransferLifecycleSets(context)
        persistOutgoingTransfers(context)
        syncUiWithAwaitingQueue(context, SyncState.Idle, "all outgoing transfers resumed by Mac")
        if (hasAcceptedPendingOutgoing()) {
            startAutomaticRecovery(context, wakeNow = true)
        } else if (hasRemainingSendableSharedFiles()) {
            activeJob?.cancel()
            activeJob = scope.launch {
                sendPendingSharedFiles(context)
            }
        }
        Log.i(TAG, "All outgoing transfers resumed by Mac")
    }

    fun isTransferCancelled(transferId: String?): Boolean =
        transferId != null && synchronized(transferStateLock) {
            transferId in cancelledTransferIds
        }

    fun isTransferAwaitingChoice(transferId: String?): Boolean =
        transferId != null && synchronized(transferStateLock) {
            awaitingChoiceTransfers.containsKey(transferId)
        }

    internal fun clearAcceptedRecoveryAfterProgress(context: Context, transferId: String) {
        val removed = synchronized(transferStateLock) {
            acceptedRecoveryIds.remove(transferId)
        }
        if (removed) {
            persistTransferLifecycleSets(context)
            Log.i(TAG, "transfer=$transferId made genuine forward progress; cleared acceptedRecoveryIds so future drops re-prompt")
        }
    }

    fun dismissLowSpeedAlert(transferId: String, continueAnyway: Boolean, context: Context? = null) {
        if (_lowSpeedAlert.value?.transferId == transferId) {
            _lowSpeedAlert.value = null
        }
        if (continueAnyway) {
            TransferHealthMonitor.markContinueAnyway(transferId)
        } else if (context != null) {
            // Pause and resume later on Wi-Fi without corrupting partial upload state.
            val record = synchronized(transferStateLock) { outgoingTransfers[transferId] }
            val fileName = record?.let { pendingFileName(it) } ?: "File"
            com.bunty.clipsync.cloud.CloudTransferCoordinator.pauseTransferByUser(context, transferId)
            ClipSyncSender.cancelActiveFileTransfer(transferId)
            synchronized(transferStateLock) {
                acceptedRecoveryIds += transferId
            }
            persistTransferLifecycleSets(context)
            _state.value = SyncState.UserPaused(
                fileName = fileName,
                progress = _pendingTransferTray.value.firstOrNull { it.transferId == transferId }?.progress ?: 0f,
                transferId = transferId,
                direction = "send",
                isCloud = activeCloudTransferId == transferId
            )
        }
    }

    fun reportInternalStall(transferId: String, fileName: String, summary: String) {
        _internalStallAlert.value = InternalStallAlert(transferId, fileName, summary)
    }

    fun dismissInternalStallAlert() {
        _internalStallAlert.value = null
    }

    fun onLowSpeedAlert(alert: TransferHealthMonitor.LowSpeedAlert) {
        _lowSpeedAlert.value = alert
    }

    fun hasAnyActiveOrPausedTransfer(): Boolean {
        val st = _state.value
        return st is SyncState.Streaming ||
            st is SyncState.Processing ||
            st is SyncState.PausedAwaitingChoice ||
            st is SyncState.UserPaused ||
            _pendingTransferTray.value.isNotEmpty()
    }

    /**
     * Safely resets stuck internal transfer/BLE/socket session state WITHOUT wiping
     * pairing keys, encryption keys, settings, or clipboard history.
     * Guarded by AtomicBoolean so concurrent taps are safely ignored.
     */
    fun performInternalSessionRecovery(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        val appContext = context.applicationContext ?: context
        if (!recoveringSessionGuard.compareAndSet(false, true)) {
            onComplete?.invoke(false)
            return
        }
        _isRecoveringSession.value = true
        scope.launch(Dispatchers.IO) {
            try {
                Log.w(TAG, "Starting internal session recovery (pairing keys preserved)")
                TransferReconciliationManager.rotateSessionId()
                processingCancelled = true
                val stalledId = _internalStallAlert.value?.transferId ?: activeTransferId ?: activeCloudTransferId
                val previousJob = activeJob
                previousJob?.cancel()
                activeJob = null
                val stagingJobs = inFlightStagingJobs.values.toList()
                stagingJobs.forEach { it.cancel() }
                ClipSyncSender.cancelActiveFileTransfer(null)
                AndroidTcpReceiver.cancel(stalledId, appContext)
                previousJob?.join()
                stagingJobs.forEach { it.join() }
                inFlightStagingJobs.clear()
                macResumeOffsetWaiters.values.forEach { it.cancel() }
                macResumeOffsetWaiters.clear()
                if (!stalledId.isNullOrBlank()) {
                    com.bunty.clipsync.cloud.CloudTransferCoordinator.pauseTransferByUser(appContext, stalledId)
                    TransferHealthMonitor.clearSession(stalledId, clearOverride = false)
                }
                synchronized(automaticRecoveryLock) {
                    recoveryGeneration++
                    recoveringTransferId = null
                    automaticRecoveryJob?.cancel()
                    automaticRecoveryJob = null
                    drainRecoveryWakeups()
                }
                TransferStallDetector.reset()
                incompatibleRouteSignature = null
                runCatching { DeviceManager.clearMacLocalEndpoint(appContext) }
                AndroidSharedSettingsCoordinator.onBleDisconnected()
                MacPushReceiver.stop()
                kotlinx.coroutines.delay(400L)
                MacPushReceiver.start(appContext)
                withTimeoutOrNull(6_000L) {
                    while (!MacPushReceiver.isCurrentlySubscribed) kotlinx.coroutines.delay(100L)
                }
                localSendRetryCounts.clear()
                activeTransferId = null
                activeCloudTransferId = null
                activeProcessingTransferId = null
                processingCancelled = false
                _isCloudTransferActive.value = false
                _cloudStatusNotice.value = null
                _lowSpeedAlert.value = null
                _internalStallAlert.value = null
                runCatching {
                    (appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.apply {
                        cancel(SEND_NOTIF_ID)
                        cancel(PAUSED_NOTIF_ID)
                        cancel(7710)
                    }
                }
                syncUiWithAwaitingQueue(appContext, SyncState.Idle, "internal session recovery complete")
                val resumedCloud = stalledId != null &&
                    com.bunty.clipsync.cloud.CloudTransferCoordinator.resumeUserPausedTransfer(appContext, stalledId)
                if (!resumedCloud && !continueNextCloudBatchTransfer(appContext)) {
                    if (hasAcceptedPendingOutgoing()) {
                        startAutomaticRecovery(appContext, wakeNow = true)
                    } else if (hasRemainingSendableSharedFiles()) {
                        activeJob = scope.launch { sendPendingSharedFiles(appContext) }
                    }
                }
                onComplete?.invoke(true)
            } catch (e: Exception) {
                Log.e(TAG, "Internal session recovery error", e)
                onComplete?.invoke(false)
            } finally {
                _isRecoveringSession.value = false
                recoveringSessionGuard.set(false)
            }
        }
    }

    internal fun isTransferAcceptedForRecovery(transferId: String?): Boolean =
        transferId != null && synchronized(transferStateLock) {
            transferId in acceptedRecoveryIds && transferId !in cancelledTransferIds
        }

    internal fun isAutomaticRecoveryActive(): Boolean =
        synchronized(automaticRecoveryLock) { automaticRecoveryJob?.isActive == true }

    fun onIncomingTransferCompleted(context: Context, transferId: String?) {
        if (transferId == null) return
        val wasPrompting: Boolean
        synchronized(transferStateLock) {
            acceptedRecoveryIds.remove(transferId)
            wasPrompting = awaitingChoiceTransfers.remove(transferId) != null
        }
        persistTransferLifecycleSets(context)
        _pendingTransferTray.update { items -> items.filterNot { it.transferId == transferId } }
        persistIncomingTray(context)
        if (wasPrompting) {
            syncUiWithAwaitingQueue(context, SyncState.Idle, "incoming transfer completed")
        }
        Log.i(TAG, "transfer=$transferId incoming transfer completed; removed from pending state")
    }

    fun notifyPeerTransferCancelled(context: Context, transferId: String?) {
        if (transferId == null) return
        synchronized(peerQueueMetadataLock) { pendingPeerQueueMetadata.remove(transferId) }
        dispatchControlPing(
            context = context,
            ping = WakeupPing(
                localIp = "",
                tcpPort = 0,
                payloadSize = 0,
                payloadType = "transfer_cancel",
                directPayload = transferId
            ),
            onFailedLog = "BLE cancel sync failed for transfer=$transferId"
        )
        TransferReconciliationManager.sendTransferEvent(
            context = context,
            event = TransferReconciliationProtocolConstants.EVENT_CANCEL,
            transfer = TransferReconciliationAuthState(
                transferId = transferId,
                direction = "send",
                state = TransferReconciliationProtocolConstants.STATE_CANCELLED
            )
        )
    }

    private fun notifyPeerTransferQueued(
        files: List<SharedFile>,
        queueStartedAtMs: Long
    ) {
        synchronized(peerQueueMetadataLock) {
            files.forEachIndexed { index, file ->
                val id = file.transferId ?: return@forEachIndexed
                pendingPeerQueueMetadata[id] = Triple(file.fileName, queueStartedAtMs + index, file.fileSize)
            }
        }
    }

    private suspend fun flushPeerQueueMetadata(ip: String, port: Int, hexKey: String) {
        if (!WakeupPingSender.supportsQueueBatch) return
        queueMetadataSendMutex.withLock {
            val batch = synchronized(peerQueueMetadataLock) {
                pendingPeerQueueMetadata.entries.take(2000).map { it.key to it.value }
            }
            if (batch.isEmpty()) return@withLock
            val items = org.json.JSONArray()
            for ((id, info) in batch) {
                items.put(
                    JSONObject()
                        .put("transfer_id", id)
                        .put("filename", info.first.take(256))
                        .put("queued_at_ms", info.second)
                        .put("size", info.third)
                )
            }
            try {
                ClipSyncSender.sendQueueBatch(ip, port, items.toString(), hexKey)
                synchronized(peerQueueMetadataLock) {
                    for ((id, info) in batch) {
                        if (pendingPeerQueueMetadata[id] == info) pendingPeerQueueMetadata.remove(id)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not sync queued files: ${e.message}")
            }
        }
    }

    internal fun seedInterruptedOutgoingForTesting(
        context: Context,
        transferId: String,
        fileName: String,
        sourceFile: File,
        progress: Float = 0.48f
    ) {
        val shared = SharedFile(
            fileName = fileName,
            fileSize = sourceFile.length(),
            file = sourceFile,
            transferId = transferId
        )
        synchronized(pendingSharedFilesLock) {
            if (pendingSharedFiles.none { it.transferId == transferId }) {
                pendingSharedFiles.add(shared)
            }
        }
        persistPendingSharedFiles(context)
        registerOrUpdateOutgoingRecord(
            context,
            PausedOutgoingFile(
                transferId = transferId,
                content = "",
                contentType = "file",
                file = null,
                uri = null,
                sharedFile = shared,
                payloadSize = sourceFile.length()
            )
        )
        showTransferPaused(context, fileName, progress, transferId, direction = "send")
    }

    internal fun resetStateForTesting() {
        synchronized(automaticRecoveryLock) {
            recoveryGeneration++
            recoveringTransferId = null
            automaticRecoveryJob?.cancel()
            automaticRecoveryJob = null
            drainRecoveryWakeups()
        }
        activeJob?.cancel()
        activeJob = null
        activeTransferId = null
        macResumeOffsetWaiters.values.forEach { it.cancel() }
        macResumeOffsetWaiters.clear()
        synchronized(transferStateLock) {
            awaitingChoiceTransfers.clear()
            outgoingTransfers.clear()
            acceptedRecoveryIds.clear()
            cloudApprovedBatchTransferIds.clear()
            cloudAutoBatchTransferIds.clear()
            cancelledTransferIds.clear()
            userPausedTransferIds.clear()
            isUserQueuePausedFlag = false
            processingCancelled = false
            activeProcessingTransferId = null
        }
        synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.clear()
        }
        _pendingTransferTray.value = emptyList()
        _state.value = SyncState.Idle
        incompatibleRouteSignature = null
        lastObservedLocalIpsSignature = null
        peerPingDispatchedHook = null
        routeAttemptOverrideForTesting = null
    }

    private suspend fun resolveMacResumeOffset(
        context: Context,
        transferId: String,
        totalSize: Long
    ): MacResumeInfo {
        val deferred = kotlinx.coroutines.CompletableDeferred<MacResumeInfo>()
        macResumeOffsetWaiters[transferId] = deferred
        WakeupPingSender.send(
            context = context,
            ping = WakeupPing(
                localIp = "", tcpPort = 0, payloadSize = 0,
                payloadType = "resume_offset_query", directPayload = "$transferId:ack1"
            ),
            onSent = { _, _ -> },
            onFailed = { deferred.complete(MacResumeInfo(0L, false)) }
        )
        // Bound BLE resume-offset lookup to 2.5s.
        val info = withTimeoutOrNull(2_500L) { deferred.await() }
            ?: MacResumeInfo(0L, false)
        macResumeOffsetWaiters.remove(transferId)
        val safeInfo = info.copy(offset = info.offset.coerceIn(0L, totalSize))
        Log.i(TAG, "transfer=$transferId resume offset received=${safeInfo.offset} total=$totalSize ack=${safeInfo.supportsCommitAck}")
        return safeInfo
    }

    private fun describeState(state: SyncState): String = when (state) {
        SyncState.Idle -> "Idle"
        SyncState.CheckingWifi -> "CheckingWifi"
        SyncState.DiscoveringMac -> "DiscoveringMac"
        is SyncState.Found -> "Found(macIp=${state.macIp})"
        SyncState.SendingWakeup -> "SendingWakeup"
        SyncState.Connecting -> "Connecting"
        is SyncState.Processing -> "Processing(file=${state.fileName}, progress=${"%.2f".format(state.progress)})"
        is SyncState.Streaming -> "Streaming(progress=${"%.2f".format(state.progress)}, speed=${state.speedString})"
        is SyncState.UserPaused -> "UserPaused(file=${state.fileName}, progress=${"%.2f".format(state.progress)})"
        SyncState.Success -> "Success"
        is SyncState.PendingCloudApproval -> "PendingCloudApproval(size=${state.contentSizeBytes})"
        is SyncState.Failed -> "Failed(reason=${state.reason})"
        is SyncState.PausedAwaitingChoice -> "PausedAwaitingChoice(${state.fileName})"
    }

    fun reconcileAwaitingChoiceUi(context: Context) {
        val activePrompt = synchronized(transferStateLock) { currentAwaitingChoiceLocked() }
        if (activePrompt != null) {
            if (_state.value != activePrompt) {
                _state.value = activePrompt
            }
        } else if (_state.value is SyncState.PausedAwaitingChoice) {
            dismissPausedNotification(context)
            _state.value = SyncState.Idle
        }
    }

    private fun setState(
        state: SyncState,
        reason: String,
        preserveAwaitingChoicePrompt: Boolean = true,
        overrideAwaitingChoice: Boolean = false
    ) {
        if (preserveAwaitingChoicePrompt && !overrideAwaitingChoice && state !is SyncState.PausedAwaitingChoice) {
            val activePrompt = synchronized(transferStateLock) { currentAwaitingChoiceLocked() }
            if (activePrompt != null) {
                if (_state.value != activePrompt) {
                    _state.value = activePrompt
                }
                return
            }
        }
        _state.value = state
    }

    // ── Entry points ──────────────────────────────────────────────────────────

    /**
     * Called from [ClipboardAccessibilityService] whenever clipboard content changes.
     *
     * Picks the fastest available route and streams the payload to the Mac.
     *
     * @param context     Application context.
     * @param content     Plain-text clipboard content (will be UTF-8 encoded).
     * @param contentType "text" | "image" | "file"
     * @param file        Populated only when [contentType] == "file".
     */
    fun onClipboardContent(
        context:     Context,
        content:     String,
        contentType: String = "text",
        file:        File?  = null,
        uri:         Uri?   = null
    ) {
        // Clipboard changes are frequent. A copied OTP/text must not cancel an
        // in-flight resumable file and discard its retry opportunity, nor wipe out
        // an active interruption prompt.
        if (contentType != "file" && !DeviceManager.isSyncToMacEnabled(context)) {
            Log.i(TAG, "Ignoring non-file clipboard update because Sync to Mac is disabled")
            return
        }
        val hasPausedPrompt = synchronized(transferStateLock) {
            awaitingChoiceTransfers.isNotEmpty()
        }
        if (contentType != "file" && (hasPausedPrompt || (hasPendingOutgoingTransfer() && activeJob?.isActive == true))) {
            Log.i(TAG, "Ignoring non-file clipboard update while file transfer or prompt is active")
            return
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            trySendWithRoute(context, content, contentType, file, uri)
        }
    }

    fun onClipboardContentSharedFiles(context: Context, sharedFiles: List<SharedFile>) {
        if (sharedFiles.isEmpty()) return
        val identifiedFiles = sharedFiles.map { file ->
            if (file.transferId == null) file.copy(transferId = UUID.randomUUID().toString()) else file
        }
        synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.addAll(identifiedFiles)
        }
        persistPendingSharedFiles(context.applicationContext)
        val queueStartedAt = System.currentTimeMillis()
        identifiedFiles.forEachIndexed { index, sharedFile ->
            val transferId = sharedFile.transferId ?: return@forEachIndexed
            val queuedAt = queueStartedAt + index
            _pendingTransferTray.update { items ->
                if (items.any { it.transferId == transferId }) {
                    items
                } else {
                    items + PendingTransferTrayItem(
                        fileName = sharedFile.fileName,
                        progress = 0f,
                        transferId = transferId,
                        direction = "send",
                        queuedAtMs = queuedAt,
                        isQueued = true
                    )
                }
            }
        }
        notifyPeerTransferQueued(identifiedFiles, queueStartedAt)
        val isWaitingForChoice = synchronized(transferStateLock) {
            awaitingChoiceTransfers.isNotEmpty()
        }
        if (isWaitingForChoice) {
            identifiedFiles.forEach { shared ->
                val id = shared.transferId ?: return@forEach
                registerOrUpdateOutgoingRecord(
                    context.applicationContext,
                    PausedOutgoingFile(
                        transferId = id,
                        content = "",
                        contentType = "file",
                        file = null,
                        uri = null,
                        sharedFile = shared.copy(pfd = null),
                        payloadSize = shared.fileSize
                    )
                )
            }
            return
        }
        processingCancelled = false
        if (activeCloudTransferId != null) return
        val queueAlreadyRunning = synchronized(pendingSharedFilesLock) { sharedQueueJob?.isActive == true }
        if (queueAlreadyRunning) return
        activeJob?.cancel()
        launchSharedQueue(context)
    }

    private fun isTransferCloudApproved(transferId: String): Boolean =
        synchronized(transferStateLock) { transferId in cloudApprovedBatchTransferIds }

    private suspend fun sendPendingSharedFiles(context: Context) {
        val ownJob = kotlin.coroutines.coroutineContext[Job]
        synchronized(pendingSharedFilesLock) { sharedQueueJob = ownJob }
        try {
            drainPendingSharedFiles(context)
        } finally {
            synchronized(pendingSharedFilesLock) {
                if (sharedQueueJob === ownJob) sharedQueueJob = null
            }
        }
    }

    private suspend fun drainPendingSharedFiles(context: Context) {
        var verifiedEndpoint: Pair<String, Int>? = null
        while (true) {
            val sharedFile = synchronized(pendingSharedFilesLock) {
                val next = pendingSharedFiles.firstOrNull { candidate ->
                    val id = candidate.transferId
                    id == null || (!isTransferCancelled(id) &&
                        !isTransferCloudApproved(id) &&
                        !isTransferAwaitingChoice(id) &&
                        !isTransferAcceptedForRecovery(id) &&
                        !isTransferUserPaused(id))
                }
                if (next == null) sharedQueueJob = null
                next
            } ?: break
            val succeeded = trySendWithRoute(
                context = context,
                content = "",
                contentType = "file",
                sharedFile = sharedFile,
                preResolvedEndpoint = verifiedEndpoint,
                transferId = sharedFile.transferId
            )
            if (succeeded) {
                val cachedIp = DeviceManager.getMacLocalIp(context)
                val cachedPort = DeviceManager.getMacLocalPort(context)
                if (!cachedIp.isNullOrBlank() && cachedPort > 0) {
                    verifiedEndpoint = cachedIp to cachedPort
                }
            } else {
                verifiedEndpoint = null
                if (sharedFile.transferId?.let(::isTransferCancelled) == true) continue
                return
            }
        }
        setState(SyncState.Idle, "Finished sending shared files", preserveAwaitingChoicePrompt = true)
    }

    /**
     * Passive pre-warm: sends a BLE ping to resolve the Mac's IP and cache it,
     * so the first real transfer doesn't need to wait for BLE resolution.
     */
    fun startDiscovery(context: Context) {
        scope.launch {
            if (!isLocalNetworkAvailable(context)) return@launch
            resolveMacEndpointViaBle(context)
        }
    }

    /** Approve cloud transfer after user confirmation. */
    fun approveCloudTransfer(context: Context, content: String) {
        scope.launch {
            withContext(Dispatchers.Main) {
                FirestoreManager.sendClipboard(
                    context   = context,
                    text      = content,
                    onSuccess = { _state.value = SyncState.Success },
                    onFailure = { e -> _state.value = SyncState.Failed("Cloud: ${e.message}") }
                )
            }
        }
    }

    fun stopDiscovery() {
        // No-op: NSD removed; BLE discovery is event-driven
    }

    fun resetToIdle() {
        setState(SyncState.Idle, "reset requested")
    }

    // ── Core routing logic ────────────────────────────────────────────────────

    private suspend fun trySendWithRoute(
        context:     Context,
        content:     String,
        contentType: String,
        file:        File? = null,
        uri:         Uri? = null,
        sharedFile:  SharedFile? = null,
        preResolvedEndpoint: Pair<String, Int>? = null,
        transferId: String? = null,
        isBackgroundRecovery: Boolean = false
    ): Boolean = transferExecutionMutex.withLock {
        val effectiveId = transferId ?: sharedFile?.transferId
        if (isTransferCancelled(effectiveId)) {
            Log.i(TAG, "Ignoring cancelled transfer=$effectiveId before route discovery")
            return@withLock false
        }
        activeTransferId = effectiveId
        try {
            trySendWithRouteImpl(
                context = context,
                content = content,
                contentType = contentType,
                file = file,
                uri = uri,
                sharedFile = sharedFile,
                preResolvedEndpoint = preResolvedEndpoint,
                transferId = transferId,
                isBackgroundRecovery = isBackgroundRecovery
            )
        } finally {
            if (activeTransferId == effectiveId) activeTransferId = null
        }
    }

    private fun resolveUriDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else null
            }
        }.getOrNull()
    }

    private fun stagePickerUriIfNeeded(
        context: Context,
        uri: Uri,
        transferId: String
    ): SharedFile? {
        return runCatching {
            val displayName = resolveUriDisplayName(context, uri)
                ?: "shared_file_${System.currentTimeMillis()}"
            val sourceDir = File(context.filesDir, "transfer_sources").apply { mkdirs() }
            val stagedFile = File(sourceDir, "$transferId.source")
            if (stagedFile.isFile && stagedFile.length() > 0L) {
                return@runCatching SharedFile(
                    fileName = displayName,
                    fileSize = stagedFile.length(),
                    file = stagedFile,
                    transferId = transferId
                )
            }
            val tempFile = File(sourceDir, "$transferId.source.tmp")
            context.contentResolver.openInputStream(uri)?.use { input ->
                java.io.FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        if (processingCancelled || isTransferCancelled(transferId) || isTransferUserPaused(transferId)) {
                            break
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                }
            } ?: run {
                tempFile.delete()
                return null
            }
            if (processingCancelled || isTransferCancelled(transferId) || isTransferUserPaused(transferId)) {
                tempFile.delete()
                return null
            }
            val size = tempFile.length()
            if (size <= 0L) {
                tempFile.delete()
                return null
            }
            if (!tempFile.renameTo(stagedFile)) {
                stagedFile.delete()
                if (!tempFile.renameTo(stagedFile)) {
                    tempFile.delete()
                    return null
                }
            }
            SharedFile(
                fileName = displayName,
                fileSize = size,
                file = stagedFile,
                transferId = transferId
            )
        }.getOrNull()
    }

    /**
     * Lazily stages a URI-backed outgoing transfer into `filesDir/transfer_sources/$transferId.source`
     * so it survives ShareTransferService shutdown, process death, Wi-Fi retry, or cloud upload.
     * Deduplicated per [transferId] so background staging and on-demand cloud lookup share one copy.
     */
    private fun getOrStartLazyStaging(context: Context, transferId: String): Deferred<File?>? {
        val appCtx = context.applicationContext ?: context
        if (isTransferCancelled(transferId)) return null

        val record = synchronized(transferStateLock) { outgoingTransfers[transferId] }
        val existingFile = record?.sharedFile?.file ?: record?.file
        if (existingFile != null && existingFile.isFile && existingFile.length() > 0L) {
            return kotlinx.coroutines.CompletableDeferred(existingFile)
        }
        val sharedPending = synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.firstOrNull { it.transferId == transferId }
        }
        val existingPendingFile = sharedPending?.file
        if (existingPendingFile != null && existingPendingFile.isFile && existingPendingFile.length() > 0L) {
            return kotlinx.coroutines.CompletableDeferred(existingPendingFile)
        }
        val sourceUri = record?.sharedFile?.uri ?: record?.uri ?: sharedPending?.uri ?: return null

        return inFlightStagingJobs.computeIfAbsent(transferId) {
            scope.async(Dispatchers.IO) {
                try {
                    val staged = stagePickerUriIfNeeded(appCtx, sourceUri, transferId) ?: return@async null
                    val stagedFile = staged.file ?: return@async null
                    if (isTransferCancelled(transferId)) {
                        deletePersistentTransferSource(appCtx, stagedFile)
                        return@async null
                    }
                    var updatedOutgoing = false
                    synchronized(transferStateLock) {
                        val current = outgoingTransfers[transferId]
                        if (current != null && transferId !in cancelledTransferIds) {
                            val updatedShared = (current.sharedFile ?: staged).copy(
                                fileName = current.sharedFile?.fileName ?: staged.fileName,
                                fileSize = staged.fileSize,
                                file = stagedFile,
                                uri = null,
                                pfd = null,
                                transferId = transferId
                            )
                            outgoingTransfers[transferId] = current.copy(
                                file = current.file,
                                uri = null,
                                sharedFile = updatedShared,
                                payloadSize = staged.fileSize
                            )
                            updatedOutgoing = true
                        }
                    }
                    var updatedPending = false
                    synchronized(pendingSharedFilesLock) {
                        val idx = pendingSharedFiles.indexOfFirst { it.transferId == transferId }
                        if (idx >= 0) {
                            pendingSharedFiles[idx] = pendingSharedFiles[idx].copy(
                                file = stagedFile,
                                fileSize = staged.fileSize,
                                uri = null,
                                pfd = null
                            )
                            updatedPending = true
                        }
                    }
                    if (!updatedOutgoing && !updatedPending) {
                        // Transfer completed while staging was in flight — clean up immediately.
                        deletePersistentTransferSource(appCtx, stagedFile)
                        return@async null
                    }
                    if (updatedOutgoing) persistOutgoingTransfers(appCtx)
                    if (updatedPending) persistPendingSharedFiles(appCtx)
                    stagedFile
                } finally {
                    inFlightStagingJobs.remove(transferId)
                }
            }
        }
    }

    /**
     * Awaits lazy persistence of any still-unfinished URI-backed transfers handed off by
     * [ShareTransferService] before the service stops and Android revokes its URI grants.
     * No-op (0 ms) when all transfers already completed over Wi-Fi.
     */
    internal suspend fun stageUnpersistedOutgoingSources(context: Context, transferIds: List<String>) {
        if (transferIds.isEmpty()) return
        for (id in transferIds) {
            if (isTransferCancelled(id)) continue
            val stillTracked = synchronized(transferStateLock) { outgoingTransfers.containsKey(id) } ||
                synchronized(pendingSharedFilesLock) { pendingSharedFiles.any { it.transferId == id } }
            if (!stillTracked) continue
            runCatching { getOrStartLazyStaging(context, id)?.await() }
        }
    }

    private suspend fun trySendWithRouteImpl(
        context:     Context,
        content:     String,
        contentType: String,
        file:        File? = null,
        uri:         Uri? = null,
        sharedFile:  SharedFile? = null,
        preResolvedEndpoint: Pair<String, Int>? = null,
        transferId: String? = null,
        isBackgroundRecovery: Boolean = false
    ): Boolean {
        setState(
            SyncState.CheckingWifi,
            "transfer route: starting",
            preserveAwaitingChoicePrompt = isBackgroundRecovery
        )

        val hexKey = DeviceManager.getEncryptionKey(context)
        if (hexKey.isNullOrEmpty()) {
            setState(
                SyncState.Failed("Not paired — no encryption key"),
                "transfer route aborted",
                preserveAwaitingChoicePrompt = isBackgroundRecovery
            )
            return false
        }

        val payloadSize = when {
            sharedFile != null -> sharedFile.fileSize
            uri != null -> {
                var size = -1L
                try {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use {
                        size = it.length
                    }
                } catch (_: Exception) {}
                if (size <= 0) {
                    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIndex >= 0) {
                                size = cursor.getLong(sizeIndex)
                            }
                        }
                    }
                }
                size
            }
            file != null -> file.length()
            else -> content.toByteArray().size.toLong()
        }

        // If the payload is small enough (text or small files), push it directly
        // over the BLE wakeup ping to completely bypass TCP latency.
        // DO NOT use this for PFD-based sharedFiles (to avoid advancing the cursor and ruining Zero-Copy).
        if (payloadSize in 1..2000 && sharedFile == null && transferId == null) {
            val payloadBytes = when {
                uri != null -> context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                file != null -> file.readBytes()
                else -> content.toByteArray(Charsets.UTF_8)
            }
            val encryptedPayloadBytes = AesGcmCipher.encrypt(payloadBytes, hexKey)
            val base64Payload = android.util.Base64.encodeToString(encryptedPayloadBytes, android.util.Base64.NO_WRAP)
            
            val info = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)?.connectionInfo
            val rawSsid = info?.ssid?.removeSurrounding("\"")
            val ssid = if (rawSsid.isNullOrBlank()) null else if (rawSsid == "<unknown ssid>") (if (info.networkId != -1) "Wi-Fi Connected" else null) else rawSsid
            
            val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
            val ping = WakeupPing(
                localIp = "",
                tcpPort = 0,
                payloadSize = payloadSize,
                payloadType = contentType,
                directPayload = base64Payload,
                battery = (context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY),
                network = ssid,
                deviceName = DeviceManager.getAndroidDeviceName(context)
            )
            WakeupPingSender.send(
                context = context,
                ping = ping,
                onSent = { _, _ -> deferred.complete(true) },
                onFailed = { deferred.complete(false) }
            )
            
            val bleSuccess = deferred.await()
            if (bleSuccess) {
                setState(SyncState.Success, "BLE direct send complete", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                com.bunty.clipsync.db.HistoryRepository.getInstance(context).addSent(
                    content = if (contentType == "file" || uri != null || file != null) "File Sent" else if (contentType == "image") "Image Sent" else content,
                    type = contentType.replaceFirstChar { if (it.isLowerCase()) it.titlecase(java.util.Locale.getDefault()) else it.toString() }
                )
                // Always clean up temp cache files after BLE send
                file?.delete()
                return true
            }
            // BLE failed — still clean up so it doesn't orphan if TCP also fails later
            // (TCP path will re-read from URI if available, so file deletion is safe here only
            //  when uri is the source of truth. If file is the sole source, keep it for TCP.)
            if (uri != null) file?.delete()
        }

        val effectiveTransferId = transferId
            ?: sharedFile?.transferId
            ?: if (contentType == "file") UUID.randomUUID().toString() else null

        // Stream directly from the content URI on the Wi-Fi fast path instead of copying the
        // entire file into filesDir/transfer_sources up front. Lazy staging only runs if Wi-Fi
        // fails, pauses, or hands off to cloud continuation.
        val effectiveSharedFile = sharedFile
        val effectiveUri = uri
        val effectivePayloadSize = effectiveSharedFile?.fileSize ?: payloadSize

        if (effectiveTransferId != null) {
            if (isTransferCancelled(effectiveTransferId)) {
                effectiveSharedFile?.file?.let { deletePersistentTransferSource(context, it) }
                Log.i(TAG, "Ignoring cancelled transfer=$effectiveTransferId before persistence")
                return false
            }
            if (effectivePayloadSize <= 0L && (effectiveSharedFile != null || file != null)) {
                Log.w(TAG, "Aborting transfer=$effectiveTransferId because source file is missing or empty")
                return false
            }
            val record = PausedOutgoingFile(
                transferId = effectiveTransferId,
                content = content,
                contentType = contentType,
                file = file,
                uri = effectiveUri,
                sharedFile = effectiveSharedFile?.copy(pfd = null),
                payloadSize = effectivePayloadSize
            )
            if (!registerOrUpdateOutgoingRecord(context, record)) {
                effectiveSharedFile?.file?.let { deletePersistentTransferSource(context, it) }
                Log.i(TAG, "Ignoring cancelled transfer=$effectiveTransferId during persistence")
                return false
            }
        }

        val displayFileName = effectiveSharedFile?.fileName
            ?: file?.name
            ?: effectiveUri?.let { resolveUriDisplayName(context, it) }
            ?: effectiveUri?.lastPathSegment
            ?: "File"

        if (effectiveTransferId != null &&
            contentType == "file" &&
            !isBackgroundRecovery &&
            _pendingTransferTray.value.none { it.transferId == effectiveTransferId }
        ) {
            notifyPeerTransferQueued(
                listOf(
                    effectiveSharedFile ?: SharedFile(
                        fileName = displayFileName,
                        fileSize = effectivePayloadSize.coerceAtLeast(0L),
                        transferId = effectiveTransferId
                    )
                ),
                System.currentTimeMillis()
            )
        }

        if (!isLocalNetworkAvailable(context)) {
            Log.w(TAG, "Transfer route: No local Wi-Fi or Hotspot interface active")
            if (effectiveTransferId != null) {
                val reason = if (effectiveTransferId !in locallyTransmittedTransferIds) {
                    com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.DIFFERENT_NETWORK
                } else {
                    com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_DISCONNECT
                }
                queueForWifiRetryOrPrompt(
                    context,
                    displayFileName,
                    0f,
                    effectiveTransferId,
                    "send",
                    isBackgroundRecovery,
                    triggerReason = reason
                )
            } else {
                handleNoRoute(context, content, contentType, isBackgroundRecovery)
            }
            return false
        }

        if (preResolvedEndpoint != null &&
            preResolvedEndpoint.first.isNotBlank() &&
            preResolvedEndpoint.second > 0 &&
            isIpOnLocalSubnet(preResolvedEndpoint.first)
        ) {
            if (isTransferCancelled(effectiveTransferId)) {
                return false
            }
            flushPeerQueueMetadata(preResolvedEndpoint.first, preResolvedEndpoint.second, hexKey)
            return sendViaTcp(
                context = context,
                macIp = preResolvedEndpoint.first,
                macPort = preResolvedEndpoint.second,
                content = content,
                contentType = contentType,
                file = file,
                uri = effectiveUri,
                hexKey = hexKey,
                sharedFile = effectiveSharedFile,
                transferId = effectiveTransferId,
                isBackgroundRecovery = isBackgroundRecovery
            )
        }

        if (contentType == "file" && !isBackgroundRecovery) {
            updateFileProcessingProgress(
                context = context,
                fileName = displayFileName,
                bytesProcessed = 0L,
                totalBytes = effectivePayloadSize.coerceAtLeast(0L),
                indeterminate = true,
                transferId = effectiveTransferId,
                preserveAwaitingChoicePrompt = isBackgroundRecovery,
                force = true
            )
        }

        val localIps = getLocalIpv4Addresses()
        val retryBeforePrompt = effectiveTransferId != null && contentType == "file" && !isBackgroundRecovery
        var lookup = resolveMacEndpointLookupViaBle(context)
        if (retryBeforePrompt && lookup is BleEndpointLookup.BleUnavailable && !isTransferCancelled(effectiveTransferId)) {
            delay(700L)
            lookup = resolveMacEndpointLookupViaBle(context)
        }
        if (isTransferCancelled(effectiveTransferId)) {
            Log.i(TAG, "Transfer=$effectiveTransferId cancelled during BLE endpoint lookup")
            return false
        }

        val candidateEndpoints: List<Pair<Pair<String, Int>, String>> = when (lookup) {
            is BleEndpointLookup.PeerHasNoLocalIp -> {
                // Mac confirmed via BLE that it has no local Wi-Fi/hotspot IP right now.
                // Never fall back to cached hotspot IPs that may belong to other tethered devices.
                incompatibleRouteSignature = "${localIps.sorted().joinToString(",")}->none"
                Log.i(TAG, "Mac reported no local IP over BLE; skipping cached endpoint fallback")
                emptyList()
            }
            is BleEndpointLookup.Found -> {
                val (ip, port) = lookup
                if (localIps.isNotEmpty() && !isIpOnLocalSubnet(ip, localIps)) {
                    incompatibleRouteSignature = "${localIps.sorted().joinToString(",")}->$ip"
                    Log.i(TAG, "Mac IP $ip is on a different subnet from Android $localIps; stopping retries until route changes")
                    emptyList()
                } else {
                    incompatibleRouteSignature = null
                    listOf((ip to port) to "transfer fresh BLE endpoint")
                }
            }
            is BleEndpointLookup.BleUnavailable -> {
                val cached = DeviceManager.getMacLocalIp(context)
                    ?.takeIf { it.isNotBlank() && isIpOnLocalSubnet(it, localIps) }
                    ?.let { it to DeviceManager.getMacLocalPort(context) }
                if (cached != null) listOf(cached to "transfer cached endpoint fallback") else emptyList()
            }
        }

        var reachableEndpoint: Pair<String, Int>? = null
        val probeDelays = if (retryBeforePrompt) listOf(0L, 700L, 1_500L) else listOf(0L)
        for (waitMs in probeDelays) {
            if (candidateEndpoints.isEmpty() || isTransferCancelled(effectiveTransferId)) break
            if (waitMs > 0L) delay(waitMs)
            reachableEndpoint = candidateEndpoints
                .firstOrNull { (endpoint, reason) ->
                    val (ip, port) = endpoint
                    ip.isNotBlank() && port > 0 && probeLan(ip, port, reason)
                }
                ?.first
            if (reachableEndpoint != null) break
        }

        if (reachableEndpoint != null) {
            if (isTransferCancelled(effectiveTransferId)) {
                Log.i(TAG, "Transfer=$effectiveTransferId cancelled after LAN probe")
                return false
            }
            val (macIp, macPort) = reachableEndpoint
            if (effectiveTransferId != null) Log.i(TAG, "transfer=$effectiveTransferId TCP route ready $macIp:$macPort")
            flushPeerQueueMetadata(macIp, macPort, hexKey)
            return sendViaTcp(
                context = context,
                macIp = macIp,
                macPort = macPort,
                content = content,
                contentType = contentType,
                file = file,
                uri = effectiveUri,
                hexKey = hexKey,
                sharedFile = effectiveSharedFile,
                transferId = effectiveTransferId,
                isBackgroundRecovery = isBackgroundRecovery
            )
        } else {
            // BLE-resolved IP not reachable or BLE unavailable
            if (isTransferCancelled(effectiveTransferId)) {
                return false
            }
            if (effectiveTransferId != null) {
                val reason = if (effectiveTransferId !in locallyTransmittedTransferIds) {
                    if (candidateEndpoints.isNotEmpty()) {
                        com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.LOCAL_UNREACHABLE
                    } else {
                        com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.DIFFERENT_NETWORK
                    }
                } else if (isOnSameLanAsMac(context)) {
                    com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_STALL
                } else {
                    com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_DISCONNECT
                }
                queueForWifiRetryOrPrompt(
                    context,
                    displayFileName,
                    0f,
                    effectiveTransferId,
                    "send",
                    isBackgroundRecovery,
                    triggerReason = reason
                )
            } else {
                handleNoRoute(context, content, contentType, isBackgroundRecovery)
            }
            return false
        }
    }

    private suspend fun sendViaTcp(
        context:     Context,
        macIp:       String,
        macPort:     Int,
        content:     String,
        contentType: String,
        file:        File?,
        uri:         Uri?,
        hexKey:      String,
        sharedFile:  SharedFile? = null,
        transferId: String? = null,
        isBackgroundRecovery: Boolean = false
    ): Boolean {
        if (isTransferCancelled(transferId)) return false
        val displayNameForPrep = sharedFile?.fileName
            ?: file?.name
            ?: uri?.let { resolveUriDisplayName(context, it) }
            ?: "File"
        val payloadSize = when {
            sharedFile != null -> sharedFile.fileSize
            uri != null -> {
                var size = -1L
                try {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use {
                        size = it.length
                    }
                } catch (_: Exception) {}
                if (size <= 0) {
                    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIndex >= 0) {
                                size = cursor.getLong(sizeIndex)
                            }
                        }
                    }
                }
                size
            }
            file != null -> file.length()
            else -> content.toByteArray().size.toLong()
        }
        val needsResumeQuery = transferId != null && (
            isBackgroundRecovery ||
                transferId in previouslyAttemptedTransferIds ||
                isTransferAcceptedForRecovery(transferId)
            )
        if (contentType == "file" && !isBackgroundRecovery && needsResumeQuery) {
            updateFileProcessingProgress(
                context = context,
                fileName = displayNameForPrep,
                bytesProcessed = 0L,
                totalBytes = payloadSize.coerceAtLeast(0L),
                indeterminate = true,
                transferId = transferId,
                preserveAwaitingChoicePrompt = isBackgroundRecovery,
                force = true
            )
        } else {
            setState(SyncState.Found(macIp), "TCP send route selected", preserveAwaitingChoicePrompt = isBackgroundRecovery)
        }

        val resumeInfo = if (needsResumeQuery && transferId != null) {
            resolveMacResumeOffset(context, transferId, payloadSize)
        } else {
            MacResumeInfo(
                0L,
                transferId != null && contentType == "file" && WakeupPingSender.supportsQueueBatch
            )
        }
        if (transferId != null) {
            previouslyAttemptedTransferIds.add(transferId)
        }
        if (isTransferCancelled(transferId)) {
            Log.i(TAG, "Transfer=$transferId cancelled while resolving Mac resume offset")
            return false
        }
        val resumeOffset = resumeInfo.offset
        var latestProgress = if (payloadSize > 0L) (resumeOffset.toFloat() / payloadSize.toFloat()).coerceIn(0f, 1f) else 0f

        setState(SyncState.Connecting, "connecting to $macIp:$macPort", preserveAwaitingChoicePrompt = isBackgroundRecovery)
        if (transferId != null) {
            locallyTransmittedTransferIds += transferId
            Log.i(TAG, "transfer=$transferId TCP connecting $macIp:$macPort from offset=$resumeOffset")
        }

        try {
            when {
                sharedFile != null -> {
                    updateTrayTransferProgress(transferId, latestProgress, isRecovering = true)
                    setState(
                        SyncState.Streaming(
                            progress = latestProgress,
                            transferId = transferId,
                            fileName = displayNameForPrep,
                            direction = "send"
                        ),
                        "file transfer started",
                        preserveAwaitingChoicePrompt = isBackgroundRecovery
                    )
                    
                    val uftEnabled = DeviceManager.isUltraFastModeEnabled(context) &&
                        (transferId == null || (localSendRetryCounts[transferId] ?: 0) == 0)
                    if (transferId != null) {
                        TransferHealthMonitor.startSession(transferId, sharedFile.fileName, "send", payloadSize, resumeOffset)
                    }
                    var openedLocalPfd: android.os.ParcelFileDescriptor? = null
                    try {
                        val zeroCopyPfd = if (uftEnabled) {
                            sharedFile.pfd ?: (
                                sharedFile.file?.let {
                                    runCatching {
                                        android.os.ParcelFileDescriptor.open(it, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                                    }.getOrNull()
                                } ?: sharedFile.uri?.let {
                                    runCatching { context.contentResolver.openFileDescriptor(it, "r") }.getOrNull()
                                }
                            )?.also { openedLocalPfd = it }
                        } else null
                        val canZeroCopy = uftEnabled && zeroCopyPfd != null && sharedFile.fileSize > 0L && zeroCopyPfd.statSize >= sharedFile.fileSize
                        if (canZeroCopy && zeroCopyPfd != null) {
                            ClipSyncSender.sendZeroCopyFileStream(
                                ip = macIp,
                                port = macPort,
                                fileName = sharedFile.fileName,
                                fileSize = sharedFile.fileSize,
                                fd = zeroCopyPfd.fileDescriptor,
                                hexKey = hexKey,
                                transferId = transferId,
                                resumeOffset = resumeOffset,
                                requireCommitAck = resumeInfo.supportsCommitAck,
                                onProgress = { p, s ->
                                    latestProgress = p
                                    if (transferId != null) {
                                        TransferHealthMonitor.recordAbsoluteBytes(transferId, (p * payloadSize).toLong())
                                        TransferHealthMonitor.evaluate(transferId)
                                    }
                                    NetworkStatusMonitor.recordTransferActivity(NetworkStatusMonitor.ActiveTransport.LAN, 1L)
                                    updateTrayTransferProgress(transferId, p, isRecovering = true)
                                    setState(SyncState.Streaming(p, s, transferId, sharedFile.fileName, "send", false), "zero copy progress", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                                    if (payloadSize > 1_000_000) showSendProgressNotification(context, sharedFile.fileName, (p * 100).toInt(), payloadSize, transferId)
                                }
                            )
                        } else {
                            ClipSyncSender.sendFileStream(
                                ip = macIp,
                                port = macPort,
                                fileName = sharedFile.fileName,
                                fileSize = sharedFile.fileSize,
                                inputStreamProvider = {
                                    if (sharedFile.pfd != null) java.io.FileInputStream(sharedFile.pfd.fileDescriptor)
                                    else sharedFile.file?.inputStream()
                                        ?: sharedFile.uri?.let(context.contentResolver::openInputStream)
                                        ?: throw Exception("Failed to open shared file source")
                                },
                                hexKey = hexKey,
                                transferId = transferId,
                                resumeOffset = resumeOffset,
                                requireCommitAck = resumeInfo.supportsCommitAck,
                                onProgress = { p, s ->
                                    latestProgress = p
                                    if (transferId != null) {
                                        TransferHealthMonitor.recordAbsoluteBytes(transferId, (p * payloadSize).toLong())
                                        TransferHealthMonitor.evaluate(transferId)
                                    }
                                    NetworkStatusMonitor.recordTransferActivity(NetworkStatusMonitor.ActiveTransport.LAN, 1L)
                                    updateTrayTransferProgress(transferId, p, isRecovering = true)
                                    setState(SyncState.Streaming(p, s, transferId, sharedFile.fileName, "send", false), "file transfer progress", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                                    if (payloadSize > 1_000_000) showSendProgressNotification(context, sharedFile.fileName, (p * 100).toInt(), payloadSize, transferId)
                                }
                            )
                        }
                        if (transferId != null && payloadSize > 0L) {
                            TransferHealthMonitor.recordAbsoluteBytes(transferId, payloadSize)
                        }
                        NetworkStatusMonitor.recordTransferActivity(
                            NetworkStatusMonitor.ActiveTransport.LAN,
                            payloadSize.coerceAtLeast(1L)
                        )
                    } finally {
                        try { openedLocalPfd?.close() } catch (_: Exception) {}
                        try { sharedFile.pfd?.close() } catch (_: Exception) {}
                        if (uftEnabled) {
                            AndroidSharedSettingsCoordinator.consumeUltraFastModeIfOnce(context)
                        }
                        if (transferId != null) TransferHealthMonitor.clearSession(transferId, clearOverride = latestProgress >= 1f)
                        NetworkStatusMonitor.clearActiveTransfer()
                    }
                }
                uri != null -> {
                    var fileName = "shared_file"
                    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIndex >= 0) {
                                fileName = cursor.getString(nameIndex)
                            }
                        }
                    }

                    updateTrayTransferProgress(transferId, latestProgress, isRecovering = true)
                    setState(
                        SyncState.Streaming(
                            progress = latestProgress,
                            transferId = transferId,
                            fileName = displayNameForPrep,
                            direction = "send"
                        ),
                        "file transfer started",
                        preserveAwaitingChoicePrompt = isBackgroundRecovery
                    )
                    val uftEnabled = DeviceManager.isUltraFastModeEnabled(context) &&
                        (transferId == null || (localSendRetryCounts[transferId] ?: 0) == 0)
                    var openedUriPfd: android.os.ParcelFileDescriptor? = null
                    try {
                        val zeroCopyPfd = if (uftEnabled) {
                            runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                                ?.also { openedUriPfd = it }
                        } else null
                        if (uftEnabled && zeroCopyPfd != null && payloadSize > 0L && zeroCopyPfd.statSize >= payloadSize) {
                            ClipSyncSender.sendZeroCopyFileStream(
                                ip = macIp,
                                port = macPort,
                                fileName = fileName,
                                fileSize = payloadSize,
                                fd = zeroCopyPfd.fileDescriptor,
                                hexKey = hexKey,
                                transferId = transferId,
                                resumeOffset = resumeOffset,
                                requireCommitAck = resumeInfo.supportsCommitAck,
                                onProgress = { p, s ->
                                    latestProgress = p
                                    updateTrayTransferProgress(transferId, p, isRecovering = true)
                                    setState(SyncState.Streaming(p, s, transferId, fileName, "send", false), "zero copy progress", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                                    if (payloadSize > 1_000_000) showSendProgressNotification(context, fileName, (p * 100).toInt(), payloadSize, transferId)
                                }
                            )
                        } else {
                            ClipSyncSender.sendFileStream(
                                ip = macIp,
                                port = macPort,
                                fileName = fileName,
                                fileSize = payloadSize,
                                inputStreamProvider = { context.contentResolver.openInputStream(uri) ?: throw Exception("Failed to open stream") },
                                hexKey = hexKey,
                                transferId = transferId,
                                resumeOffset = resumeOffset,
                                requireCommitAck = resumeInfo.supportsCommitAck,
                                onProgress = { p, s ->
                                    latestProgress = p
                                    updateTrayTransferProgress(transferId, p, isRecovering = true)
                                    setState(SyncState.Streaming(p, s), "file transfer progress", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                                    if (payloadSize > 1_000_000) showSendProgressNotification(context, fileName, (p * 100).toInt(), payloadSize, transferId)
                                }
                            )
                        }
                        if (transferId != null && payloadSize > 0L) {
                            TransferHealthMonitor.recordAbsoluteBytes(transferId, payloadSize)
                        }
                        NetworkStatusMonitor.recordTransferActivity(
                            NetworkStatusMonitor.ActiveTransport.LAN,
                            payloadSize.coerceAtLeast(1L)
                        )
                    } finally {
                        try { openedUriPfd?.close() } catch (_: Exception) {}
                        if (uftEnabled) {
                            AndroidSharedSettingsCoordinator.consumeUltraFastModeIfOnce(context)
                        }
                    }
                }
                file != null && contentType == "image" -> {
                    setState(SyncState.Streaming(0f), "image transfer started", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                    ClipSyncSender.sendImageFile(
                        ip         = macIp,
                        port       = macPort,
                        file       = file,
                        hexKey     = hexKey,
                        onProgress = { p, s -> 
                            latestProgress = p
                            setState(SyncState.Streaming(p, s), "image transfer progress", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                            if (payloadSize > 1_000_000) showSendProgressNotification(context, "Image", (p * 100).toInt(), payloadSize, transferId)
                        }
                    )
                }
                file != null -> {
                    if (DeviceManager.isUltraFastModeEnabled(context) &&
                        (transferId == null || (localSendRetryCounts[transferId] ?: 0) == 0)
                    ) {
                        setState(SyncState.Streaming(0f), "ultra fast transfer started", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                        
                        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                        val wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "clipsync_uft_transfer_lock")
                        
                        try {
                            wifiLock.acquire()
                            java.io.FileInputStream(file).use { fis ->
                                ClipSyncSender.sendZeroCopyFileStream(
                                    ip         = macIp,
                                    port       = macPort,
                                    fileName   = file.name,
                                    fileSize   = payloadSize,
                                    fd         = fis.fd,
                                    hexKey     = hexKey,
                                    transferId = transferId,
                                    resumeOffset = resumeOffset,
                                    requireCommitAck = resumeInfo.supportsCommitAck,
                                    onProgress = { p, s -> 
                                        latestProgress = p
                                        setState(SyncState.Streaming(p, s, transferId, file.name, "send", false), "ultra fast transfer progress", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                                        if (payloadSize > 1_000_000) showSendProgressNotification(context, "File", (p * 100).toInt(), payloadSize, transferId)
                                    }
                                )
                            }
                        } finally {
                            if (wifiLock.isHeld) {
                                wifiLock.release()
                            }
                            // Resets ONCE -> OFF while preserving ALWAYS_ON and updates shared settings snapshot.
                            AndroidSharedSettingsCoordinator.consumeUltraFastModeIfOnce(context)
                        }
                    } else {
                        updateTrayTransferProgress(transferId, latestProgress, isRecovering = true)
                        setState(
                            SyncState.Streaming(
                                progress = latestProgress,
                                transferId = transferId,
                                fileName = displayNameForPrep,
                                direction = "send"
                            ),
                            "file transfer started",
                            preserveAwaitingChoicePrompt = isBackgroundRecovery
                        )
                        ClipSyncSender.sendFile(
                            ip         = macIp,
                            port       = macPort,
                            file       = file,
                            hexKey     = hexKey,
                            transferId = transferId,
                            resumeOffset = resumeOffset,
                            requireCommitAck = resumeInfo.supportsCommitAck,
                            onProgress = { p, s -> 
                                latestProgress = p
                                updateTrayTransferProgress(transferId, p, isRecovering = true)
                                setState(SyncState.Streaming(p, s), "file transfer progress", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                                if (payloadSize > 1_000_000) showSendProgressNotification(context, "File", (p * 100).toInt(), payloadSize, transferId)
                            }
                        )
                    }
                }
                contentType == "image" -> {
                    setState(SyncState.Streaming(0f), "image transfer started", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                    ClipSyncSender.sendImage(macIp, macPort, content.toByteArray(), hexKey)
                }
                else -> {
                    setState(SyncState.Streaming(0f), "text transfer started", preserveAwaitingChoicePrompt = isBackgroundRecovery)
                    ClipSyncSender.sendText(macIp, macPort, content, hexKey)
                }
            }
            if (isTransferCancelled(transferId)) {
                Log.i(TAG, "Transfer=$transferId cancelled before finalizing success")
                return false
            }
            setState(SyncState.Success, "transfer complete via LAN", preserveAwaitingChoicePrompt = isBackgroundRecovery)
            if (transferId != null) {
                Log.i(TAG, "transfer=$transferId sender completed")
                completeOutgoingTransfer(context, transferId)
            }
            com.bunty.clipsync.db.HistoryRepository.getInstance(context).addSent(
                content = if (contentType == "file" || uri != null || file != null || sharedFile != null) "File Sent" else if (contentType == "image") "Image Sent" else content,
                type = contentType.replaceFirstChar { if (it.isLowerCase()) it.titlecase(java.util.Locale.getDefault()) else it.toString() }
            )
            if (payloadSize > 1_000_000 || uri != null || sharedFile != null) showSendCompleteNotification(context, transferId)
            return true
        } catch (e: CancellationException) {
            Log.w(TAG, "TCP send cancelled transfer=$transferId")
            runCatching {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                    ?.cancel(SEND_NOTIF_ID)
            }
            if (isTransferCancelled(transferId)) {
                Log.i(TAG, "Skipping cancelled transfer=$transferId and continuing the shared-file queue")
                return false
            }
            showSendFailedNotification(context, "Cancelled")
            throw e
        } catch (e: Exception) {
            if (isTransferCancelled(transferId)) {
                Log.i(TAG, "Ignoring failure callback for cancelled transfer=$transferId")
                return false
            }
            if (isTransferUserPaused(transferId)) {
                Log.i(TAG, "TCP send paused by user for transfer=$transferId")
                return false
            }
            Log.e(TAG, "TCP send interrupted: ${e.message}")
            val name = sharedFile?.fileName ?: file?.name ?: "File"
            if (transferId != null && payloadSize > 0L) {
                val record = PausedOutgoingFile(
                    transferId = transferId,
                    content = content,
                    contentType = contentType,
                    file = file,
                    uri = uri,
                    sharedFile = sharedFile?.copy(pfd = null),
                    payloadSize = payloadSize
                )
                if (!registerOrUpdateOutgoingRecord(context, record)) {
                    return false
                }
            }
            if (transferId != null) {
                val socketInterrupted = e is java.net.SocketException ||
                    e is java.net.SocketTimeoutException || e is java.io.EOFException
                val sameLocalRoute = isIpOnLocalSubnet(macIp, getLocalIpv4Addresses())
                if (payloadSize > 0L && socketInterrupted && sameLocalRoute) {
                    val attempts = localSendRetryCounts.merge(transferId, 1) { old, _ -> old + 1 } ?: 1
                    if (attempts <= 2) {
                        Log.i(TAG, "transfer=$transferId retrying local send after socket interruption, attempt=$attempts")
                        acceptPausedTransfer(context, transferId, "send")
                        return false
                    }
                    synchronized(transferStateLock) { acceptedRecoveryIds.remove(transferId) }
                    persistTransferLifecycleSets(context)
                }
                val isStall = (e is java.net.SocketTimeoutException ||
                    e.message?.contains("stall", ignoreCase = true) == true ||
                    e.message?.contains("timed out", ignoreCase = true) == true) &&
                    sameLocalRoute
                val reason = if (isStall) {
                    com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_STALL
                } else {
                    com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_DISCONNECT
                }
                queueForWifiRetryOrPrompt(
                    context,
                    name,
                    latestProgress,
                    transferId,
                    "send",
                    isBackgroundRecovery && (localSendRetryCounts[transferId] ?: 0) <= 2,
                    triggerReason = reason
                )
            }
            return false
        } finally {
            val keepFile = transferId != null && synchronized(transferStateLock) {
                outgoingTransfers.containsKey(transferId)
            }
            if (file != null && file.absolutePath.startsWith(context.cacheDir.absolutePath) && !keepFile) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
    }


    private fun handleNoRoute(
        context: Context,
        content: String,
        contentType: String,
        isBackgroundRecovery: Boolean = false
    ) {
        // [SETTINGS INTEGRATION] Respect Full Offline Mode master kill-switch.
        if (DeviceManager.isFullOfflineModeEnabled(context)) {
            setState(
                SyncState.Failed("Full Offline Mode is on. Connect to the same Wi-Fi."),
                "no route available; fullOfflineMode=true",
                preserveAwaitingChoicePrompt = isBackgroundRecovery
            )
            return
        }
        val syncMode = DeviceManager.getSyncMode(context)

        if (syncMode == "hybrid" && contentType != "file") {
            val sizeBytes = content.toByteArray().size.toLong()
            if (sizeBytes <= 100 * 1024 * 1024) {
                setState(
                    SyncState.PendingCloudApproval(sizeBytes),
                    "cloud fallback available",
                    preserveAwaitingChoicePrompt = isBackgroundRecovery
                )
                return
            }
        }

        val failure = if (syncMode == "hybrid") "File too large for cloud (>100 MB). Connect to same Wi-Fi."
            else "Not on same network. Local sync only — connect to same Wi-Fi."
        setState(
            SyncState.Failed(failure),
            "no route available; syncMode=$syncMode",
            preserveAwaitingChoicePrompt = isBackgroundRecovery
        )
    }

    fun handleIncomingTransferInterrupted(
        context: Context,
        fileName: String,
        progress: Float,
        transferId: String?,
        isStall: Boolean
    ) {
        if (isTransferCancelled(transferId) || isTransferUserPaused(transferId)) return
        // Reconcile with peer over BLE before classifying an interrupted stream as a network drop.
        if (transferId != null && MacPushReceiver.isCurrentlySubscribed) {
            scope.launch {
                TransferReconciliationManager.requestReconciliation(context, listOf(transferId), reason = "tcp_drop")
                if (isTransferCancelled(transferId) || isTransferUserPaused(transferId)) return@launch
                completeIncomingTransferInterrupted(context, fileName, progress, transferId, isStall)
            }
            return
        }
        completeIncomingTransferInterrupted(context, fileName, progress, transferId, isStall)
    }

    private fun completeIncomingTransferInterrupted(
        context: Context,
        fileName: String,
        progress: Float,
        transferId: String?,
        isStall: Boolean
    ) {
        if (isTransferCancelled(transferId) || isTransferUserPaused(transferId)) return
        val reason = if (isStall && isOnSameLanAsMac(context)) {
            com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_STALL
        } else {
            com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_DISCONNECT
        }
        if (transferId != null &&
            com.bunty.clipsync.cloud.CloudTransferPolicy.isCloudAllowedRightNow(context, reason)
        ) {
            selectPausedTransferOption(
                context = context,
                choice = "continue_cloud",
                transferId = transferId,
                direction = "receive",
                isAutoTriggered = true
            )
            return
        }
        showTransferPaused(context, fileName, progress, transferId, "receive")
    }

    private fun queueForWifiRetryOrPrompt(
        context: Context,
        fileName: String,
        progress: Float,
        transferId: String,
        direction: String,
        isBackgroundRecovery: Boolean,
        triggerReason: com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason =
            if (isWifiTransportConnected(context)) {
                com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_STALL
            } else {
                com.bunty.clipsync.cloud.CloudTransferPolicy.TriggerReason.WIFI_DISCONNECT
            }
    ) {
        if (isBackgroundRecovery || isTransferAcceptedForRecovery(transferId) || isTransferUserPaused(transferId)) {
            return
        }
        // Wi-Fi failed or isn't available: start persisting any URI-backed source in the background
        // so it survives process death, later Wi-Fi retry, or cloud continuation without blocking UI.
        if (direction == "send") {
            getOrStartLazyStaging(context, transferId)
        }
        // Auto-continue via Cloud if enabled and allowed by policy.
        if (com.bunty.clipsync.cloud.CloudTransferPolicy.isCloudAllowedRightNow(context, triggerReason)) {
            Log.i(TAG, "Auto-continuing transfer=$transferId via cloud (reason=$triggerReason)")
            selectPausedTransferOption(
                context = context,
                choice = "continue_cloud",
                transferId = transferId,
                direction = direction,
                isAutoTriggered = true
            )
            return
        }
        _cloudStatusNotice.value = null
        showTransferPaused(context, fileName, progress, transferId, direction)
    }

    private fun isWifiTransportConnected(context: Context): Boolean {
        val connectivityManager = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return connectivityManager.allNetworks.any { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    // ── Notifications ─────────────────────────────────────────────────────────

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(NOTIF_CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(NOTIF_CHANNEL, "File Transfers", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun showProcessingProgressNotification(
        context: Context,
        filename: String,
        percent: Int,
        bytesProcessed: Long,
        totalBytes: Long,
        indeterminate: Boolean,
        transferId: String?
    ) {
        if (ShareTransferService.isManagingTransfer(transferId)) return
        runCatching {
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val title = if (indeterminate) {
                "Processing $filename"
            } else {
                "Processing $filename — $percent%"
            }

            val cancelIntent = Intent(context, CancelTransferReceiver::class.java).apply {
                action = CancelTransferReceiver.ACTION_CANCEL_SEND
                putExtra(EXTRA_TRANSFER_ID, transferId)
            }
            val cancelPendingIntent = PendingIntent.getBroadcast(
                context, transferId?.hashCode() ?: 1, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(context, NOTIF_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setColor(0xFF0A84FF.toInt())
                .setContentTitle(title)
                .setContentText("File sharing will start once processing is done")
                .setProgress(100, percent, indeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPendingIntent)

            if (totalBytes > 0L && bytesProcessed > 0L) {
                builder.setSubText(formatByteProgress(bytesProcessed, totalBytes))
            } else if (totalBytes > 0L) {
                builder.setSubText(formatByteSize(totalBytes))
            }

            nm.notify(SEND_NOTIF_ID, builder.build())
        }
    }

    private fun showSendProgressNotification(
        context: Context,
        filename: String,
        percent: Int,
        totalBytes: Long,
        transferId: String?
    ) {
        if (ShareTransferService.isManagingTransfer(transferId)) return
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val sizeStr = formatByteSize(totalBytes)

        val cancelIntent = Intent(context, CancelTransferReceiver::class.java).apply {
            action = CancelTransferReceiver.ACTION_CANCEL_SEND
            putExtra(EXTRA_TRANSFER_ID, transferId)
        }
        val cancelPendingIntent = PendingIntent.getBroadcast(
            context, transferId?.hashCode() ?: 1, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setColor(if (_isCloudTransferActive.value) 0xFFF38020.toInt() else 0xFF34C759.toInt())
            .setContentTitle(if (_isCloudTransferActive.value) "Sending via Internet" else "Sending to Mac")
            .setContentText("$filename — $percent% of $sizeStr")
            .setProgress(100, percent, percent == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPendingIntent)
            .build()
        nm.notify(SEND_NOTIF_ID, notif)
    }

    private fun showSendCompleteNotification(context: Context, transferId: String?) {
        if (ShareTransferService.isManagingTransfer(transferId)) {
            ShareTransferService.releaseTransfer(transferId)
            return
        }
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(SEND_NOTIF_ID)
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Sent to Mac")
            .setContentText("Transfer complete")
            .setAutoCancel(true)
            .build()
        nm.notify(SEND_NOTIF_ID + 1, notif)
    }

    private fun showSendFailedNotification(context: Context, reason: String) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(SEND_NOTIF_ID)
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Transfer Failed")
            .setContentText(reason)
            .setAutoCancel(true)
            .build()
        nm.notify(SEND_NOTIF_ID + 1, notif)
    }

    // ── Utility ───────────────────────────────────────────────────────────────

    private fun probeLan(host: String, port: Int, reason: String): Boolean {
        val ok = ClipSyncSender.probeTcp(host, port, LAN_PROBE_MS)
        Log.i(TAG, "TCP reachability probe $host:$port reason=$reason result=$ok")
        return ok
    }

    // ── BLE IP Discovery ──────────────────────────────────────────────────────

    /**
     * Always performs a fresh BLE GATT read of the Mac's DeviceName characteristic
     * to get its live IP and ephemeral TCP port right before a transfer.
     * No IP caching—prevents stale IPs when switching between Home Wi-Fi and Personal Hotspot.
     */
    private suspend fun resolveMacEndpointLookupViaBle(context: Context): BleEndpointLookup {
        val myIp = getLocalIpAddress(context) ?: ""
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        val battery = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val deviceName = DeviceManager.getAndroidDeviceName(context)

        val ping = WakeupPing(
            localIp = myIp,
            tcpPort = TCP_PORT,
            payloadSize = 0,
            payloadType = "ip_probe",
            battery = battery,
            network = null,
            deviceName = deviceName
        )

        val deferred = kotlinx.coroutines.CompletableDeferred<BleEndpointLookup>()
        WakeupPingSender.send(
            context = context,
            ping = ping,
            onSent = { resolvedIp, resolvedPort ->
                if (resolvedIp.isNotEmpty() && isValidIpv4(resolvedIp) && resolvedPort > 0) {
                    DeviceManager.saveMacLocalEndpoint(context, resolvedIp, resolvedPort)
                    deferred.complete(BleEndpointLookup.Found(resolvedIp, resolvedPort))
                } else {
                    runCatching { DeviceManager.clearMacLocalEndpoint(context) }
                    deferred.complete(BleEndpointLookup.PeerHasNoLocalIp)
                }
            },
            onFailed = { reason ->
                Log.w(TAG, "Fresh BLE endpoint lookup failed: $reason")
                deferred.complete(BleEndpointLookup.BleUnavailable)
            }
        )

        return withTimeoutOrNull(BLE_IP_RESOLVE_MS) { deferred.await() }
            ?: BleEndpointLookup.BleUnavailable
    }

    private suspend fun resolveMacEndpointViaBle(context: Context): Pair<String, Int>? {
        return when (val lookup = resolveMacEndpointLookupViaBle(context)) {
            is BleEndpointLookup.Found -> lookup.ip to lookup.port
            BleEndpointLookup.PeerHasNoLocalIp, BleEndpointLookup.BleUnavailable -> null
        }
    }

    private val EXCLUDED_IFACE_PREFIXES = listOf("rmnet", "ccmni", "pdp", "tun", "tap", "ppp", "dummy", "lo")
    private val PREFERRED_LOCAL_PREFIXES = listOf("ap", "swlan", "softap", "wlan", "rndis", "usb", "eth")

    /**
     * Returns all active private IPv4 addresses on local / hotspot / tether interfaces,
     * excluding cellular data and VPN tunnels.
     */
    fun getLocalIpv4Addresses(): List<String> {
        val preferred = mutableListOf<String>()
        val fallback = mutableListOf<String>()
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces.asSequence()) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (EXCLUDED_IFACE_PREFIXES.any { name.startsWith(it) }) continue

                for (addr in iface.inetAddresses.asSequence()) {
                    if (addr.isLoopbackAddress || addr !is java.net.Inet4Address) continue
                    if (!addr.isSiteLocalAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (PREFERRED_LOCAL_PREFIXES.any { name.startsWith(it) }) {
                        preferred.add(ip)
                    } else {
                        fallback.add(ip)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enumerate local IPv4 interfaces: ${e.message}")
        }
        return preferred + fallback
    }

    /**
     * Returns the best local IPv4 address for this phone.
     * If [peerIp] is provided (e.g. Mac's Hotspot IP) and Android has both Wi-Fi and Hotspot
     * active simultaneously, this picks the matching subnet IP.
     */
    fun getLocalIpAddress(context: Context, peerIp: String? = null): String? {
        val locals = getLocalIpv4Addresses()
        if (peerIp != null && locals.size > 1) {
            val peerPrefix = peerIp.substringBeforeLast(".")
            locals.firstOrNull { it.substringBeforeLast(".") == peerPrefix }?.let { return it }
        }
        return locals.firstOrNull()
    }

    /** True when a local interface or a connected Wi-Fi transport is available. */
    private fun isLocalNetworkAvailable(context: Context): Boolean {
        return getLocalIpv4Addresses().isNotEmpty() || isWifiTransportConnected(context)
    }

    private fun acquireMulticastLock(context: Context) {
        if (multicastLock?.isHeld == true) return
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        multicastLock = wm.createMulticastLock("clipsync_mdns_lock").apply {
            setReferenceCounted(true)
            try {
                acquire()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire multicast lock: ${e.message}")
            }
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
            if (multicastLock != null) {
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release multicast lock: ${e.message}")
        } finally {
            multicastLock = null
        }
    }

    // ── Cloud Fallback Bridge (Reuses Existing Transfer Sessions) ────────────

    internal data class CloudOutboundLookup(
        val transferId: String,
        val sourceFile: File,
        val fileName: String,
        val fileSize: Long,
        val isFolderArchive: Boolean
    )

    internal suspend fun resolveOutgoingTransferForCloud(context: Context, transferId: String): CloudOutboundLookup? {
        val record = synchronized(transferStateLock) { outgoingTransfers[transferId] } ?: return null
        val file = record.sharedFile?.file ?: record.file
            ?: getOrStartLazyStaging(context, transferId)?.await()
            ?: return null
        val latest = synchronized(transferStateLock) { outgoingTransfers[transferId] } ?: record
        return CloudOutboundLookup(
            transferId = transferId,
            sourceFile = file,
            fileName = pendingFileName(latest),
            fileSize = latest.payloadSize.takeIf { it > 0L } ?: file.length(),
            isFolderArchive = false
        )
    }

    fun beginCloudTransferUI(
        context: Context,
        transferId: String,
        fileName: String,
        direction: String,
        totalBytes: Long,
        statusNotice: String?
    ) {
        synchronized(transferStateLock) {
            awaitingChoiceTransfers.remove(transferId)
            acceptedRecoveryIds.remove(transferId)
            userPausedTransferIds.remove(transferId)
        }
        dismissPausedNotification(context)
        activeCloudTransferId = transferId
        _isCloudTransferActive.value = true
        _cloudStatusNotice.value = statusNotice
        setState(
            SyncState.Streaming(
                progress = 0f,
                speedString = statusNotice ?: "Internet",
                transferId = transferId,
                fileName = fileName,
                direction = direction,
                isCloud = true
            ),
            "cloud transfer started",
            overrideAwaitingChoice = true
        )
    }

    fun updateCloudTransferProgress(
        transferId: String,
        direction: String,
        progress: Float,
        speedString: String
    ) {
        if (isTransferCancelled(transferId) || isTransferUserPaused(transferId)) return
        val bounded = progress.coerceIn(0f, 1f)
        activeCloudTransferId = transferId
        _isCloudTransferActive.value = true
        _cloudStatusNotice.value = null
        updateTrayTransferProgress(transferId, bounded, isRecovering = true)
        val fileName = _pendingTransferTray.value.firstOrNull { it.transferId == transferId }?.fileName
            ?: (_state.value as? SyncState.Streaming)?.takeIf { it.transferId == transferId }?.fileName
        setState(
            SyncState.Streaming(
                progress = bounded,
                speedString = speedString,
                transferId = transferId,
                fileName = fileName,
                direction = direction,
                isCloud = true
            ),
            "cloud transfer progress",
            overrideAwaitingChoice = true
        )
    }

    fun finishCloudUploadDelivered(context: Context, transferId: String, fileName: String) {
        if (isTransferCancelled(transferId)) return
        if (activeCloudTransferId == transferId) activeCloudTransferId = null
        _isCloudTransferActive.value = false
        _cloudStatusNotice.value = null
        _lowSpeedAlert.value = null
        _internalStallAlert.value = null
        locallyTransmittedTransferIds.remove(transferId)
        previouslyAttemptedTransferIds.remove(transferId)
        synchronized(transferStateLock) {
            cloudApprovedBatchTransferIds.remove(transferId)
            cloudAutoBatchTransferIds.remove(transferId)
        }
        completeOutgoingTransfer(context, transferId)
        com.bunty.clipsync.db.HistoryRepository.getInstance(context).addSent(
            content = "$fileName (Internet)",
            type = "File"
        )
        if (continueNextCloudBatchTransfer(context)) return
        if (hasRemainingSendableSharedFiles() &&
            synchronized(transferStateLock) { !isUserQueuePausedFlag && awaitingChoiceTransfers.isEmpty() } &&
            activeJob?.isActive != true
        ) {
            activeJob = scope.launch {
                sendPendingSharedFiles(context.applicationContext)
            }
            return
        }
        setState(SyncState.Success, "cloud upload complete", overrideAwaitingChoice = true)
        showSendCompleteNotification(context, transferId)
        if (hasAcceptedPendingOutgoing()) {
            startAutomaticRecovery(context.applicationContext, wakeNow = true)
        }
    }

    private fun continueNextCloudBatchTransfer(context: Context): Boolean {
        var autoTriggered = false
        val pendingIds = synchronized(pendingSharedFilesLock) {
            pendingSharedFiles.mapNotNull { it.transferId }.toSet()
        }
        val nextBatchCloudId = synchronized(transferStateLock) {
            var found: String? = null
            val iterator = cloudApprovedBatchTransferIds.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                val valid = candidate !in cancelledTransferIds &&
                    !isUserPausedLocked(candidate) &&
                    (outgoingTransfers.containsKey(candidate) || candidate in pendingIds)
                iterator.remove()
                if (valid) {
                    autoTriggered = cloudAutoBatchTransferIds.remove(candidate)
                    found = candidate
                    break
                }
            }
            found
        } ?: return false
        val appCtx = context.applicationContext
        processingCancelled = false
        scope.launch {
            val pendingShared = synchronized(pendingSharedFilesLock) {
                pendingSharedFiles.firstOrNull { it.transferId == nextBatchCloudId }
            }
            if (pendingShared != null) {
                registerBatchOutgoingRecordIfMissing(appCtx, pendingShared)
            }
            selectPausedTransferOption(
                context = appCtx,
                choice = "continue_cloud",
                transferId = nextBatchCloudId,
                direction = "send",
                isAutoTriggered = autoTriggered,
                includeRemainingCloudBatch = false
            )
        }
        return true
    }

    fun finishCloudReceiveCompleted(context: Context, transferId: String, fileName: String, totalBytes: Long) {
        if (activeCloudTransferId == transferId) activeCloudTransferId = null
        _isCloudTransferActive.value = false
        _cloudStatusNotice.value = null
        _lowSpeedAlert.value = null
        _internalStallAlert.value = null
        onIncomingTransferCompleted(context, transferId)
        setState(SyncState.Success, "cloud receive complete", overrideAwaitingChoice = true)
    }

    fun onCloudTransferFailed(
        context: Context,
        transferId: String,
        message: String,
        continueBatch: Boolean = false
    ) {
        if (activeCloudTransferId == transferId) activeCloudTransferId = null
        _isCloudTransferActive.value = false
        _cloudStatusNotice.value = message
        val record = synchronized(transferStateLock) { outgoingTransfers[transferId] }
        val fileName = record?.let { pendingFileName(it) } ?: "File"
        val direction = if (record != null) "send" else "receive"
        showTransferPaused(context, fileName, 0f, transferId, direction)
        if (continueBatch) continueNextCloudBatchTransfer(context)
    }

    fun onCloudTransferCancelledByOfflineMode(context: Context) {
        synchronized(transferStateLock) {
            cloudApprovedBatchTransferIds.clear()
            cloudAutoBatchTransferIds.clear()
        }
        activeCloudTransferId = null
        _isCloudTransferActive.value = false
        _cloudStatusNotice.value = "Full Offline Mode enabled — cloud transfer stopped."
        dismissPausedNotification(context)
        if (_state.value is SyncState.Streaming ||
            _state.value is SyncState.Processing ||
            _state.value is SyncState.PendingCloudApproval
        ) {
            setState(SyncState.Idle, "cloud transfer cancelled by full offline mode", overrideAwaitingChoice = true)
        }
        resumeSharedQueueIfIdle(context)
    }
}
