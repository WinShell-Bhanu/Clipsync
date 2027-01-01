package com.bunty.clipsync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

object DeviceManager {

    private const val PREFS_NAME = "clipsync_prefs"
    private const val ENCRYPTED_PREFS_NAME = "clipsync_prefs_secure"

    private const val KEY_PAIRED = "is_paired"
    private const val KEY_PAIRED_DEVICE_ID = "paired_device_id"
    private const val KEY_PAIRED_DEVICE_NAME = "paired_device_name"
    private const val KEY_PAIRING_ID = "pairing_id"
    private const val KEY_ENCRYPTION_KEY = "encryption_key"
    private const val KEY_ANDROID_DEVICE_ID = "android_device_id"
    private const val KEY_ANDROID_DEVICE_NAME = "android_device_name"
    private const val KEY_SYNC_TO_MAC = "sync_to_mac"
    private const val KEY_SYNC_FROM_MAC = "sync_from_mac"
    private const val KEY_REGION = "server_region"
    private const val KEY_AUTO_SYNC_OTPS = "auto_sync_otps"
    private const val KEY_AUTO_SYNC_SCREENSHOTS = "auto_sync_screenshots"
    private const val KEY_ENCRYPTION_FAILURE_POLICY = "encryption_failure_policy"
    private const val KEY_SYNC_MODE = "sync_mode"
    private const val KEY_MAC_BLE_ADDRESS = "mac_ble_address"
    private const val KEY_MAC_LOCAL_IP = "mac_local_ip"
    private const val KEY_MAC_LOCAL_PORT = "mac_local_port"
    private const val KEY_ULTRA_FAST_MODE = "ultra_fast_mode"
    private const val KEY_DEFAULT_SAVE_DIR = "default_save_dir"
    private const val KEY_MAC_CACHE_SSID = "mac_cache_ssid"

    // [SETTINGS ADDITIONS] Persisted Settings Page keys.
    private const val KEY_FULL_OFFLINE_MODE = "full_offline_mode"
    private const val KEY_AUTO_SEND_CLOUD_DIFF_NET = "auto_send_cloud_diff_net"
    private const val KEY_AUTO_CONTINUE_CLOUD_DISCONNECT = "auto_continue_cloud_disconnect"
    private const val KEY_FALLBACK_CLOUD_STALL = "fallback_cloud_stall"
    private const val KEY_AUTO_CLOUD_NETWORK = "auto_cloud_network"
    private const val KEY_ULTRA_FAST_MODE_POLICY = "ultra_fast_mode_policy"
    private const val KEY_DEFAULT_SAVE_DIR_NAME = "default_save_dir_name"
    private const val KEY_SHARED_SETTINGS_REVISION = "shared_settings_revision"
    private const val KEY_SHARED_SETTINGS_SCHEMA_VERSION = "shared_settings_schema_version"

    const val ENCRYPTION_POLICY_NEVER_ALLOW = "never_allow"
    const val ENCRYPTION_POLICY_ALWAYS_ALLOW = "always_allow"

    var initializedRegion: String = "IN"

    // ── Hot-path volatile flag caches (avoids EncryptedSharedPreferences crypto per event) ──
    @Volatile private var cachedSyncToMac: Boolean? = null
    @Volatile private var cachedSyncFromMac: Boolean? = null
    @Volatile private var cachedSyncMode: String? = null
    @Volatile private var cachedFullOfflineMode: Boolean? = null
    @Volatile private var cachedIsPaired: Boolean? = null

    // ── Received File Location helpers ────────────────────────────────────────

    fun getDefaultSaveDirectory(context: Context): String? =
        getPrefs(context).getString(KEY_DEFAULT_SAVE_DIR, null)

    fun saveDefaultSaveDirectory(context: Context, uriString: String) {
        getPrefs(context).edit().putString(KEY_DEFAULT_SAVE_DIR, uriString).commit()
    }

    // Stores a user-friendly folder name (e.g. "Clips") for UI display.
    fun getDefaultSaveDirectoryName(context: Context): String? =
        getPrefs(context).getString(KEY_DEFAULT_SAVE_DIR_NAME, null)

    fun saveDefaultSaveDirectoryWithName(context: Context, uriString: String, displayName: String) {
        getPrefs(context).edit()
            .putString(KEY_DEFAULT_SAVE_DIR, uriString)
            .putString(KEY_DEFAULT_SAVE_DIR_NAME, displayName)
            .commit()
    }

    fun clearDefaultSaveDirectory(context: Context) {
        getPrefs(context).edit()
            .remove(KEY_DEFAULT_SAVE_DIR)
            .remove(KEY_DEFAULT_SAVE_DIR_NAME)
            .commit()
    }

    // ── UltraFast LAN Transfer helpers ────────────────────────────────────────

    // Keeps legacy boolean API working while reading the new 3-state policy.
    fun isUltraFastModeEnabled(context: Context): Boolean {
        return getUltraFastModePolicy(context) != UltraFastModePolicy.OFF
    }

    fun setUltraFastModeEnabled(context: Context, enabled: Boolean) {
        val current = getUltraFastModePolicy(context)
        if (!enabled) {
            // Preserve ALWAYS_ON if a legacy caller tries to auto-reset after a single transfer.
            if (current == UltraFastModePolicy.ONCE) {
                setUltraFastModePolicy(context, UltraFastModePolicy.OFF)
            }
            getPrefs(context).edit().putBoolean(KEY_ULTRA_FAST_MODE, false).apply()
        } else {
            if (current == UltraFastModePolicy.OFF) {
                setUltraFastModePolicy(context, UltraFastModePolicy.ONCE)
            }
            getPrefs(context).edit().putBoolean(KEY_ULTRA_FAST_MODE, true).apply()
        }
    }

    fun getUltraFastModePolicy(context: Context): UltraFastModePolicy {
        val prefs = getPrefs(context)
        val stored = prefs.getString(KEY_ULTRA_FAST_MODE_POLICY, null)
        if (stored != null) return UltraFastModePolicy.fromStorageKey(stored)
        // One-time migration from legacy boolean key.
        return if (prefs.getBoolean(KEY_ULTRA_FAST_MODE, false)) {
            UltraFastModePolicy.ONCE
        } else {
            UltraFastModePolicy.OFF
        }
    }

    fun setUltraFastModePolicy(context: Context, policy: UltraFastModePolicy) {
        getPrefs(context).edit()
            .putString(KEY_ULTRA_FAST_MODE_POLICY, policy.storageKey)
            .putBoolean(KEY_ULTRA_FAST_MODE, policy != UltraFastModePolicy.OFF)
            .apply()
    }

    // Called at the end of a single transfer: resets ONCE -> OFF while leaving ALWAYS_ON active.
    fun consumeUltraFastModeIfOnce(context: Context) {
        if (getUltraFastModePolicy(context) == UltraFastModePolicy.ONCE) {
            setUltraFastModePolicy(context, UltraFastModePolicy.OFF)
        }
    }

    // ── Sync Mode & Cloud Fallback helpers ────────────────────────────────────

    fun isFullOfflineModeEnabled(context: Context): Boolean {
        cachedFullOfflineMode?.let { return it }
        val prefs = getPrefs(context)
        val value = if (prefs.contains(KEY_FULL_OFFLINE_MODE)) {
            prefs.getBoolean(KEY_FULL_OFFLINE_MODE, false)
        } else {
            // Derive initial value from existing onboarding sync_mode ("local" -> true).
            getSyncMode(context) == "local"
        }
        cachedFullOfflineMode = value
        return value
    }

    fun setFullOfflineModeEnabled(context: Context, enabled: Boolean) {
        val mode = if (enabled) "local" else "hybrid"
        cachedFullOfflineMode = enabled
        cachedSyncMode = mode
        getPrefs(context).edit()
            .putBoolean(KEY_FULL_OFFLINE_MODE, enabled)
            // Keep legacy sync_mode aligned so ClipboardAccessibilityService and LocalSyncManager agree.
            .putString(KEY_SYNC_MODE, mode)
            .apply()
        ClipboardAccessibilityService.refreshFirestoreListener()
    }

    fun isAutoSendViaCloudDifferentNetworksEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_SEND_CLOUD_DIFF_NET, false)

    fun setAutoSendViaCloudDifferentNetworksEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_SEND_CLOUD_DIFF_NET, enabled).apply()
    }

    fun isAutoContinueViaCloudOnWifiDisconnectEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_CONTINUE_CLOUD_DISCONNECT, false)

    fun setAutoContinueViaCloudOnWifiDisconnectEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_CONTINUE_CLOUD_DISCONNECT, enabled).apply()
    }

    fun isFallbackToCloudOnWifiStallEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_FALLBACK_CLOUD_STALL, false)

    fun setFallbackToCloudOnWifiStallEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_FALLBACK_CLOUD_STALL, enabled).apply()
    }

    fun getAutoCloudNetwork(context: Context): AutoCloudNetwork {
        val raw = getPrefs(context).getString(KEY_AUTO_CLOUD_NETWORK, null)
        return AutoCloudNetwork.fromStorageKey(raw)
    }

    fun setAutoCloudNetwork(context: Context, network: AutoCloudNetwork) {
        getPrefs(context).edit().putString(KEY_AUTO_CLOUD_NETWORK, network.storageKey).apply()
    }

    // ── Shared Settings Snapshot persistence (BLE sync with Mac) ─────────────

    fun getSharedSettingsRevision(context: Context): Long =
        getPrefs(context).getLong(KEY_SHARED_SETTINGS_REVISION, 0L).coerceAtLeast(0L)

    fun resetSharedSettingsRevision(context: Context) {
        getPrefs(context).edit()
            .putLong(KEY_SHARED_SETTINGS_REVISION, 0L)
            .commit()
    }

    fun readSharedSettingsSnapshot(context: Context): SharedSettingsSnapshot {
        val prefs = getPrefs(context)
        return SharedSettingsSnapshot(
            rev = prefs.getLong(KEY_SHARED_SETTINGS_REVISION, 0L).coerceAtLeast(0L),
            off = isFullOfflineModeEnabled(context),
            asc = isAutoSendViaCloudDifferentNetworksEnabled(context),
            acd = isAutoContinueViaCloudOnWifiDisconnectEnabled(context),
            fcs = isFallbackToCloudOnWifiStallEnabled(context),
            uf = getUltraFastModePolicy(context).storageKey,
            a2m = isSyncToMacEnabled(context),
            m2a = isSyncFromMacEnabled(context),
            otp = isAutoSyncOTPsEnabled(context)
        )
    }

    fun saveSharedSettingsSnapshot(context: Context, snapshot: SharedSettingsSnapshot) {
        val ufPolicy = snapshot.ultraFastPolicy
        val mode = if (snapshot.off) "local" else "hybrid"
        cachedFullOfflineMode = snapshot.off
        cachedSyncMode = mode
        cachedSyncToMac = snapshot.a2m
        cachedSyncFromMac = snapshot.m2a
        getPrefs(context).edit()
            .putLong(KEY_SHARED_SETTINGS_REVISION, snapshot.rev)
            .putInt(KEY_SHARED_SETTINGS_SCHEMA_VERSION, SharedSettingsProtocolConstants.SCHEMA_VERSION)
            .putBoolean(KEY_FULL_OFFLINE_MODE, snapshot.off)
            .putString(KEY_SYNC_MODE, mode)
            .putBoolean(KEY_AUTO_SEND_CLOUD_DIFF_NET, snapshot.asc)
            .putBoolean(KEY_AUTO_CONTINUE_CLOUD_DISCONNECT, snapshot.acd)
            .putBoolean(KEY_FALLBACK_CLOUD_STALL, snapshot.fcs)
            .putString(KEY_ULTRA_FAST_MODE_POLICY, ufPolicy.storageKey)
            .putBoolean(KEY_ULTRA_FAST_MODE, ufPolicy != UltraFastModePolicy.OFF)
            .putBoolean(KEY_SYNC_TO_MAC, snapshot.a2m)
            .putBoolean(KEY_SYNC_FROM_MAC, snapshot.m2a)
            .putBoolean(KEY_AUTO_SYNC_OTPS, snapshot.otp)
            .commit()
        ClipboardAccessibilityService.refreshFirestoreListener()
    }

    // ── Region helpers ────────────────────────────────────────────────────────

    fun getTargetRegion(context: Context): String =
        getPrefs(context).getString(KEY_REGION, "IN") ?: "IN"

    fun isRegionSet(context: Context): Boolean =
        getPrefs(context).contains(KEY_REGION)

    fun setTargetRegion(context: Context, region: String) {
        val normalizedRegion = region.uppercase()
        if (normalizedRegion != getTargetRegion(context)) {
            getPrefs(context).edit().putString(KEY_REGION, normalizedRegion).commit()
        }
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    @Volatile
    private var cachedPrefs: SharedPreferences? = null
    private val prefsLock = Any()

    private fun getPrefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(prefsLock) {
            cachedPrefs?.let { return it }
            val encPrefs = try {
                createEncryptedPrefs(context)
            } catch (e: Exception) {
                Log.w("DeviceManager", "EncryptedSharedPreferences corrupted — resetting", e)
                context.getSharedPreferences(ENCRYPTED_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().clear().commit()
                val file = java.io.File(
                    context.applicationInfo.dataDir,
                    "shared_prefs/$ENCRYPTED_PREFS_NAME.xml"
                )
                file.delete()
                try {
                    createEncryptedPrefs(context)
                } catch (e2: Exception) {
                    // Fail closed: NEVER persist pairing keys/secrets to plaintext SharedPreferences.
                    Log.e(
                        "DeviceManager",
                        "Second attempt to create EncryptedSharedPreferences failed! Failing closed with ephemeral in-memory store.",
                        e2
                    )
                    return FailClosedMemoryPrefs
                }
            }
            migrateFromPlainPrefs(context, encPrefs)
            cachedPrefs = encPrefs
            return encPrefs
        }
    }

    /** Ephemeral in-memory fallback used only when Android Keystore is unavailable so secrets are never written in plaintext. */
    private object FailClosedMemoryPrefs : SharedPreferences {
        private val data = java.util.concurrent.ConcurrentHashMap<String, Any>()
        private val listeners = java.util.concurrent.CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (key?.let { data[it] } as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (key?.let { data[it] } as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int =
            (key?.let { data[it] } as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long =
            (key?.let { data[it] } as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            (key?.let { data[it] } as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (key?.let { data[it] } as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                    listeners.forEach { it.onSharedPreferenceChanged(this@FailClosedMemoryPrefs, k) }
                }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            ENCRYPTED_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun migrateFromPlainPrefs(context: Context, encPrefs: SharedPreferences) {
        val legacyPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val legacyPairingId = legacyPrefs.getString(KEY_PAIRING_ID, null)
        val legacyKey = legacyPrefs.getString(KEY_ENCRYPTION_KEY, null)
        if (legacyPairingId == null && legacyKey == null) return

        val editor = encPrefs.edit()
        legacyPrefs.getString(KEY_ENCRYPTION_KEY, null)?.let { editor.putString(KEY_ENCRYPTION_KEY, it) }
        legacyPrefs.getString(KEY_PAIRING_ID, null)?.let { editor.putString(KEY_PAIRING_ID, it) }
        legacyPrefs.getString(KEY_PAIRED_DEVICE_ID, null)?.let { editor.putString(KEY_PAIRED_DEVICE_ID, it) }
        legacyPrefs.getString(KEY_PAIRED_DEVICE_NAME, null)?.let { editor.putString(KEY_PAIRED_DEVICE_NAME, it) }
        legacyPrefs.getString(KEY_ANDROID_DEVICE_ID, null)?.let { editor.putString(KEY_ANDROID_DEVICE_ID, it) }
        legacyPrefs.getString(KEY_ANDROID_DEVICE_NAME, null)?.let { editor.putString(KEY_ANDROID_DEVICE_NAME, it) }
        legacyPrefs.getString(KEY_REGION, null)?.let { editor.putString(KEY_REGION, it) }
        legacyPrefs.getString(KEY_SYNC_MODE, null)?.let { editor.putString(KEY_SYNC_MODE, it) }
        if (legacyPrefs.contains(KEY_PAIRED)) editor.putBoolean(KEY_PAIRED, legacyPrefs.getBoolean(KEY_PAIRED, false))
        if (legacyPrefs.contains(KEY_SYNC_TO_MAC)) editor.putBoolean(KEY_SYNC_TO_MAC, legacyPrefs.getBoolean(KEY_SYNC_TO_MAC, true))
        if (legacyPrefs.contains(KEY_SYNC_FROM_MAC)) editor.putBoolean(KEY_SYNC_FROM_MAC, legacyPrefs.getBoolean(KEY_SYNC_FROM_MAC, true))
        editor.commit()
        legacyPrefs.edit().clear().commit()
    }

    internal fun notifySecurityError(context: Context, message: String) {
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(context.applicationContext, "⚠️ ClipSync: $message", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) { }
    }

    // ── Device ID ─────────────────────────────────────────────────────────────

    fun getDeviceId(context: Context): String {
        var deviceId = getPrefs(context).getString(KEY_ANDROID_DEVICE_ID, null)
        if (deviceId == null) {
            deviceId = "${Build.MODEL}_${UUID.randomUUID()}"
            getPrefs(context).edit().putString(KEY_ANDROID_DEVICE_ID, deviceId).apply()
        }
        return deviceId
    }

    // ── Pairing state ─────────────────────────────────────────────────────────

    fun isPaired(context: Context): Boolean {
        cachedIsPaired?.let { return it }
        return getPrefs(context).getBoolean(KEY_PAIRED, false).also { cachedIsPaired = it }
    }

    fun savePairing(
        context: Context,
        pairingId: String,
        macDeviceId: String,
        macDeviceName: String
    ) {
        val androidDeviceName = getAndroidDeviceName(context)
        cachedIsPaired = true
        getPrefs(context).edit().apply {
            putBoolean(KEY_PAIRED, true)
            putString(KEY_PAIRING_ID, pairingId)
            putString(KEY_PAIRED_DEVICE_ID, macDeviceId)
            putString(KEY_PAIRED_DEVICE_NAME, macDeviceName)
            putString(KEY_ANDROID_DEVICE_NAME, androidDeviceName)
            apply()
        }
        ClipboardAccessibilityService.refreshFirestoreListener()
    }

    fun getPairedMacDeviceName(context: Context): String =
        getPrefs(context).getString(KEY_PAIRED_DEVICE_NAME, "Unknown Device") ?: "Unknown Device"

    fun getPairedMacDeviceId(context: Context): String? =
        getPrefs(context).getString(KEY_PAIRED_DEVICE_ID, null)?.takeIf { it.isNotBlank() }

    fun getAndroidDeviceName(context: Context? = null): String {
        if (context != null) {
            val configuredName = runCatching {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            }.getOrNull()?.trim()
            if (!configuredName.isNullOrEmpty()) {
                return configuredName.take(30)
            }
        }
        val manufacturer = Build.MANUFACTURER ?: ""
        val model = Build.MODEL ?: "Android"
        return when {
            model.contains("sdk", ignoreCase = true) -> "Android Emulator"
            manufacturer.isNotEmpty() -> {
                val capitalizedManufacturer = manufacturer.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase() else it.toString()
                }
                "$capitalizedManufacturer $model"
            }
            else -> model
        }.take(20)
    }

    fun getPairingId(context: Context): String? =
        getPrefs(context).getString(KEY_PAIRING_ID, null)

    fun clearPairing(context: Context) {
        cachedIsPaired = false
        getPrefs(context).edit().apply {
            putBoolean(KEY_PAIRED, false)
            remove(KEY_PAIRING_ID)
            remove(KEY_PAIRED_DEVICE_ID)
            remove(KEY_PAIRED_DEVICE_NAME)
            remove(KEY_ENCRYPTION_KEY)
            remove(KEY_MAC_BLE_ADDRESS)
            remove(KEY_MAC_LOCAL_IP)
            remove(KEY_MAC_LOCAL_PORT)
            putLong(KEY_SHARED_SETTINGS_REVISION, 0L)
            apply()
        }
        ClipboardAccessibilityService.refreshFirestoreListener()
    }

    // ── Encryption key ────────────────────────────────────────────────────────

    fun getEncryptionKey(context: Context): String? =
        getPrefs(context).getString(KEY_ENCRYPTION_KEY, null)

    fun saveEncryptionKey(context: Context, key: String) {
        getPrefs(context).edit().putString(KEY_ENCRYPTION_KEY, key).apply()
    }

    fun setSyncMode(context: Context, mode: String) {
        val normalized = when (mode.lowercase()) {
            "local", "local_only", "local-only" -> "local"
            else -> "hybrid"
        }
        cachedSyncMode = normalized
        cachedFullOfflineMode = (normalized == "local")
        getPrefs(context).edit()
            .putString(KEY_SYNC_MODE, normalized)
            .putBoolean(KEY_FULL_OFFLINE_MODE, normalized == "local")
            .apply()
        ClipboardAccessibilityService.refreshFirestoreListener()
    }

    fun getSyncMode(context: Context): String {
        cachedSyncMode?.let { return it }
        return (getPrefs(context).getString(KEY_SYNC_MODE, "hybrid") ?: "hybrid")
            .also { cachedSyncMode = it }
    }

    // ── Encryption failure policy ──────────────────────────────────────────────

    fun getEncryptionFailurePolicy(context: Context): String =
        getPrefs(context).getString(KEY_ENCRYPTION_FAILURE_POLICY, ENCRYPTION_POLICY_NEVER_ALLOW)
            ?: ENCRYPTION_POLICY_NEVER_ALLOW

    fun setEncryptionFailurePolicy(context: Context, policy: String) {
        getPrefs(context).edit().putString(KEY_ENCRYPTION_FAILURE_POLICY, policy).apply()
    }

    // ── Sync direction toggles ────────────────────────────────────────────────

    fun isSyncToMacEnabled(context: Context): Boolean {
        cachedSyncToMac?.let { return it }
        return getPrefs(context).getBoolean(KEY_SYNC_TO_MAC, true).also { cachedSyncToMac = it }
    }

    fun setSyncToMacEnabled(context: Context, enabled: Boolean) {
        cachedSyncToMac = enabled
        getPrefs(context).edit().putBoolean(KEY_SYNC_TO_MAC, enabled).apply()
    }

    fun isSyncFromMacEnabled(context: Context): Boolean {
        cachedSyncFromMac?.let { return it }
        return getPrefs(context).getBoolean(KEY_SYNC_FROM_MAC, true).also { cachedSyncFromMac = it }
    }

    fun setSyncFromMacEnabled(context: Context, enabled: Boolean) {
        cachedSyncFromMac = enabled
        getPrefs(context).edit().putBoolean(KEY_SYNC_FROM_MAC, enabled).apply()
        ClipboardAccessibilityService.refreshFirestoreListener()
    }

    fun isAutoSyncOTPsEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_SYNC_OTPS, true)

    fun setAutoSyncOTPsEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_SYNC_OTPS, enabled).apply()
    }

    fun isAutoSyncScreenshotsEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_SYNC_SCREENSHOTS, true)

    fun setAutoSyncScreenshotsEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_SYNC_SCREENSHOTS, enabled).apply()
    }

    // ── Local sync — Mac BLE address ──────────────────────────────────────────

    fun saveMacBleAddress(context: Context, address: String) {
        getPrefs(context).edit().putString(KEY_MAC_BLE_ADDRESS, address).apply()
    }

    fun getMacBleAddress(context: Context): String? =
        getPrefs(context).getString(KEY_MAC_BLE_ADDRESS, null)

    // ── Local sync — Mac LAN IP ───────────────────────────────────────────────

    fun saveMacLocalIp(context: Context, ip: String) {
        getPrefs(context).edit().putString(KEY_MAC_LOCAL_IP, ip).apply()
    }

    fun getMacLocalIp(context: Context): String? =
        getPrefs(context).getString(KEY_MAC_LOCAL_IP, null)

    fun saveMacLocalEndpoint(context: Context, host: String, port: Int) {
        getPrefs(context).edit()
            .putString(KEY_MAC_LOCAL_IP, host)
            .putInt(KEY_MAC_LOCAL_PORT, port)
            .apply()
    }

    fun clearMacLocalEndpoint(context: Context) {
        getPrefs(context).edit()
            .remove(KEY_MAC_LOCAL_IP)
            .remove(KEY_MAC_LOCAL_PORT)
            .apply()
    }

    fun getMacLocalPort(context: Context): Int =
        getPrefs(context).getInt(KEY_MAC_LOCAL_PORT, 8765)

    fun saveMacCacheNetwork(context: Context, ssid: String?) {
        getPrefs(context).edit().putString(KEY_MAC_CACHE_SSID, ssid).apply()
    }

    fun getMacCacheNetwork(context: Context): String? =
        getPrefs(context).getString(KEY_MAC_CACHE_SSID, null)
}
