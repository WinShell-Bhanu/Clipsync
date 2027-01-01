package com.bunty.clipsync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.bunty.clipsync.cloud.CloudTransferCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.LinkedHashMap
import java.util.UUID

// Coordinates the authenticated bidirectional BLE shared-settings session on Android.
// Mac (SharedSettingsArbiter) is the single serialized authority.
object AndroidSharedSettingsCoordinator {
    private const val TAG = "SharedSettingsBLE"
    private const val MAX_IDEMPOTENCY_ENTRIES = 32

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reassembler = SharedSettingsReassembler()
    private val stateLock = Any()

    private val _sessionState = MutableStateFlow<SettingsSessionState>(
        SettingsSessionState.Disconnected("Open Settings to sync with Mac.")
    )
    val sessionState: StateFlow<SettingsSessionState> = _sessionState.asStateFlow()

    private val _sharedSnapshot = MutableStateFlow(SharedSettingsSnapshot())
    val sharedSnapshot: StateFlow<SharedSettingsSnapshot> = _sharedSnapshot.asStateFlow()

    private val _lastSyncedAtMs = MutableStateFlow<Long?>(null)
    val lastSyncedAtMs: StateFlow<Long?> = _lastSyncedAtMs.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var isSettingsVisible = false
    @Volatile private var activeLeaseId: String? = null
    @Volatile private var pendingOpenRid: String? = null
    @Volatile private var pendingUpdateRid: String? = null
    @Volatile private var pendingPreviousSnapshot: SharedSettingsSnapshot? = null
    @Volatile private var queuedDesiredSnapshot: SharedSettingsSnapshot? = null
    private val committedPushRids = object : LinkedHashMap<String, Long>(MAX_IDEMPOTENCY_ENTRIES, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_IDEMPOTENCY_ENTRIES
    }

    private var connectionObserverJob: Job? = null
    private var heartbeatJob: Job? = null
    private var requestTimeoutJob: Job? = null

    fun ensureInitialized(context: Context) {
        val app = context.applicationContext
        synchronized(stateLock) {
            appContext = app
            if (connectionObserverJob == null) {
                _sharedSnapshot.value = DeviceManager.readSharedSettingsSnapshot(app)
                connectionObserverJob = scope.launch {
                    MacPushReceiver.isConnectedFlow.collect { connected ->
                        if (!connected) {
                            onBleDisconnected()
                        } else if (isSettingsVisible) {
                            beginSessionHandshake(app)
                        }
                    }
                }
            }
        }
    }

    private fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun enterSettings(context: Context) {
        val app = context.applicationContext
        ensureInitialized(app)
        synchronized(stateLock) {
            isSettingsVisible = true
            _statusMessage.value = null
            _sharedSnapshot.value = DeviceManager.readSharedSettingsSnapshot(app)
        }

        if (!DeviceManager.isPaired(app)) {
            _sessionState.value = SettingsSessionState.Unpaired
            return
        }
        if (!hasBluetoothConnectPermission(app)) {
            _sessionState.value = SettingsSessionState.Disconnected(
                "Bluetooth permission required — grant Nearby Devices in Android Settings."
            )
            return
        }
        if (!MacPushReceiver.isCurrentlySubscribed) {
            _sessionState.value = SettingsSessionState.Connecting
            MacPushReceiver.reconnect(app)
            synchronized(stateLock) {
                requestTimeoutJob?.cancel()
                requestTimeoutJob = scope.launch {
                    delay(SharedSettingsProtocolConstants.REQUEST_TIMEOUT_MS)
                    if (isSettingsVisible && !MacPushReceiver.isCurrentlySubscribed) {
                        _sessionState.value = SettingsSessionState.Disconnected(
                            "Connect to your paired Mac via Bluetooth to edit shared settings."
                        )
                    }
                }
            }
            return
        }
        beginSessionHandshake(app)
    }

    fun exitSettings(context: Context) {
        val app = context.applicationContext
        val lidToRelease: String?
        synchronized(stateLock) {
            isSettingsVisible = false
            stopHeartbeatLocked()
            lidToRelease = activeLeaseId
            activeLeaseId = null
            pendingOpenRid = null
            // Keep pendingUpdateRid alive until ACK/timeout if connected so committed Mac updates still persist.
            if (!MacPushReceiver.isCurrentlySubscribed) {
                requestTimeoutJob?.cancel()
                requestTimeoutJob = null
                rollbackPendingUpdateLocked()
            }
        }
        if (lidToRelease != null && MacPushReceiver.isCurrentlySubscribed) {
            scope.launch {
                sendMessage(
                    app,
                    SharedSettingsMessage(
                        op = SharedSettingsOps.SESSION_RELEASE,
                        pid = DeviceManager.getPairingId(app) ?: return@launch,
                        role = SettingsPeerRole.ANDROID.wireValue,
                        dev = DeviceManager.getAndroidDeviceName(app),
                        lid = lidToRelease
                    )
                )
            }
        }
    }

    fun retryHandshake(context: Context) {
        val app = context.applicationContext
        ensureInitialized(app)
        _statusMessage.value = null
        if (!DeviceManager.isPaired(app)) {
            _sessionState.value = SettingsSessionState.Unpaired
            return
        }
        if (!hasBluetoothConnectPermission(app)) {
            _sessionState.value = SettingsSessionState.Disconnected(
                "Bluetooth permission required — grant Nearby Devices in Android Settings."
            )
            return
        }
        if (!MacPushReceiver.isCurrentlySubscribed) {
            _sessionState.value = SettingsSessionState.Reconnecting
            MacPushReceiver.reconnect(app)
            synchronized(stateLock) {
                requestTimeoutJob?.cancel()
                requestTimeoutJob = scope.launch {
                    delay(SharedSettingsProtocolConstants.REQUEST_TIMEOUT_MS)
                    if (isSettingsVisible && !MacPushReceiver.isCurrentlySubscribed) {
                        _sessionState.value = SettingsSessionState.Disconnected(
                            "Connect to your paired Mac via Bluetooth to edit shared settings."
                        )
                    }
                }
            }
            return
        }
        beginSessionHandshake(app)
    }

    fun onPairingCleared() {
        synchronized(stateLock) {
            stopHeartbeatLocked()
            requestTimeoutJob?.cancel()
            requestTimeoutJob = null
            pendingOpenRid = null
            activeLeaseId = null
            committedPushRids.clear()
            reassembler.reset()
            rollbackPendingUpdateLocked()
            _sharedSnapshot.value = _sharedSnapshot.value.copy(rev = 0L)
            _lastSyncedAtMs.value = null
            _statusMessage.value = null
            _sessionState.value = SettingsSessionState.Unpaired
        }
    }

    fun onBleDisconnected() {
        val app: Context?
        synchronized(stateLock) {
            stopHeartbeatLocked()
            requestTimeoutJob?.cancel()
            requestTimeoutJob = null
            pendingOpenRid = null
            activeLeaseId = null
            reassembler.reset()
            rollbackPendingUpdateLocked()
            app = appContext
        }

        if (app != null && !DeviceManager.isPaired(app)) {
            _sessionState.value = SettingsSessionState.Unpaired
        } else {
            _sessionState.value = SettingsSessionState.Disconnected(
                "Bluetooth connection lost. Shared settings are read-only until reconnected."
            )
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    /**
     * Updates a local Home screen toggle (`a2m`, `m2a`, `otp`), bumps revision,
     * so a future BLE handshake never reverts it with stale Mac state.
     */
    fun updateLocalHomeToggle(
        context: Context,
        transform: (SharedSettingsSnapshot) -> SharedSettingsSnapshot
    ) {
        val app = context.applicationContext
        ensureInitialized(app)
        val current = DeviceManager.readSharedSettingsSnapshot(app)
        val next = transform(current).let { if (it != current) it.copy(rev = current.rev + 1L) else it }
        if (next == current) return
        persistAndApply(app, next)
        if (MacPushReceiver.isCurrentlySubscribed) {
            val pairingId = DeviceManager.getPairingId(app)
            if (!pairingId.isNullOrBlank()) {
                scope.launch {
                    sendMessage(
                        app,
                        SharedSettingsMessage(
                            op = SharedSettingsOps.SNAPSHOT_CHANGED,
                            pid = pairingId,
                            role = SettingsPeerRole.ANDROID.wireValue,
                            dev = DeviceManager.getAndroidDeviceName(app),
                            rev = next.rev,
                            snap = next
                        )
                    )
                }
            }
        }
    }

    /**
     * Consumes `UltraFastModePolicy.ONCE -> OFF`, increments revision, and updates shared state
     * so Settings UI and subsequent BLE handshakes stay consistent with storage.
     */
    fun consumeUltraFastModeIfOnce(context: Context) {
        val app = context.applicationContext
        if (DeviceManager.getUltraFastModePolicy(app) != UltraFastModePolicy.ONCE) return
        updateLocalHomeToggle(app) { it.withUltraFastPolicy(UltraFastModePolicy.OFF) }
    }

    fun requestUpdate(context: Context, transform: (SharedSettingsSnapshot) -> SharedSettingsSnapshot) {
        val app = context.applicationContext
        val currentState = _sessionState.value
        if (!currentState.canEditSharedSettings) {
            _statusMessage.value = "Connect to your paired Mac via Bluetooth to change shared settings."
            return
        }
        val pairingId = DeviceManager.getPairingId(app) ?: run {
            _sessionState.value = SettingsSessionState.Unpaired
            return
        }
        if (!MacPushReceiver.isCurrentlySubscribed) {
            onBleDisconnected()
            return
        }

        val dispatchArgs: Triple<String, SharedSettingsSnapshot, SharedSettingsSnapshot> =
            synchronized(stateLock) {
                val lid = activeLeaseId ?: run {
                    _sessionState.value = SettingsSessionState.Disconnected(
                        "Edit session expired. Reconnect to continue editing."
                    )
                    return
                }
                val currentDisplayed = _sharedSnapshot.value
                val desired = transform(currentDisplayed)
                if (desired == currentDisplayed) return

                // Update optimistically right away so the toggle animates smoothly without flashing the UI.
                _sharedSnapshot.value = desired
                _statusMessage.value = null

                // If an update is already in flight over BLE, coalesce and flush right after UPDATE_ACK.
                if (pendingUpdateRid != null) {
                    queuedDesiredSnapshot = desired
                    return
                }
                Triple(lid, currentDisplayed, desired)
            }

        dispatchUpdateRequest(
            app = app,
            pairingId = pairingId,
            lid = dispatchArgs.first,
            baseSnapshot = dispatchArgs.second,
            desired = dispatchArgs.third
        )
    }

    private fun dispatchUpdateRequest(
        app: Context,
        pairingId: String,
        lid: String,
        baseSnapshot: SharedSettingsSnapshot,
        desired: SharedSettingsSnapshot
    ) {
        val rid = UUID.randomUUID().toString()
        synchronized(stateLock) {
            pendingUpdateRid = rid
            pendingPreviousSnapshot = baseSnapshot
            requestTimeoutJob?.cancel()
            requestTimeoutJob = scope.launch {
                delay(SharedSettingsProtocolConstants.REQUEST_TIMEOUT_MS)
                val shouldError = synchronized(stateLock) {
                    if (pendingUpdateRid == rid) {
                        rollbackPendingUpdateLocked()
                        true
                    } else {
                        false
                    }
                }
                if (shouldError) {
                    _sessionState.value = SettingsSessionState.Error(
                        "Update was not acknowledged by Mac. Rolled back.",
                        canRetry = true
                    )
                }
            }
        }
        _sessionState.value = SettingsSessionState.Updating(rid, baseSnapshot.rev)

        val req = SharedSettingsMessage(
            op = SharedSettingsOps.UPDATE_REQ,
            pid = pairingId,
            rid = rid,
            role = SettingsPeerRole.ANDROID.wireValue,
            dev = DeviceManager.getAndroidDeviceName(app),
            lid = lid,
            expRev = baseSnapshot.rev,
            snap = desired
        )

        scope.launch {
            val sent = sendMessage(app, req)
            if (!sent) {
                val failed = synchronized(stateLock) {
                    if (pendingUpdateRid == rid) {
                        requestTimeoutJob?.cancel()
                        requestTimeoutJob = null
                        rollbackPendingUpdateLocked()
                        true
                    } else {
                        false
                    }
                }
                if (failed) {
                    _sessionState.value = SettingsSessionState.Error(
                        "Could not send update over Bluetooth.",
                        canRetry = true
                    )
                }
            }
        }
    }

    fun onRawBlePacket(context: Context, frameBytes: ByteArray) {
        val app = context.applicationContext
        ensureInitialized(app)
        val pairingId = DeviceManager.getPairingId(app) ?: return
        val hexKey = DeviceManager.getEncryptionKey(app) ?: return

        val base64Payload = reassembler.ingest(frameBytes) ?: return
        val decoded = SharedSettingsCodec.decodeMessage(base64Payload, hexKey, pairingId)
        val msg = (decoded as? SharedSettingsDecodeResult.Success)?.message ?: run {
            Log.w(TAG, "Dropped unauthenticated or invalid shared-settings packet")
            return
        }

        when (msg.op) {
            SharedSettingsOps.SESSION_GRANTED -> {
                synchronized(stateLock) {
                    if (msg.rid != pendingOpenRid) return
                    requestTimeoutJob?.cancel()
                    requestTimeoutJob = null
                    pendingOpenRid = null
                    activeLeaseId = msg.lid
                }
                msg.snap?.let { persistAndApply(app, it.copy(rev = it.rev.coerceAtLeast(0L))) }
                val rev = msg.snap?.rev?.coerceAtLeast(0L) ?: msg.rev?.coerceAtLeast(0L) ?: _sharedSnapshot.value.rev
                val now = System.currentTimeMillis()
                _lastSyncedAtMs.value = now
                _sessionState.value = SettingsSessionState.ReadyToEdit(rev, now)
                startHeartbeat(app)
            }

            SharedSettingsOps.SESSION_BUSY -> {
                synchronized(stateLock) {
                    if (msg.rid != pendingOpenRid) return
                    requestTimeoutJob?.cancel()
                    requestTimeoutJob = null
                    pendingOpenRid = null
                    activeLeaseId = null
                    stopHeartbeatLocked()
                }
                msg.snap?.let { persistAndApply(app, it.copy(rev = it.rev.coerceAtLeast(0L))) }
                val owner = msg.ownerName?.takeIf { it.isNotBlank() } ?: "Mac"
                val rev = msg.snap?.rev?.coerceAtLeast(0L) ?: msg.rev?.coerceAtLeast(0L) ?: _sharedSnapshot.value.rev
                _sessionState.value = SettingsSessionState.ReadOnlyPeerEditing(owner, rev)
            }

            SharedSettingsOps.SCHEMA_MISMATCH -> {
                synchronized(stateLock) {
                    requestTimeoutJob?.cancel()
                    requestTimeoutJob = null
                    pendingOpenRid = null
                    activeLeaseId = null
                    stopHeartbeatLocked()
                }
                _sessionState.value = SettingsSessionState.ReadOnlySchemaMismatch(msg.sv)
            }

            SharedSettingsOps.PEER_SYNC_REQ -> {
                val localSnap = DeviceManager.readSharedSettingsSnapshot(app)
                val editing = isSettingsVisible && (_sessionState.value is SettingsSessionState.ReadyToEdit)
                scope.launch {
                    sendMessage(
                        app,
                        SharedSettingsMessage(
                            op = SharedSettingsOps.PEER_SYNC_RESP,
                            pid = pairingId,
                            rid = msg.rid,
                            role = SettingsPeerRole.ANDROID.wireValue,
                            dev = DeviceManager.getAndroidDeviceName(app),
                            rev = localSnap.rev,
                            snap = localSnap,
                            editing = editing
                        )
                    )
                }
            }

            SharedSettingsOps.UPDATE_ACK -> {
                val queued: SharedSettingsSnapshot?
                val lid: String?
                synchronized(stateLock) {
                    if (msg.rid != pendingUpdateRid) return
                    requestTimeoutJob?.cancel()
                    requestTimeoutJob = null
                    queued = queuedDesiredSnapshot
                    pendingUpdateRid = null
                    pendingPreviousSnapshot = null
                    queuedDesiredSnapshot = null
                    lid = activeLeaseId
                }

                val committed = (msg.snap ?: _sharedSnapshot.value.copy(
                    rev = msg.newRev ?: msg.rev ?: _sharedSnapshot.value.rev
                )).let { it.copy(rev = it.rev.coerceAtLeast(0L)) }
                persistAndApply(app, committed)
                val now = System.currentTimeMillis()
                _lastSyncedAtMs.value = now

                if (queued != null && lid != null && isSettingsVisible) {
                    val normalizedQueued = queued.copy(rev = committed.rev)
                    if (normalizedQueued != committed) {
                        _sharedSnapshot.value = normalizedQueued
                        dispatchUpdateRequest(app, pairingId, lid, baseSnapshot = committed, desired = normalizedQueued)
                        return
                    }
                }
                if (isSettingsVisible && lid != null) {
                    _sessionState.value = SettingsSessionState.ReadyToEdit(committed.rev, now)
                }
            }

            SharedSettingsOps.UPDATE_CONFLICT -> {
                synchronized(stateLock) {
                    if (msg.rid != pendingUpdateRid) return
                    requestTimeoutJob?.cancel()
                    requestTimeoutJob = null
                    rollbackPendingUpdateLocked()
                }
                msg.snap?.let { persistAndApply(app, it.copy(rev = it.rev.coerceAtLeast(0L))) }
                _statusMessage.value = msg.reason ?: "Settings changed on Mac — refreshed."
                val rev = msg.snap?.rev?.coerceAtLeast(0L) ?: _sharedSnapshot.value.rev
                if (msg.ownerRole == SettingsPeerRole.MAC.wireValue) {
                    val owner = msg.ownerName?.takeIf { it.isNotBlank() } ?: "Mac"
                    _sessionState.value = SettingsSessionState.ReadOnlyPeerEditing(owner, rev)
                } else {
                    _sessionState.value = SettingsSessionState.ReadyToEdit(rev, System.currentTimeMillis())
                }
            }

            SharedSettingsOps.COMMIT_PUSH -> {
                val incoming = msg.snap?.let { it.copy(rev = it.rev.coerceAtLeast(0L)) }
                val expRev = msg.expRev
                val local = DeviceManager.readSharedSettingsSnapshot(app)
                if (msg.sv != SharedSettingsProtocolConstants.SCHEMA_VERSION) {
                    scope.launch {
                        sendMessage(
                            app,
                            SharedSettingsMessage(
                                op = SharedSettingsOps.COMMIT_NACK,
                                pid = pairingId,
                                rid = msg.rid,
                                role = SettingsPeerRole.ANDROID.wireValue,
                                dev = DeviceManager.getAndroidDeviceName(app),
                                snap = local,
                                reason = "Incompatible schema version."
                            )
                        )
                    }
                    return
                }

                // Idempotency: duplicate COMMIT_PUSH retries reply COMMIT_ACK cleanly.
                val duplicateRev = synchronized(stateLock) { committedPushRids[msg.rid] }
                if (duplicateRev != null || (incoming != null && incoming == local && incoming.rev == local.rev)) {
                    val ackRev = duplicateRev ?: local.rev
                    scope.launch {
                        sendMessage(
                            app,
                            SharedSettingsMessage(
                                op = SharedSettingsOps.COMMIT_ACK,
                                pid = pairingId,
                                rid = msg.rid,
                                role = SettingsPeerRole.ANDROID.wireValue,
                                dev = DeviceManager.getAndroidDeviceName(app),
                                newRev = ackRev,
                                rev = ackRev
                            )
                        )
                    }
                    return
                }

                if (incoming == null || expRev == null || expRev != local.rev) {
                    scope.launch {
                        sendMessage(
                            app,
                            SharedSettingsMessage(
                                op = SharedSettingsOps.COMMIT_NACK,
                                pid = pairingId,
                                rid = msg.rid,
                                role = SettingsPeerRole.ANDROID.wireValue,
                                dev = DeviceManager.getAndroidDeviceName(app),
                                snap = local,
                                reason = "Stale revision on Mac."
                            )
                        )
                    }
                    return
                }
                persistAndApply(app, incoming)
                synchronized(stateLock) { committedPushRids[msg.rid] = incoming.rev }
                _lastSyncedAtMs.value = System.currentTimeMillis()
                val current = _sessionState.value
                if (current is SettingsSessionState.ReadOnlyPeerEditing) {
                    _sessionState.value = current.copy(revision = incoming.rev)
                }
                scope.launch {
                    sendMessage(
                        app,
                        SharedSettingsMessage(
                            op = SharedSettingsOps.COMMIT_ACK,
                            pid = pairingId,
                            rid = msg.rid,
                            role = SettingsPeerRole.ANDROID.wireValue,
                            dev = DeviceManager.getAndroidDeviceName(app),
                            newRev = incoming.rev,
                            rev = incoming.rev
                        )
                    )
                }
            }

            SharedSettingsOps.SNAPSHOT_CHANGED -> {
                val incoming = msg.snap?.let { it.copy(rev = it.rev.coerceAtLeast(0L)) } ?: return
                if (incoming.rev >= _sharedSnapshot.value.rev) {
                    persistAndApply(app, incoming)
                    _lastSyncedAtMs.value = System.currentTimeMillis()
                    val current = _sessionState.value
                    if (current is SettingsSessionState.ReadOnlyPeerEditing) {
                        _sessionState.value = current.copy(revision = incoming.rev)
                    }
                }
            }

            SharedSettingsOps.SESSION_RELEASE -> {
                if (isSettingsVisible && _sessionState.value is SettingsSessionState.ReadOnlyPeerEditing) {
                    beginSessionHandshake(app)
                }
            }
        }
    }

    private fun beginSessionHandshake(app: Context) {
        val pairingId = DeviceManager.getPairingId(app) ?: run {
            _sessionState.value = SettingsSessionState.Unpaired
            return
        }
        val local = DeviceManager.readSharedSettingsSnapshot(app)
        _sharedSnapshot.value = local
        _sessionState.value = SettingsSessionState.SyncingSnapshot

        val rid = UUID.randomUUID().toString()
        synchronized(stateLock) {
            pendingOpenRid = rid
            requestTimeoutJob?.cancel()
            requestTimeoutJob = scope.launch {
                delay(SharedSettingsProtocolConstants.REQUEST_TIMEOUT_MS)
                val timedOut = synchronized(stateLock) {
                    if (pendingOpenRid == rid) {
                        pendingOpenRid = null
                        true
                    } else {
                        false
                    }
                }
                if (timedOut) {
                    _sessionState.value = SettingsSessionState.Disconnected(
                        "Mac did not respond over Bluetooth. Retry to edit shared settings."
                    )
                }
            }
        }

        val openMsg = SharedSettingsMessage(
            op = SharedSettingsOps.SESSION_OPEN,
            pid = pairingId,
            rid = rid,
            role = SettingsPeerRole.ANDROID.wireValue,
            dev = DeviceManager.getAndroidDeviceName(app),
            rev = local.rev,
            snap = local
        )

        scope.launch {
            val sent = sendMessage(app, openMsg)
            if (!sent) {
                val clear = synchronized(stateLock) {
                    if (pendingOpenRid == rid) {
                        pendingOpenRid = null
                        requestTimeoutJob?.cancel()
                        requestTimeoutJob = null
                        true
                    } else {
                        false
                    }
                }
                if (clear) {
                    _sessionState.value = SettingsSessionState.Disconnected(
                        "Connect to your paired Mac via Bluetooth to edit shared settings."
                    )
                }
            }
        }
    }

    private fun startHeartbeat(app: Context) {
        synchronized(stateLock) {
            stopHeartbeatLocked()
            heartbeatJob = scope.launch {
                while (isSettingsVisible) {
                    delay(SharedSettingsProtocolConstants.HEARTBEAT_INTERVAL_MS)
                    val lid = synchronized(stateLock) { activeLeaseId } ?: break
                    val pairingId = DeviceManager.getPairingId(app) ?: break
                    if (!MacPushReceiver.isCurrentlySubscribed) break
                    sendMessage(
                        app,
                        SharedSettingsMessage(
                            op = SharedSettingsOps.SESSION_HEARTBEAT,
                            pid = pairingId,
                            role = SettingsPeerRole.ANDROID.wireValue,
                            dev = DeviceManager.getAndroidDeviceName(app),
                            lid = lid,
                            ttlMs = SharedSettingsProtocolConstants.LEASE_TTL_MS
                        )
                    )
                }
            }
        }
    }

    private fun stopHeartbeatLocked() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun rollbackPendingUpdateLocked() {
        queuedDesiredSnapshot = null
        pendingPreviousSnapshot?.let { _sharedSnapshot.value = it }
        pendingUpdateRid = null
        pendingPreviousSnapshot = null
    }

    private fun persistAndApply(app: Context, snapshot: SharedSettingsSnapshot) {
        val wasOffline = DeviceManager.isFullOfflineModeEnabled(app)
        val prevA2m = DeviceManager.isSyncToMacEnabled(app)
        DeviceManager.saveSharedSettingsSnapshot(app, snapshot)
        _sharedSnapshot.value = snapshot

        if (snapshot.a2m != prevA2m) {
            runCatching {
                val intent = Intent(app, ClipboardAccessibilityService::class.java).apply {
                    action = if (snapshot.a2m) "RESUME_SYNC" else "PAUSE_SYNC"
                }
                app.startService(intent)
            }
        }

        if (snapshot.off != wasOffline) {
            if (snapshot.off) {
                CloudTransferCoordinator.cancelAllForOfflineMode(app)
            } else {
                ClipSyncApp.ensureFirebaseAuthForActiveRegion(app)
                CloudTransferCoordinator.startMonitoringIfPaired(app)
            }
        }
    }

    private suspend fun sendMessage(app: Context, message: SharedSettingsMessage): Boolean {
        val hexKey = DeviceManager.getEncryptionKey(app) ?: return false
        val maxBytes = MacPushReceiver.effectiveWritePayloadLimit
        val frames = try {
            SharedSettingsCodec.encodeFrames(message, hexKey, maxPacketBytes = maxBytes)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encode settings message", e)
            return false
        }
        for (frame in frames) {
            if (!MacPushReceiver.writeSettingsPacket(frame)) {
                return false
            }
        }
        return true
    }
}
