package com.bunty.clipsync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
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
import java.security.KeyPair
import java.util.UUID

/**
 * Manages the GATT pairing session with the Mac after BLE discovery.
 *
 * Performs an ephemeral P-256 ECDH key agreement + HKDF-SHA256 + 6-digit SAS
 * verification code + HMAC mutual confirmation over the existing ClipSync BLE service.
 */
object BLEConnector {

    private const val TAG = "BLEConnector"
    private val WAKEUP_CHAR_UUID: UUID = UUID.fromString("C11C5AC2-0001-1000-8000-00805F9B34FB")
    private val SEND_REQUEST_CHAR_UUID: UUID = UUID.fromString("C11C5AC3-0001-1000-8000-00805F9B34FB")
    private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    private const val FINALIZATION_TIMEOUT_MS = 15_000L

    sealed class ConnectionState {
        object Idle : ConnectionState()
        object Connecting : ConnectionState()
        data class AwaitingConfirmation(
            val macName: String,
            val sasCode: String,
            val macSyncMode: String,
            val modeMismatch: Boolean,
            val localConfirmed: Boolean,
            val remoteConfirmed: Boolean
        ) : ConnectionState()
        object Finalizing : ConnectionState()
        data class Paired(
            val macName: String,
            val pairingId: String,
            val syncMode: String
        ) : ConnectionState()
        data class Failed(val reason: String) : ConnectionState()
    }

    private data class ActiveOffer(
        val sid: String,
        val pairingId: String,
        val macDeviceId: String,
        val macDeviceName: String,
        val region: String,
        val syncMode: String,
        val modeMismatch: Boolean,
        val derivedKeys: BlePairingDerivedKeys,
        var localConfirmRequested: Boolean = false,
        var localConfirmSent: Boolean = false,
        var remoteConfirmed: Boolean = false,
        var isFinalizing: Boolean = false
    )

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val writeMutex = Mutex()
    private val reassembler = BlePairingChunkReassembler()

    @Volatile
    private var activeGeneration: Long = 0L
    private var gatt: BluetoothGatt? = null
    private var wakeupChar: BluetoothGattCharacteristic? = null
    private var appContext: Context? = null
    private var macBleAddress: String? = null
    private var negotiatedMtu: Int = 23
    private var servicesDiscoveryStarted = false
    private var serviceDiscoveryRetries = 0

    private var timeoutJob: Job? = null
    private var mtuFallbackJob: Job? = null
    private var finalizationTimeoutJob: Job? = null
    private var pendingWriteDeferred: CompletableDeferred<Boolean>? = null

    private var sessionId: String? = null
    private var completedSid: String? = null
    private var ephemeralKeyPair: KeyPair? = null
    private var androidPubB64: String? = null
    private var activeOffer: ActiveOffer? = null

    private fun logEvent(
        event: String,
        sid: String? = sessionId ?: activeOffer?.sid,
        ok: Boolean = true,
        error: String? = null
    ) {
        val stateLabel = when (val s = _state.value) {
            ConnectionState.Idle -> "Idle"
            ConnectionState.Connecting -> "Connecting"
            is ConnectionState.AwaitingConfirmation ->
                "AwaitingConfirmation(local=${s.localConfirmed},remote=${s.remoteConfirmed})"
            ConnectionState.Finalizing -> "Finalizing"
            is ConnectionState.Paired -> "Paired(${s.syncMode})"
            is ConnectionState.Failed -> "Failed(${s.reason})"
        }
        val line = BlePairingLog.format(
            event = event,
            sid = sid,
            state = stateLabel,
            ok = ok,
            error = error
        )
        if (ok) Log.i(TAG, line) else Log.e(TAG, line)
    }

    @SuppressLint("MissingPermission")
    fun connect(context: Context, address: String) {
        if (_state.value is ConnectionState.Connecting ||
            _state.value is ConnectionState.AwaitingConfirmation ||
            _state.value is ConnectionState.Finalizing
        ) {
            return
        }

        val gen = ++activeGeneration
        timeoutJob?.cancel()
        mtuFallbackJob?.cancel()
        finalizationTimeoutJob?.cancel()
        pendingWriteDeferred?.complete(false)
        pendingWriteDeferred = null
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Cleanup of prior GATT before connect failed: ${e.message}")
        }

        gatt = null
        wakeupChar = null
        val safeAppContext = context.applicationContext
        appContext = safeAppContext
        macBleAddress = address
        negotiatedMtu = 23
        servicesDiscoveryStarted = false
        serviceDiscoveryRetries = 0
        reassembler.reset()
        activeOffer = null
        sessionId = null
        completedSid = null
        ephemeralKeyPair = null
        androidPubB64 = null
        _state.value = ConnectionState.Connecting
        startTimeout(15_000L, "Timeout — is the Mac nearby and awake?", sendRejectOnTimeout = false)

        // Wait for Xiaomi/HyperOS/Samsung BT stacks to finish releasing BLEScanner's temp GATT.
        scope.launch {
            delay(700)
            if (gen != activeGeneration) return@launch

            val bluetoothManager = safeAppContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bluetoothManager?.adapter ?: run {
                fail("Bluetooth not available")
                return@launch
            }

            val device = try {
                adapter.getRemoteDevice(address)
            } catch (e: IllegalArgumentException) {
                fail("Invalid device address: ${e.message}")
                return@launch
            }

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    scope.launch {
                        if (gen != activeGeneration) {
                            try { g.close() } catch (_: Exception) {}
                            return@launch
                        }
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            if (status != BluetoothGatt.GATT_SUCCESS) {
                                logEvent(
                                    "PAIRING_BLE_CONNECTED",
                                    ok = false,
                                    error = "GATT connect status=$status"
                                )
                                fail("Bluetooth connection failed (status $status)")
                                return@launch
                            }
                            logEvent("PAIRING_BLE_CONNECTED", ok = true)
                            val mtuRequested = try {
                                g.requestMtu(517)
                            } catch (e: Exception) {
                                logEvent(
                                    "PAIRING_MTU_REQUEST",
                                    ok = false,
                                    error = "requestMtu threw: ${e.message}"
                                )
                                false
                            }
                            if (!mtuRequested) {
                                startServiceDiscoveryOnce(g, gen)
                            } else {
                                mtuFallbackJob?.cancel()
                                mtuFallbackJob = scope.launch {
                                    delay(2_500L)
                                    if (gen == activeGeneration && !servicesDiscoveryStarted) {
                                        logEvent(
                                            "PAIRING_MTU_FALLBACK",
                                            ok = false,
                                            error = "onMtuChanged timed out; discovering services with mtu=$negotiatedMtu"
                                        )
                                        startServiceDiscoveryOnce(g, gen)
                                    }
                                }
                            }
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            val current = _state.value
                            if (current is ConnectionState.Connecting || current is ConnectionState.AwaitingConfirmation) {
                                logEvent(
                                    "PAIRING_BLE_DISCONNECTED",
                                    ok = false,
                                    error = "GATT disconnected status=$status"
                                )
                                fail("Disconnected before pairing finished")
                            }
                        }
                    }
                }

                override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                    scope.launch {
                        if (gen != activeGeneration) return@launch
                        mtuFallbackJob?.cancel()
                        if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                            negotiatedMtu = mtu
                            logEvent("PAIRING_MTU_NEGOTIATED", ok = true, error = "mtu=$mtu")
                        } else {
                            logEvent(
                                "PAIRING_MTU_NEGOTIATED",
                                ok = false,
                                error = "status=$status mtu=$mtu"
                            )
                        }
                        startServiceDiscoveryOnce(g, gen)
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    scope.launch {
                        if (gen != activeGeneration) return@launch
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            logEvent("PAIRING_GATT_READY", ok = false, error = "status=$status")
                            fail("Service discovery failed (status $status)")
                            return@launch
                        }

                        val service = g.getService(BLEScanner.SERVICE_UUID)
                        if (service == null) {
                            if (serviceDiscoveryRetries < 1) {
                                serviceDiscoveryRetries++
                                delay(600)
                                if (gen == activeGeneration) {
                                    g.discoverServices()
                                }
                                return@launch
                            }
                            logEvent("PAIRING_GATT_READY", ok = false, error = "ClipSync service missing")
                            fail("ClipSync service not found on this device")
                            return@launch
                        }

                        val wChar = service.getCharacteristic(WAKEUP_CHAR_UUID)
                        val notifyChar = service.getCharacteristic(SEND_REQUEST_CHAR_UUID)
                        if (wChar == null || notifyChar == null) {
                            logEvent("PAIRING_GATT_READY", ok = false, error = "Required characteristics missing")
                            fail("ClipSync pairing characteristics missing")
                            return@launch
                        }

                        wakeupChar = wChar
                        logEvent("PAIRING_GATT_READY", ok = true, error = "mtu=$negotiatedMtu")
                        g.setCharacteristicNotification(notifyChar, true)
                        val descriptor = notifyChar.getDescriptor(CCCD_UUID)
                        if (descriptor == null) {
                            logEvent("PAIRING_NOTIFICATIONS_ENABLED", ok = false, error = "CCCD missing")
                            fail("Notification descriptor missing")
                            return@launch
                        }

                        val wrote = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0
                        } else {
                            @Suppress("DEPRECATION")
                            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            g.writeDescriptor(descriptor)
                        }
                        if (!wrote) {
                            logEvent("PAIRING_NOTIFICATIONS_ENABLED", ok = false, error = "writeDescriptor returned false")
                            fail("Could not enable pairing notifications")
                        }
                    }
                }

                override fun onDescriptorWrite(
                    g: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int
                ) {
                    scope.launch {
                        if (gen != activeGeneration) return@launch
                        if (descriptor.uuid != CCCD_UUID) return@launch
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            logEvent("PAIRING_NOTIFICATIONS_ENABLED", ok = false, error = "CCCD status=$status")
                            fail("Pairing subscription failed (status $status)")
                            return@launch
                        }
                        logEvent("PAIRING_NOTIFICATIONS_ENABLED", ok = true)
                        sendHelloPacket(gen)
                    }
                }

                override fun onCharacteristicWrite(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (characteristic.uuid != WAKEUP_CHAR_UUID) return
                    val success = (status == BluetoothGatt.GATT_SUCCESS)
                    scope.launch {
                        if (gen == activeGeneration) {
                            pendingWriteDeferred?.complete(success)
                        }
                    }
                }

                @Deprecated("Deprecated in Java — required for API < 33")
                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    if (characteristic.uuid != SEND_REQUEST_CHAR_UUID) return
                    @Suppress("DEPRECATION")
                    val bytes = characteristic.value?.copyOf() ?: return
                    handleIncomingBytes(bytes, gen)
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    if (characteristic.uuid != SEND_REQUEST_CHAR_UUID) return
                    handleIncomingBytes(value.copyOf(), gen)
                }
            }

            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(safeAppContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(safeAppContext, false, callback)
            }
            if (gatt == null) {
                fail("Could not open Bluetooth GATT connection")
            }
        }
    }

    fun confirmPairing() {
        val offer = activeOffer ?: run {
            logEvent("PAIRING_SAS_CONFIRMED_LOCAL", ok = false, error = "No active offer")
            return
        }
        if (offer.localConfirmRequested || offer.isFinalizing) return

        val gen = activeGeneration
        offer.localConfirmRequested = true
        logEvent("PAIRING_SAS_CONFIRMED_LOCAL", sid = offer.sid, ok = true)

        _state.value = ConnectionState.AwaitingConfirmation(
            macName = offer.macDeviceName,
            sasCode = offer.derivedKeys.formattedSasCode,
            macSyncMode = offer.syncMode,
            modeMismatch = offer.modeMismatch,
            localConfirmed = true,
            remoteConfirmed = offer.remoteConfirmed
        )

        val tag = BlePairingProtocol.computeAndroidConfirmTag(
            confirmKey = offer.derivedKeys.confirmKey,
            sid = offer.sid
        )

        val confirmJson = JSONObject().apply {
            put("t", BlePairingProtocolConstants.PACKET_TYPE)
            put("op", "confirm")
            put("sid", offer.sid)
            put("mac", tag)
        }

        scope.launch {
            val sent = sendPacket(confirmJson)
            if (gen != activeGeneration) return@launch
            if (!sent) {
                logEvent("PAIRING_HMAC_SENT", sid = offer.sid, ok = false, error = "BLE write failed")
                fail("Couldn't send confirmation over Bluetooth.")
                return@launch
            }
            offer.localConfirmSent = true
            logEvent("PAIRING_HMAC_SENT", sid = offer.sid, ok = true)
            if (offer.remoteConfirmed && !offer.isFinalizing) {
                finalizePairing(offer)
            }
        }
    }

    fun cancelPairing() {
        val offer = activeOffer
        val gen = activeGeneration
        if (offer != null) {
            val rejectJson = JSONObject().apply {
                put("t", BlePairingProtocolConstants.PACKET_TYPE)
                put("op", "reject")
                put("sid", offer.sid)
                put("reason", "Cancelled on Android")
            }
            scope.launch {
                sendPacket(rejectJson)
                delay(150)
                if (gen == activeGeneration) {
                    reset()
                }
            }
        } else {
            reset()
        }
    }

    @SuppressLint("MissingPermission")
    fun reset() {
        activeGeneration++
        timeoutJob?.cancel()
        mtuFallbackJob?.cancel()
        finalizationTimeoutJob?.cancel()
        pendingWriteDeferred?.complete(false)
        pendingWriteDeferred = null
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing GATT during reset: ${e.message}")
        }
        gatt = null
        wakeupChar = null
        activeOffer = null
        sessionId = null
        completedSid = null
        ephemeralKeyPair = null
        androidPubB64 = null
        reassembler.reset()
        _state.value = ConnectionState.Idle
    }

    // ── Handshake Internals ────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun startServiceDiscoveryOnce(g: BluetoothGatt, gen: Long) {
        if (gen != activeGeneration || servicesDiscoveryStarted) return
        servicesDiscoveryStarted = true
        val started = g.discoverServices()
        if (!started) {
            fail("Could not start Bluetooth service discovery")
        }
    }

    private fun sendHelloPacket(gen: Long) {
        val ctx = appContext ?: run {
            fail("Missing context")
            return
        }

        val sid = BlePairingProtocol.generateSessionIdHex()
        val kp = BlePairingProtocol.generateKeyPair()
        val pubB64 = BlePairingProtocol.exportPublicKeyBase64(kp.public)

        sessionId = sid
        ephemeralKeyPair = kp
        androidPubB64 = pubB64

        val hello = JSONObject().apply {
            put("t", BlePairingProtocolConstants.PACKET_TYPE)
            put("op", "hello")
            put("sid", sid)
            put("apub", pubB64)
            put("aname", DeviceManager.getAndroidDeviceName(ctx))
            put("aid", DeviceManager.getDeviceId(ctx))
            put("mode", DeviceManager.getSyncMode(ctx))
        }

        scope.launch {
            val ok = sendPacket(hello)
            if (gen != activeGeneration) return@launch
            if (!ok) {
                logEvent("PAIRING_PUBLIC_KEY_SENT", sid = sid, ok = false, error = "BLE write failed")
                fail("Failed to send pairing hello over Bluetooth")
            } else {
                logEvent("PAIRING_PUBLIC_KEY_SENT", sid = sid, ok = true)
            }
        }
    }

    private fun handleIncomingBytes(bytes: ByteArray, gen: Long) {
        scope.launch {
            if (gen != activeGeneration) return@launch
            val assembled = reassembler.ingest(bytes) ?: run {
                val rawStr = String(bytes, Charsets.UTF_8)
                val maybeBpUnchunked = runCatching { JSONObject(rawStr) }.getOrNull()
                if (maybeBpUnchunked != null &&
                    maybeBpUnchunked.optString("t") == BlePairingProtocolConstants.PACKET_TYPE &&
                    maybeBpUnchunked.optInt("c", 0) != 1
                ) {
                    logEvent("PAIRING_PACKET_REASSEMBLY_FAILED", ok = false, error = "Unchunked packet rejected")
                }
                return@launch
            }
            val json = try {
                JSONObject(String(assembled, Charsets.UTF_8))
            } catch (e: Exception) {
                logEvent("PAIRING_PACKET_REASSEMBLY_FAILED", ok = false, error = "Malformed JSON: ${e.message}")
                return@launch
            }

            when (json.optString("op")) {
                "offer" -> handleOffer(json)
                "confirm" -> handleConfirm(json)
                "reject" -> handleReject(json)
                else -> logEvent("PAIRING_INVALID_OP", ok = false, error = "Unknown op '${json.optString("op")}'")
            }
        }
    }

    private fun handleOffer(json: JSONObject) {
        val expectedSid = sessionId ?: return
        val kp = ephemeralKeyPair ?: return
        val aPubB64 = androidPubB64 ?: return
        val ctx = appContext ?: return

        val incomingSid = json.optString("sid")
        if (incomingSid != expectedSid) {
            logEvent("PAIRING_INVALID_SESSION", sid = incomingSid, ok = false, error = "Offer sid mismatch")
            return
        }
        if (activeOffer?.sid == expectedSid) {
            logEvent("PAIRING_PUBLIC_KEY_RECEIVED", sid = expectedSid, ok = true, error = "Ignored duplicate offer")
            return
        }

        val macPubB64 = json.optString("mpub", "")
        val nonceB64 = json.optString("nonce", "")
        val macDeviceId = json.optString("mid", "")
        val macDeviceName = json.optString("mname", "Mac").ifBlank { "Mac" }
        val pairingId = json.optString("pid", "")
        val region = json.optString("reg", "IN").ifBlank { "IN" }
        val macSyncMode = if (json.optString("mode") == "local") "local" else "hybrid"

        val macPubKey = BlePairingProtocol.importPublicKey(macPubB64)
        if (macPubKey == null || nonceB64.isEmpty() || macDeviceId.isEmpty() || pairingId.isEmpty()) {
            logEvent("PAIRING_PUBLIC_KEY_RECEIVED", sid = expectedSid, ok = false, error = "Invalid offer fields")
            fail("Invalid pairing offer from Mac")
            return
        }

        logEvent("PAIRING_PUBLIC_KEY_RECEIVED", sid = expectedSid, ok = true)

        val sharedSecret = BlePairingProtocol.computeSharedSecret(kp.private, macPubKey) ?: run {
            logEvent("PAIRING_KEYS_DERIVED", sid = expectedSid, ok = false, error = "ECDH failed")
            fail("Failed to derive pairing key")
            return
        }

        val derived = BlePairingProtocol.deriveSessionKeys(
            sharedSecret = sharedSecret,
            macPubB64 = macPubB64,
            androidPubB64 = aPubB64,
            nonceB64 = nonceB64,
            sid = expectedSid,
            pairingId = pairingId,
            macDeviceId = macDeviceId,
            region = region,
            syncMode = macSyncMode
        )
        logEvent("PAIRING_KEYS_DERIVED", sid = expectedSid, ok = true)

        val localSyncMode = DeviceManager.getSyncMode(ctx)
        val mismatch = localSyncMode != macSyncMode

        val offer = ActiveOffer(
            sid = expectedSid,
            pairingId = pairingId,
            macDeviceId = macDeviceId,
            macDeviceName = macDeviceName,
            region = region,
            syncMode = macSyncMode,
            modeMismatch = mismatch,
            derivedKeys = derived
        )
        activeOffer = offer
        startTimeout(
            BlePairingProtocolConstants.CONFIRMATION_TIMEOUT_MS,
            "Confirmation timed out. Please try again.",
            sendRejectOnTimeout = true
        )

        _state.value = ConnectionState.AwaitingConfirmation(
            macName = macDeviceName,
            sasCode = derived.formattedSasCode,
            macSyncMode = macSyncMode,
            modeMismatch = mismatch,
            localConfirmed = false,
            remoteConfirmed = false
        )
    }

    private fun handleConfirm(json: JSONObject) {
        val incomingSid = json.optString("sid")
        if (incomingSid == completedSid) {
            logEvent("PAIRING_HMAC_RECEIVED", sid = incomingSid, ok = true, error = "Ignored duplicate confirm")
            return
        }
        val offer = activeOffer ?: return
        if (incomingSid != offer.sid) {
            logEvent("PAIRING_INVALID_SESSION", sid = incomingSid, ok = false, error = "Confirm sid mismatch")
            return
        }

        logEvent("PAIRING_HMAC_RECEIVED", sid = offer.sid, ok = true)
        val incomingMac = json.optString("mac", "")
        val expectedMac = BlePairingProtocol.computeMacConfirmTag(
            confirmKey = offer.derivedKeys.confirmKey,
            sid = offer.sid
        )

        if (!BlePairingProtocol.constantTimeEquals(incomingMac, expectedMac)) {
            logEvent("PAIRING_HMAC_VERIFIED", sid = offer.sid, ok = false, error = "Remote HMAC mismatch")
            val rejectJson = JSONObject().apply {
                put("t", BlePairingProtocolConstants.PACKET_TYPE)
                put("op", "reject")
                put("sid", offer.sid)
                put("reason", "Verification mismatch")
            }
            val gen = activeGeneration
            scope.launch {
                sendPacket(rejectJson)
                delay(120)
                if (gen == activeGeneration) {
                    fail("Verification failed — please try again.")
                }
            }
            return
        }

        logEvent("PAIRING_HMAC_VERIFIED", sid = offer.sid, ok = true)
        if (offer.remoteConfirmed || offer.isFinalizing) return

        offer.remoteConfirmed = true
        if (offer.localConfirmSent) {
            finalizePairing(offer)
        } else {
            _state.value = ConnectionState.AwaitingConfirmation(
                macName = offer.macDeviceName,
                sasCode = offer.derivedKeys.formattedSasCode,
                macSyncMode = offer.syncMode,
                modeMismatch = offer.modeMismatch,
                localConfirmed = offer.localConfirmRequested,
                remoteConfirmed = true
            )
        }
    }

    private fun handleReject(json: JSONObject) {
        val offer = activeOffer ?: return
        if (json.optString("sid") != offer.sid) {
            logEvent("PAIRING_INVALID_SESSION", sid = json.optString("sid"), ok = false, error = "Reject sid mismatch")
            return
        }
        val reason = json.optString("reason", "Pairing cancelled on Mac")
        logEvent("PAIRING_REMOTE_REJECTED", sid = offer.sid, ok = false, error = reason)
        fail(reason)
    }

    @SuppressLint("MissingPermission")
    private fun finalizePairing(offer: ActiveOffer) {
        if (offer.isFinalizing ||
            _state.value is ConnectionState.Finalizing ||
            _state.value is ConnectionState.Paired
        ) {
            return
        }
        offer.isFinalizing = true
        completedSid = offer.sid
        val gen = activeGeneration

        logEvent("PAIRING_FINALIZATION_STARTED", sid = offer.sid, ok = true)
        timeoutJob?.cancel()
        mtuFallbackJob?.cancel()
        _state.value = ConnectionState.Finalizing

        val ctx = appContext ?: run {
            fail("Missing context")
            return
        }

        macBleAddress?.let { DeviceManager.saveMacBleAddress(ctx, it) }
        DeviceManager.saveEncryptionKey(ctx, offer.derivedKeys.aesKeyHex)
        DeviceManager.setSyncMode(ctx, offer.syncMode)
        DeviceManager.setTargetRegion(ctx, offer.region)
        DeviceManager.initializedRegion = offer.region.uppercase()

        activeOffer = null
        sessionId = null
        ephemeralKeyPair = null
        androidPubB64 = null
        reassembler.reset()

        scope.launch {
            // Let Mac process our final confirm write cleanly before tearing down temporary GATT.
            delay(400)
            if (gen != activeGeneration) return@launch

            try {
                gatt?.disconnect()
                gatt?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Non-fatal error closing pairing GATT: ${e.message}")
            }
            gatt = null
            wakeupChar = null

            if (offer.syncMode == "local") {
                DeviceManager.savePairing(
                    context = ctx,
                    pairingId = offer.pairingId,
                    macDeviceId = offer.macDeviceId,
                    macDeviceName = offer.macDeviceName
                )
                _state.value = ConnectionState.Paired(
                    macName = offer.macDeviceName,
                    pairingId = offer.pairingId,
                    syncMode = offer.syncMode
                )
                logEvent("PAIRING_COMPLETED", sid = offer.sid, ok = true)
            } else {
                finalizationTimeoutJob?.cancel()
                finalizationTimeoutJob = scope.launch {
                    delay(FINALIZATION_TIMEOUT_MS)
                    if (gen == activeGeneration && _state.value is ConnectionState.Finalizing) {
                        logEvent(
                            "PAIRING_PERSISTENCE_FAILED",
                            sid = offer.sid,
                            ok = false,
                            error = "Firestore pairing write timed out"
                        )
                        fail("Cloud pairing timed out. Check your internet connection and try again.")
                    }
                }

                FirestoreManager.createPairingWithId(
                    context = ctx,
                    pairingId = offer.pairingId,
                    macDeviceId = offer.macDeviceId,
                    macDeviceName = offer.macDeviceName,
                    secretHex = offer.derivedKeys.aesKeyHex,
                    onSuccess = { savedId ->
                        scope.launch {
                            if (gen != activeGeneration) return@launch
                            finalizationTimeoutJob?.cancel()
                            if (_state.value !is ConnectionState.Finalizing) return@launch
                            _state.value = ConnectionState.Paired(
                                macName = offer.macDeviceName,
                                pairingId = savedId,
                                syncMode = offer.syncMode
                            )
                            logEvent("PAIRING_COMPLETED", sid = offer.sid, ok = true)
                        }
                    },
                    onFailure = { e ->
                        scope.launch {
                            if (gen != activeGeneration) return@launch
                            finalizationTimeoutJob?.cancel()
                            if (_state.value !is ConnectionState.Finalizing) return@launch
                            fail("Cloud pairing failed: ${e.message ?: "Unable to save pairing"}")
                        }
                    }
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendPacket(json: JSONObject): Boolean = writeMutex.withLock {
        val g = gatt ?: return@withLock false
        val char = wakeupChar ?: return@withLock false
        val raw = json.toString().toByteArray(Charsets.UTF_8)
        val maxPayload = (negotiatedMtu - 3).coerceAtLeast(BlePairingProtocolConstants.MIN_PAYLOAD_BYTES)
        val frames = BlePairingProtocol.chunkPayload(raw, maxPayload)

        for (frame in frames) {
            val deferred = CompletableDeferred<Boolean>()
            pendingWriteDeferred = deferred

            val started = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(char, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
                } else {
                    @Suppress("DEPRECATION")
                    char.value = frame
                    @Suppress("DEPRECATION")
                    char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(char)
                }
            } catch (e: Exception) {
                Log.e(TAG, "writeCharacteristic threw: ${e.message}", e)
                false
            }
            if (!started) {
                pendingWriteDeferred = null
                return@withLock false
            }

            val ok = withTimeoutOrNull(5_000L) { deferred.await() } ?: false
            pendingWriteDeferred = null
            if (!ok) return@withLock false
        }
        true
    }

    private fun startTimeout(ms: Long, reason: String, sendRejectOnTimeout: Boolean) {
        val gen = activeGeneration
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(ms)
            if (gen != activeGeneration) return@launch
            val current = _state.value
            if (current is ConnectionState.Connecting || current is ConnectionState.AwaitingConfirmation) {
                val sid = activeOffer?.sid ?: sessionId
                logEvent("PAIRING_CONFIRMATION_TIMEOUT", sid = sid, ok = false, error = reason)
                if (sendRejectOnTimeout && sid != null) {
                    sendPacket(
                        JSONObject().apply {
                            put("t", BlePairingProtocolConstants.PACKET_TYPE)
                            put("op", "reject")
                            put("sid", sid)
                            put("reason", "Confirmation timed out")
                        }
                    )
                }
                if (gen == activeGeneration) {
                    fail(reason)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun fail(reason: String) {
        val sid = activeOffer?.sid ?: sessionId
        activeGeneration++
        timeoutJob?.cancel()
        mtuFallbackJob?.cancel()
        finalizationTimeoutJob?.cancel()
        pendingWriteDeferred?.complete(false)
        pendingWriteDeferred = null
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing GATT during fail: ${e.message}")
        }
        gatt = null
        wakeupChar = null
        activeOffer = null
        sessionId = null
        ephemeralKeyPair = null
        androidPubB64 = null
        reassembler.reset()
        _state.value = ConnectionState.Failed(reason)
        logEvent("PAIRING_FAILED", sid = sid, ok = false, error = reason)
    }
}
