package com.bunty.clipsync

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates reliable BLE transfer-state reconciliation between Android and macOS.
 * Uses chunked AES-256-GCM "tr" frames over MacPushReceiver's persistent GATT link.
 */
object TransferReconciliationManager {
    private const val TAG = "TransferRecon"
    private const val REQUEST_TIMEOUT_MS = 2_500L
    private const val EVENT_TTL_MS = 5 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reassembler = TransferReconciliationReassembler()
    private val stateVersions = ConcurrentHashMap<String, AtomicLong>()
    private val pendingSyncWaiters = ConcurrentHashMap<String, CompletableDeferred<TransferReconciliationMessage>>()
    private val pendingEventAcks = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val unackedTerminalEvents = ConcurrentHashMap<String, Pair<TransferReconciliationMessage, Long>>()
    private val inFlightReconcile = AtomicBoolean(false)

    @Volatile private var sessionId: String = UUID.randomUUID().toString()
    @Volatile private var pendingReconcileOnReconnect: Boolean = false

    val isReconciling: Boolean get() = inFlightReconcile.get()

    fun currentSessionId(): String = sessionId

    fun rotateSessionId(): String {
        val next = UUID.randomUUID().toString()
        sessionId = next
        pendingSyncWaiters.values.forEach { it.cancel() }
        pendingSyncWaiters.clear()
        pendingEventAcks.values.forEach { it.complete(false) }
        pendingEventAcks.clear()
        reassembler.reset()
        Log.i(TAG, "Rotated reconciliation sessionId=$next")
        return next
    }

    fun nextVersion(transferId: String): Long =
        stateVersions.computeIfAbsent(transferId) { AtomicLong(0L) }.incrementAndGet()

    fun currentVersion(transferId: String): Long =
        stateVersions[transferId]?.get() ?: 0L

    fun onBleConnected(context: Context) {
        val appCtx = context.applicationContext ?: context
        scope.launch {
            replayUnackedEvents(appCtx)
            if (pendingReconcileOnReconnect || LocalSyncManager.hasAnyActiveOrPausedTransfer()) {
                pendingReconcileOnReconnect = false
                requestReconciliation(appCtx, reason = "ble_reconnected")
            }
        }
    }

    /**
     * Requests authoritative transfer states from macOS over BLE.
     * Safe & non-blocking: degrades gracefully if BLE is unavailable.
     */
    suspend fun requestReconciliation(
        context: Context,
        transferIds: List<String> = emptyList(),
        reason: String = "manual"
    ): Boolean {
        val appCtx = context.applicationContext ?: context
        if (!DeviceManager.isPaired(appCtx) || !MacPushReceiver.isCurrentlySubscribed) {
            pendingReconcileOnReconnect = true
            return false
        }
        if (!inFlightReconcile.compareAndSet(false, true)) return false
        try {
            val rid = UUID.randomUUID().toString()
            val deferred = CompletableDeferred<TransferReconciliationMessage>()
            pendingSyncWaiters[rid] = deferred

            val msg = TransferReconciliationMessage(
                op = TransferReconciliationProtocolConstants.OP_STATE_SYNC_REQ,
                rid = rid,
                sessionId = sessionId,
                transferIds = transferIds,
                reason = reason
            )
            val sent = sendMessage(appCtx, msg)
            if (!sent) {
                pendingSyncWaiters.remove(rid)
                pendingReconcileOnReconnect = true
                return false
            }

            val resp = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() }
            pendingSyncWaiters.remove(rid)
            if (resp == null) return false

            applySyncResponse(appCtx, resp)
            return true
        } finally {
            inFlightReconcile.set(false)
        }
    }

    /**
     * Sends a transfer event (cancel / pause_user / resume_user / complete) over BLE with
     * bounded retries until acknowledged, caching terminal cancel events for replay on reconnect.
     */
    fun sendTransferEvent(
        context: Context,
        event: String,
        transfer: TransferReconciliationAuthState
    ) {
        val appCtx = context.applicationContext ?: context
        val rid = UUID.randomUUID().toString()
        val versioned = transfer.copy(stateVersion = maxOf(transfer.stateVersion, nextVersion(transfer.transferId)))
        val msg = TransferReconciliationMessage(
            op = TransferReconciliationProtocolConstants.OP_TRANSFER_EVENT,
            rid = rid,
            sessionId = sessionId,
            event = event,
            transfer = versioned,
            transferId = versioned.transferId,
            stateVersion = versioned.stateVersion
        )
        if (event == TransferReconciliationProtocolConstants.EVENT_CANCEL) {
            unackedTerminalEvents[versioned.transferId] = msg to System.currentTimeMillis()
        }

        scope.launch {
            val delaysMs = listOf(0L, 1_500L, 3_500L)
            for (d in delaysMs) {
                if (d > 0L) delay(d)
                if (!MacPushReceiver.isCurrentlySubscribed) {
                    pendingReconcileOnReconnect = true
                    continue
                }
                val ackDeferred = CompletableDeferred<Boolean>()
                pendingEventAcks[rid] = ackDeferred
                val sent = sendMessage(appCtx, msg)
                if (sent) {
                    val acked = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { ackDeferred.await() } ?: false
                    pendingEventAcks.remove(rid)
                    if (acked) {
                        unackedTerminalEvents.remove(versioned.transferId)
                        return@launch
                    }
                } else {
                    pendingEventAcks.remove(rid)
                }
            }
        }
    }

    fun handleIncomingFrame(context: Context, rawBytes: ByteArray): Boolean {
        val frame = TransferReconciliationCodec.parseOuterFrame(rawBytes) ?: return false
        val appCtx = context.applicationContext ?: context
        val completeB64 = reassembler.ingest(frame) ?: return true
        val keyHex = DeviceManager.getEncryptionKey(appCtx) ?: return true
        val pairingId = DeviceManager.getPairingId(appCtx) ?: return true
        val msg = TransferReconciliationCodec.decodeMessage(completeB64, keyHex, pairingId) ?: return true

        when (msg.op) {
            TransferReconciliationProtocolConstants.OP_STATE_SYNC_RESP -> {
                pendingSyncWaiters[msg.rid]?.complete(msg)
            }
            TransferReconciliationProtocolConstants.OP_TRANSFER_EVENT_ACK -> {
                pendingEventAcks[msg.rid]?.complete(true)
                msg.transferId?.let { unackedTerminalEvents.remove(it) }
            }
            TransferReconciliationProtocolConstants.OP_STATE_SYNC_REQ -> {
                val resp = buildLocalSyncResponse(appCtx, msg.rid)
                scope.launch { sendMessage(appCtx, resp) }
            }
            TransferReconciliationProtocolConstants.OP_TRANSFER_EVENT -> {
                val t = msg.transfer
                if (t != null && t.transferId.isNotBlank()) {
                    applyIncomingTransferState(appCtx, t)
                    val ack = TransferReconciliationMessage(
                        op = TransferReconciliationProtocolConstants.OP_TRANSFER_EVENT_ACK,
                        rid = msg.rid,
                        sessionId = sessionId,
                        transferId = t.transferId,
                        stateVersion = t.stateVersion
                    )
                    scope.launch { sendMessage(appCtx, ack) }
                }
            }
        }
        return true
    }

    private suspend fun replayUnackedEvents(context: Context) {
        val now = System.currentTimeMillis()
        val entries = unackedTerminalEvents.entries.toList()
        for ((id, pair) in entries) {
            val (msg, createdAt) = pair
            if (now - createdAt > EVENT_TTL_MS) {
                unackedTerminalEvents.remove(id)
                continue
            }
            val ackDeferred = CompletableDeferred<Boolean>()
            pendingEventAcks[msg.rid] = ackDeferred
            val sent = sendMessage(context, msg)
            if (sent) {
                val acked = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { ackDeferred.await() } ?: false
                if (acked) unackedTerminalEvents.remove(id)
            }
            pendingEventAcks.remove(msg.rid)
        }
    }

    private suspend fun sendMessage(context: Context, msg: TransferReconciliationMessage): Boolean {
        val keyHex = DeviceManager.getEncryptionKey(context) ?: return false
        val pairingId = DeviceManager.getPairingId(context) ?: return false
        val maxPacket = MacPushReceiver.effectiveWritePayloadLimit
        val frames = TransferReconciliationCodec.encodeFrames(msg, keyHex, pairingId, maxPacket)
            ?: return false
        for (frame in frames) {
            if (!MacPushReceiver.writeControlPacket(frame)) return false
        }
        return true
    }

    private fun buildLocalSyncResponse(context: Context, rid: String): TransferReconciliationMessage {
        val transfers = LocalSyncManager.pendingTransferTray.value.map { item ->
            val st = when {
                LocalSyncManager.isTransferCancelled(item.transferId) -> TransferReconciliationProtocolConstants.STATE_CANCELLED
                LocalSyncManager.isTransferUserPaused(item.transferId) -> TransferReconciliationProtocolConstants.STATE_PAUSED_USER
                LocalSyncManager.isTransferAwaitingChoice(item.transferId) -> TransferReconciliationProtocolConstants.STATE_PAUSED_NET
                item.isRecovering -> TransferReconciliationProtocolConstants.STATE_ACTIVE
                else -> TransferReconciliationProtocolConstants.STATE_PAUSED_NET
            }
            TransferReconciliationAuthState(
                transferId = item.transferId,
                direction = item.direction,
                state = st,
                stateVersion = currentVersion(item.transferId),
                progress = item.progress.toDouble(),
                fileName = item.fileName
            )
        }
        return TransferReconciliationMessage(
            op = TransferReconciliationProtocolConstants.OP_STATE_SYNC_RESP,
            rid = rid,
            sessionId = sessionId,
            transfers = transfers,
            knownCancelledIds = emptyList()
        )
    }

    private fun applySyncResponse(context: Context, resp: TransferReconciliationMessage) {
        resp.knownCancelledIds?.forEach { id ->
            if (!id.isNullOrBlank()) {
                LocalSyncManager.handleRemoteTransferCancellation(context, id)
            }
        }
        resp.transfers?.forEach { incoming ->
            applyIncomingTransferState(context, incoming)
        }
    }

    private fun applyIncomingTransferState(context: Context, incoming: TransferReconciliationAuthState) {
        val localStateStr = when {
            LocalSyncManager.isTransferCancelled(incoming.transferId) ->
                TransferReconciliationProtocolConstants.STATE_CANCELLED
            LocalSyncManager.isTransferUserPaused(incoming.transferId) ->
                TransferReconciliationProtocolConstants.STATE_PAUSED_USER
            LocalSyncManager.isTransferAwaitingChoice(incoming.transferId) ->
                TransferReconciliationProtocolConstants.STATE_PAUSED_NET
            else -> null
        }
        val local = localStateStr?.let {
            TransferReconciliationAuthState(
                transferId = incoming.transferId,
                direction = incoming.direction,
                state = it,
                stateVersion = currentVersion(incoming.transferId),
                progress = incoming.progress,
                fileName = incoming.fileName
            )
        }

        if (TransferReconciliationCodec.resolveConflict(local, incoming) == ReconciliationDecision.KEEP_LOCAL) {
            return
        }

        stateVersions.computeIfAbsent(incoming.transferId) { AtomicLong(0L) }
            .accumulateAndGet(incoming.stateVersion) { cur, inc -> maxOf(cur, inc) }

        when (incoming.state) {
            TransferReconciliationProtocolConstants.STATE_CANCELLED -> {
                LocalSyncManager.handleRemoteTransferCancellation(context, incoming.transferId)
            }
            TransferReconciliationProtocolConstants.STATE_PAUSED_USER -> {
                LocalSyncManager.handleMacUserPausedTransfer(
                    context = context,
                    transferId = incoming.transferId,
                    direction = if (incoming.direction == "send") "send" else "receive",
                    fileName = incoming.fileName.ifBlank { "File" },
                    progress = incoming.progress.toFloat()
                )
            }
            TransferReconciliationProtocolConstants.STATE_COMPLETED -> {
                if (incoming.direction == "receive") {
                    LocalSyncManager.onIncomingTransferCompleted(context, incoming.transferId)
                }
            }
        }
    }
}
