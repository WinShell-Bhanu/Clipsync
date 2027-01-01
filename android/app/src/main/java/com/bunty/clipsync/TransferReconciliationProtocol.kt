package com.bunty.clipsync

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM BLE transfer-state reconciliation wire protocol ("tr" v1).
 * Symmetric with mac/ClipSync/TransferReconciliationProtocol.swift.
 *
 * Outer frame:
 *   {"t":"tr","v":1,"id":"<8-hex>","i":0,"n":1,"p":"<base64 slice>"}
 * Encrypted payload:
 *   iv(12) || ciphertext || tag(16) using AES-256-GCM with AAD "clipsync-ble-recon-v1|<pairingId>".
 */
object TransferReconciliationProtocolConstants {
    const val FRAME_TYPE = "tr"
    const val PROTOCOL_VERSION = 1
    const val MAX_CHUNKS = 32
    const val REASSEMBLY_TTL_MS = 5_000L
    const val OUTER_OVERHEAD_BYTES = 64
    const val MIN_SLICE_BYTES = 16
    const val AAD_PREFIX = "clipsync-ble-recon-v1|"

    // Transfer states ordered by absorbing precedence (higher wins on terminal / equal version).
    const val STATE_ACTIVE = "active"
    const val STATE_CLOUD = "cloud"
    const val STATE_PAUSED_NET = "paused_net"
    const val STATE_PAUSED_USER = "paused_user"
    const val STATE_COMPLETED = "completed"
    const val STATE_CANCELLED = "cancelled"

    const val OP_STATE_SYNC_REQ = "state_sync_req"
    const val OP_STATE_SYNC_RESP = "state_sync_resp"
    const val OP_TRANSFER_EVENT = "transfer_event"
    const val OP_TRANSFER_EVENT_ACK = "transfer_event_ack"

    const val EVENT_CANCEL = "cancel"
    const val EVENT_PAUSE_USER = "pause_user"
    const val EVENT_RESUME_USER = "resume_user"
    const val EVENT_COMPLETE = "complete"
}

data class TransferReconciliationAuthState(
    val transferId: String = "",
    val direction: String = "send",
    val state: String = TransferReconciliationProtocolConstants.STATE_ACTIVE,
    val stateVersion: Long = 0L,
    val durableOffset: Long = 0L,
    val totalSize: Long = 0L,
    val progress: Double = 0.0,
    val fileName: String = ""
) {
    fun isTerminal(): Boolean =
        state == TransferReconciliationProtocolConstants.STATE_CANCELLED ||
            state == TransferReconciliationProtocolConstants.STATE_COMPLETED
}

data class TransferReconciliationMessage(
    val op: String = "",
    val rid: String = "",
    val sessionId: String = "",
    val event: String? = null,
    val reason: String? = null,
    val transferIds: List<String>? = null,
    val transfers: List<TransferReconciliationAuthState>? = null,
    val knownCancelledIds: List<String>? = null,
    val transfer: TransferReconciliationAuthState? = null,
    val transferId: String? = null,
    val stateVersion: Long? = null,
    val tsMs: Long = System.currentTimeMillis()
)

data class TransferReconciliationOuterFrame(
    val t: String = TransferReconciliationProtocolConstants.FRAME_TYPE,
    val v: Int = TransferReconciliationProtocolConstants.PROTOCOL_VERSION,
    val id: String = "",
    val i: Int = 0,
    val n: Int = 1,
    val p: String = ""
)

enum class ReconciliationDecision {
    APPLY_INCOMING,
    KEEP_LOCAL
}

object TransferReconciliationCodec {
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val random = SecureRandom()

    fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length != 64) return null
        return runCatching {
            ByteArray(32) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    fun aadFor(pairingId: String): ByteArray =
        "${TransferReconciliationProtocolConstants.AAD_PREFIX}$pairingId".toByteArray(Charsets.UTF_8)

    fun encrypt(plaintext: ByteArray, keyBytes: ByteArray, pairingId: String): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aadFor(pairingId))
        val ctAndTag = cipher.doFinal(plaintext)
        return ByteArray(iv.size + ctAndTag.size).also { out ->
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ctAndTag, 0, out, iv.size, ctAndTag.size)
        }
    }

    fun decrypt(sealed: ByteArray, keyBytes: ByteArray, pairingId: String): ByteArray? {
        if (sealed.size < 12 + 16) return null
        return runCatching {
            val iv = sealed.copyOfRange(0, 12)
            val ctAndTag = sealed.copyOfRange(12, sealed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aadFor(pairingId))
            cipher.doFinal(ctAndTag)
        }.getOrNull()
    }

    fun encodeFrames(
        message: TransferReconciliationMessage,
        keyHex: String,
        pairingId: String,
        maxPacketBytes: Int
    ): List<ByteArray>? {
        val key = hexToBytes(keyHex) ?: return null
        val innerJson = gson.toJson(message).toByteArray(Charsets.UTF_8)
        val sealed = encrypt(innerJson, key, pairingId)
        val b64 = Base64.getEncoder().encodeToString(sealed)

        val msgIdBytes = ByteArray(4).also { random.nextBytes(it) }
        val msgId = msgIdBytes.joinToString("") { "%02x".format(it) }

        val sliceSize = (maxPacketBytes - TransferReconciliationProtocolConstants.OUTER_OVERHEAD_BYTES)
            .coerceAtLeast(TransferReconciliationProtocolConstants.MIN_SLICE_BYTES)
        val totalChunks = ((b64.length + sliceSize - 1) / sliceSize).coerceAtLeast(1)
        if (totalChunks > TransferReconciliationProtocolConstants.MAX_CHUNKS) return null

        return (0 until totalChunks).map { idx ->
            val start = idx * sliceSize
            val end = minOf(b64.length, start + sliceSize)
            val frame = TransferReconciliationOuterFrame(
                t = TransferReconciliationProtocolConstants.FRAME_TYPE,
                v = TransferReconciliationProtocolConstants.PROTOCOL_VERSION,
                id = msgId,
                i = idx,
                n = totalChunks,
                p = b64.substring(start, end)
            )
            gson.toJson(frame).toByteArray(Charsets.UTF_8)
        }
    }

    fun decodeMessage(
        sealedBase64: String,
        keyHex: String,
        pairingId: String
    ): TransferReconciliationMessage? {
        val key = hexToBytes(keyHex) ?: return null
        val sealed = runCatching { Base64.getDecoder().decode(sealedBase64) }.getOrNull() ?: return null
        val plaintext = decrypt(sealed, key, pairingId) ?: return null
        return runCatching {
            gson.fromJson(String(plaintext, Charsets.UTF_8), TransferReconciliationMessage::class.java)
        }.getOrNull()
    }

    fun parseOuterFrame(rawBytes: ByteArray): TransferReconciliationOuterFrame? {
        return runCatching {
            val frame = gson.fromJson(
                String(rawBytes, Charsets.UTF_8),
                TransferReconciliationOuterFrame::class.java
            ) ?: return null
            if (frame.t != TransferReconciliationProtocolConstants.FRAME_TYPE ||
                frame.v != TransferReconciliationProtocolConstants.PROTOCOL_VERSION ||
                frame.id.isBlank() ||
                frame.n !in 1..TransferReconciliationProtocolConstants.MAX_CHUNKS ||
                frame.i !in 0 until frame.n
            ) {
                return null
            }
            frame
        }.getOrNull()
    }

    /**
     * Pure monotonic conflict-resolution rule shared identically with Swift.
     * - Terminal states (`cancelled`, `completed`) always absorb non-terminal states.
     * - `cancelled` > `completed` > `paused_user` > `paused_net` > `cloud` > `active`.
     * - Never allow an older version to overwrite a newer authoritative state.
     */
    fun statePrecedence(state: String): Int = when (state) {
        TransferReconciliationProtocolConstants.STATE_CANCELLED -> 6
        TransferReconciliationProtocolConstants.STATE_COMPLETED -> 5
        TransferReconciliationProtocolConstants.STATE_PAUSED_USER -> 4
        TransferReconciliationProtocolConstants.STATE_PAUSED_NET -> 3
        TransferReconciliationProtocolConstants.STATE_CLOUD -> 2
        TransferReconciliationProtocolConstants.STATE_ACTIVE -> 1
        else -> 0
    }

    fun resolveConflict(
        local: TransferReconciliationAuthState?,
        incoming: TransferReconciliationAuthState
    ): ReconciliationDecision {
        if (local == null) return ReconciliationDecision.APPLY_INCOMING
        if (incoming.transferId != local.transferId) return ReconciliationDecision.KEEP_LOCAL

        val localPrec = statePrecedence(local.state)
        val incomingPrec = statePrecedence(incoming.state)

        // Absorbing terminal states: cancelled/completed never regress to non-terminal.
        if (local.isTerminal() && !incoming.isTerminal()) {
            return ReconciliationDecision.KEEP_LOCAL
        }
        if (incoming.isTerminal() && !local.isTerminal()) {
            return ReconciliationDecision.APPLY_INCOMING
        }
        if (local.isTerminal() && incoming.isTerminal()) {
            return if (incomingPrec > localPrec) ReconciliationDecision.APPLY_INCOMING
            else ReconciliationDecision.KEEP_LOCAL
        }

        // Non-terminal states: strictly monotonic by stateVersion, then precedence.
        return when {
            incoming.stateVersion > local.stateVersion -> ReconciliationDecision.APPLY_INCOMING
            incoming.stateVersion < local.stateVersion -> ReconciliationDecision.KEEP_LOCAL
            incomingPrec > localPrec -> ReconciliationDecision.APPLY_INCOMING
            else -> ReconciliationDecision.KEEP_LOCAL
        }
    }
}

class TransferReconciliationReassembler {
    private data class Buffer(
        val totalChunks: Int,
        val chunks: MutableMap<Int, String>,
        val createdAtMs: Long
    )

    private val buffers = ConcurrentHashMap<String, Buffer>()

    fun ingest(frame: TransferReconciliationOuterFrame, nowMs: Long = System.currentTimeMillis()): String? {
        prune(nowMs)
        val buf = buffers.computeIfAbsent(frame.id) {
            Buffer(frame.n, mutableMapOf(), nowMs)
        }
        synchronized(buf) {
            if (buf.totalChunks != frame.n) {
                buffers.remove(frame.id)
                return null
            }
            buf.chunks[frame.i] = frame.p
            if (buf.chunks.size == buf.totalChunks) {
                buffers.remove(frame.id)
                return buildString {
                    for (idx in 0 until buf.totalChunks) {
                        append(buf.chunks[idx] ?: return null)
                    }
                }
            }
        }
        return null
    }

    fun reset() {
        buffers.clear()
    }

    private fun prune(nowMs: Long) {
        val it = buffers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value.createdAtMs > TransferReconciliationProtocolConstants.REASSEMBLY_TTL_MS) {
                it.remove()
            }
        }
    }
}
