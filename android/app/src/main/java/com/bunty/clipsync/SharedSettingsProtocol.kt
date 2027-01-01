package com.bunty.clipsync

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Wire-compatible Kotlin mirror of mac/ClipSync/SharedSettingsProtocol.swift.
// Pure JVM (uses Gson + java.util.Base64) so JUnit tests run without Robolectric.
object SharedSettingsProtocolConstants {
    const val OUTER_TYPE = "ss"
    const val OUTER_VERSION = 1
    const val SCHEMA_VERSION = 1
    const val LEASE_TTL_MS = 45_000L
    const val HEARTBEAT_INTERVAL_MS = 15_000L
    const val REQUEST_TIMEOUT_MS = 4_000L
    const val CHUNK_EXPIRY_MS = 5_000L
    const val MIN_WRITE_PAYLOAD_LIMIT = 120
    const val DEFAULT_WRITE_PAYLOAD_LIMIT = 180
}

enum class SettingsPeerRole(val wireValue: String) {
    MAC("mac"),
    ANDROID("android")
}

object SharedSettingsOps {
    const val SESSION_OPEN = "session_open"
    const val SESSION_GRANTED = "session_granted"
    const val SESSION_BUSY = "session_busy"
    const val SESSION_HEARTBEAT = "session_heartbeat"
    const val SESSION_RELEASE = "session_release"
    const val PEER_SYNC_REQ = "peer_sync_req"
    const val PEER_SYNC_RESP = "peer_sync_resp"
    const val UPDATE_REQ = "update_req"
    const val UPDATE_ACK = "update_ack"
    const val UPDATE_CONFLICT = "update_conflict"
    const val COMMIT_PUSH = "commit_push"
    const val COMMIT_ACK = "commit_ack"
    const val COMMIT_NACK = "commit_nack"
    const val SNAPSHOT_CHANGED = "snapshot_changed"
    const val SCHEMA_MISMATCH = "schema_mismatch"
    const val RESYNC_REQ = "resync_req"
}

// Compact wire snapshot of all pair-shared settings (sv = 1).
// Unknown JSON keys are ignored safely for forward compatibility.
data class SharedSettingsSnapshot(
    val rev: Long = 0L,
    val off: Boolean = false,       // fullOfflineMode
    val asc: Boolean = false,       // autoSendViaCloudDifferentNetworks
    val acd: Boolean = false,       // autoContinueViaCloudOnWifiDisconnect
    val fcs: Boolean = false,       // fallbackToCloudOnWifiStall
    val uf: String = UltraFastModePolicy.OFF.storageKey,
    val a2m: Boolean = true,        // syncAndroidToMac (Android KEY_SYNC_TO_MAC / Mac syncToMac)
    val m2a: Boolean = true,        // syncMacToAndroid (Android KEY_SYNC_FROM_MAC / Mac syncFromMac)
    val otp: Boolean = true         // syncOTPs
) {
    val ultraFastPolicy: UltraFastModePolicy
        get() = UltraFastModePolicy.fromStorageKey(uf)

    fun withUltraFastPolicy(policy: UltraFastModePolicy): SharedSettingsSnapshot =
        copy(uf = policy.storageKey)
}

// Explicit state machine for the pair-shared Settings session.
sealed interface SettingsSessionState {
    data object Unpaired : SettingsSessionState
    data class Disconnected(val reason: String) : SettingsSessionState
    data object Connecting : SettingsSessionState
    data object SyncingSnapshot : SettingsSessionState
    data class ReadyToEdit(val revision: Long, val lastSyncedAtMs: Long? = null) : SettingsSessionState
    data class Updating(val reqId: String, val revision: Long) : SettingsSessionState
    data class ReadOnlyPeerEditing(val peerName: String, val revision: Long) : SettingsSessionState
    data class ReadOnlySchemaMismatch(val peerVersion: Int) : SettingsSessionState
    data object Reconnecting : SettingsSessionState
    data class Error(val message: String, val canRetry: Boolean = true) : SettingsSessionState

    val canEditSharedSettings: Boolean
        get() = this is ReadyToEdit || this is Updating

    val isBusyUpdating: Boolean
        get() = this is Updating
}

data class SharedSettingsMessage(
    val sv: Int = SharedSettingsProtocolConstants.SCHEMA_VERSION,
    val op: String,
    val pid: String,
    val rid: String = UUID.randomUUID().toString(),
    val role: String = SettingsPeerRole.ANDROID.wireValue,
    val dev: String? = null,
    val ts: Long = System.currentTimeMillis(),
    val lid: String? = null,
    val ttlMs: Long? = null,
    val expRev: Long? = null,
    val newRev: Long? = null,
    val rev: Long? = null,
    val snap: SharedSettingsSnapshot? = null,
    val editing: Boolean? = null,
    val ownerRole: String? = null,
    val ownerName: String? = null,
    val reason: String? = null
)

data class SharedSettingsOuterFrame(
    val type: String,
    val v: Int,
    val id: String? = null,
    val i: Int? = null,
    val n: Int? = null,
    val p: String
)

sealed class SharedSettingsDecodeResult {
    data class Success(val message: SharedSettingsMessage) : SharedSettingsDecodeResult()
    data object InvalidHexKey : SharedSettingsDecodeResult()
    data object DecryptionFailed : SharedSettingsDecodeResult()
    data object PairingIdMismatch : SharedSettingsDecodeResult()
    data object InvalidJson : SharedSettingsDecodeResult()
}

object SharedSettingsCodec {
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length != 64 || clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    fun sealBase64(plaintext: ByteArray, hexKey: String): String {
        val keyBytes = hexToBytes(hexKey) ?: throw IllegalArgumentException("Invalid hex key")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        val nonce = cipher.iv // 12 bytes by default for AES/GCM
        val ciphertextWithTag = cipher.doFinal(plaintext)
        val combined = ByteArray(nonce.size + ciphertextWithTag.size)
        System.arraycopy(nonce, 0, combined, 0, nonce.size)
        System.arraycopy(ciphertextWithTag, 0, combined, nonce.size, ciphertextWithTag.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    fun openBase64(base64: String, hexKey: String): ByteArray? {
        val keyBytes = hexToBytes(hexKey) ?: return null
        val combined = try {
            Base64.getDecoder().decode(base64)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (combined.size <= 28) return null
        return try {
            val nonce = combined.copyOfRange(0, 12)
            val ciphertext = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            null
        }
    }

    fun encodeFrames(
        message: SharedSettingsMessage,
        hexKey: String,
        maxPacketBytes: Int = SharedSettingsProtocolConstants.DEFAULT_WRITE_PAYLOAD_LIMIT,
        transferIdHex: String? = null
    ): List<ByteArray> {
        val innerJson = gson.toJson(message).toByteArray(Charsets.UTF_8)
        val b64 = sealBase64(innerJson, hexKey)

        val single = SharedSettingsOuterFrame(
            type = SharedSettingsProtocolConstants.OUTER_TYPE,
            v = SharedSettingsProtocolConstants.OUTER_VERSION,
            p = b64
        )
        val singleBytes = gson.toJson(single).toByteArray(Charsets.UTF_8)
        if (singleBytes.size <= maxPacketBytes) {
            return listOf(singleBytes)
        }

        val id = transferIdHex ?: String.format("%08x", (System.nanoTime() xor message.rid.hashCode().toLong()).toInt())
        val overhead = 62
        val sliceSize = (maxPacketBytes - overhead).coerceAtLeast(24)
        val slices = b64.chunked(sliceSize)
        val total = slices.size
        return slices.mapIndexed { idx, slice ->
            val frame = SharedSettingsOuterFrame(
                type = SharedSettingsProtocolConstants.OUTER_TYPE,
                v = SharedSettingsProtocolConstants.OUTER_VERSION,
                id = id,
                i = idx,
                n = total,
                p = slice
            )
            gson.toJson(frame).toByteArray(Charsets.UTF_8)
        }
    }

    fun decodeMessage(
        base64: String,
        hexKey: String,
        expectedPairingId: String
    ): SharedSettingsDecodeResult {
        if (hexToBytes(hexKey) == null) return SharedSettingsDecodeResult.InvalidHexKey
        val plaintext = openBase64(base64, hexKey) ?: return SharedSettingsDecodeResult.DecryptionFailed
        val parsed = try {
            val obj = gson.fromJson(String(plaintext, Charsets.UTF_8), JsonObject::class.java)
            if (obj == null || !obj.has("op") || !obj.has("pid")) {
                return SharedSettingsDecodeResult.InvalidJson
            }
            gson.fromJson(obj, SharedSettingsMessage::class.java)
        } catch (_: Exception) {
            return SharedSettingsDecodeResult.InvalidJson
        } ?: return SharedSettingsDecodeResult.InvalidJson

        if (parsed.pid != expectedPairingId) {
            return SharedSettingsDecodeResult.PairingIdMismatch
        }
        return SharedSettingsDecodeResult.Success(parsed)
    }
}

class SharedSettingsReassembler {
    private data class ChunkBuffer(
        val total: Int,
        val parts: MutableMap<Int, String> = mutableMapOf(),
        val createdAtMs: Long
    )

    private val gson = Gson()
    private val buffers = ConcurrentHashMap<String, ChunkBuffer>()

    @Synchronized
    fun ingest(frameBytes: ByteArray, nowMs: Long = System.currentTimeMillis()): String? {
        sweepExpired(nowMs)
        val frame = try {
            gson.fromJson(String(frameBytes, Charsets.UTF_8), SharedSettingsOuterFrame::class.java)
        } catch (_: Exception) {
            return null
        } ?: return null

        if (frame.type != SharedSettingsProtocolConstants.OUTER_TYPE ||
            frame.v != SharedSettingsProtocolConstants.OUTER_VERSION
        ) {
            return null
        }

        val id = frame.id
        val idx = frame.i
        val total = frame.n
        if (id == null || idx == null || total == null) {
            return frame.p
        }
        if (total !in 1..64 || idx !in 0 until total) return null

        val buffer = buffers.getOrPut(id) { ChunkBuffer(total = total, createdAtMs = nowMs) }
        if (buffer.total != total) {
            buffers.remove(id)
            return null
        }
        buffer.parts[idx] = frame.p
        if (buffer.parts.size == total) {
            buffers.remove(id)
            val sb = StringBuilder()
            for (partIndex in 0 until total) {
                val slice = buffer.parts[partIndex] ?: return null
                sb.append(slice)
            }
            return sb.toString()
        }
        return null
    }

    @Synchronized
    fun sweepExpired(nowMs: Long = System.currentTimeMillis()) {
        val it = buffers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value.createdAtMs > SharedSettingsProtocolConstants.CHUNK_EXPIRY_MS) {
                it.remove()
            }
        }
    }

    @Synchronized
    fun reset() {
        buffers.clear()
    }
}
