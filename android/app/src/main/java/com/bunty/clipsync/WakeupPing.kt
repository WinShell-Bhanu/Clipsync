package com.bunty.clipsync

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 30-byte BLE wakeup ping sent from Android to Mac before each TCP transfer.
 *
 * The ping tells the Mac:
 *  - Where Android's TCP server is listening (ip + port)
 *  - How large the incoming payload is (so Mac can show progress)
 *  - What type of content is coming ("text" | "image" | "file")
 *
 * Serialised as compact JSON to stay under the BLE MTU (≤ 512 bytes).
 * Typical payload: {"ip":"192.168.1.15","p":8765,"s":2048,"t":"text"} — 54 bytes.
 */
data class WakeupPing(
    val localIp:     String,
    val tcpPort:     Int    = LocalSyncManager.TCP_PORT,
    val payloadSize: Long,
    val payloadType: String,  // "text" | "image" | "file"
    val directPayload: String? = null,
    val battery: Int? = null,
    val network: String? = null,
    val deviceName: String? = null,
    val isDiagnostic: Boolean = false
) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        if (isDiagnostic) {
            put("diagnostic", true)
        }
        if (directPayload != null) {
            put("d", directPayload)
            put("t", payloadType)
            put("s", payloadSize)
        } else {
            put("ip", localIp)
            put("p",  tcpPort)
            put("s",  payloadSize)
            put("t",  payloadType)
        }
        if (battery != null) put("b", battery)
        if (network != null) put("n", network)
        if (deviceName != null) put("dev", deviceName)
    }.toString().toByteArray(Charsets.UTF_8)
}

// ── BLE Wakeup Sender ─────────────────────────────────────────────────────────

/**
 * Connects to the Mac's BLE GATT server, performs a single GATT session that:
 *   1. Reads the DeviceName characteristic → parses {"name":..., "ip":...} to get the Mac's live IP.
 *   2. Writes the WakeupPing to the Wakeup characteristic.
 *   3. Disconnects.
 *
 * This completely replaces mDNS/Bonjour for MAC IP discovery. No hardcoded IPs.
 * The resolved Mac IP is returned via [onReady] so LocalSyncManager can use it for TCP.
 */
object WakeupPingSender {

    private const val TAG = "WakeupPing"

    /** Must match the characteristic UUID registered in WakeupReceiver.swift on Mac. */
    val WAKEUP_CHAR_UUID: UUID = UUID.fromString("C11C5AC2-0001-1000-8000-00805F9B34FB")

    /** Mac→Android push characteristic: Mac calls updateValue() to notify Android of incoming content. */
    val SEND_REQUEST_CHAR_UUID: UUID = UUID.fromString("C11C5AC3-0001-1000-8000-00805F9B34FB")

    /** Standard GATT CCCD descriptor UUID — must be written to enable notifications. */
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** DeviceName char UUID — Mac serves {"name":..., "ip":...} JSON from this. */
    private val DEVICE_NAME_CHAR_UUID: UUID = UUID.fromString("C11C5AC1-0001-1000-8000-00805F9B34FB")

    /** ClipSync service UUID — same as BLEScanner. */
    private val SERVICE_UUID: UUID = UUID.fromString("C11C5AC0-0001-1000-8000-00805F9B34FB")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var supportsQueueBatch = false
        private set

    private val gattSessionMutex = Mutex()
    private const val GATT_SESSION_TIMEOUT_MS = 12_000L
    const val CONTROL_ENVELOPE_TYPE = "bc"
    const val CONTROL_ENVELOPE_VERSION = 1

    private fun decodeHexKey(hex: String): ByteArray? {
        if (hex.length != 64) return null
        return try {
            ByteArray(32) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Wraps a raw JSON control payload into the authenticated AES-256-GCM `"bc"` BLE envelope (F-05).
     * Returns null if not paired or key is unavailable.
     */
    fun wrapEncryptedControlPayload(context: Context, rawJsonBytes: ByteArray): ByteArray? {
        val pairingId = DeviceManager.getPairingId(context)?.takeIf { it.isNotEmpty() } ?: return null
        val keyHex = DeviceManager.getEncryptionKey(context)?.takeIf { it.length == 64 } ?: return null
        val keyBytes = decodeHexKey(keyHex) ?: return null
        return try {
            val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                javax.crypto.spec.GCMParameterSpec(128, iv)
            )
            cipher.updateAAD("clipsync-ble-ctrl-v1|$pairingId".toByteArray(Charsets.UTF_8))
            val ciphertextAndTag = cipher.doFinal(rawJsonBytes)
            val combined = ByteArray(iv.size + ciphertextAndTag.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertextAndTag, 0, combined, iv.size, ciphertextAndTag.size)
            val b64 = android.util.Base64.encodeToString(combined, android.util.Base64.NO_WRAP)
            JSONObject().apply {
                put("t", CONTROL_ENVELOPE_TYPE)
                put("v", CONTROL_ENVELOPE_VERSION)
                put("pid", pairingId)
                put("p", b64)
            }.toString().toByteArray(Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encrypt BLE control payload", e)
            null
        }
    }

    /**
     * Verifies and decrypts an authenticated AES-256-GCM `"bc"` BLE envelope (F-05).
     * Returns decrypted JSON bytes or null on any mismatch/auth failure.
     */
    fun unwrapEncryptedControlPayload(context: Context, envelopeBytes: ByteArray): ByteArray? {
        val expectedPid = DeviceManager.getPairingId(context)?.takeIf { it.isNotEmpty() } ?: return null
        val keyHex = DeviceManager.getEncryptionKey(context)?.takeIf { it.length == 64 } ?: return null
        val keyBytes = decodeHexKey(keyHex) ?: return null
        return try {
            val json = JSONObject(String(envelopeBytes, Charsets.UTF_8))
            if (json.optString("t") != CONTROL_ENVELOPE_TYPE) return null
            if (json.optInt("v", -1) != CONTROL_ENVELOPE_VERSION) return null
            if (json.optString("pid") != expectedPid) return null
            val b64 = json.optString("p", "")
            if (b64.isEmpty()) return null
            val combined = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            if (combined.size < 28) return null
            val iv = combined.copyOfRange(0, 12)
            val ciphertextAndTag = combined.copyOfRange(12, combined.size)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                javax.crypto.spec.GCMParameterSpec(128, iv)
            )
            cipher.updateAAD("clipsync-ble-ctrl-v1|$expectedPid".toByteArray(Charsets.UTF_8))
            cipher.doFinal(ciphertextAndTag)
        } catch (e: Exception) {
            Log.w(TAG, "Rejected invalid BLE control envelope: ${e.message}")
            null
        }
    }

    /**
     * Sends [ping] to the Mac via BLE in a single GATT session:
     * read DeviceName char (to get Mac's live IP) → write wakeup ping → disconnect.
     *
     * @param context   Application context for Bluetooth access.
     * @param ping      The wakeup payload (localIp = Android's IP, filled by caller).
     * @param onSent    Called with the Mac's resolved IP and Port when the write succeeds.
     * @param onFailed  Called with a reason string if anything fails.
     */
    fun send(
        context:  Context,
        ping:     WakeupPing,
        onSent:   (macIp: String, macPort: Int) -> Unit,
        onFailed: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        val macAddress = DeviceManager.getMacBleAddress(appContext)
        if (macAddress.isNullOrEmpty()) {
            onFailed("No Mac BLE address stored — pair first")
            return
        }

        val rawPingBytes = ping.toJsonBytes()
        val pingBytes = wrapEncryptedControlPayload(appContext, rawPingBytes) ?: run {
            if (DeviceManager.isPaired(appContext)) {
                onFailed("Missing encryption key for authenticated BLE control")
                return
            }
            rawPingBytes
        }

        scope.launch {
            // Prefer the persistent MacPushReceiver GATT channel for control pings
            // (eliminates dual-GATT contention that drops notifications & causes Settings timeouts).
            val canUsePersistent = ping.payloadType != "ip_probe" &&
                ping.payloadType != "tcp_ready" &&
                MacPushReceiver.isCurrentlySubscribed &&
                pingBytes.size <= MacPushReceiver.effectiveWritePayloadLimit
            if (canUsePersistent) {
                val ok = MacPushReceiver.writeControlPacket(pingBytes)
                if (ok) {
                    val cachedIp = DeviceManager.getMacLocalIp(appContext).orEmpty()
                    val cachedPort = DeviceManager.getMacLocalPort(appContext)
                    onSent(cachedIp, cachedPort)
                    return@launch
                }
            }

            gattSessionMutex.withLock {
                val completed = withTimeoutOrNull(GATT_SESSION_TIMEOUT_MS) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        val finished = AtomicBoolean(false)
                        continuation.invokeOnCancellation { finished.set(true) }

                        fun finish(callback: () -> Unit) {
                            if (!finished.compareAndSet(false, true)) return
                            try {
                                callback()
                            } finally {
                                if (continuation.isActive) continuation.resume(Unit)
                            }
                        }

                        connectReadThenWrite(
                            appContext,
                            macAddress,
                            pingBytes,
                            ping,
                            onSent = { ip, port -> finish { onSent(ip, port) } },
                            onFailed = { reason -> finish { onFailed(reason) } }
                        )
                    }
                }
                if (completed == null) {
                    val reason = "BLE GATT session timed out"
                    Log.w(TAG, "$reason payload=${ping.payloadType}")
                    onFailed(reason)
                }
                delay(100)
            }
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun connectReadThenWrite(
        context:    Context,
        address:    String,
        pingData:   ByteArray,
        ping:       WakeupPing,
        onSent:     (macIp: String, macPort: Int) -> Unit,
        onFailed:   (String) -> Unit
    ) {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter   = btManager?.adapter ?: run {
            onFailed("Bluetooth not available")
            return
        }

        if (!adapter.isEnabled) {
            onFailed("Bluetooth is disabled")
            return
        }

        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            onFailed("Invalid BLE address: $address")
            return
        }


        val gattClosed = AtomicBoolean(false)
        var safetyJob: kotlinx.coroutines.Job? = null
        fun closeGattOnce(g: BluetoothGatt?) {
            if (!gattClosed.compareAndSet(false, true)) return
            safetyJob?.cancel()
            try { g?.disconnect() } catch (_: Exception) {}
            try { g?.close() } catch (_: Exception) {}
        }

        val callback = object : BluetoothGattCallback() {
            private var ipReadDone = false
            private var writeAttempted = false
            private var resolvedMacIp: String = ""
            private var resolvedMacPort: Int = LocalSyncManager.TCP_PORT

            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        gatt.requestMtu(512)
                    } else {
                        gatt.discoverServices()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!writeAttempted) {
                        Log.w(TAG, "BLE disconnected before write; resolvedIp=$resolvedMacIp, port=$resolvedMacPort")
                        // Even if write wasn't confirmed, if we got the IP, partial success
                        if (resolvedMacIp.isNotEmpty()) {
                            onSent(resolvedMacIp, resolvedMacPort)
                        } else {
                            onFailed("BLE disconnected before wakeup write")
                        }
                    }
                    closeGattOnce(gatt)
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onFailed("BLE service discovery failed ($status)")
                    closeGattOnce(gatt)
                    return
                }

                val service = gatt.getService(SERVICE_UUID)
                if (service == null) {
                    onFailed("ClipSync BLE service not found on Mac")
                    closeGattOnce(gatt)
                    return
                }

                // Step 1: Read the DeviceName characteristic to get Mac's live IP
                val nameChar = service.getCharacteristic(DEVICE_NAME_CHAR_UUID)
                if (nameChar != null && !ipReadDone) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.readCharacteristic(nameChar)
                    } else {
                        @Suppress("DEPRECATION")
                        gatt.readCharacteristic(nameChar)
                    }
                } else {
                    // Fallback: skip read, write directly (will use cached IP)
                    Log.w(TAG, "DeviceName char not found; skipping IP read, going directly to write")
                    writeWakeupPing(gatt, service, pingData, resolvedMacIp, ::onFailed)
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (characteristic.uuid == DEVICE_NAME_CHAR_UUID) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        val json = characteristic.value?.toString(Charsets.UTF_8) ?: ""
                        val (ip, port) = parseIpAndPortFromJson(json)
                        resolvedMacIp = ip
                        resolvedMacPort = port
                        if (resolvedMacIp.isNotEmpty()) {
                            DeviceManager.saveMacLocalEndpoint(context, resolvedMacIp, resolvedMacPort)
                        } else {
                            DeviceManager.clearMacLocalEndpoint(context)
                        }
                    } else {
                        Log.w(TAG, "DeviceName read failed (status=$status); will use cached IP")
                        resolvedMacIp = DeviceManager.getMacLocalIp(context) ?: ""
                        resolvedMacPort = DeviceManager.getMacLocalPort(context)
                    }
                    ipReadDone = true

                    // Step 2: Now write the wakeup ping in the same connection
                    val service = gatt.getService(SERVICE_UUID)
                    if (service != null) {
                        writeWakeupPing(gatt, service, pingData, resolvedMacIp, ::onFailed)
                    } else {
                        onFailed("Service disappeared after IP read")
                        gatt.disconnect()
                    }
                }
            }

            // API 33+ version
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                if (characteristic.uuid == DEVICE_NAME_CHAR_UUID) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        val json = value.toString(Charsets.UTF_8)
                        val (ip, port) = parseIpAndPortFromJson(json)
                        resolvedMacIp = ip
                        resolvedMacPort = port
                        if (resolvedMacIp.isNotEmpty()) {
                            DeviceManager.saveMacLocalEndpoint(context, resolvedMacIp, resolvedMacPort)
                        } else {
                            DeviceManager.clearMacLocalEndpoint(context)
                        }
                    } else {
                        Log.w(TAG, "DeviceName read failed API33 (status=$status); using cached IP")
                        resolvedMacIp = DeviceManager.getMacLocalIp(context) ?: ""
                        resolvedMacPort = DeviceManager.getMacLocalPort(context)
                    }
                    ipReadDone = true

                    val service = gatt.getService(SERVICE_UUID)
                    if (service != null) {
                        writeWakeupPing(gatt, service, pingData, resolvedMacIp, ::onFailed)
                    } else {
                        onFailed("Service disappeared after IP read")
                        gatt.disconnect()
                    }
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    writeAttempted = true
                    onSent(resolvedMacIp, resolvedMacPort)
                } else {
                    onFailed("BLE write failed (status $status)")
                }
                closeGattOnce(gatt)
            }

            // Helper to keep both code paths DRY
            private fun onSent(ip: String, port: Int) = onSent.invoke(ip, port)
            private fun onFailed(msg: String) = onFailed.invoke(msg)
        }

        val gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, callback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
        } else {
            @Suppress("DEPRECATION")
            device.connectGatt(context, false, callback)
        }

        // Safety: close the GATT after 10 seconds if nothing happened (cancelled on normal close).
        safetyJob = scope.launch {
            delay(10_000)
            closeGattOnce(gatt)
        }
    }

    private fun writeWakeupPing(
        gatt:       BluetoothGatt,
        service:    android.bluetooth.BluetoothGattService,
        data:       ByteArray,
        macIp:      String,
        onFailed:   (String) -> Unit
    ) {
        val wakeupChar = service.getCharacteristic(WAKEUP_CHAR_UUID)
        if (wakeupChar == null) {
            onFailed("Wakeup characteristic not found on Mac")
            gatt.close()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(wakeupChar, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            wakeupChar.value = data
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(wakeupChar)
        }
    }

    /** Parse {"name":"...", "ip":"192.168.x.x", "port":8765} — returns the ip and port. */
    fun parseIpAndPortFromJson(jsonStr: String): Pair<String, Int> {
        return try {
            val json = JSONObject(jsonStr)
            supportsQueueBatch = json.optBoolean("queue_batch_v1", false)
            val ip = json.optString("ip", "")
            val port = json.optInt("port", LocalSyncManager.TCP_PORT)
            Pair(ip, port)
        } catch (_: Exception) {
            supportsQueueBatch = false
            // Legacy: plain text device name (no IP embedded) — return empty
            Log.w(TAG, "DeviceName char is not JSON (legacy Mac?): $jsonStr")
            Pair("", LocalSyncManager.TCP_PORT)
        }
    }
}
