package com.bunty.clipsync

import android.content.Context
import android.util.Log
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration

/** Central entry point for Firestore operations, region selection, and AES-256-GCM payload encryption. */
object FirestoreManager {

    internal fun getDb(context: Context): FirebaseFirestore {
        val targetRegion = DeviceManager.getTargetRegion(context)
        return if (targetRegion == RegionConfig.REGION_US) {
            try {
                FirebaseFirestore.getInstance(com.google.firebase.FirebaseApp.getInstance("ClipSyncUS"))
            } catch (e: Exception) {
                Log.e("FirestoreManager", "US App not initialized, falling back to default", e)
                FirebaseFirestore.getInstance()
            }
        } else {
            // Default Firebase app targets the India region via google-services.json.
            FirebaseFirestore.getInstance()
        }
    }

    private fun getSharedSecret(context: Context): String? =
        DeviceManager.getEncryptionKey(context)

    private fun decryptData(context: Context, encryptedBase64: String): String {
        val encryptedBytes = android.util.Base64.decode(encryptedBase64, android.util.Base64.NO_WRAP)
        if (encryptedBytes.size < 28) return "" // 12-byte IV + 16-byte GCM tag minimum

        val secret = getSharedSecret(context)
            ?: throw IllegalStateException("No encryption key — device is not paired")
        val keySpec = javax.crypto.spec.SecretKeySpec(hexStringToByteArray(secret), "AES")

        val iv = encryptedBytes.copyOfRange(0, 12)
        val ciphertext = encryptedBytes.copyOfRange(12, encryptedBytes.size)

        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, javax.crypto.spec.GCMParameterSpec(128, iv))

        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun encryptData(context: Context, plainText: String): String {
        return try {
            val secret = getSharedSecret(context)
                ?: throw IllegalStateException("No encryption key — device is not paired")
            val keySpec = javax.crypto.spec.SecretKeySpec(hexStringToByteArray(secret), "AES")
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")

            val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, javax.crypto.spec.GCMParameterSpec(128, iv))

            val ciphertext = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)

            android.util.Base64.encodeToString(combined, android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e("FirestoreManager", "Encryption failed", e)
            throw e // Never fall back to plaintext upload.
        }
    }

    private fun hexStringToByteArray(s: String): ByteArray {
        require(s.length % 2 == 0) { "Invalid hex length: ${s.length}" }
        val data = ByteArray(s.length / 2)
        var i = 0
        while (i < s.length) {
            val high = Character.digit(s[i], 16)
            val low = Character.digit(s[i + 1], 16)
            require(high != -1 && low != -1) { "Invalid hex character at index $i" }
            data[i / 2] = ((high shl 4) + low).toByte()
            i += 2
        }
        return data
    }

    /** Creates the pairing document using the deterministic ID derived during the BLE ECDH handshake. */
    fun createPairingWithId(
        context: Context,
        pairingId: String,
        macDeviceId: String,
        macDeviceName: String,
        secretHex: String,
        onSuccess: (String) -> Unit,
        onFailure: (Exception) -> Unit
    ) {
        val androidDeviceId = DeviceManager.getDeviceId(context)
        val androidDeviceName = DeviceManager.getAndroidDeviceName(context)

        if (secretHex.isNotEmpty()) {
            DeviceManager.saveEncryptionKey(context, secretHex)
        }

        val pairingData = hashMapOf<String, Any>(
            "pairingId" to pairingId,
            "androidDeviceId" to androidDeviceId,
            "androidDeviceName" to androidDeviceName,
            "macDeviceId" to macDeviceId,
            "macId" to macDeviceId,
            "macDeviceName" to macDeviceName,
            "createdAt" to System.currentTimeMillis(),
            "timestamp" to com.google.firebase.Timestamp.now(),
            "status" to "active"
        )

        val db = getDb(context)
        val targetApp = db.app
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance(targetApp)

        val oldPairingId = DeviceManager.getPairingId(context)

        fun writePairing() {
            Log.i(
                "FirestoreManager",
                BlePairingLog.format(
                    event = "PAIRING_FIRESTORE_WRITE_STARTED",
                    sid = pairingId,
                    state = "Finalizing(region=${DeviceManager.getTargetRegion(context)})",
                    ok = true
                )
            )
            db.collection("pairings").document(pairingId)
                .set(pairingData)
                .addOnSuccessListener {
                    DeviceManager.savePairing(
                        context = context,
                        pairingId = pairingId,
                        macDeviceId = macDeviceId,
                        macDeviceName = macDeviceName
                    )
                    if (oldPairingId != null && oldPairingId != pairingId) {
                        // Best-effort cleanup of stale pairing doc only after the new pairing write succeeds.
                        db.collection("pairings").document(oldPairingId).delete()
                            .addOnFailureListener { err ->
                                Log.w("FirestoreManager", "Non-blocking delete of old pairing failed: ${err.message}")
                            }
                    }
                    Log.i(
                        "FirestoreManager",
                        BlePairingLog.format(
                            event = "PAIRING_FIRESTORE_WRITE_SUCCEEDED",
                            sid = pairingId,
                            state = "Paired",
                            ok = true
                        )
                    )
                    onSuccess(pairingId)
                }
                .addOnFailureListener { exception ->
                    Log.e(
                        "FirestoreManager",
                        BlePairingLog.format(
                            event = "PAIRING_PERSISTENCE_FAILED",
                            sid = pairingId,
                            state = "Finalizing",
                            ok = false,
                            error = exception.message ?: exception.javaClass.simpleName
                        ),
                        exception
                    )
                    onFailure(exception)
                }
        }

        if (auth.currentUser == null) {
            auth.signInAnonymously()
                .addOnSuccessListener { writePairing() }
                .addOnFailureListener { authErr ->
                    Log.e("FirestoreManager", "Anonymous sign-in before pairing write failed", authErr)
                    onFailure(authErr)
                }
        } else {
            writePairing()
        }
    }

    fun updateStatusToActive(context: Context) {
        val pairingId = DeviceManager.getPairingId(context)
        if (pairingId != null) {
            getDb(context).collection("pairings").document(pairingId)
                .update("status", "active")
        }
    }

    fun listenToClipboard(
        context: Context,
        onClipboardUpdate: (String) -> Unit
    ): ListenerRegistration? {
        val pairingId = DeviceManager.getPairingId(context) ?: return null
        val currentDeviceId = DeviceManager.getDeviceId(context)

        return getDb(context).collection("clipboardItems")
            .whereEqualTo("pairingId", pairingId)
            .orderBy("timestamp", com.google.firebase.firestore.Query.Direction.DESCENDING)
            .limit(1)
            .addSnapshotListener { snapshots, error ->
                if (error != null) {
                    Log.e("FirestoreManager", "Listen failed", error)
                    return@addSnapshotListener
                }

                snapshots?.documents?.firstOrNull()?.let { document ->
                    val encryptedContent = document.getString("content")
                    val sourceDeviceId = document.getString("sourceDeviceId")

                    if (encryptedContent != null && sourceDeviceId != currentDeviceId) {
                        try {
                            val decryptedContent = decryptData(context, encryptedContent)
                            if (decryptedContent.isNotEmpty()) {
                                onClipboardUpdate(decryptedContent)
                            }
                        } catch (e: Exception) {
                            Log.e("FirestoreManager", "Failed to decrypt incoming clipboard", e)
                            DeviceManager.notifySecurityError(context, "Decryption failed — clipboard not synced")
                        }
                    }
                }
            }
    }

    fun fetchLatestClipboard(
        context: Context,
        onClipboardUpdate: (String) -> Unit
    ) {
        val pairingId = DeviceManager.getPairingId(context) ?: return
        val currentDeviceId = DeviceManager.getDeviceId(context)

        getDb(context).collection("clipboardItems")
            .whereEqualTo("pairingId", pairingId)
            .orderBy("timestamp", com.google.firebase.firestore.Query.Direction.DESCENDING)
            .limit(1)
            .get()
            .addOnSuccessListener { snapshots ->
                snapshots.documents.firstOrNull()?.let { document ->
                    val encryptedContent = document.getString("content")
                    val sourceDeviceId = document.getString("sourceDeviceId")

                    if (encryptedContent != null && sourceDeviceId != currentDeviceId) {
                        try {
                            val decryptedContent = decryptData(context, encryptedContent)
                            if (decryptedContent.isNotEmpty()) {
                                onClipboardUpdate(decryptedContent)
                            }
                        } catch (e: Exception) {
                            Log.e("FirestoreManager", "Failed to decrypt incoming clipboard", e)
                        }
                    }
                }
            }
            .addOnFailureListener { error ->
                Log.e("FirestoreManager", "fetchLatestClipboard failed", error)
            }
    }

    private const val MAX_FIRESTORE_CLIPBOARD_BYTES = 750 * 1024

    fun sendClipboard(
        context: Context,
        text: String,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val pairingId = DeviceManager.getPairingId(context)
        if (pairingId == null) {
            onFailure(Exception("No pairing ID found"))
            return
        }

        if (text.toByteArray(Charsets.UTF_8).size > MAX_FIRESTORE_CLIPBOARD_BYTES) {
            onFailure(IllegalArgumentException("Clipboard payload exceeds Firestore cloud limit (750 KB)"))
            return
        }

        val encryptedContent = try {
            encryptData(context, text)
        } catch (e: Exception) {
            Log.e("FirestoreManager", "Cannot send clipboard: encryption failed", e)
            DeviceManager.notifySecurityError(context, "Encryption failed — clipboard not sent")
            onFailure(e)
            return
        }

        val clipboardData = hashMapOf<String, Any>(
            "content" to encryptedContent,
            "pairingId" to pairingId,
            "sourceDeviceId" to DeviceManager.getDeviceId(context),
            "timestamp" to com.google.firebase.firestore.FieldValue.serverTimestamp(),
            "type" to "text"
        )

        getDb(context).collection("clipboardItems")
            .add(clipboardData)
            .addOnSuccessListener { onSuccess() }
            .addOnFailureListener { exception ->
                Log.e("FirestoreManager", "Failed to send clipboard", exception)
                onFailure(exception)
            }
    }

    fun clearPairing(
        context: Context,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val pairingId = DeviceManager.getPairingId(context)
        if (pairingId == null) {
            DeviceManager.clearPairing(context)
            onSuccess()
            return
        }

        getDb(context).collection("pairings")
            .document(pairingId)
            .delete()
            .addOnSuccessListener {
                DeviceManager.clearPairing(context)
                onSuccess()
            }
            .addOnFailureListener { exception ->
                Log.e("FirestoreManager", "Failed to clear pairing", exception)
                onFailure(exception)
            }
    }

    fun clearClipboard(
        context: Context,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val pairingId = DeviceManager.getPairingId(context)
        if (pairingId == null) {
            onFailure(Exception("No pairing ID found"))
            return
        }

        getDb(context).collection("clipboardItems")
            .whereEqualTo("pairingId", pairingId)
            .get()
            .addOnSuccessListener { snapshot ->
                val batch = getDb(context).batch()
                for (doc in snapshot.documents) {
                    batch.delete(doc.reference)
                }
                batch.commit()
                    .addOnSuccessListener { onSuccess() }
                    .addOnFailureListener { e ->
                        Log.e("FirestoreManager", "Failed to commit batch delete", e)
                        onFailure(e)
                    }
            }
            .addOnFailureListener { e ->
                Log.e("FirestoreManager", "Failed to fetch clipboard items for deletion", e)
                onFailure(e)
            }
    }
}
