package com.bunty.clipsync

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object BlePairingProtocolConstants {
    const val PACKET_TYPE = "bp"
    const val TRANSCRIPT_PREFIX = "ClipSync-BLE-Pair-v2"
    const val AES_KEY_INFO = "clipsync-aes256-key-v1"
    const val SAS_INFO = "clipsync-sas-6digit-v1"
    const val CONFIRM_KEY_INFO = "clipsync-confirm-v1"
    const val MAX_CHUNKS = 64
    const val CHUNK_EXPIRY_MS = 15_000L
    const val CONFIRMATION_TIMEOUT_MS = 60_000L
    const val MIN_PAYLOAD_BYTES = 20
}

object BlePairingLog {
    @Volatile
    var sink: ((String) -> Unit)? = null

    fun abbreviateSid(sid: String?): String {
        if (sid.isNullOrEmpty()) return "none"
        return if (sid.length <= 6) sid else "${sid.take(4)}…${sid.takeLast(2)}"
    }

    fun format(
        event: String,
        sid: String? = null,
        state: String,
        ok: Boolean = true,
        error: String? = null
    ): String {
        val ts = Instant.now().toString()
        val sb = StringBuilder()
        sb.append("[BlePairing] platform=Android ts=").append(ts)
            .append(" event=").append(event)
            .append(" sid=").append(abbreviateSid(sid))
            .append(" state=").append(state)
            .append(" ok=").append(ok)
        if (!error.isNullOrBlank()) {
            sb.append(" error=\"").append(error).append("\"")
        }
        return sb.toString()
    }

    fun event(
        name: String,
        sid: String? = null,
        state: String,
        ok: Boolean = true,
        error: String? = null
    ) {
        val line = format(event = name, sid = sid, state = state, ok = ok, error = error)
        val customSink = sink
        if (customSink != null) {
            customSink(line)
        } else {
            println(line)
        }
    }
}

data class BlePairingDerivedKeys(
    val aesKeyHex: String,    // 64-char UPPERCASE hex (32 bytes)
    val sasCode: String,      // 6 digits, e.g. "482910"
    val confirmKey: ByteArray // 32 bytes
) {
    val formattedSasCode: String
        get() = if (sasCode.length == 6) "${sasCode.substring(0, 3)} ${sasCode.substring(3, 6)}" else sasCode
}

object BlePairingProtocol {

    private val secureRandom = SecureRandom()
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun generateKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return kpg.generateKeyPair()
    }

    /** Exports an EC P-256 public key in uncompressed X9.63 format (65 bytes: 0x04 || X || Y). */
    fun exportPublicKeyBase64(publicKey: PublicKey): String {
        val ecPub = publicKey as ECPublicKey
        val x = toUnsignedFixed32(ecPub.w.affineX)
        val y = toUnsignedFixed32(ecPub.w.affineY)
        val x963 = ByteArray(65)
        x963[0] = 0x04
        System.arraycopy(x, 0, x963, 1, 32)
        System.arraycopy(y, 0, x963, 33, 32)
        return Base64.getEncoder().encodeToString(x963)
    }

    /** Imports an uncompressed X9.63 P-256 public key (65 bytes, starting with 0x04). */
    fun importPublicKey(base64: String): PublicKey? {
        return try {
            val bytes = Base64.getDecoder().decode(base64)
            if (bytes.size != 65 || bytes[0] != 0x04.toByte()) return null
            val x = BigInteger(1, bytes.copyOfRange(1, 33))
            val y = BigInteger(1, bytes.copyOfRange(33, 65))
            val params = AlgorithmParameters.getInstance("EC")
            params.init(ECGenParameterSpec("secp256r1"))
            val ecParams = params.getParameterSpec(ECParameterSpec::class.java)
            val keySpec = ECPublicKeySpec(ECPoint(x, y), ecParams)
            KeyFactory.getInstance("EC").generatePublic(keySpec)
        } catch (_: Exception) {
            null
        }
    }

    fun generateNonceBase64(byteCount: Int = 16): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun generateSessionIdHex(): String {
        val bytes = ByteArray(4)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun computeSharedSecret(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray? {
        return try {
            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(privateKey)
            ka.doPhase(peerPublicKey, true)
            ka.generateSecret()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Derives AES-256 master key (uppercase hex), 6-digit SAS code, and HMAC confirm key.
     * Canonically binds session id and pairing metadata (`pid`, `mid`, `reg`, `mode`)
     * so an active BLE MITM cannot silently flip local-only <-> hybrid mode or alter ids.
     * Byte-for-byte identical to macOS `BlePairingProtocol.deriveSessionKeys`.
     */
    fun deriveSessionKeys(
        sharedSecret: ByteArray,
        macPubB64: String,
        androidPubB64: String,
        nonceB64: String,
        sid: String,
        pairingId: String,
        macDeviceId: String,
        region: String,
        syncMode: String
    ): BlePairingDerivedKeys {
        val transcript = "${BlePairingProtocolConstants.TRANSCRIPT_PREFIX}|$macPubB64|$androidPubB64|$nonceB64|$sid|$pairingId|$macDeviceId|$region|$syncMode"
        val salt = MessageDigest.getInstance("SHA-256").digest(transcript.toByteArray(Charsets.UTF_8))
        val prk = hmacSha256(salt, sharedSecret)

        val aesKey = hkdfExpandSingleBlock(prk, BlePairingProtocolConstants.AES_KEY_INFO, 32)
        val sasBytes = hkdfExpandSingleBlock(prk, BlePairingProtocolConstants.SAS_INFO, 4)
        val confirmKey = hkdfExpandSingleBlock(prk, BlePairingProtocolConstants.CONFIRM_KEY_INFO, 32)

        val aesKeyHex = aesKey.joinToString("") { "%02X".format(it) }

        val value = ((sasBytes[0].toLong() and 0xFFL) shl 24) or
            ((sasBytes[1].toLong() and 0xFFL) shl 16) or
            ((sasBytes[2].toLong() and 0xFFL) shl 8) or
            (sasBytes[3].toLong() and 0xFFL)
        val sasCode = String.format("%06d", value % 1_000_000L)

        return BlePairingDerivedKeys(
            aesKeyHex = aesKeyHex,
            sasCode = sasCode,
            confirmKey = confirmKey
        )
    }

    fun computeMacConfirmTag(confirmKey: ByteArray, sid: String): String {
        val msg = "mac-confirm|$sid".toByteArray(Charsets.UTF_8)
        return Base64.getEncoder().encodeToString(hmacSha256(confirmKey, msg))
    }

    fun computeAndroidConfirmTag(confirmKey: ByteArray, sid: String): String {
        val msg = "android-confirm|$sid".toByteArray(Charsets.UTF_8)
        return Base64.getEncoder().encodeToString(hmacSha256(confirmKey, msg))
    }

    fun constantTimeEquals(base64A: String, base64B: String): Boolean {
        return try {
            val a = Base64.getDecoder().decode(base64A)
            val b = Base64.getDecoder().decode(base64B)
            if (a.size != b.size) return false
            var diff = 0
            for (i in a.indices) {
                diff = diff or (a[i].toInt() xor b[i].toInt())
            }
            diff == 0
        } catch (_: Exception) {
            false
        }
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdfExpandSingleBlock(prk: ByteArray, info: String, length: Int): ByteArray {
        require(length in 1..32)
        val infoBytes = info.toByteArray(Charsets.UTF_8)
        val input = ByteArray(infoBytes.size + 1)
        System.arraycopy(infoBytes, 0, input, 0, infoBytes.size)
        input[infoBytes.size] = 0x01
        val full = hmacSha256(prk, input)
        return full.copyOfRange(0, length)
    }

    private fun toUnsignedFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> {
                System.arraycopy(raw, raw.size - 32, out, 0, 32)
                out
            }
            else -> {
                System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
                out
            }
        }
    }

    // ── Chunking ───────────────────────────────────────────────────────────────

    fun chunkPayload(rawPayload: ByteArray, maxPayloadBytes: Int): List<ByteArray> {
        val effectiveMax = maxPayloadBytes.coerceAtLeast(BlePairingProtocolConstants.MIN_PAYLOAD_BYTES)
        if (rawPayload.size <= effectiveMax) {
            return listOf(rawPayload)
        }

        val id = randomChunkId()
        val envelopeBudget = (effectiveMax - 52).coerceAtLeast(12)
        val rawChunkSize = ((envelopeBudget / 4) * 3).coerceAtLeast(9)

        val slices = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < rawPayload.size) {
            val end = (offset + rawChunkSize).coerceAtMost(rawPayload.size)
            slices.add(rawPayload.copyOfRange(offset, end))
            offset = end
        }

        val total = slices.size
        val encoder = Base64.getEncoder()
        return slices.mapIndexed { index, slice ->
            val obj = JsonObject().apply {
                addProperty("t", BlePairingProtocolConstants.PACKET_TYPE)
                addProperty("c", 1)
                addProperty("id", id)
                addProperty("i", index)
                addProperty("n", total)
                addProperty("d", encoder.encodeToString(slice))
            }
            gson.toJson(obj).toByteArray(Charsets.UTF_8)
        }
    }

    private fun randomChunkId(): String {
        val bytes = ByteArray(2)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

class BlePairingChunkReassembler {
    private data class Buffer(
        val total: Int,
        val createdAtMs: Long,
        val parts: MutableMap<Int, ByteArray> = mutableMapOf()
    )

    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val buffers = mutableMapOf<String, Buffer>()

    fun reset() {
        buffers.clear()
    }

    /**
     * Feeds a raw BLE packet. Returns complete UTF-8 JSON bytes once all chunks arrive
     * (or immediately if unchunked), or `null` while waiting for more chunks / invalid.
     */
    fun ingest(data: ByteArray, nowMs: Long = System.currentTimeMillis()): ByteArray? {
        pruneExpired(nowMs)
        val json = try {
            gson.fromJson(String(data, Charsets.UTF_8), JsonObject::class.java)
        } catch (_: Exception) {
            return null
        } ?: return null

        val type = json.get("t")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        if (type != BlePairingProtocolConstants.PACKET_TYPE) {
            return null
        }

        val isChunk = json.get("c")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
        if (isChunk != 1) {
            return data
        }

        val id = json.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        val index = json.get("i")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: -1
        val total = json.get("n")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: -1
        val b64 = json.get("d")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        if (id.isEmpty() || total !in 1..BlePairingProtocolConstants.MAX_CHUNKS || index !in 0 until total || b64.isEmpty()) {
            return null
        }

        val chunkBytes = try {
            Base64.getDecoder().decode(b64)
        } catch (_: Exception) {
            return null
        }

        val buffer = buffers.getOrPut(id) { Buffer(total = total, createdAtMs = nowMs) }
        if (buffer.total != total) {
            buffers.remove(id)
            return null
        }

        buffer.parts[index] = chunkBytes
        if (buffer.parts.size != total) {
            return null
        }

        buffers.remove(id)
        var totalSize = 0
        for (i in 0 until total) {
            totalSize += buffer.parts[i]?.size ?: return null
        }
        val combined = ByteArray(totalSize)
        var pos = 0
        for (i in 0 until total) {
            val part = buffer.parts[i] ?: return null
            System.arraycopy(part, 0, combined, pos, part.size)
            pos += part.size
        }
        return combined
    }

    private fun pruneExpired(nowMs: Long) {
        val it = buffers.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.createdAtMs >= BlePairingProtocolConstants.CHUNK_EXPIRY_MS) {
                it.remove()
            }
        }
    }
}
