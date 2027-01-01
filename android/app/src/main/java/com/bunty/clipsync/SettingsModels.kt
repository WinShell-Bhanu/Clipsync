package com.bunty.clipsync

import android.net.Uri

// Controls which network transports are allowed for automatic cloud transfers.
// Persisted as its stable storageKey in EncryptedSharedPreferences via DeviceManager.
enum class AutoCloudNetwork(val storageKey: String, val label: String) {
    WIFI_ONLY("wifi_only", "WiFi Only"),
    WIFI_AND_MOBILE("wifi_and_mobile", "WiFi + Mobile Data");

    companion object {
        fun fromStorageKey(value: String?): AutoCloudNetwork =
            entries.firstOrNull { it.storageKey == value } ?: WIFI_ONLY
    }
}

// Controls UltraFast (unencrypted zero-copy) LAN file transfers.
// Replaces the legacy single boolean so "Once" vs "Always On" survives restarts cleanly.
enum class UltraFastModePolicy(val storageKey: String, val label: String) {
    OFF("off", "Off"),
    ONCE("once", "Once"),
    ALWAYS_ON("always_on", "Always On");

    companion object {
        fun fromStorageKey(value: String?): UltraFastModePolicy =
            entries.firstOrNull { it.storageKey == value } ?: OFF
    }
}

// The 3 permissions shown in the Fix Permissions card on the final Figma frame.
enum class SettingsPermissionType {
    DISPLAY_OVER_APPS,
    ACCESSIBILITY,
    NOTIFICATIONS
}

data class PermissionStatusItem(
    val type: SettingsPermissionType,
    val title: String,
    val isGranted: Boolean
)

// Server-authoritative quota state returned by POST /v1/getQuotaStatus.
// resetAtEpochMs is stored as epoch milliseconds so the countdown ticker never drifts.
data class CloudQuotaUiState(
    val isLoading: Boolean = false,
    val bytesUsed: Long = 0L,
    val bytesReserved: Long = 0L,
    val dailyLimitBytes: Long = 1_073_741_824L, // 1 GiB (matches DAILY_QUOTA_LIMIT_BYTES in cloudFallback.js)
    val resetAtEpochMs: Long? = null,
    val isStale: Boolean = false,
    val errorMessage: String? = null
) {
    val totalCommittedBytes: Long
        get() = (bytesUsed + bytesReserved).coerceAtLeast(0L)

    // Safe clamped progress in [0f, 1f] so division by zero or overshoot never breaks the bar.
    val usedFraction: Float
        get() = if (dailyLimitBytes <= 0L) 0f
        else (totalCommittedBytes.toFloat() / dailyLimitBytes.toFloat()).coerceIn(0f, 1f)
}

// Represents every visible state for the Check for Updates card.
sealed interface UpdateCheckUiState {
    data object Idle : UpdateCheckUiState
    data object Checking : UpdateCheckUiState
    data object UpToDate : UpdateCheckUiState
    data class Available(val release: GithubUpdateChecker.GithubRelease) : UpdateCheckUiState
    data class Error(val message: String) : UpdateCheckUiState
}

// Complete immutable snapshot rendered by SettingsScreen.
data class SettingsUiState(
    val quota: CloudQuotaUiState = CloudQuotaUiState(),
    val isPaired: Boolean = false,
    val permissions: List<PermissionStatusItem> = listOf(
        PermissionStatusItem(SettingsPermissionType.DISPLAY_OVER_APPS, "Display over apps", false),
        PermissionStatusItem(SettingsPermissionType.ACCESSIBILITY, "Accessibility", false),
        PermissionStatusItem(SettingsPermissionType.NOTIFICATIONS, "Notifications", false)
    ),
    val fullOfflineMode: Boolean = false,
    val autoSendViaCloudDifferentNetworks: Boolean = false,
    val autoContinueViaCloudOnWifiDisconnect: Boolean = false,
    val fallbackToCloudOnWifiStall: Boolean = false,
    val autoCloudNetwork: AutoCloudNetwork = AutoCloudNetwork.WIFI_ONLY,
    val ultraFastModePolicy: UltraFastModePolicy = UltraFastModePolicy.OFF,
    val saveFolderName: String = "Downloads",
    val isDefaultSaveFolder: Boolean = true,
    val savedFolderUri: Uri? = null,
    val folderWarning: String? = null,
    val isResettingPairing: Boolean = false,
    val historyCount: Int = 0,
    val isClearingHistory: Boolean = false,
    val installedVersionName: String = "",
    val updateState: UpdateCheckUiState = UpdateCheckUiState.Idle,
    val isOfflineResetWarningVisible: Boolean = false,
    val bleSessionState: SettingsSessionState = SettingsSessionState.Disconnected("Open Settings to sync with Mac."),
    val bleStatusMessage: String? = null,
    val sharedRevision: Long = 0L,
    val pendingUltraFastConfirm: UltraFastModePolicy? = null
) {
    // Dynamic aggregate count — always computed from actual OS permission checks.
    val missingPermissionsCount: Int
        get() = permissions.count { !it.isGranted }
}

// One-time UI events emitted from SettingsViewModel (toasts, dialogs, navigation).
sealed interface SettingsEvent {
    data class ShowMessage(val text: String) : SettingsEvent
    data object PairingResetCompleted : SettingsEvent
    data class OpenUpdateDialog(val updateInfo: UpdateNotificationManager.UpdateInfo) : SettingsEvent
}
