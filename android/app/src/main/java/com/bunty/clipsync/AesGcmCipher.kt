package com.bunty.clipsync

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM cipher for local TCP sync. Wire format matches [FirestoreManager]:
 * `[12-byte IV][ciphertext + 16-byte GCM tag]` so both paths share the same hex key.
 */
object AesGcmCipher {

    private const val IV_SIZE_BYTES = 12
    private const val TAG_SIZE_BITS = 128
    private const val ALGORITHM = "AES/GCM/NoPadding"

    fun encrypt(plaintext: ByteArray, hexKey: String): ByteArray {
        val keySpec = SecretKeySpec(hexKey.hexToBytes(), "AES")
        val iv = ByteArray(IV_SIZE_BYTES).also { SecureRandom().nextBytes(it) }

        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_SIZE_BITS, iv))

        return iv + cipher.doFinal(plaintext)
    }

    fun encrypt(plaintext: String, hexKey: String): ByteArray =
        encrypt(plaintext.toByteArray(Charsets.UTF_8), hexKey)

    fun decrypt(data: ByteArray, hexKey: String): ByteArray {
        require(data.size > IV_SIZE_BYTES) { "Ciphertext too short (${data.size} bytes)" }

        val keySpec = SecretKeySpec(hexKey.hexToBytes(), "AES")
        val iv = data.copyOfRange(0, IV_SIZE_BYTES)
        val ciphertext = data.copyOfRange(IV_SIZE_BYTES, data.size)

        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_SIZE_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    fun decryptToString(data: ByteArray, hexKey: String): String =
        decrypt(data, hexKey).toString(Charsets.UTF_8)

    private fun String.hexToBytes(): ByteArray {
        val s = this.lowercase()
        require(s.length % 2 == 0) { "Hex string length must be even (was ${s.length})" }
        return ByteArray(s.length / 2) { i ->
            val hi = s[i * 2].digitToInt(16)
            val lo = s[i * 2 + 1].digitToInt(16)
            ((hi shl 4) or lo).toByte()
        }
    }
}
