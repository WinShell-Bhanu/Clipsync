package com.bunty.clipsync

import android.content.Context
import android.util.Log
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.tasks.await

object FCMTokenManager {

    private const val TAG = "FCMTokenManager"
    private const val COLLECTION_FCM_TOKENS = "fcmTokens"

    suspend fun registerFCMToken(context: Context) {
        try {
            val token = FirebaseMessaging.getInstance().token.await()
            storeFCMToken(context, token)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to retrieve FCM token", e)
        }
    }

    suspend fun storeFCMToken(context: Context, token: String) {
        try {
            val deviceId = DeviceManager.getDeviceId(context)
            val deviceName = DeviceManager.getAndroidDeviceName(context)
            val targetRegion = DeviceManager.getTargetRegion(context)

            val projectId = when (targetRegion) {
                "US" -> "clipsync1-c3c3c"
                else -> "clipsyncind"
            }

            val appVersion = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
            } catch (_: Exception) {
                "unknown"
            }

            val tokenData = hashMapOf(
                "token" to token,
                "platform" to "android",
                "projectId" to projectId,
                "deviceId" to deviceId,
                "deviceName" to deviceName,
                "appVersion" to appVersion,
                "lastUpdated" to com.google.firebase.firestore.FieldValue.serverTimestamp()
            )

            // Keyed by deviceId so token rotation updates the existing record instead of duplicating it.
            val db = FirestoreManager.getDb(context)
            db.collection(COLLECTION_FCM_TOKENS)
                .document(deviceId)
                .set(tokenData, SetOptions.merge())
                .await()

            // Unsubscribe from legacy "all_devices" broadcast topic (phishing vector; removed on macOS).
            FirebaseMessaging.getInstance().unsubscribeFromTopic("all_devices")
                .addOnFailureListener { Log.w(TAG, "Failed to unsubscribe from legacy topic", it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to store FCM token", e)
        }
    }

    suspend fun deleteFCMToken(context: Context) {
        try {
            val deviceId = DeviceManager.getDeviceId(context)
            val db = FirestoreManager.getDb(context)

            db.collection(COLLECTION_FCM_TOKENS)
                .document(deviceId)
                .delete()
                .await()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete FCM token", e)
        }
    }
}
