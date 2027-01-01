package com.bunty.clipsync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Separates Internet connectivity, Wi-Fi/hotspot interface, same-LAN reachability,
 * BLE control channel, and active transfer health into distinct dimensions with
 * hysteresis/debouncing so transient network churn never flaps the UI to "Disconnected".
 */
object NetworkStatusMonitor {

    enum class ActiveTransport {
        NONE,
        LAN,
        CLOUD
    }

    data class NetworkStatusSnapshot(
        val hasInternet: Boolean = false,
        val wifiConnected: Boolean = false,
        val cellularConnected: Boolean = false,
        val sameLanAsMac: Boolean = false,
        val macIpKnown: Boolean = false,
        val bleConnected: Boolean = false,
        val activeTransport: ActiveTransport = ActiveTransport.NONE,
        val lastByteActivityMs: Long = 0L,
        val healthPercent: Int = 100
    ) {
        val isTransferRecentlyActive: Boolean
            get() = activeTransport != ActiveTransport.NONE &&
                lastByteActivityMs > 0L &&
                (System.currentTimeMillis() - lastByteActivityMs) < ACTIVE_GRACE_MS

        val displayNetworkLabel: String
            get() = when {
                activeTransport == ActiveTransport.CLOUD && wifiConnected -> "Wi-Fi (Cloud)"
                activeTransport == ActiveTransport.CLOUD -> "Mobile Data (Cloud)"
                activeTransport == ActiveTransport.LAN && isTransferRecentlyActive -> "Same network as Mac"
                sameLanAsMac -> "Same network as Mac"
                wifiConnected && macIpKnown -> "Different network than Mac"
                wifiConnected -> "Wi-Fi connected"
                cellularConnected && hasInternet -> "Mobile Data"
                bleConnected -> "Bluetooth only"
                else -> "Disconnected"
            }

        val transportBadge: String
            get() = when {
                activeTransport == ActiveTransport.CLOUD -> "Internet (R2)"
                sameLanAsMac || wifiConnected -> "Wi-Fi"
                cellularConnected && hasInternet -> "Cellular"
                bleConnected -> "BLE"
                else -> "Offline"
            }
    }

    private const val TAG = "NetworkStatusMonitor"
    private const val ACTIVE_GRACE_MS = 15_000L
    private const val LOSS_DEBOUNCE_MS = 2_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _snapshot = MutableStateFlow(NetworkStatusSnapshot())
    val snapshot: StateFlow<NetworkStatusSnapshot> = _snapshot.asStateFlow()

    @Volatile private var initialized = false
    private var appContext: Context? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var refreshJob: Job? = null
    private var lossDebounceJob: Job? = null
    private var consecutiveLanMisses = 0
    @Volatile private var lastActivityTransport: ActiveTransport = ActiveTransport.NONE
    @Volatile private var lastActivityMs: Long = 0L

    @Synchronized
    fun ensureStarted(context: Context) {
        if (initialized) return
        initialized = true
        val ctx = context.applicationContext ?: context
        appContext = ctx

        // Observe BLE control-channel state.
        scope.launch {
            MacPushReceiver.isConnectedFlow.collect { bleUp ->
                updateSnapshot { current ->
                    val next = current.copy(bleConnected = bleUp)
                    next.copy(healthPercent = computeHealth(next))
                }
            }
        }

        // Register ConnectivityManager callback for Internet / Wi-Fi / Cellular changes.
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    lossDebounceJob?.cancel()
                    scheduleRefresh(delayMs = 150L)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    scheduleRefresh(delayMs = 150L)
                }

                override fun onLost(network: Network) {
                    lossDebounceJob?.cancel()
                    lossDebounceJob = scope.launch {
                        delay(LOSS_DEBOUNCE_MS)
                        refreshNow()
                    }
                }
            }
            runCatching {
                cm.registerNetworkCallback(req, cb)
                networkCallback = cb
            }.onFailure {
                Log.w(TAG, "Failed registering network callback: ${it.message}")
            }
        }

        // Perform initial off-main-thread probe.
        scheduleRefresh(delayMs = 0L)
    }

    fun recordTransferActivity(transport: ActiveTransport, bytesDelta: Long = 0L) {
        val now = System.currentTimeMillis()
        lastActivityTransport = transport
        if (bytesDelta > 0L || lastActivityMs == 0L) {
            lastActivityMs = now
        }
        updateSnapshot { current ->
            val next = current.copy(
                activeTransport = transport,
                lastByteActivityMs = lastActivityMs,
                sameLanAsMac = if (transport == ActiveTransport.LAN) true else current.sameLanAsMac
            )
            next.copy(healthPercent = computeHealth(next))
        }
    }

    fun clearActiveTransfer() {
        lastActivityTransport = ActiveTransport.NONE
        updateSnapshot { current ->
            val next = current.copy(activeTransport = ActiveTransport.NONE)
            next.copy(healthPercent = computeHealth(next))
        }
    }

    fun requestRefresh() {
        scheduleRefresh(delayMs = 0L)
    }

    private fun scheduleRefresh(delayMs: Long) {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            refreshNow()
        }
    }

    private fun refreshNow() {
        val ctx = appContext ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = cm?.activeNetwork
        val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }

        var hasInternet = false
        var wifi = false
        var cellular = false

        if (caps != null) {
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }

        // Also inspect all networks briefly in case cellular is secondary while Wi-Fi has no Internet.
        if (cm != null && (!wifi || !cellular || !hasInternet)) {
            @Suppress("DEPRECATION")
            val allNetworks = runCatching { cm.allNetworks }.getOrDefault(emptyArray())
            for (net in allNetworks) {
                val c = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = true
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cellular = true
                if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) {
                    hasInternet = true
                }
            }
        }

        val localIps = LocalSyncManager.getLocalIpv4Addresses()
        val macIp = DeviceManager.getMacLocalIp(ctx)
        val hasLocalIface = localIps.isNotEmpty()
        if (hasLocalIface) wifi = true
        val rawSameLan = !macIp.isNullOrEmpty() &&
            localIps.any { it.substringBeforeLast(".") == macIp.substringBeforeLast(".") }

        val recentlyActiveLan = lastActivityTransport == ActiveTransport.LAN &&
            (System.currentTimeMillis() - lastActivityMs) < ACTIVE_GRACE_MS

        // Apply hysteresis: require 2 consecutive misses before clearing sameLanAsMac / wifi.
        val current = _snapshot.value
        val effectiveSameLan = when {
            rawSameLan || recentlyActiveLan -> {
                consecutiveLanMisses = 0
                true
            }
            current.sameLanAsMac && consecutiveLanMisses < 1 -> {
                consecutiveLanMisses++
                true
            }
            else -> {
                consecutiveLanMisses++
                false
            }
        }

        val next = current.copy(
            hasInternet = hasInternet,
            wifiConnected = wifi || effectiveSameLan,
            cellularConnected = cellular,
            sameLanAsMac = effectiveSameLan,
            macIpKnown = !macIp.isNullOrEmpty(),
            bleConnected = MacPushReceiver.isConnectedFlow.value,
            activeTransport = lastActivityTransport,
            lastByteActivityMs = lastActivityMs
        )
        _snapshot.value = next.copy(healthPercent = computeHealth(next))
    }

    private fun computeHealth(snap: NetworkStatusSnapshot): Int {
        var score = 0
        if (snap.sameLanAsMac || (snap.activeTransport == ActiveTransport.CLOUD && snap.hasInternet)) {
            score += 60
        } else if (snap.wifiConnected || snap.hasInternet) {
            score += 40
        } else if (snap.cellularConnected) {
            score += 20
        }
        if (snap.bleConnected) score += 30
        if (snap.isTransferRecentlyActive || snap.activeTransport == ActiveTransport.NONE) {
            score += 10
        }
        return score.coerceIn(0, 100)
    }

    private inline fun updateSnapshot(transform: (NetworkStatusSnapshot) -> NetworkStatusSnapshot) {
        _snapshot.value = transform(_snapshot.value)
    }
}
