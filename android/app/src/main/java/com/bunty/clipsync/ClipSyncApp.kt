package com.bunty.clipsync

import android.app.Application
import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth

class ClipSyncApp : Application() {

    companion object {
        private const val TAG = "ClipSync"
        private const val US_APP_NAME = "ClipSyncUS"

        /**
         * Ensures the FirebaseApp for the active target region is initialized (when valid)
         * and signed in anonymously. Strictly a no-op when Full Offline Mode is enabled.
         */
        fun ensureFirebaseAuthForActiveRegion(context: Context) {
            val appCtx = context.applicationContext
            val isOffline = try {
                DeviceManager.isFullOfflineModeEnabled(appCtx)
            } catch (_: Exception) {
                false
            }
            if (isOffline) return

            val targetRegion = try {
                DeviceManager.getTargetRegion(appCtx)
            } catch (_: Exception) {
                RegionConfig.REGION_INDIA
            }

            if (targetRegion == RegionConfig.REGION_US) {
                val usApp = ensureUsAppInitialized(appCtx)
                if (usApp != null) {
                    signInApp(usApp)
                } else {
                    Log.w(
                        TAG,
                        "Skipping ClipSyncUS anonymous auth: US_API_KEY in RegionConfig.kt is invalid or truncated."
                    )
                }
            } else {
                runCatching { FirebaseApp.getInstance() }
                    .getOrNull()
                    ?.let(::signInApp)
            }
        }

        private fun ensureUsAppInitialized(context: Context): FirebaseApp? {
            runCatching { FirebaseApp.getInstance(US_APP_NAME) }
                .getOrNull()
                ?.let { return it }

            val usOptions = RegionConfig.getOptionsForRegion(context, RegionConfig.REGION_US)
                ?: return null
            return runCatching {
                FirebaseApp.initializeApp(context, usOptions, US_APP_NAME)
            }.onFailure {
                Log.w(TAG, "Failed to initialize $US_APP_NAME: ${it.message}")
            }.getOrNull()
        }

        private fun signInApp(app: FirebaseApp) {
            val auth = FirebaseAuth.getInstance(app)
            if (auth.currentUser == null) {
                auth.signInAnonymously()
                    .addOnFailureListener {
                        Log.e(TAG, "Anonymous Auth Failed for ${app.name}", it)
                    }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        LocalSyncManager.restorePendingOutgoing(this)
        NetworkStatusMonitor.ensureStarted(this)
        TransferStallDetector.ensureStarted(this)
        TransferHealthMonitor.onGenuineResumedProgress = { transferId ->
            LocalSyncManager.clearAcceptedRecoveryAfterProgress(this, transferId)
        }
        TransferHealthMonitor.onLowSpeedAlert = { alert ->
            LocalSyncManager.onLowSpeedAlert(alert)
        }

        val isOfflineMode = try {
            DeviceManager.isFullOfflineModeEnabled(this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read offline mode on startup (likely Keystore crash)", e)
            false
        }

        if (!isOfflineMode) {
            try {
                // Only initialize ClipSyncUS if its API key is valid and the active region is US.
                ensureFirebaseAuthForActiveRegion(this)
                // Only monitor cloud transfers when Full Offline Mode is OFF.
                com.bunty.clipsync.cloud.CloudTransferCoordinator.startMonitoringIfPaired(this)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize Firebase: ${e.message}")
            }
        } else {
            Log.i(TAG, "Full Offline Mode enabled — skipping Firebase auth and cloud monitoring on startup.")
        }

        DeviceManager.getDeviceId(this)
        TransferStorageCleaner.cleanupOrphanedStorageAsync(this, isColdStart = true)
    }
}
