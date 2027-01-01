package com.bunty.clipsync.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.bunty.clipsync.AutoCloudNetwork
import com.bunty.clipsync.DeviceManager
import com.bunty.clipsync.LocalSyncManager

// Single source of truth for whether an automatic cloud transfer action is permitted.
// Keeping these rules here prevents LocalSyncManager and CloudTransferCoordinator from drifting apart.
object CloudTransferPolicy {

    enum class TriggerReason {
        DIFFERENT_NETWORK, // Local LAN unreachable before transfer started
        LOCAL_UNREACHABLE,
        WIFI_DISCONNECT,   // Active transfer lost Wi-Fi transport
        WIFI_STALL         // Active TCP transfer hit STALL_TIMEOUT_MS (30s) while Wi-Fi stayed up
    }

    fun isCloudAllowedRightNow(context: Context, reason: TriggerReason): Boolean {
        // Hard master kill-switch: Full Offline Mode overrides all cloud toggles.
        if (DeviceManager.isFullOfflineModeEnabled(context)) return false

        val toggleEnabled = isToggleEnabledFor(
            reason = reason,
            autoSendDifferentNetwork = DeviceManager.isAutoSendViaCloudDifferentNetworksEnabled(context),
            continueOnDisconnect = DeviceManager.isAutoContinueViaCloudOnWifiDisconnectEnabled(context),
            fallbackOnStall = DeviceManager.isFallbackToCloudOnWifiStallEnabled(context),
            onSameLanAsMac = LocalSyncManager.isOnSameLanAsMac(context)
        )
        if (!toggleEnabled) return false

        return isActiveNetworkAllowedForAutoCloud(context)
    }

    internal fun isToggleEnabledFor(
        reason: TriggerReason,
        autoSendDifferentNetwork: Boolean,
        continueOnDisconnect: Boolean,
        fallbackOnStall: Boolean,
        onSameLanAsMac: Boolean
    ): Boolean = when (reason) {
        TriggerReason.DIFFERENT_NETWORK -> autoSendDifferentNetwork
        TriggerReason.LOCAL_UNREACHABLE -> autoSendDifferentNetwork || fallbackOnStall
        TriggerReason.WIFI_DISCONNECT -> continueOnDisconnect || (autoSendDifferentNetwork && !onSameLanAsMac)
        TriggerReason.WIFI_STALL -> fallbackOnStall || (autoSendDifferentNetwork && !onSameLanAsMac)
    }

    fun isActiveNetworkAllowedForAutoCloud(context: Context): Boolean {
        if (DeviceManager.isFullOfflineModeEnabled(context)) return false
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false

        return when (DeviceManager.getAutoCloudNetwork(context)) {
            AutoCloudNetwork.WIFI_ONLY ->
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            AutoCloudNetwork.WIFI_AND_MOBILE ->
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }
    }
}
