package com.bunty.clipsync

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * MacPushReceiver — Android-side subscriber for the Mac→Android BLE Notify path.
 *
 * Flow:
 *   1. [start] is called after pairing/BLE connection.
 *   2. Connects to the Mac's GATT server, discovers services.
 *   3. Subscribes to SEND_REQUEST_CHAR (C11C5AC3) by writing CCCD descriptor.
 *   4. [onCharacteristicChanged] fires whenever Mac calls updateValue():
 *      - type=="text"        → decrypt → write to clipboard
 *      - type=="file_incoming" → spin up AndroidTcpReceiver → send tcp_ready ACK via WAKEUP_CHAR
 *   5. On disconnect, retries up to 3 times with 2-second backoff.
 */
object MacPushReceiver {

    private const val TAG = "MacPushReceiver"
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val INITIAL_RETRY_DELAY_MS = 2_000L
    private const val MAX_RETRY_DELAY_MS = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var gatt: BluetoothGatt? = null
    private var wakeupChar: BluetoothGattCharacteristic? = null
    private var retryCount = 0
    @Volatile private var isSubscribed = false
    @Volatile private var isConnecting = false
    @Volatile private var isStopped = false
    private var retryJob: Job? = null
    private var connectTimeoutJob: Job? = null
    private val writeMutex = Mutex()
    private var pendingWriteDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    var negotiatedMtu: Int = 23
        private set

    private val _isConnectedFlow = MutableStateFlow(false)
    val isConnectedFlow: StateFlow<Boolean> = _isConnectedFlow.asStateFlow()

    val isCurrentlySubscribed: Boolean
        get() = isSubscribed && gatt != null

    val effectiveWritePayloadLimit: Int
        get() = (negotiatedMtu - 3).coerceAtLeast(20)

    /** Start listening. Call this after pairing is confirmed and BLE address is known. */
    @Synchronized
    fun start(context: Context) {
        if (isSubscribed || isConnecting) {
            return
        }
        val appContext = context.applicationContext
        val macAddress = DeviceManager.getMacBleAddress(appContext)
        if (macAddress.isNullOrEmpty()) {
            Log.w(TAG, "No Mac BLE address — cannot start MacPushReceiver")
            return
        }
        isStopped = false
        retryCount = 0
        try {
            connect(appContext, macAddress)
        } catch (e: SecurityException) {
            isConnecting = false
            Log.e(TAG, "SecurityException: Missing BLUETOOTH_CONNECT permission", e)
        }
    }

    @Synchronized
    fun reconnect(context: Context) {
        if (isSubscribed) return
        retryJob?.cancel()
        retryJob = null
        isStopped = false
        retryCount = 0
        if (!isConnecting) {
            start(context.applicationContext)
        }
    }

    @Synchronized
    fun stop() {
        isStopped = true
        retryJob?.cancel()
        retryJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        pendingWriteDeferred?.complete(false)
        pendingWriteDeferred = null
        wakeupChar = null
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        isSubscribed = false
        isConnecting = false
        retryCount = 0
        _isConnectedFlow.value = false
    }

    /** Writes any control/reconciliation packet over the persistent GATT link (reusing writeMutex). */
    suspend fun writeControlPacket(bytes: ByteArray): Boolean = writeSettingsPacket(bytes)

    suspend fun writeSettingsPacket(bytes: ByteArray): Boolean = writeMutex.withLock {
        val activeGatt = gatt
        val targetChar = wakeupChar
        if (!isSubscribed || activeGatt == null || targetChar == null) {
            return@withLock false
        }
        val deferred = CompletableDeferred<Boolean>()
        pendingWriteDeferred = deferred
        val initiated = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activeGatt.writeCharacteristic(
                    targetChar,
                    bytes,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                targetChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                targetChar.value = bytes
                @Suppress("DEPRECATION")
                activeGatt.writeCharacteristic(targetChar)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException writing settings packet", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Error writing settings packet", e)
            false
        }
        if (!initiated) {
            if (pendingWriteDeferred === deferred) pendingWriteDeferred = null
            return@withLock false
        }
        val result = withTimeoutOrNull(3_000L) { deferred.await() } ?: false
        if (pendingWriteDeferred === deferred) pendingWriteDeferred = null
        result
    }

    // ── Private helpers ─────────────────────────────────────────────────────

    private fun scheduleReconnect(appContext: Context, address: String) {
        synchronized(this@MacPushReceiver) {
            if (isStopped) return
            retryCount++
            val backoffMs = (INITIAL_RETRY_DELAY_MS shl (retryCount - 1).coerceAtMost(4))
                .coerceAtMost(MAX_RETRY_DELAY_MS)
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(backoffMs)
                synchronized(this@MacPushReceiver) {
                    if (!isStopped && !isSubscribed && !isConnecting) {
                        try {
                            connect(appContext, address)
                        } catch (e: SecurityException) {
                            isConnecting = false
                            Log.e(TAG, "SecurityException on reconnect", e)
                        }
                    }
                }
            }
        }
    }

    private fun connect(context: Context, address: String) {
        val appContext = context.applicationContext
        val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter ?: return
        if (!adapter.isEnabled) {
            Log.w(TAG, "Bluetooth disabled — cannot connect")
            return
        }
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: Exception) {
            Log.e(TAG, "Invalid address: $address", e)
            return
        }

        isConnecting = true
        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            val hungGatt = synchronized(this@MacPushReceiver) {
                if (isConnecting && !isSubscribed) {
                    Log.w(TAG, "GATT connect timed out after ${CONNECT_TIMEOUT_MS}ms — resetting")
                    isConnecting = false
                    val g = gatt
                    gatt = null
                    wakeupChar = null
                    g
                } else null
            }
            hungGatt?.runCatching { disconnect(); close() }
            if (hungGatt != null && !isStopped) {
                scheduleReconnect(appContext, address)
            }
        }

        val callback = object : BluetoothGattCallback() {

            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                synchronized(this@MacPushReceiver) {
                    if (gatt != null && gatt !== g) {
                        if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            g.close()
                        }
                        return
                    }
                }
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            if (!g.requestMtu(512)) {
                                g.discoverServices()
                            }
                        } else {
                            g.discoverServices()
                        }
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        val shouldRetry = synchronized(this@MacPushReceiver) {
                            Log.w(TAG, "GATT disconnected (status=$status); isSubscribed=$isSubscribed")
                            connectTimeoutJob?.cancel()
                            connectTimeoutJob = null
                            isSubscribed = false
                            isConnecting = false
                            wakeupChar = null
                            pendingWriteDeferred?.complete(false)
                            pendingWriteDeferred = null
                            _isConnectedFlow.value = false
                            g.close()
                            if (gatt === g) gatt = null
                            !isStopped
                        }
                        AndroidSharedSettingsCoordinator.onBleDisconnected()
                        if (shouldRetry) {
                            scheduleReconnect(appContext, address)
                        }
                    }
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                    negotiatedMtu = mtu
                }
                g.discoverServices()
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "Service discovery failed ($status)")
                    g.disconnect()
                    return
                }
                val service = g.getService(BLEScanner.SERVICE_UUID)
                if (service == null) {
                    Log.w(TAG, "ClipSync service not found on Mac")
                    g.disconnect()
                    return
                }
                val sendRequestChar = service.getCharacteristic(WakeupPingSender.SEND_REQUEST_CHAR_UUID)
                wakeupChar = service.getCharacteristic(WakeupPingSender.WAKEUP_CHAR_UUID)
                if (sendRequestChar == null) {
                    Log.w(TAG, "SendRequest char not found — Mac may be running older firmware")
                    g.disconnect()
                    return
                }

                // Enable notifications locally
                g.setCharacteristicNotification(sendRequestChar, true)

                // Write to CCCD descriptor to enable server-side notifications
                val cccd = sendRequestChar.getDescriptor(WakeupPingSender.CCCD_UUID)
                if (cccd == null) {
                    Log.w(TAG, "CCCD descriptor not found on SendRequest char")
                    g.disconnect()
                    return
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }

            override fun onDescriptorWrite(
                g: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                if (descriptor.uuid == WakeupPingSender.CCCD_UUID && status == BluetoothGatt.GATT_SUCCESS) {
                    connectTimeoutJob?.cancel()
                    connectTimeoutJob = null
                    isSubscribed = true
                    isConnecting = false
                    retryCount = 0  // reset retry count on successful subscription
                    _isConnectedFlow.value = true
                    TransferReconciliationManager.onBleConnected(appContext)
                } else {
                    connectTimeoutJob?.cancel()
                    connectTimeoutJob = null
                    isConnecting = false
                    _isConnectedFlow.value = false
                    Log.w(TAG, "CCCD write failed (status=$status) — retrying connection")
                    g.disconnect()
                }
            }

            override fun onCharacteristicWrite(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (characteristic.uuid == WakeupPingSender.WAKEUP_CHAR_UUID) {
                    pendingWriteDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            // API < 33
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (characteristic.uuid == WakeupPingSender.SEND_REQUEST_CHAR_UUID) {
                    @Suppress("DEPRECATION")
                    handlePush(appContext, g, characteristic.value ?: return)
                }
            }

            // API 33+
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (characteristic.uuid == WakeupPingSender.SEND_REQUEST_CHAR_UUID) {
                    handlePush(appContext, g, value)
                }
            }
        }

        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(appContext, false, callback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
        } else {
            @Suppress("DEPRECATION")
            device.connectGatt(appContext, false, callback)
        }
    }

    // ── Push handler ─────────────────────────────────────────────────────────

    private fun handlePush(context: Context, gatt: BluetoothGatt, value: ByteArray) {
        val envelope = try { JSONObject(String(value, Charsets.UTF_8)) } catch (e: Exception) {
            Log.e(TAG, "Invalid JSON from Mac push", e)
            return
        }
        val envelopeType = envelope.optString("type", "")
        val shortType = envelope.optString("t", "")

        // Shared settings packets ("ss") carry their own authenticated SharedSettingsCodec envelope.
        if (envelopeType == "ss" || shortType == "ss") {
            AndroidSharedSettingsCoordinator.onRawBlePacket(context, value)
            return
        }

        // Transfer reconciliation packets ("tr") carry their own AES-256-GCM authenticated envelope.
        if (shortType == TransferReconciliationProtocolConstants.FRAME_TYPE ||
            envelopeType == TransferReconciliationProtocolConstants.FRAME_TYPE
        ) {
            TransferReconciliationManager.handleIncomingFrame(context, value)
            return
        }

        // Reject all unauthenticated plaintext control pushes when paired (F-05).
        if (!DeviceManager.isPaired(context)) {
            Log.w(TAG, "Ignoring BLE control push while unpaired")
            return
        }
        val unwrappedBytes = WakeupPingSender.unwrapEncryptedControlPayload(context, value)
        if (unwrappedBytes == null) {
            Log.w(TAG, "Dropping unauthenticated or invalid BLE control push")
            return
        }
        val raw = try { JSONObject(String(unwrappedBytes, Charsets.UTF_8)) } catch (e: Exception) {
            Log.e(TAG, "Invalid decrypted JSON in BLE control push", e)
            return
        }

        val isDiagnosticAck = raw.optBoolean("diagnostic_ack", false)
        if (isDiagnosticAck) {
            context.sendBroadcast(android.content.Intent("com.bunty.clipsync.DIAGNOSTIC_ACK"))
            return
        }

        val type = raw.optString("type", "")

        when (type) {
            "local_route_ready" -> {
                val macIp = raw.optString("mac_ip", "").ifBlank { null }
                val tcpPort = raw.optInt("tcp_port", 0).takeIf { it in 1..65535 }
                Log.i(TAG, "Mac local route ready: ${macIp ?: "endpoint pending"}:${tcpPort ?: "?"}")
                LocalSyncManager.handleMacRouteReady(context, macIp, tcpPort)
            }

            "resume_offset" -> {
                LocalSyncManager.receiveMacResumeOffset(
                    raw.optString("transfer_id", ""),
                    raw.optLong("offset", 0L),
                    raw.optBoolean("commit_ack", false)
                )
            }

            "transfer_paused" -> {
                // The Mac's NWPathMonitor fires immediately when it leaves the
                // Android hotspot. Android remains the hotspot host, so this
                // BLE signal is the prompt pause indication for its UI.
                LocalSyncManager.handleMacTransferPaused(
                    context,
                    raw.optString("direction", "receive"),
                    raw.optString("filename", "File"),
                    raw.optDouble("progress", 0.0).toFloat(),
                    raw.optString("transfer_id", "").ifBlank { null }
                )
            }

            "transfer_user_paused" -> {
                LocalSyncManager.handleMacUserPausedTransfer(
                    context = context,
                    transferId = raw.optString("transfer_id", "").ifBlank { null },
                    direction = raw.optString("direction", "send"),
                    fileName = raw.optString("filename", "File"),
                    progress = raw.optDouble("progress", 0.0).toFloat()
                )
            }

            "transfer_choice" -> {
                val choice = raw.optString("choice", "later_on_wifi")
                val transferId = raw.optString("transfer_id", "").ifBlank { null }
                LocalSyncManager.handleRemoteTransferChoice(
                    context,
                    if (transferId == null) choice else "$choice:$transferId",
                    applyToBatch = raw.optString("scope", "") == "batch"
                )
            }

            "transfer_cancel" -> {
                raw.optString("transfer_id", "").takeIf { it.isNotBlank() }?.let {
                    LocalSyncManager.handleRemoteTransferCancellation(context, it)
                }
            }

            "transfer_queue_control" -> {
                val action = raw.optString("action", "")
                val transferId = raw.optString("transfer_id", "").ifBlank { null }
                val progress = if (raw.has("progress")) raw.optDouble("progress", -1.0).toFloat().takeIf { it >= 0f } else null
                if (action.isNotBlank()) {
                    LocalSyncManager.handleRemoteQueueControl(context, action, transferId, progress)
                }
            }

            "text" -> {
                if (!DeviceManager.isSyncFromMacEnabled(context)) return
                val base64Content = raw.optString("content", "")
                if (base64Content.isEmpty()) return
                val decrypted = decryptBase64(context, base64Content) ?: run {
                    Log.e(TAG, "Failed to decrypt text push from Mac")
                    return
                }
                val text = decrypted.toString(Charsets.UTF_8)

                // Handle text/image payload and write to clipboard safely
                ClipboardGhostActivity.copyToClipboard(context, text)
            }
            "file_incoming" -> {
                val size = raw.optLong("size", 0)
                val filename = raw.optString("filename", "ClipSync_file")
                val port = raw.optInt("port", 8766)
                val transferId = raw.optString("transfer_id", "").ifBlank { null }

                if (LocalSyncManager.isTransferCancelled(transferId)) {
                    Log.i(TAG, "Ignoring file_incoming for cancelled transfer=$transferId")
                    LocalSyncManager.notifyPeerTransferCancelled(context, transferId)
                    return
                }
                if (LocalSyncManager.isTransferAwaitingChoice(transferId)) {
                    Log.i(TAG, "Ignoring file_incoming while transfer=$transferId awaits user choice")
                    return
                }

                scope.launch {
                    val resumeOffset = AndroidTcpReceiver.savedResumeOffset(
                        context, transferId, size
                    )
                    // Spin up the TCP server and wait for it to be ready
                    val ready = AndroidTcpReceiver.start(
                        context, port, size, filename,
                        expectedTransferId = transferId,
                        expectedResumeOffset = resumeOffset
                    )
                    if (ready) {
                        // Send tcp_ready ACK back to Mac via the WAKEUP_CHAR (Android→Mac write)
                        sendTcpReadyAck(
                            context,
                            port,
                            transferId,
                            resumeOffset,
                                supportsCommitAck = true,
                                peerIp = raw.optString("mac_ip").ifBlank { null }
                        )
                    } else {
                        Log.e(TAG, "AndroidTcpReceiver failed to start")
                    }
                }
            }
            "text_incoming" -> {
                if (!DeviceManager.isSyncFromMacEnabled(context)) return
                // Large clipboard text that didn't fit in a BLE notify.
                // Mac sends it over TCP using the same encrypted-chunk protocol as file
                // transfers. We receive into memory and set the system clipboard directly
                // instead of saving to Downloads.
                val size = raw.optLong("size", 0)
                val port = raw.optInt("port", 8766)

                scope.launch {
                    val ready = AndroidTcpReceiver.startForText(context, port, size) { text ->

                        // Add to history and set clipboard (ClipboardGhostActivity handles both text and images safely)
                        ClipboardGhostActivity.copyToClipboard(context, text)
                    }

                    if (ready) {
                        sendTcpReadyAck(
                            context,
                            port,
                            peerIp = raw.optString("mac_ip").ifBlank { null }
                        )
                    } else {
                        Log.e(TAG, "AndroidTcpReceiver.startForText failed to start")
                    }
                }
            }
            "ss" -> {
                AndroidSharedSettingsCoordinator.onRawBlePacket(context, value)
            }
            "ping" -> {
                // Mac is pre-pinging to get a fresh Android IP before starting a transfer.
                // Reuse sendTcpReadyAck with payloadType "ping_ack" so Mac's lastAndroidIp
                // is refreshed immediately — no doze guessing needed.
                scope.launch {
                    sendPingAck(context, raw.optString("peer_ip").ifBlank { null })
                }
            }
            else -> {
                Log.w(TAG, "Unknown push type from Mac: $type")
            }
        }
    }

    private fun sendPingAck(context: Context, peerIp: String?) {
        val androidIp = getLocalIp(context, peerIp) ?: return
        val battery = try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Exception) { -1 }

        val ping = WakeupPing(
            localIp = androidIp,
            tcpPort = 8766,
            payloadSize = 0,
            payloadType = "ping_ack",
            battery = if (battery >= 0) battery else null
        )

        WakeupPingSender.send(
            context = context,
            ping = ping,
            onSent = { _, _ -> },
            onFailed = { reason -> Log.w(TAG, "ping_ack failed: $reason") }
        )
    }

    private fun sendTcpReadyAck(
        context: Context,
        port: Int,
        transferId: String? = null,
        resumeOffset: Long = 0L,
        supportsCommitAck: Boolean = false,
        peerIp: String? = null
    ) {
        val androidIp = getLocalIp(context, peerIp) ?: return
        val battery = try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Exception) { -1 }

        val ping = WakeupPing(
            localIp = androidIp,
            tcpPort = port,
            payloadSize = 0,
            payloadType = "tcp_ready",
            directPayload = transferId?.let {
                if (supportsCommitAck) "$it:$resumeOffset:ack1" else "$it:$resumeOffset"
            },
            battery = if (battery >= 0) battery else null
        )

        WakeupPingSender.send(
            context = context,
            ping = ping,
            onSent = { _, _ -> },
            onFailed = { reason -> Log.w(TAG, "tcp_ready ACK failed: $reason") }
        )
    }

    // ── Network helper ────────────────────────────────────────────────────────

    private fun getLocalIp(context: Context, peerIp: String? = null): String? {
        // This address advertises Android's listening TCP server.  It must not be
        // chosen using a cached, pre-disconnect Mac address from another subnet.
        return LocalSyncManager.getLocalIpAddress(context, peerIp)
    }

    // ── Decryption (AES-256-GCM, matches Mac's encryption) ───────────────────

    private fun decryptBase64(context: Context, base64: String): ByteArray? {
        return try {
            val hexKey = DeviceManager.getEncryptionKey(context) ?: return null
            val keyBytes = hexKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val combined = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
            // combined = nonce(12) + ciphertext + GCM tag(16)
            if (combined.size < 28) return null
            val nonce = combined.copyOfRange(0, 12)
            val ciphertext = combined.copyOfRange(12, combined.size)
            val key = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            Log.e(TAG, "Decryption error", e)
            null
        }
    }
}
