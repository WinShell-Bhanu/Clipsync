package com.bunty.clipsync

import android.content.Context
import android.net.Uri
import com.bunty.clipsync.cloud.CloudQuotaStatusResponse
import com.bunty.clipsync.cloud.CloudTransferApi
import com.bunty.clipsync.cloud.CloudTransferCoordinator
import com.bunty.clipsync.db.HistoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class SettingsRepository(private val context: Context) {
    private val appContext = context.applicationContext
    private val historyRepository = HistoryRepository.getInstance(appContext)

    // ── Existing Home sync preferences (preserved) ───────────────────────────
    private val _syncToMac = MutableStateFlow(DeviceManager.isSyncToMacEnabled(appContext))
    val syncToMac: StateFlow<Boolean> = _syncToMac.asStateFlow()

    private val _syncFromMac = MutableStateFlow(DeviceManager.isSyncFromMacEnabled(appContext))
    val syncFromMac: StateFlow<Boolean> = _syncFromMac.asStateFlow()

    private val _autoSyncOTPs = MutableStateFlow(DeviceManager.isAutoSyncOTPsEnabled(appContext))
    val autoSyncOTPs: StateFlow<Boolean> = _autoSyncOTPs.asStateFlow()

    // ── [SETTINGS ADDITIONS] New reactive Settings StateFlows ────────────────
    private val _fullOfflineMode = MutableStateFlow(DeviceManager.isFullOfflineModeEnabled(appContext))
    val fullOfflineMode: StateFlow<Boolean> = _fullOfflineMode.asStateFlow()

    private val _autoSendCloudDiffNet =
        MutableStateFlow(DeviceManager.isAutoSendViaCloudDifferentNetworksEnabled(appContext))
    val autoSendCloudDiffNet: StateFlow<Boolean> = _autoSendCloudDiffNet.asStateFlow()

    private val _autoContinueCloudDisconnect =
        MutableStateFlow(DeviceManager.isAutoContinueViaCloudOnWifiDisconnectEnabled(appContext))
    val autoContinueCloudDisconnect: StateFlow<Boolean> = _autoContinueCloudDisconnect.asStateFlow()

    private val _fallbackCloudStall =
        MutableStateFlow(DeviceManager.isFallbackToCloudOnWifiStallEnabled(appContext))
    val fallbackCloudStall: StateFlow<Boolean> = _fallbackCloudStall.asStateFlow()

    private val _autoCloudNetwork = MutableStateFlow(DeviceManager.getAutoCloudNetwork(appContext))
    val autoCloudNetwork: StateFlow<AutoCloudNetwork> = _autoCloudNetwork.asStateFlow()

    private val _ultraFastModePolicy = MutableStateFlow(DeviceManager.getUltraFastModePolicy(appContext))
    val ultraFastModePolicy: StateFlow<UltraFastModePolicy> = _ultraFastModePolicy.asStateFlow()

    val historyList = historyRepository.allHistory

    fun getPairedMacDeviceName(): String = DeviceManager.getPairedMacDeviceName(appContext)
    fun isPaired(): Boolean = DeviceManager.isPaired(appContext)
    fun getInstalledVersionName(): String = GithubUpdateChecker.getInstalledVersionName(appContext)

    fun setSyncToMac(enabled: Boolean) {
        DeviceManager.setSyncToMacEnabled(appContext, enabled)
        _syncToMac.value = enabled
    }

    fun setSyncFromMac(enabled: Boolean) {
        DeviceManager.setSyncFromMacEnabled(appContext, enabled)
        _syncFromMac.value = enabled
    }

    fun setAutoSyncOTPs(enabled: Boolean) {
        DeviceManager.setAutoSyncOTPsEnabled(appContext, enabled)
        _autoSyncOTPs.value = enabled
    }

    fun setFullOfflineMode(enabled: Boolean) {
        DeviceManager.setFullOfflineModeEnabled(appContext, enabled)
        _fullOfflineMode.value = enabled
        if (enabled) {
            // Stop Firestore cloud transfer monitoring immediately when going offline.
            CloudTransferCoordinator.stopMonitoring()
        } else {
            CloudTransferCoordinator.startMonitoringIfPaired(appContext)
        }
    }

    fun setAutoSendCloudDiffNet(enabled: Boolean) {
        DeviceManager.setAutoSendViaCloudDifferentNetworksEnabled(appContext, enabled)
        _autoSendCloudDiffNet.value = enabled
    }

    fun setAutoContinueCloudDisconnect(enabled: Boolean) {
        DeviceManager.setAutoContinueViaCloudOnWifiDisconnectEnabled(appContext, enabled)
        _autoContinueCloudDisconnect.value = enabled
    }

    fun setFallbackCloudStall(enabled: Boolean) {
        DeviceManager.setFallbackToCloudOnWifiStallEnabled(appContext, enabled)
        _fallbackCloudStall.value = enabled
    }

    fun setAutoCloudNetwork(network: AutoCloudNetwork) {
        DeviceManager.setAutoCloudNetwork(appContext, network)
        _autoCloudNetwork.value = network
    }

    fun setUltraFastModePolicy(policy: UltraFastModePolicy) {
        DeviceManager.setUltraFastModePolicy(appContext, policy)
        _ultraFastModePolicy.value = policy
    }

    fun refreshUltraFastPolicyFromStorage() {
        _ultraFastModePolicy.value = DeviceManager.getUltraFastModePolicy(appContext)
    }

    fun readPermissionStatuses(): List<PermissionStatusItem> = listOf(
        PermissionStatusItem(
            type = SettingsPermissionType.DISPLAY_OVER_APPS,
            title = "Display over apps",
            isGranted = PermissionHelper.isOverlayEnabled(appContext)
        ),
        PermissionStatusItem(
            type = SettingsPermissionType.ACCESSIBILITY,
            title = "Accessibility",
            isGranted = PermissionHelper.isAccessibilityEnabled(appContext)
        ),
        PermissionStatusItem(
            type = SettingsPermissionType.NOTIFICATIONS,
            title = "Notifications",
            isGranted = PermissionHelper.isNotificationsEnabled(appContext)
        )
    )

    fun readSavedFolderInfo(): SavedFolderInfo {
        val raw = DeviceManager.getDefaultSaveDirectory(appContext)
            ?: return SavedFolderInfo(null, "Downloads", true, null)
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
            ?: run {
                DeviceManager.clearDefaultSaveDirectory(appContext)
                return SavedFolderInfo(null, "Downloads", true, "Saved folder was invalid — reverted to Downloads.")
            }
        if (!SafFileWriter.hasPersistedWritePermission(appContext, uri)) {
            DeviceManager.clearDefaultSaveDirectory(appContext)
            return SavedFolderInfo(null, "Downloads", true, "Folder permission revoked — reverted to Downloads.")
        }
        if (!SafFileWriter.isTreeAccessible(appContext, uri)) {
            DeviceManager.clearDefaultSaveDirectory(appContext)
            return SavedFolderInfo(null, "Downloads", true, "Selected folder is unavailable — reverted to Downloads.")
        }
        val name = DeviceManager.getDefaultSaveDirectoryName(appContext)
            ?: SafFileWriter.resolveDisplayName(appContext, uri)
        return SavedFolderInfo(uri, name, false, null)
    }

    data class SavedFolderInfo(
        val uri: Uri?,
        val displayName: String,
        val isDefault: Boolean,
        val warning: String?
    )

    fun saveCustomFolder(treeUri: Uri): Result<String> {
        if (!SafFileWriter.persistTreePermission(appContext, treeUri)) {
            return Result.failure(SecurityException("Could not keep access to that folder."))
        }
        val displayName = SafFileWriter.resolveDisplayName(appContext, treeUri)
        DeviceManager.saveDefaultSaveDirectoryWithName(appContext, treeUri.toString(), displayName)
        return Result.success(displayName)
    }

    fun resetSaveFolderToDefault() {
        DeviceManager.clearDefaultSaveDirectory(appContext)
    }

    suspend fun fetchCloudQuota(): Result<CloudQuotaStatusResponse> = withContext(Dispatchers.IO) {
        if (!DeviceManager.isPaired(appContext)) {
            return@withContext Result.failure(IllegalStateException("Device is not paired."))
        }
        runCatching { CloudTransferApi.getQuotaStatus(appContext) }
    }

    fun clearLocalClipboardHistory() {
        historyRepository.clearAll()
    }

    suspend fun checkForUpdates(forceRefresh: Boolean): GithubUpdateChecker.UpdateCheckResult {
        return GithubUpdateChecker.checkForUpdateDetailed(appContext, forceRefresh)
    }

    // Safely unpairs locally even if Firestore is unreachable (e.g. offline mode).
    // Preserves local clipboard history and user Settings preferences.
    suspend fun resetPairing(): Boolean = withContext(Dispatchers.IO) {
        CloudTransferCoordinator.cancelAllForOfflineMode(appContext)
        LocalSyncManager.cancelAllTransfers(appContext)
        MacPushReceiver.stop()
        runCatching {
            appContext.stopService(android.content.Intent(appContext, MacPushForegroundService::class.java))
        }
        val wasLocalOnly = DeviceManager.isFullOfflineModeEnabled(appContext)
        val pairingId = DeviceManager.getPairingId(appContext)

        if (!wasLocalOnly && !pairingId.isNullOrBlank()) {
            val remoteDeleted = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    FirestoreManager.clearPairing(
                        context = appContext,
                        onSuccess = { if (cont.isActive) cont.resume(true) },
                        onFailure = { if (cont.isActive) cont.resume(false) }
                    )
                }
            } ?: false
            if (!remoteDeleted) {
                // Still clear local pairing so the user is never stuck in a broken state.
                DeviceManager.clearPairing(appContext)
            }
        } else {
            DeviceManager.clearPairing(appContext)
        }
        DeviceManager.clearMacLocalEndpoint(appContext)
        AndroidSharedSettingsCoordinator.onPairingCleared()
        true
    }
}
