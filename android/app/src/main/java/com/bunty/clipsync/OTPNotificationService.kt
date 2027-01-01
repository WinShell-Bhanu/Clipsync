package com.bunty.clipsync

import android.content.Context
import android.util.Log

/**
 * Forwards detected OTP codes to the paired Mac via the Firestore `notifications` collection.
 * Uses the same AES-256-GCM framing as [FirestoreManager] so the Mac shares one decryption path.
 */
object OTPNotificationService {

    private const val TAG = "OTPNotificationService"

    fun notifyOTPDetected(context: Context, otpCode: String) {
        val appContext = context.applicationContext

        if (DeviceManager.isFullOfflineModeEnabled(appContext) ||
            DeviceManager.getSyncMode(appContext) == "local"
        ) {
            return
        }

        try {
            val pairingId = DeviceManager.getPairingId(appContext)
            val deviceId = DeviceManager.getDeviceId(appContext)
            val deviceName = DeviceManager.getAndroidDeviceName()

            if (pairingId == null) {
                Log.e(TAG, "No pairing ID found - cannot send OTP notification")
                return
            }

            val encryptedOTP = encryptOTP(appContext, otpCode) ?: run {
                Log.e(TAG, "Skipping OTP notification upload because encryption failed")
                return
            }

            val notificationData = hashMapOf<String, Any>(
                "type" to "OTP_NOTIFICATION",
                "encryptedOTP" to encryptedOTP,
                "pairingId" to pairingId,
                "sourceDeviceId" to deviceId,
                "sourceDeviceName" to deviceName,
                "timestamp" to com.google.firebase.firestore.FieldValue.serverTimestamp()
            )

            FirestoreManager.getDb(appContext).collection("notifications")
                .add(notificationData)
                .addOnSuccessListener { }
                .addOnFailureListener { exception ->
                    Log.e(TAG, "Failed to send OTP notification", exception)
                }

        } catch (e: Exception) {
            Log.e(TAG, "Error sending OTP notification: ${e.message}", e)
        }
    }

    private fun encryptOTP(context: Context, otpCode: String): String? {
        return try {
            val hexKey = DeviceManager.getEncryptionKey(context)
            if (hexKey.isNullOrBlank()) {
                Log.e(TAG, "Missing encryption key — cannot encrypt OTP")
                return null
            }
            val keySpec = javax.crypto.spec.SecretKeySpec(
                hexStringToByteArray(hexKey), "AES"
            )
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")

            // Fresh random 12-byte IV per message; reusing an IV breaks GCM guarantees.
            val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, javax.crypto.spec.GCMParameterSpec(128, iv))

            val ciphertext = cipher.doFinal(otpCode.toByteArray(Charsets.UTF_8))

            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)

            android.util.Base64.encodeToString(combined, android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "OTP encryption failed — refusing plaintext fallback", e)
            null
        }
    }

    private fun hexStringToByteArray(s: String): ByteArray {
        require(s.length % 2 == 0) { "Invalid hex length" }
        val data = ByteArray(s.length / 2)
        var i = 0
        while (i < s.length) {
            val high = Character.digit(s[i], 16)
            val low = Character.digit(s[i + 1], 16)
            require(high != -1 && low != -1) { "Invalid hex character" }
            data[i / 2] = ((high shl 4) + low).toByte()
            i += 2
        }
        return data
    }
}
