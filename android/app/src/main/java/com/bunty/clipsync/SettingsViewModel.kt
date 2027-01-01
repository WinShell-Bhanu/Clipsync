package com.bunty.clipsync

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = SettingsRepository(application)

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val _events = Channel<SettingsEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var isFetchingQuota = false
    private var lastLiveRefreshMs = 0L

    init {
        viewModelScope.launch(Dispatchers.IO) {
            AndroidSharedSettingsCoordinator.ensureInitialized(application)
            val initial = buildInitialState()
            lastLiveRefreshMs = System.currentTimeMillis()
            _uiState.value = initial
            withContext(Dispatchers.Main) {
                refreshQuota()
            }
        }
        viewModelScope.launch {
            AndroidSharedSettingsCoordinator.sessionState.collect { session ->
                _uiState.update { it.copy(bleSessionState = session) }
            }
        }
        viewModelScope.launch {
            AndroidSharedSettingsCoordinator.statusMessage.collect { msg ->
                _uiState.update { it.copy(bleStatusMessage = msg) }
            }
        }
        viewModelScope.launch {
            AndroidSharedSettingsCoordinator.sharedSnapshot.collect { snap ->
                val wasOffline = _uiState.value.fullOfflineMode
                _uiState.update {
                    it.copy(
                        sharedRevision = snap.rev,
                        fullOfflineMode = snap.off,
                        autoSendViaCloudDifferentNetworks = snap.asc,
                        autoContinueViaCloudOnWifiDisconnect = snap.acd,
                        fallbackToCloudOnWifiStall = snap.fcs,
                        ultraFastModePolicy = snap.ultraFastPolicy
                    )
                }
                if (wasOffline && !snap.off) {
                    refreshQuota()
                }
            }
        }
        viewModelScope.launch {
            com.bunty.clipsync.cloud.CloudTransferCoordinator.quotaRefreshTick.collect { tick ->
                if (tick > 0L) {
                    refreshQuota()
                }
            }
        }
        viewModelScope.launch {
            repository.autoCloudNetwork.collect { value ->
                _uiState.update { it.copy(autoCloudNetwork = value) }
            }
        }
        viewModelScope.launch {
            repository.historyList.collect { items ->
                _uiState.update { it.copy(historyCount = items.size) }
            }
        }
    }

    fun onSettingsEntered() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            AndroidSharedSettingsCoordinator.enterSettings(app)
        }
        // Avoid duplicating the heavy SAF + permission IPC read immediately after init() completes.
        if (System.currentTimeMillis() - lastLiveRefreshMs > 500L) {
            refreshLiveStatus()
        }
    }

    fun onSettingsExited() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            AndroidSharedSettingsCoordinator.exitSettings(app)
        }
    }

    fun onRetryBleSync() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            AndroidSharedSettingsCoordinator.retryHandshake(app)
        }
    }

    private fun buildInitialState(): SettingsUiState {
        val folderInfo = repository.readSavedFolderInfo()
        return SettingsUiState(
            isPaired = repository.isPaired(),
            permissions = repository.readPermissionStatuses(),
            fullOfflineMode = repository.fullOfflineMode.value,
            autoSendViaCloudDifferentNetworks = repository.autoSendCloudDiffNet.value,
            autoContinueViaCloudOnWifiDisconnect = repository.autoContinueCloudDisconnect.value,
            fallbackToCloudOnWifiStall = repository.fallbackCloudStall.value,
            autoCloudNetwork = repository.autoCloudNetwork.value,
            ultraFastModePolicy = repository.ultraFastModePolicy.value,
            saveFolderName = folderInfo.displayName,
            isDefaultSaveFolder = folderInfo.isDefault,
            savedFolderUri = folderInfo.uri,
            folderWarning = folderInfo.warning,
            historyCount = repository.historyList.value.size,
            installedVersionName = repository.getInstalledVersionName()
        )
    }

    // Called on ON_RESUME so OS permission changes, revoked folder grants, and ONCE resets appear immediately.
    // All disk/SAF/Binder IPC work runs on Dispatchers.IO to keep tab transitions jank-free.
    fun refreshLiveStatus() {
        lastLiveRefreshMs = System.currentTimeMillis()
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                repository.refreshUltraFastPolicyFromStorage()
                Triple(
                    repository.isPaired(),
                    repository.readPermissionStatuses(),
                    repository.readSavedFolderInfo()
                )
            }
            val (paired, perms, folderInfo) = snapshot
            _uiState.update {
                it.copy(
                    isPaired = paired,
                    permissions = perms,
                    saveFolderName = folderInfo.displayName,
                    isDefaultSaveFolder = folderInfo.isDefault,
                    savedFolderUri = folderInfo.uri,
                    folderWarning = folderInfo.warning
                )
            }
            refreshQuota()
        }
    }

    fun refreshQuota() {
        if (isFetchingQuota || _uiState.value.fullOfflineMode || !repository.isPaired()) return
        isFetchingQuota = true
        _uiState.update { it.copy(quota = it.quota.copy(isLoading = true, errorMessage = null)) }
        viewModelScope.launch {
            val result = repository.fetchCloudQuota()
            result.onSuccess { res ->
                val resetEpoch = runCatching { Instant.parse(res.resetAtUtc).toEpochMilli() }.getOrNull()
                _uiState.update {
                    it.copy(
                        quota = CloudQuotaUiState(
                            isLoading = false,
                            bytesUsed = res.bytesUsed.coerceAtLeast(0L),
                            bytesReserved = res.bytesReserved.coerceAtLeast(0L),
                            dailyLimitBytes = res.dailyLimit.coerceAtLeast(1L),
                            resetAtEpochMs = resetEpoch,
                            isStale = false,
                            errorMessage = null
                        )
                    )
                }
            }.onFailure { err ->
                android.util.Log.e("SettingsViewModel", "Failed to fetch cloud quota", err)
                val friendlyMessage = when (err) {
                    is com.bunty.clipsync.cloud.CloudApiException -> err.message
                    is java.io.IOException -> "Network unavailable"
                    else -> "Quota temporarily unavailable"
                }
                _uiState.update {
                    it.copy(
                        quota = it.quota.copy(
                            isLoading = false,
                            isStale = true,
                            errorMessage = friendlyMessage
                        )
                    )
                }
            }
            isFetchingQuota = false
        }
    }

    fun onFullOfflineModeChanged(enabled: Boolean) {
        AndroidSharedSettingsCoordinator.requestUpdate(getApplication()) { it.copy(off = enabled) }
    }

    fun onAutoSendCloudDiffNetChanged(enabled: Boolean) {
        AndroidSharedSettingsCoordinator.requestUpdate(getApplication()) { it.copy(asc = enabled) }
    }

    fun onAutoContinueCloudDisconnectChanged(enabled: Boolean) {
        AndroidSharedSettingsCoordinator.requestUpdate(getApplication()) { it.copy(acd = enabled) }
    }

    fun onFallbackCloudStallChanged(enabled: Boolean) {
        AndroidSharedSettingsCoordinator.requestUpdate(getApplication()) { it.copy(fcs = enabled) }
    }

    fun onAutoCloudNetworkSelected(network: AutoCloudNetwork) =
        repository.setAutoCloudNetwork(network)

    fun onUltraFastPolicySelected(policy: UltraFastModePolicy) {
        val state = _uiState.value
        if (!state.bleSessionState.canEditSharedSettings) {
            sendEvent(SettingsEvent.ShowMessage("Connect to your paired Mac via Bluetooth to change shared settings"))
            return
        }
        if (policy != UltraFastModePolicy.OFF && state.ultraFastModePolicy == UltraFastModePolicy.OFF) {
            _uiState.update { it.copy(pendingUltraFastConfirm = policy) }
        } else {
            AndroidSharedSettingsCoordinator.requestUpdate(getApplication()) { it.withUltraFastPolicy(policy) }
        }
    }

    fun onConfirmUltraFastPolicy() {
        val policy = _uiState.value.pendingUltraFastConfirm ?: return
        _uiState.update { it.copy(pendingUltraFastConfirm = null) }
        AndroidSharedSettingsCoordinator.requestUpdate(getApplication()) { it.withUltraFastPolicy(policy) }
    }

    fun onDismissUltraFastPolicy() {
        _uiState.update { it.copy(pendingUltraFastConfirm = null) }
    }

    fun onSaveFolderSelected(treeUri: Uri) {
        repository.saveCustomFolder(treeUri)
            .onSuccess { displayName ->
                _uiState.update {
                    it.copy(
                        savedFolderUri = treeUri,
                        saveFolderName = displayName,
                        isDefaultSaveFolder = false,
                        folderWarning = null
                    )
                }
                sendEvent(SettingsEvent.ShowMessage("Incoming files will save to $displayName"))
            }
            .onFailure { err ->
                sendEvent(SettingsEvent.ShowMessage(err.message ?: "Could not select folder"))
            }
    }

    fun onResetSaveFolderToDefault() {
        repository.resetSaveFolderToDefault()
        _uiState.update {
            it.copy(
                savedFolderUri = null,
                saveFolderName = "Downloads",
                isDefaultSaveFolder = true,
                folderWarning = null
            )
        }
        sendEvent(SettingsEvent.ShowMessage("Save location reset to Downloads"))
    }

    fun onClearHistoryConfirmed() {
        if (_uiState.value.isClearingHistory) return
        _uiState.update { it.copy(isClearingHistory = true) }
        viewModelScope.launch {
            repository.clearLocalClipboardHistory()
            _uiState.update { it.copy(isClearingHistory = false) }
            sendEvent(SettingsEvent.ShowMessage("Clipboard history cleared from this device"))
        }
    }

    fun onResetPairingConfirmed() {
        if (_uiState.value.isResettingPairing) return
        _uiState.update { it.copy(isResettingPairing = true) }
        viewModelScope.launch {
            repository.resetPairing()
            _uiState.update {
                it.copy(
                    isResettingPairing = false,
                    isPaired = false,
                    quota = CloudQuotaUiState()
                )
            }
            sendEvent(SettingsEvent.PairingResetCompleted)
        }
    }

    fun onCheckForUpdatesClicked() {
        val current = _uiState.value.updateState
        if (current is UpdateCheckUiState.Checking) return
        if (current is UpdateCheckUiState.Available) {
            sendEvent(
                SettingsEvent.OpenUpdateDialog(
                    UpdateNotificationManager.UpdateInfo(
                        version = current.release.version,
                        downloadUrl = current.release.downloadUrl,
                        releaseNotes = current.release.releaseNotes
                    )
                )
            )
            return
        }
        _uiState.update { it.copy(updateState = UpdateCheckUiState.Checking) }
        viewModelScope.launch {
            when (val res = repository.checkForUpdates(forceRefresh = true)) {
                is GithubUpdateChecker.UpdateCheckResult.UpToDate -> {
                    _uiState.update { it.copy(updateState = UpdateCheckUiState.UpToDate) }
                }
                is GithubUpdateChecker.UpdateCheckResult.UpdateAvailable -> {
                    _uiState.update { it.copy(updateState = UpdateCheckUiState.Available(res.release)) }
                    sendEvent(
                        SettingsEvent.OpenUpdateDialog(
                            UpdateNotificationManager.UpdateInfo(
                                version = res.release.version,
                                downloadUrl = res.release.downloadUrl,
                                releaseNotes = res.release.releaseNotes
                            )
                        )
                    )
                }
                is GithubUpdateChecker.UpdateCheckResult.Error -> {
                    _uiState.update { it.copy(updateState = UpdateCheckUiState.Error(res.message)) }
                }
            }
        }
    }

    private fun sendEvent(event: SettingsEvent) {
        viewModelScope.launch { _events.send(event) }
    }
}
