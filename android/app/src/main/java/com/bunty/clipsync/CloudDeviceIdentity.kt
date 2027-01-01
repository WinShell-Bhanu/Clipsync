package com.bunty.clipsync.cloud

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

object CloudDeviceIdentity {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "clipsync_cloud_device_p256_v1"

    @Synchronized
    private fun ensureKeyPair(): KeyStore.PrivateKeyEntry {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
        if (existing != null) return existing

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        kpg.initialize(spec)
        kpg.generateKeyPair()
        return ks.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
    }

    fun getPublicKeySpkiBase64(): String {
        val entry = ensureKeyPair()
        // Java EC PublicKey.encoded is standard X.509 SPKI DER — matches Swift .derRepresentation & Node createPublicKey(type:"spki")
        return Base64.encodeToString(entry.certificate.publicKey.encoded, Base64.NO_WRAP)
    }

    fun signRequest(
        method: String,
        path: String,
        timestampMs: String,
        nonce: String,
        pairingId: String,
        deviceId: String,
        bodyBytes: ByteArray
    ): String {
        val entry = ensureKeyPair()
        val bodyShaHex = MessageDigest.getInstance("SHA-256")
            .digest(bodyBytes)
            .joinToString("") { "%02x".format(it) }

        val canonical = listOf(
            method.uppercase(),
            path,
            timestampMs,
            nonce,
            pairingId,
            deviceId,
            bodyShaHex
        ).joinToString("\n").toByteArray(Charsets.UTF_8)

        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(entry.privateKey as PrivateKey)
            update(canonical)
        }.sign() // Standard ASN.1 DER — matches Swift .derRepresentation & Node crypto.verify
        return Base64.encodeToString(sig, Base64.NO_WRAP)
    }
}
