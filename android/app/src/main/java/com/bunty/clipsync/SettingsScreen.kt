package com.bunty.clipsync

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

// Sits transparently inside NewHomeScreen, inheriting the root MeshBackground from MainActivity.kt.
// Do NOT add another MeshBackground or opaque background here.
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    onPairingReset: () -> Unit = {},
    onShowUpdateDialog: (UpdateNotificationManager.UpdateInfo) -> Unit = {},
    viewModel: SettingsViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // Android 13+ notification runtime prompt; falls back to OS notification settings if denied.
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            PermissionHelper.openNotificationSettings(context)
        }
        viewModel.refreshLiveStatus()
    }

    // SAF folder picker (persists long-lived URI grant inside SettingsRepository).
    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.onSaveFolderSelected(uri)
        }
    }

    // Re-check actual OS permission state & folder grants and manage BLE shared-settings lease.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.onSettingsEntered()
                Lifecycle.Event.ON_STOP -> viewModel.onSettingsExited()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onSettingsExited()
        }
    }

    state.pendingUltraFastConfirm?.let { policy ->
        AlertDialog(
            onDismissRequest = viewModel::onDismissUltraFastPolicy,
            title = { Text("Enable Unencrypted LAN Transfer?") },
            text = {
                Text(
                    "UltraFast LAN Transfer disables encryption on local Wi-Fi file transfers for maximum speed. Cloud transfers stay end-to-end encrypted. Only use this on a trusted home network."
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::onConfirmUltraFastPolicy) {
                    Text("Enable ${policy.label}", color = SettingsColors.ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::onDismissUltraFastPolicy) {
                    Text("Cancel")
                }
            }
        )
    }

    // One-time side effects (toasts, update dialog, post-reset navigation).
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is SettingsEvent.ShowMessage -> {
                    Toast.makeText(context, event.text, Toast.LENGTH_SHORT).show()
                }
                is SettingsEvent.PairingResetCompleted -> {
                    Toast.makeText(context, "Pairing reset", Toast.LENGTH_SHORT).show()
                    onPairingReset()
                }
                is SettingsEvent.OpenUpdateDialog -> {
                    onShowUpdateDialog(event.updateInfo)
                }
            }
        }
    }

    SettingsScreenContent(
        state = state,
        contentPadding = contentPadding,
        onRetryQuota = viewModel::refreshQuota,
        onRetryBleSync = viewModel::onRetryBleSync,
        onFixPermission = { type ->
            when (type) {
                SettingsPermissionType.DISPLAY_OVER_APPS -> PermissionHelper.requestOverlay(context)
                SettingsPermissionType.ACCESSIBILITY -> PermissionHelper.requestAccessibility(context)
                SettingsPermissionType.NOTIFICATIONS -> {
                    if (Build.VERSION.SDK_INT >= 33) {
                        val runtimeGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        if (runtimeGranted) {
                            // Runtime permission is granted, so the OS app-level toggle is off.
                            PermissionHelper.openNotificationSettings(context)
                        } else {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    } else {
                        PermissionHelper.openNotificationSettings(context)
                    }
                }
            }
        },
        onFullOfflineModeChanged = viewModel::onFullOfflineModeChanged,
        onAutoSendCloudChanged = viewModel::onAutoSendCloudDiffNetChanged,
        onAutoContinueDisconnectChanged = viewModel::onAutoContinueCloudDisconnectChanged,
        onFallbackStallChanged = viewModel::onFallbackCloudStallChanged,
        onAutoCloudNetworkSelected = viewModel::onAutoCloudNetworkSelected,
        onUltraFastPolicySelected = viewModel::onUltraFastPolicySelected,
        onChangeFolderClick = {
            runCatching { folderPickerLauncher.launch(state.savedFolderUri) }
                .onFailure {
                    Toast.makeText(context, "No folder picker available on this device", Toast.LENGTH_SHORT).show()
                }
        },
        onResetFolderClick = viewModel::onResetSaveFolderToDefault,
        onResetPairingConfirmed = viewModel::onResetPairingConfirmed,
        onClearHistoryConfirmed = viewModel::onClearHistoryConfirmed,
        onSupportClick = {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(CLIPSYNC_SUPPORT_URL)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, "No browser app found to open support link", Toast.LENGTH_SHORT).show()
            }
        },
        onCheckUpdatesClick = viewModel::onCheckForUpdatesClicked,
        modifier = modifier
    )
}

// Stateless content composable so @Preview works cleanly without a ViewModel.
@Composable
fun SettingsScreenContent(
    state: SettingsUiState,
    contentPadding: PaddingValues,
    onRetryQuota: () -> Unit,
    onRetryBleSync: () -> Unit = {},
    onFixPermission: (SettingsPermissionType) -> Unit,
    onFullOfflineModeChanged: (Boolean) -> Unit,
    onAutoSendCloudChanged: (Boolean) -> Unit,
    onAutoContinueDisconnectChanged: (Boolean) -> Unit,
    onFallbackStallChanged: (Boolean) -> Unit,
    onAutoCloudNetworkSelected: (AutoCloudNetwork) -> Unit,
    onUltraFastPolicySelected: (UltraFastModePolicy) -> Unit,
    onChangeFolderClick: () -> Unit,
    onResetFolderClick: () -> Unit,
    onResetPairingConfirmed: () -> Unit,
    onClearHistoryConfirmed: () -> Unit,
    onSupportClick: () -> Unit,
    onCheckUpdatesClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val canEditShared = state.bleSessionState.canEditSharedSettings
    val cloudControlsEnabled = canEditShared && !state.fullOfflineMode
    val localCloudNetworkEnabled = !state.fullOfflineMode

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = SettingsDimens.ScreenHorizontalPadding),
        contentPadding = PaddingValues(
            top = 72.dp + contentPadding.calculateTopPadding(),
            bottom = 150.dp
        )
    ) {
        item {
            SettingsScreenTitle(
                text = "Settings",
                modifier = Modifier.padding(start = 4.dp, bottom = 18.dp)
            )
        }

        // A. Cloud Daily Quota
        item {
            SettingsQuotaCard(
                quota = state.quota,
                fullOfflineMode = state.fullOfflineMode,
                onRetry = onRetryQuota
            )
        }

        // B. System Health
        item {
            SettingsSectionHeader(text = "System Health", isBold = false)
            SettingsPermissionsCard(
                permissions = state.permissions,
                missingCount = state.missingPermissionsCount,
                onFixClick = onFixPermission
            )
        }

        // C. Sync Mode & Cloud Fallback
        item {
            SettingsSectionHeader(text = "Sync Mode & Cloud Fallback")
            SettingsBleStatusBanner(
                sessionState = state.bleSessionState,
                statusMessage = state.bleStatusMessage,
                onRetry = onRetryBleSync
            )
            Spacer(modifier = Modifier.height(SettingsDimens.CardSpacing))
            Column(verticalArrangement = Arrangement.spacedBy(SettingsDimens.CardSpacing)) {
                SettingsToggleCard(
                    title = "Full Offline Mode",
                    subtitle = "BLE & Wi-Fi only. Zero cloud or internet usage.",
                    iconRawResId = R.raw.settings_full_offline,
                    checked = state.fullOfflineMode,
                    enabled = canEditShared,
                    onCheckedChange = onFullOfflineModeChanged
                )
                SettingsToggleCard(
                    title = "Auto-send via Cloud on different networks",
                    iconRawResId = R.raw.settings_cloud_upload,
                    checked = state.autoSendViaCloudDifferentNetworks,
                    enabled = cloudControlsEnabled,
                    onCheckedChange = onAutoSendCloudChanged
                )
                SettingsToggleCard(
                    title = "Auto-continue via Cloud if Wi-Fi disconnects",
                    iconRawResId = R.raw.settings_cloud_sync,
                    checked = state.autoContinueViaCloudOnWifiDisconnect,
                    enabled = cloudControlsEnabled,
                    onCheckedChange = onAutoContinueDisconnectChanged
                )
                SettingsToggleCard(
                    title = "Fallback to Cloud if local Wi-Fi stalls",
                    iconRawResId = R.raw.settings_wifi_bad,
                    checked = state.fallbackToCloudOnWifiStall,
                    enabled = cloudControlsEnabled,
                    onCheckedChange = onFallbackStallChanged
                )
                SettingsAutoCloudNetworkCard(
                    selectedNetwork = state.autoCloudNetwork,
                    enabled = localCloudNetworkEnabled,
                    onSelect = onAutoCloudNetworkSelected
                )
            }
        }

        // D & E. File Transfers
        item {
            SettingsSectionHeader(text = "File Transfers")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsDimens.CardSpacing)) {
                SettingsUltraFastCard(
                    selectedPolicy = state.ultraFastModePolicy,
                    enabled = canEditShared,
                    onSelect = onUltraFastPolicySelected
                )
                SettingsFileLocationCard(
                    folderName = state.saveFolderName,
                    isDefault = state.isDefaultSaveFolder,
                    folderWarning = state.folderWarning,
                    onChangeFolderClick = onChangeFolderClick,
                    onResetToDefaultClick = onResetFolderClick
                )
            }
        }

        // F & G. Privacy and Troubleshooting
        item {
            SettingsSectionHeader(text = "Privacy and Troubleshooting")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsDimens.CardSpacing)) {
                SettingsResetPairingSlider(
                    isResetting = state.isResettingPairing,
                    enabled = state.isPaired,
                    onResetConfirmed = onResetPairingConfirmed
                )
                SettingsClearHistoryCard(
                    historyCount = state.historyCount,
                    isClearing = state.isClearingHistory,
                    onConfirmClear = onClearHistoryConfirmed
                )
            }
        }

        // H & I. Support and Info
        item {
            SettingsSectionHeader(text = "Support and Info")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsDimens.CardSpacing)) {
                SettingsSupportCard(onSupportClick = onSupportClick)
                SettingsUpdateCard(
                    installedVersion = state.installedVersionName,
                    updateState = state.updateState,
                    onCheckUpdatesClick = onCheckUpdatesClick
                )
            }
        }

        item { Spacer(modifier = Modifier.height(24.dp)) }
    }
}

@Composable
private fun SettingsBleStatusBanner(
    sessionState: SettingsSessionState,
    statusMessage: String?,
    onRetry: () -> Unit
) {
    val visible = !((sessionState is SettingsSessionState.ReadyToEdit || sessionState is SettingsSessionState.Updating) && statusMessage == null)

    val isBusy = sessionState is SettingsSessionState.SyncingSnapshot ||
        sessionState is SettingsSessionState.Connecting ||
        sessionState is SettingsSessionState.Reconnecting ||
        sessionState is SettingsSessionState.Updating
    val showRetry = sessionState is SettingsSessionState.Disconnected ||
        (sessionState is SettingsSessionState.Error && sessionState.canRetry)

    val text = statusMessage ?: when (sessionState) {
        is SettingsSessionState.Unpaired -> "Pair with your Mac to edit shared settings."
        is SettingsSessionState.Disconnected -> sessionState.reason
        is SettingsSessionState.Connecting -> "Connecting to Mac via Bluetooth…"
        is SettingsSessionState.SyncingSnapshot -> "Syncing shared settings with Mac…"
        is SettingsSessionState.Updating -> "Saving change on both devices…"
        is SettingsSessionState.ReadOnlyPeerEditing -> "Settings currently being edited on ${sessionState.peerName} (read-only)."
        is SettingsSessionState.ReadOnlySchemaMismatch -> "Incompatible settings version (${sessionState.peerVersion}). Update both apps."
        is SettingsSessionState.Reconnecting -> "Reconnecting to Mac…"
        is SettingsSessionState.Error -> sessionState.message
        is SettingsSessionState.ReadyToEdit -> "Synced with Mac"
    }

    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) +
            androidx.compose.animation.expandVertically(ClipSyncMotion.smoothSpring()),
        exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(140)) +
            androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(140))
    ) {
        SettingsGlassCard(
            backgroundColor = SettingsColors.CardGlass80,
            shape = RoundedCornerShape(18.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = SettingsColors.PrimaryBlue
                    )
                }
                ClipSyncCrossfadeText(
                    text = text,
                    fontFamily = SettingsRobotoFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.sp,
                    color = SettingsColors.BodyBlack,
                    maxLines = 2,
                    verticalOffsetDp = 2f,
                    modifier = Modifier.weight(1f)
                )
                if (showRetry) {
                    Text(
                        text = "Retry",
                        fontFamily = SettingsRobotoFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        color = SettingsColors.PrimaryBlue,
                        modifier = Modifier
                            .tactileClickable(
                                pressedScale = 0.92f,
                                haptic = HapticKind.VIRTUAL_KEY,
                                onClick = onRetry
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 1600)
@Composable
private fun SettingsScreenPreview() {
    ClipSyncTheme {
        // Preview explicitly reuses the real existing MeshBackground composable unchanged.
        MeshBackground(isPaused = true) {
            SettingsScreenContent(
                state = SettingsUiState(
                    isPaired = true,
                    quota = CloudQuotaUiState(
                        bytesUsed = 751_619_276L,
                        dailyLimitBytes = 1_073_741_824L,
                        resetAtEpochMs = System.currentTimeMillis() + 8_040_000L
                    ),
                    installedVersionName = "3.0.0",
                    historyCount = 12
                ),
                contentPadding = PaddingValues(0.dp),
                onRetryQuota = {},
                onFixPermission = {},
                onFullOfflineModeChanged = {},
                onAutoSendCloudChanged = {},
                onAutoContinueDisconnectChanged = {},
                onFallbackStallChanged = {},
                onAutoCloudNetworkSelected = {},
                onUltraFastPolicySelected = {},
                onChangeFolderClick = {},
                onResetFolderClick = {},
                onResetPairingConfirmed = {},
                onClearHistoryConfirmed = {},
                onSupportClick = {},
                onCheckUpdatesClick = {}
            )
        }
    }
}
