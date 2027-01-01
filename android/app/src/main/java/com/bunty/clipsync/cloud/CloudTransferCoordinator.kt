package com.bunty.clipsync.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Base64
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.bunty.clipsync.AndroidTcpReceiver
import com.bunty.clipsync.DeviceManager
import com.bunty.clipsync.FirestoreManager
import com.bunty.clipsync.LocalSyncManager
import com.bunty.clipsync.NetworkStatusMonitor
import com.bunty.clipsync.TransferHealthMonitor
import com.google.firebase.firestore.ListenerRegistration
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object CloudTransferCoordinator {
    private const val TAG = "CloudTransferCoord"
    private const val STATE_FILE_NAME = "cloud_state_v1.json"
    private const val WORK_TAG = "clipsync_cloud_transfer"

    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val activeUploadIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingUploadIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingDownloadIds = ConcurrentHashMap.newKeySet<String>()
    private val finishedTransferIds = ConcurrentHashMap.newKeySet<String>()

    private val _quotaRefreshTick = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val quotaRefreshTick: kotlinx.coroutines.flow.StateFlow<Long> = _quotaRefreshTick

    fun notifyQuotaMayHaveChanged() {
        _quotaRefreshTick.value = _quotaRefreshTick.value + 1L
    }

    private var transfersListener: ListenerRegistration? = null
    private var listeningPairingId: String? = null

    // Tracks remote terminal states (cancelled/failed/expired/completed) from Firestore.
    private val remoteTransferState = ConcurrentHashMap<String, String>()

    // Internet reconnect watcher for automatic mid-transfer resumption (debounced 1.5s).
    private val reconnectLock = Any()
    private var reconnectCallback: ConnectivityManager.NetworkCallback? = null
    private var reconnectAppCtx: Context? = null
    private var reconnectDebounceJob: Job? = null
    private const val UPLOAD_CONCURRENCY = 3
    private const val DOWNLOAD_CONCURRENCY = 3
    private const val SEGMENT_MAX_RETRIES = 3
    private const val URL_BATCH_SIZE = 25

    private fun stagingRoot(context: Context): File =
        File(context.filesDir, "cloud_staging").apply { mkdirs() }

    private fun transferStagingDir(context: Context, transferId: String): File {
        val safe = transferId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(stagingRoot(context), safe).apply { mkdirs() }
    }

    private fun stateFile(context: Context): File = File(stagingRoot(context), STATE_FILE_NAME)

    private fun loadStateMap(context: Context): MutableMap<String, PersistedCloudTransfer> {
        synchronized(stateLock) {
            val f = stateFile(context)
            if (!f.exists()) return mutableMapOf()
            return runCatching {
                val type = object : TypeToken<MutableMap<String, PersistedCloudTransfer>>() {}.type
                gson.fromJson<MutableMap<String, PersistedCloudTransfer>>(f.readText(), type)
                    ?: mutableMapOf()
            }.onFailure { err ->
                Log.w(TAG, "Failed to deserialize cloud transfer state: ${err.message}")
            }.getOrDefault(mutableMapOf())
        }
    }

    private fun saveStateMap(context: Context, map: Map<String, PersistedCloudTransfer>) {
        synchronized(stateLock) {
            val tmp = File(stagingRoot(context), "$STATE_FILE_NAME.tmp")
            tmp.writeText(gson.toJson(map))
            if (!tmp.renameTo(stateFile(context))) {
                stateFile(context).writeText(gson.toJson(map))
                tmp.delete()
            }
        }
    }

    private fun getRecord(context: Context, transferId: String): PersistedCloudTransfer? =
        loadStateMap(context)[transferId]

    private fun putRecord(context: Context, record: PersistedCloudTransfer) {
        synchronized(stateLock) {
            val map = loadStateMap(context)
            map[record.transferId] = record.copy(updatedAtMs = System.currentTimeMillis())
            saveStateMap(context, map)
        }
    }

    private fun updateRecord(
        context: Context,
        transferId: String,
        transform: (PersistedCloudTransfer) -> PersistedCloudTransfer
    ): PersistedCloudTransfer? = synchronized(stateLock) {
        val map = loadStateMap(context)
        val current = map[transferId] ?: return@synchronized null
        val updated = transform(current).copy(updatedAtMs = System.currentTimeMillis())
        map[transferId] = updated
        saveStateMap(context, map)
        updated
    }

    private fun removeRecord(context: Context, transferId: String) {
        synchronized(stateLock) {
            val map = loadStateMap(context)
            if (map.remove(transferId) != null) {
                saveStateMap(context, map)
            }
        }
        cleanupTransferStaging(context, transferId)
    }

    internal fun cleanupTransferStaging(context: Context, transferId: String) {
        if (transferId.isBlank()) return
        val safe = transferId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dir = File(stagingRoot(context), safe)
        if (dir.exists() && !dir.deleteRecursively()) {
            Log.w(TAG, "Failed to delete cloud staging directory for transfer=$transferId")
        }
    }

    internal fun getActiveCloudTransferIds(context: Context): Set<String> {
        val terminalStates = setOf("completed", "cancelled", "failed", "expired")
        return loadStateMap(context).values
            .filter { it.state !in terminalStates }
            .map { it.transferId }
            .toSet()
    }

    // MARK: - Lifecycle & Firestore Signaling Listener

    fun startMonitoringIfPaired(context: Context) {
        val appCtx = context.applicationContext
        // [SETTINGS INTEGRATION] Never open Firestore cloud listeners in Full Offline Mode.
        if (DeviceManager.isFullOfflineModeEnabled(appCtx)) {
            stopMonitoring()
            return
        }
        val pairingId = DeviceManager.getPairingId(appCtx)
        if (!DeviceManager.isPaired(appCtx) || pairingId.isNullOrBlank()) {
            stopMonitoring()
            return
        }
        if (listeningPairingId == pairingId && transfersListener != null) {
            return
        }

        stopMonitoring()
        listeningPairingId = pairingId
        pruneExpiredStaging(appCtx)

        val db = FirestoreManager.getDb(appCtx)
        transfersListener = db.collection("cloudTransfers")
            .whereEqualTo("pairingId", pairingId)
            .addSnapshotListener { snapshots, error ->
                if (error != null) {
                    Log.e(TAG, "cloudTransfers listener error: ${error.message}")
                    return@addSnapshotListener
                }
                val docs = snapshots?.documents ?: return@addSnapshotListener
                for (doc in docs) {
                    handleCloudTransferDocument(appCtx, doc.id, doc.data ?: continue)
                }
            }

        if (loadStateMap(appCtx).values.any { it.waitingForReconnect }) {
            registerReconnectCallbackIfNeeded(appCtx)
        }
    }

    fun stopMonitoring() {
        transfersListener?.remove()
        transfersListener = null
        listeningPairingId = null
        unregisterReconnectCallback()
        remoteTransferState.clear()
    }

    /**
     * Immediately halts all cloud signaling, WorkManager jobs, and staged cloud records
     * when Full Offline Mode is turned ON or pairing is reset.
     */
    fun cancelAllForOfflineMode(context: Context) {
        val appCtx = context.applicationContext
        stopMonitoring()
        val wm = WorkManager.getInstance(appCtx)
        runCatching { wm.cancelAllWorkByTag(WORK_TAG) }
        val activeIds = loadStateMap(appCtx).keys.toList()
        for (id in activeIds) {
            runCatching { wm.cancelUniqueWork(uniqueWorkName(id)) }
            removeRecord(appCtx, id)
        }
        activeUploadIds.clear()
        pendingUploadIds.clear()
        pendingDownloadIds.clear()
        LocalSyncManager.onCloudTransferCancelledByOfflineMode(appCtx)
    }

    fun markWaitingForReconnect(context: Context, transferId: String, mode: String) {
        val appCtx = context.applicationContext
        val rec = getRecord(appCtx, transferId)
        if (rec?.state == "user_paused" || LocalSyncManager.isTransferUserPaused(transferId) || LocalSyncManager.isTransferCancelled(transferId)) {
            return
        }
        val direction = when {
            rec != null -> rec.direction
            mode == CloudTransferWorker.MODE_DOWNLOAD || mode == CloudTransferWorker.MODE_REQUEST_RECEIVER_CONTINUE -> "receive"
            else -> "send"
        }
        if (rec != null) {
            putRecord(appCtx, rec.copy(waitingForReconnect = true))
        }
        registerReconnectCallbackIfNeeded(appCtx)
        val approxProgress = if (rec != null && rec.totalFileSize > 0L) {
            val base = rec.acknowledgedOffset ?: 0L
            val segUnits = if (direction == "receive") rec.completedDownloadSegments else rec.completedPartETags.size
            val doneBytes = (base + segUnits.toLong() * Clsc1Constants.CHUNKS_PER_SEGMENT * Clsc1Constants.CHUNK_SIZE_BYTES)
                .coerceAtMost(rec.totalFileSize)
            (doneBytes.toFloat() / rec.totalFileSize).coerceIn(0f, 1f)
        } else {
            0f
        }
        // Prompt user once per outage epoch (if not already accepted for this outage).
        val fileName = rec?.fileName ?: "File"
        if (!LocalSyncManager.isTransferAcceptedForRecovery(transferId)) {
            LocalSyncManager.showTransferPaused(
                context = appCtx,
                fileName = fileName,
                progress = approxProgress,
                transferId = transferId,
                direction = direction
            )
        } else {
            LocalSyncManager.updateCloudTransferProgress(
                transferId = transferId,
                direction = direction,
                progress = approxProgress,
                speedString = "Paused — waiting for Internet…"
            )
        }
    }

    fun pauseTransferByUser(context: Context, transferId: String) {
        val appCtx = context.applicationContext ?: context
        pendingUploadIds.remove(transferId)
        pendingDownloadIds.remove(transferId)
        runCatching { WorkManager.getInstance(appCtx).cancelUniqueWork(uniqueWorkName(transferId)) }
        val rec = getRecord(appCtx, transferId)
        if (rec != null) {
            putRecord(appCtx, rec.copy(state = "user_paused", waitingForReconnect = false))
        }
    }

    fun resumeUserPausedTransfer(context: Context, transferId: String): Boolean {
        val appCtx = context.applicationContext ?: context
        val rec = getRecord(appCtx, transferId) ?: return false
        if (LocalSyncManager.isTransferCancelled(transferId)) return false
        val nextState = when {
            rec.direction == "receive" -> "ready_for_download"
            rec.completedPartETags.isNotEmpty() || rec.uploadMode == "segmented" -> "uploading"
            else -> "requested_by_receiver"
        }
        putRecord(appCtx, rec.copy(state = nextState, waitingForReconnect = false))
        val mode = when {
            rec.direction == "receive" && nextState == "ready_for_download" -> CloudTransferWorker.MODE_DOWNLOAD
            rec.direction == "receive" -> CloudTransferWorker.MODE_REQUEST_RECEIVER_CONTINUE
            nextState == "uploading" -> CloudTransferWorker.MODE_UPLOAD
            else -> CloudTransferWorker.MODE_REQUEST_SENDER_CONTINUE
        }
        enqueueWorker(appCtx, transferId, mode, forceReplace = true)
        return true
    }

    private fun scheduleDebouncedResume(appCtx: Context) {
        synchronized(reconnectLock) {
            reconnectDebounceJob?.cancel()
            reconnectDebounceJob = scope.launch {
                delay(1_500L)
                resumeWaitingCloudTransfers(appCtx)
            }
        }
    }

    private fun registerReconnectCallbackIfNeeded(appCtx: Context) {
        synchronized(reconnectLock) {
            if (reconnectCallback != null) return
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scheduleDebouncedResume(appCtx)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        scheduleDebouncedResume(appCtx)
                    }
                }
            }
            runCatching {
                cm.registerNetworkCallback(request, cb)
                reconnectCallback = cb
                reconnectAppCtx = appCtx
            }.onFailure {
                Log.w(TAG, "Failed registering reconnect callback: ${it.message}")
            }
        }
    }

    private fun unregisterReconnectCallback() {
        synchronized(reconnectLock) {
            reconnectDebounceJob?.cancel()
            reconnectDebounceJob = null
            val cb = reconnectCallback ?: return
            val ctx = reconnectAppCtx
            reconnectCallback = null
            reconnectAppCtx = null
            if (ctx != null) {
                runCatching {
                    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    cm?.unregisterNetworkCallback(cb)
                }
            }
        }
    }

    private fun resumeWaitingCloudTransfers(appCtx: Context) {
        val waiting = loadStateMap(appCtx).values.filter {
            it.waitingForReconnect &&
                it.state != "user_paused" &&
                !LocalSyncManager.isTransferCancelled(it.transferId) &&
                !LocalSyncManager.isTransferUserPaused(it.transferId)
        }
        if (waiting.isEmpty()) {
            unregisterReconnectCallback()
            return
        }
        Log.i(TAG, "Internet connectivity restored — resuming ${waiting.size} waiting cloud transfer(s)")
        for (rec in waiting) {
            putRecord(appCtx, rec.copy(waitingForReconnect = false))
            val mode = when {
                rec.direction == "receive" && rec.state == "ready_for_download" ->
                    CloudTransferWorker.MODE_DOWNLOAD
                rec.direction == "receive" ->
                    CloudTransferWorker.MODE_REQUEST_RECEIVER_CONTINUE
                rec.state == "uploading" ->
                    CloudTransferWorker.MODE_UPLOAD
                else ->
                    CloudTransferWorker.MODE_REQUEST_SENDER_CONTINUE
            }
            enqueueWorker(appCtx, rec.transferId, mode, forceReplace = true)
        }
        unregisterReconnectCallback()
    }

    fun handlePushWakeup(context: Context, transferId: String?, action: String?) {
        val appCtx = context.applicationContext
        if (!DeviceManager.isPaired(appCtx) || DeviceManager.getPairingId(appCtx).isNullOrBlank()) return

        startMonitoringIfPaired(appCtx)
        if (transferId.isNullOrBlank()) return

        FirestoreManager.getDb(appCtx)
            .collection("cloudTransfers")
            .document(transferId)
            .get()
            .addOnSuccessListener { snap ->
                val data = snap.data ?: return@addOnSuccessListener
                handleCloudTransferDocument(appCtx, transferId, data)
            }
    }

    // MARK: - User Action: "Continue" over Mobile Data (R2)

    fun continuePausedTransfer(
        context: Context,
        transferId: String,
        direction: String,
        fileName: String,
        totalFileSize: Long,
        hadLocalTransferActivity: Boolean,
        isAutoTriggered: Boolean = false
    ) {
        val appCtx = context.applicationContext
        if (DeviceManager.isFullOfflineModeEnabled(appCtx)) {
            LocalSyncManager.onCloudTransferFailed(
                appCtx,
                transferId,
                "Full Offline Mode is enabled."
            )
            return
        }
        if (DeviceManager.getPairingId(appCtx).isNullOrBlank() || DeviceManager.getEncryptionKey(appCtx).isNullOrBlank()) {
            LocalSyncManager.onCloudTransferFailed(
                appCtx,
                transferId,
                "Pair your Mac first to continue over Mobile Data."
            )
            return
        }

        finishedTransferIds.remove(transferId)
        startMonitoringIfPaired(appCtx)

        if (direction == "receive") {
            val existingSize = if (totalFileSize > 0L) totalFileSize else {
                AndroidTcpReceiver.getStagedTotalSize(appCtx, transferId)
            }
            if (existingSize <= 0L) {
                LocalSyncManager.onCloudTransferFailed(
                    appCtx,
                    transferId,
                    "Missing file size for Mobile Data continuation."
                )
                return
            }

            LocalSyncManager.beginCloudTransferUI(
                context = appCtx,
                transferId = transferId,
                fileName = fileName,
                direction = "receive",
                totalBytes = existingSize,
                statusNotice = "Requesting Internet continuation from Mac…"
            )

            putRecord(
                appCtx,
                PersistedCloudTransfer(
                    transferId = transferId,
                    direction = "receive",
                    fileName = fileName,
                    sourceFilePath = null,
                    totalFileSize = existingSize,
                    state = "requested_by_receiver",
                    isAutoTriggered = isAutoTriggered
                )
            )
            enqueueWorker(
                appCtx,
                transferId,
                CloudTransferWorker.MODE_REQUEST_RECEIVER_CONTINUE,
                enforceAutoCloudNetwork = isAutoTriggered
            )
        } else {
            val isFreshOffline = !hadLocalTransferActivity
            LocalSyncManager.beginCloudTransferUI(
                context = appCtx,
                transferId = transferId,
                fileName = fileName,
                direction = "send",
                totalBytes = totalFileSize,
                statusNotice = if (isFreshOffline) {
                    "Preparing encrypted Mobile Data upload…"
                } else {
                    "Confirming Mac's exact received offset…"
                }
            )
            scope.launch(Dispatchers.IO) {
                val outbound = LocalSyncManager.resolveOutgoingTransferForCloud(appCtx, transferId)
                if (outbound == null || !outbound.sourceFile.exists()) {
                    LocalSyncManager.onCloudTransferFailed(
                        appCtx,
                        transferId,
                        "Source file is no longer available. Re-share the file.",
                        continueBatch = true
                    )
                    return@launch
                }

                val actualSize = outbound.sourceFile.length().takeIf { it > 0L } ?: outbound.fileSize
                putRecord(
                    appCtx,
                    PersistedCloudTransfer(
                        transferId = transferId,
                        direction = "send",
                        fileName = outbound.fileName,
                        sourceFilePath = outbound.sourceFile.absolutePath,
                        isFolderArchive = outbound.isFolderArchive,
                        totalFileSize = actualSize,
                        acknowledgedOffset = if (isFreshOffline) 0L else null,
                        freshOfflineTransfer = isFreshOffline,
                        state = if (isFreshOffline) "requested_by_receiver" else "awaiting_offset",
                        isAutoTriggered = isAutoTriggered
                    )
                )
                enqueueWorker(
                    appCtx,
                    transferId,
                    CloudTransferWorker.MODE_REQUEST_SENDER_CONTINUE,
                    enforceAutoCloudNetwork = isAutoTriggered
                )
            }
        }
    }

    fun cancelTransfer(context: Context, transferId: String, reason: String = "cancelled_by_user") {
        val appCtx = context.applicationContext ?: context
        pendingUploadIds.remove(transferId)
        pendingDownloadIds.remove(transferId)
        runCatching { WorkManager.getInstance(appCtx).cancelUniqueWork(uniqueWorkName(transferId)) }
        remoteTransferState[transferId] = "cancelled"
        val hadRecord = getRecord(appCtx, transferId) != null
        removeRecord(appCtx, transferId)
        TransferHealthMonitor.clearSession(transferId, clearOverride = true)
        NetworkStatusMonitor.clearActiveTransfer()
        if (!hadRecord) return

        scope.launch {
            var attempt = 0
            while (attempt < 3) {
                val ok = runCatching {
                    CloudTransferApi.postSigned(
                        context = appCtx,
                        path = "/v1/cancelCloudTransfer",
                        payload = mapOf("transferId" to transferId, "reason" to reason),
                        responseClass = JsonObject::class.java
                    )
                }.isSuccess
                if (ok) break
                attempt++
                delay(1_500L * attempt)
            }
        }
    }

    // MARK: - Firestore Document State Machine

    private fun handleCloudTransferDocument(
        context: Context,
        transferId: String,
        data: Map<String, Any>
    ) {
        val deviceId = DeviceManager.getDeviceId(context)
        val state = data["state"] as? String ?: return
        val senderDeviceId = data["senderDeviceId"] as? String ?: ""
        val receiverDeviceId = data["receiverDeviceId"] as? String ?: ""
        val totalFileSize = (data["totalFileSize"] as? Number)?.toLong() ?: 0L
        val uploadMode = data["uploadMode"] as? String ?: "single"
        val totalSegments = (data["totalSegments"] as? Number)?.toInt() ?: 1

        val previousState = remoteTransferState.put(transferId, state)

        if (state == "cancelled" || state == "expired" || state == "failed") {
            val hadRecord = getRecord(context, transferId) != null
            if (hadRecord) {
                WorkManager.getInstance(context).cancelUniqueWork(uniqueWorkName(transferId))
                removeRecord(context, transferId)
            }
            if (state == "cancelled" &&
                (hadRecord || (previousState != "cancelled" && !LocalSyncManager.isTransferCancelled(transferId)))
            ) {
                // Always propagate remote cancellation even if local cloud record wasn't persisted yet.
                LocalSyncManager.cancelTransfer(context, transferId, notifyPeer = false)
            } else if (state != "cancelled" && hadRecord) {
                val errMsg = (data["errorMessage"] as? String) ?: "Cloud transfer $state."
                LocalSyncManager.onCloudTransferFailed(context, transferId, errMsg)
            }
            return
        }

        if (state == "completed") {
            remoteTransferState.remove(transferId)
            if (senderDeviceId == deviceId && getRecord(context, transferId) != null) {
                val fileName = getRecord(context, transferId)?.fileName ?: "File"
                removeRecord(context, transferId)
                LocalSyncManager.finishCloudUploadDelivered(context, transferId, fileName)
            }
            return
        }

        // Respect local user pause — do not auto-enqueue workers until user resumes.
        if (LocalSyncManager.isTransferUserPaused(transferId) || getRecord(context, transferId)?.state == "user_paused") {
            return
        }

        // Case 1: Android is RECEIVER and Mac requested our exact durable byte offset.
        val isAndroidReceiver = receiverDeviceId == deviceId ||
            (receiverDeviceId.isEmpty() && senderDeviceId.isNotEmpty() && senderDeviceId != deviceId)
        if (isAndroidReceiver && state == "awaiting_offset" && totalFileSize > 0L) {
            putRecord(
                context,
                (getRecord(context, transferId) ?: PersistedCloudTransfer(
                    transferId = transferId,
                    direction = "receive",
                    fileName = "File",
                    sourceFilePath = null,
                    totalFileSize = totalFileSize,
                    state = state
                )).copy(totalFileSize = totalFileSize, state = state)
            )
            enqueueWorker(context, transferId, CloudTransferWorker.MODE_CONFIRM_OFFSET)
            return
        }

        // Case 2: Android is SENDER and receiver confirmed offset (or sender is resuming).
        if (senderDeviceId == deviceId &&
            (state == "requested_by_receiver" || state == "uploading") &&
            (data["offsetConfirmedByReceiver"] == true || data["freshOfflineTransfer"] == true)
        ) {
            val confirmedOffset = (data["acknowledgedOffset"] as? Number)?.toLong() ?: 0L
            val secretHex = DeviceManager.getEncryptionKey(context)
            var prefixSha: String? = null
            val rxMetaMap = data["receiverCheckpointMeta"] as? Map<*, *>
            val encRx = rxMetaMap?.get("encryptedReceiverMeta") as? String
            if (!encRx.isNullOrBlank() && !secretHex.isNullOrBlank()) {
                runCatching {
                    CloudTransferCrypto.decryptReceiverCheckpointMeta(encRx, secretHex, transferId)
                }.getOrNull()?.let { decoded ->
                    prefixSha = decoded.prefixSha256
                }
            }
            val isFresh = data["freshOfflineTransfer"] == true
            if (transferId in activeUploadIds || transferId in finishedTransferIds) return

            // Hydrate from LocalSyncManager's paused/queued local transfer if Mac triggered Continue.
            val existing = getRecord(context, transferId)
            if (existing == null) {
                val appCtx = context.applicationContext ?: context
                scope.launch(Dispatchers.IO) {
                    val local = LocalSyncManager.resolveOutgoingTransferForCloud(appCtx, transferId)
                        ?: return@launch
                    val hydrated = PersistedCloudTransfer(
                        transferId = transferId,
                        direction = "send",
                        fileName = local.fileName,
                        sourceFilePath = local.sourceFile.absolutePath,
                        isFolderArchive = local.isFolderArchive,
                        totalFileSize = local.fileSize,
                        acknowledgedOffset = confirmedOffset,
                        freshOfflineTransfer = isFresh,
                        expectedPrefixSha256 = prefixSha,
                        state = state,
                        uploadMode = uploadMode,
                        totalSegments = totalSegments
                    )
                    putRecord(appCtx, hydrated)
                    enqueueWorker(appCtx = appCtx, transferId = transferId, mode = CloudTransferWorker.MODE_UPLOAD)
                }
                return
            }
            updateRecord(context, transferId) { current ->
                current.copy(
                    acknowledgedOffset = confirmedOffset,
                    expectedPrefixSha256 = prefixSha ?: current.expectedPrefixSha256,
                    freshOfflineTransfer = isFresh,
                    state = state,
                    uploadMode = uploadMode,
                    totalSegments = totalSegments,
                    waitingForReconnect = false
                )
            } ?: return
            enqueueWorker(appCtx = context, transferId = transferId, mode = CloudTransferWorker.MODE_UPLOAD)
            return
        }

        // Case 3: Android is RECEIVER — strictly sequential: start downloading ONLY after
        // the sender's entire upload is verified and committed (`ready_for_download`).
        if (isAndroidReceiver && state == "ready_for_download") {
            if (LocalSyncManager.isTransferCancelled(transferId) ||
                transferId in finishedTransferIds || transferId in pendingDownloadIds
            ) return
            putRecord(
                context,
                (getRecord(context, transferId) ?: PersistedCloudTransfer(
                    transferId = transferId,
                    direction = "receive",
                    fileName = "File",
                    sourceFilePath = null,
                    totalFileSize = totalFileSize,
                    state = state,
                    uploadMode = uploadMode,
                    totalSegments = totalSegments
                )).copy(
                    totalFileSize = totalFileSize,
                    state = state,
                    uploadMode = uploadMode,
                    totalSegments = totalSegments,
                    waitingForReconnect = false
                )
            )
            enqueueWorker(context, transferId, CloudTransferWorker.MODE_DOWNLOAD)
        }
    }

    // MARK: - Worker Execution Entrypoints

    suspend fun executeRequestReceiverContinue(context: Context, transferId: String) {
        val record = getRecord(context, transferId) ?: return
        val secretHex = DeviceManager.getEncryptionKey(context)
            ?: throw CloudApiException(400, "MISSING_KEY", "Missing pairing encryption key.")

        val checkpoint = AndroidTcpReceiver.captureDurableReceiveCheckpoint(
            context = context,
            transferId = transferId,
            expectedTotalSize = record.totalFileSize
        )

        if (checkpoint.alreadyCompleted || checkpoint.durableOffset >= record.totalFileSize) {
            CloudTransferApi.postSigned(
                context = context,
                path = "/v1/requestCloudContinue",
                payload = mapOf(
                    "transferId" to transferId,
                    "callerRole" to "receiver",
                    "totalFileSize" to record.totalFileSize,
                    "acknowledgedOffset" to record.totalFileSize
                ),
                responseClass = CloudContinueResponse::class.java
            )
            removeRecord(context, transferId)
            LocalSyncManager.finishCloudReceiveCompleted(
                context = context,
                transferId = transferId,
                fileName = record.fileName,
                totalBytes = record.totalFileSize
            )
            return
        }

        val encRxMeta = CloudTransferCrypto.encryptReceiverCheckpointMeta(
            CloudReceiverCheckpointMeta(checkpoint.durableOffset, checkpoint.prefixSha256),
            secretHex,
            transferId
        )

        val resp = CloudTransferApi.postSigned(
            context = context,
            path = "/v1/requestCloudContinue",
            payload = mapOf(
                "transferId" to transferId,
                "callerRole" to "receiver",
                "totalFileSize" to record.totalFileSize,
                "acknowledgedOffset" to checkpoint.durableOffset,
                "encryptedReceiverMeta" to encRxMeta
            ),
            responseClass = CloudContinueResponse::class.java
        )

        putRecord(
            context,
            record.copy(
                acknowledgedOffset = checkpoint.durableOffset,
                expectedPrefixSha256 = checkpoint.prefixSha256,
                state = resp.state
            )
        )
        val baseProgress = (checkpoint.durableOffset.toFloat() / record.totalFileSize.coerceAtLeast(1L)).coerceIn(0f, 1f)
        LocalSyncManager.updateCloudTransferProgress(
            transferId = transferId,
            direction = "receive",
            progress = baseProgress,
            speedString = "Waiting for Mac…"
        )
    }

    suspend fun executeRequestSenderContinue(
        context: Context,
        transferId: String,
        onWorkerProgress: (Int, String) -> Unit = { _, _ -> }
    ) {
        val record = getRecord(context, transferId) ?: return
        val isFresh = record.freshOfflineTransfer
        val payload = mutableMapOf<String, Any>(
            "transferId" to transferId,
            "callerRole" to "sender",
            "totalFileSize" to record.totalFileSize,
            "freshOfflineTransfer" to isFresh
        )
        if (isFresh) {
            payload["acknowledgedOffset"] = 0L
        }

        val resp = CloudTransferApi.postSigned(
            context = context,
            path = "/v1/requestCloudContinue",
            payload = payload,
            responseClass = CloudContinueResponse::class.java
        )

        if (resp.state == "completed") {
            removeRecord(context, transferId)
            LocalSyncManager.finishCloudUploadDelivered(context, transferId, record.fileName)
            return
        }

        if (isFresh) {
            putRecord(context, record.copy(acknowledgedOffset = 0L, state = "uploading", waitingForReconnect = false))
            executeUpload(context, transferId, onWorkerProgress)
        } else if (resp.offsetConfirmedByReceiver == true && resp.acknowledgedOffset != null) {
            putRecord(context, record.copy(acknowledgedOffset = resp.acknowledgedOffset, state = "uploading", waitingForReconnect = false))
            executeUpload(context, transferId, onWorkerProgress)
        } else {
            val latest = updateRecord(context, transferId) { current ->
                if (current.state == "requested_by_receiver" || current.state == "uploading") current
                else current.copy(state = "awaiting_offset")
            }
            if (latest == null || latest.state != "awaiting_offset") return
            LocalSyncManager.updateCloudTransferProgress(
                transferId = transferId,
                direction = "send",
                progress = 0f,
                speedString = "Waiting for Mac offset…"
            )
        }
    }

    suspend fun executeConfirmOffset(context: Context, transferId: String) {
        val record = getRecord(context, transferId) ?: return
        val secretHex = DeviceManager.getEncryptionKey(context)
            ?: throw CloudApiException(400, "MISSING_KEY", "Missing pairing encryption key.")

        val checkpoint = AndroidTcpReceiver.captureDurableReceiveCheckpoint(
            context = context,
            transferId = transferId,
            expectedTotalSize = record.totalFileSize
        )
        val encRxMeta = CloudTransferCrypto.encryptReceiverCheckpointMeta(
            CloudReceiverCheckpointMeta(checkpoint.durableOffset, checkpoint.prefixSha256),
            secretHex,
            transferId
        )

        CloudTransferApi.postSigned(
            context = context,
            path = "/v1/confirmReceiverOffset",
            payload = mapOf(
                "transferId" to transferId,
                "totalFileSize" to record.totalFileSize,
                "acknowledgedOffset" to checkpoint.durableOffset,
                "encryptedReceiverMeta" to encRxMeta
            ),
            responseClass = CloudContinueResponse::class.java
        )
    }

    suspend fun executeUpload(
        context: Context,
        transferId: String,
        onWorkerProgress: (Int, String) -> Unit
    ) {
        if (!activeUploadIds.add(transferId)) {
            Log.i(TAG, "Skipping duplicate concurrent executeUpload for $transferId")
            return
        }
        pendingUploadIds.remove(transferId)
        if (getRecord(context, transferId) == null) {
            activeUploadIds.remove(transferId)
            return
        }
        try {
            executeUploadInternal(context, transferId, onWorkerProgress)
        } finally {
            activeUploadIds.remove(transferId)
        }
    }

    private suspend fun executeUploadInternal(
        context: Context,
        transferId: String,
        onWorkerProgress: (Int, String) -> Unit
    ) {
        var record = getRecord(context, transferId)
            ?: throw CloudApiException(404, "MISSING_RECORD", "Missing local cloud transfer record.")
        val sourcePath = record.sourceFilePath
            ?: throw CloudApiException(404, "MISSING_SOURCE", "Source file path missing.")
        val sourceFile = File(sourcePath)
        if (!sourceFile.exists()) {
            throw CloudApiException(404, "MISSING_SOURCE", "Source file no longer exists.")
        }
        val secretHex = DeviceManager.getEncryptionKey(context)
            ?: throw CloudApiException(400, "MISSING_KEY", "Missing pairing encryption key.")

        val acknowledgedOffset = record.acknowledgedOffset ?: 0L
        val totalFileSize = record.totalFileSize
        if (acknowledgedOffset >= totalFileSize) {
            removeRecord(context, transferId)
            LocalSyncManager.finishCloudUploadDelivered(context, transferId, record.fileName)
            return
        }

        LocalSyncManager.beginCloudTransferUI(
            context = context,
            transferId = transferId,
            fileName = record.fileName,
            direction = "send",
            totalBytes = totalFileSize,
            statusNotice = null
        )

        val salt = record.saltBase64?.let { Base64.decode(it, Base64.DEFAULT) }
            ?.takeIf { it.size == Clsc1Constants.SALT_SIZE_BYTES }
            ?: CloudTransferCrypto.randomBytes(Clsc1Constants.SALT_SIZE_BYTES).also { newSalt ->
                record = record.copy(
                    saltBase64 = Base64.encodeToString(newSalt, Base64.NO_WRAP),
                    completedPartETags = mutableMapOf()
                )
                putRecord(context, record)
            }

        val partsDir = File(transferStagingDir(context, transferId), "parts")
        if (partsDir.exists()) {
            partsDir.deleteRecursively()
        }
        partsDir.mkdirs()

        onWorkerProgress(
            0,
            "Processing ${record.fileName} — File sharing will start once processing is done"
        )
        LocalSyncManager.updateFileProcessingProgress(
            context = context,
            fileName = record.fileName,
            bytesProcessed = 0L,
            totalBytes = totalFileSize,
            indeterminate = totalFileSize <= 0L,
            transferId = transferId,
            overrideAwaitingChoice = true,
            force = true
        )

        // Single sequential hash pass; segment encryption is pipelined with upload below,
        // and the receiver is notified only after upload completion is verified.
        val plan = withContext(Dispatchers.IO) {
            CloudTransferCrypto.prepareUploadPlan(
                sourceFile = sourceFile,
                fileName = record.fileName,
                isFolderArchive = record.isFolderArchive,
                transferId = transferId,
                pairingSecretHex = secretHex,
                baseOffset = acknowledgedOffset,
                totalFileSize = totalFileSize,
                expectedPrefixSha256 = record.expectedPrefixSha256,
                salt = salt,
                isCancelled = {
                    LocalSyncManager.isProcessingCancelled() || LocalSyncManager.isTransferCancelled(transferId)
                },
                onProgress = { processed, total ->
                    val pct = if (total > 0L) ((processed * 100L) / total).toInt().coerceIn(0, 100) else 0
                    LocalSyncManager.updateFileProcessingProgress(
                        context = context,
                        fileName = record.fileName,
                        bytesProcessed = processed,
                        totalBytes = total,
                        indeterminate = false,
                        transferId = transferId,
                        overrideAwaitingChoice = true
                    )
                    onWorkerProgress(
                        pct,
                        "Processing ${record.fileName} ($pct%) — File sharing will start once processing is done"
                    )
                }
            )
        }

        val createResp = CloudTransferApi.postSigned(
            context = context,
            path = "/v1/createCloudTransfer",
            payload = mapOf(
                "transferId" to transferId,
                "totalFileSize" to totalFileSize,
                "acknowledgedOffset" to acknowledgedOffset,
                "freshOfflineTransfer" to record.freshOfflineTransfer,
                "encryption" to CloudEncryptionPayloadDto(
                    formatVersion = Clsc1Constants.FORMAT_VERSION,
                    chunkSize = Clsc1Constants.CHUNK_SIZE_BYTES,
                    saltBase64 = plan.saltBase64,
                    encryptedMetaBlob = plan.encryptedMetaBlob
                )
            ),
            responseClass = CloudCreateTransferResponse::class.java
        )

        if (plan.expectedEncryptedSize != createResp.expectedEncryptedSize) {
            throw CloudApiException(
                400,
                "CLSC1_SIZE_MISMATCH",
                "Local CLSC1 size (${plan.expectedEncryptedSize}) differs from server (${createResp.expectedEncryptedSize})."
            )
        }

        // Server picks a uniform segment size per transfer (see pickChunksPerSegment in the backend).
        val chunksPerSegment = (createResp.chunksPerSegment ?: Clsc1Constants.CHUNKS_PER_SEGMENT).coerceAtLeast(1)

        record = record.copy(
            state = "uploading",
            uploadMode = createResp.uploadMode,
            totalSegments = createResp.totalSegments ?: 1,
            waitingForReconnect = false
        )
        putRecord(context, record)

        val uploadStartMs = System.currentTimeMillis()
        val remainingBytes = plan.remainingBytes
        val expectedEncSize = plan.expectedEncryptedSize

        if (createResp.uploadMode == "single") {
            val staged = mutableListOf<CloudStagedPart>()
            withContext(Dispatchers.IO) {
                CloudTransferCrypto.encryptTailSegments(
                    sourceFile = sourceFile,
                    transferId = transferId,
                    pairingSecretHex = secretHex,
                    baseOffset = acknowledgedOffset,
                    totalFileSize = totalFileSize,
                    salt = salt,
                    outputDir = partsDir,
                    chunksPerSegment = chunksPerSegment,
                    segmented = false,
                    onPartStaged = { staged += it }
                )
            }
            val part = staged.first()
            val putUrl = createResp.uploadUrl ?: throw CloudApiException(502, "MISSING_URL", "Missing uploadUrl")
            CloudTransferApi.uploadStagedFileToR2(
                file = File(part.filePath),
                presignedUrl = putUrl,
                includeContentType = true
            ) { sent, _ ->
                reportProgress(
                    transferId, "send", acknowledgedOffset, remainingBytes, totalFileSize,
                    sent, expectedEncSize, uploadStartMs, onWorkerProgress
                )
            }
            CloudTransferApi.postSigned(
                context = context,
                path = "/v1/completeCloudUpload",
                payload = mapOf("transferId" to transferId),
                responseClass = JsonObject::class.java
            )
        } else if (createResp.uploadMode == "segmented") {
            val totalSegs = createResp.totalSegments ?: createResp.totalParts
            val computedSegs = (plan.totalChunks + chunksPerSegment - 1) / chunksPerSegment
            if (computedSegs != totalSegs) {
                throw CloudApiException(
                    400,
                    "CLSC1_SEGMENT_MISMATCH",
                    "Local segment count ($computedSegs) differs from server ($totalSegs)."
                )
            }
            val urlBySeg = ConcurrentHashMap<Int, String>()
            createResp.partUrls?.forEach { urlBySeg[it.partNumber] = it.url }

            val completedSegs = ConcurrentHashMap<Int, String>(record.completedPartETags)
            val uploadedPriorBytes = completedSegs.keys.sumOf {
                CloudTransferCrypto.expectedSegmentEncryptedSize(remainingBytes, it, totalSegs, chunksPerSegment)
            }
            val inFlightBytes = ConcurrentHashMap<Int, Long>()
            val completedSegBytes = java.util.concurrent.atomic.AtomicLong(uploadedPriorBytes)
            val lastProgressMs = java.util.concurrent.atomic.AtomicLong(0L)
            val recordSaveLock = Any()

            TransferHealthMonitor.startSession(
                transferId = transferId,
                fileName = record.fileName,
                direction = "send",
                totalBytes = totalFileSize,
                resumeOffset = acknowledgedOffset
            )

            // Producer (IO thread): encrypt segments ahead into bounded channel.
            // Consumers (3 concurrent workers): upload segments in parallel with per-segment
            // retry + automatic URL refresh on HTTP 403/expiry. Zero per-segment server round-trips.
            val skipSegments = completedSegs.keys.toSet()
            val stagedQueue = Channel<CloudStagedPart>(capacity = 4)
            try {
                coroutineScope {
                    val producer = launch(Dispatchers.IO) {
                        try {
                            CloudTransferCrypto.encryptTailSegments(
                                sourceFile = sourceFile,
                                transferId = transferId,
                                pairingSecretHex = secretHex,
                                baseOffset = acknowledgedOffset,
                                totalFileSize = totalFileSize,
                                salt = salt,
                                outputDir = partsDir,
                                chunksPerSegment = chunksPerSegment,
                                segmented = true,
                                skipPartNumbers = skipSegments,
                                checkCancelled = {
                                    if (!isActive || LocalSyncManager.isTransferCancelled(transferId) || LocalSyncManager.isTransferUserPaused(transferId)) {
                                        throw CancellationException("upload cancelled or paused")
                                    }
                                },
                                onPartStaged = { part -> stagedQueue.trySendBlocking(part).getOrThrow() }
                            )
                            stagedQueue.close()
                        } catch (t: Throwable) {
                            stagedQueue.close(t)
                            throw t
                        }
                    }

                    val workers = (0 until UPLOAD_CONCURRENCY).map {
                        launch(Dispatchers.IO) {
                            for (seg in stagedQueue) {
                                val segFile = File(seg.filePath)
                                var attempt = 0
                                var lastErr: Exception? = null
                                var uploaded = false
                                while (attempt < SEGMENT_MAX_RETRIES && !uploaded) {
                                    if (LocalSyncManager.isTransferCancelled(transferId) || LocalSyncManager.isTransferUserPaused(transferId)) {
                                        segFile.delete()
                                        throw CancellationException("upload cancelled or paused")
                                    }
                                    try {
                                        var segUrl = if (attempt == 0) urlBySeg[seg.partNumber] else null
                                        if (segUrl == null) {
                                            val batch = synchronized(recordSaveLock) {
                                                (seg.partNumber..totalSegs)
                                                    .filter { !completedSegs.containsKey(it) }
                                                    .take(URL_BATCH_SIZE)
                                            }
                                            val refreshed = CloudTransferApi.postSigned(
                                                context = context,
                                                path = "/v1/getSegmentUploadUrls",
                                                payload = mapOf("transferId" to transferId, "segmentNumbers" to batch),
                                                responseClass = CloudPartUrlsResponse::class.java
                                            )
                                            refreshed.partUrls.forEach { urlBySeg[it.partNumber] = it.url }
                                            segUrl = urlBySeg[seg.partNumber]
                                                ?: throw CloudApiException(502, "MISSING_URL", "Missing segment upload URL")
                                        }
                                        val eTag = CloudTransferApi.uploadStagedFileToR2(
                                            file = segFile,
                                            presignedUrl = segUrl,
                                            includeContentType = false
                                        ) { sent, _ ->
                                            inFlightBytes[seg.partNumber] = sent
                                            val now = System.currentTimeMillis()
                                            val prev = lastProgressMs.get()
                                            if (now - prev >= 250L && lastProgressMs.compareAndSet(prev, now)) {
                                                val totalEncDone = completedSegBytes.get() + inFlightBytes.values.sum()
                                                reportProgress(
                                                    transferId, "send", acknowledgedOffset, remainingBytes, totalFileSize,
                                                    totalEncDone, expectedEncSize, uploadStartMs, onWorkerProgress
                                                )
                                            }
                                        }
                                        inFlightBytes.remove(seg.partNumber)
                                        completedSegBytes.addAndGet(seg.byteSize)
                                        completedSegs[seg.partNumber] = eTag.ifBlank { "ok" }
                                        synchronized(recordSaveLock) {
                                            record = record.copy(completedPartETags = completedSegs.toMutableMap(), state = "uploading")
                                            putRecord(context, record)
                                        }
                                        reportProgress(
                                            transferId, "send", acknowledgedOffset, remainingBytes, totalFileSize,
                                            completedSegBytes.get() + inFlightBytes.values.sum(), expectedEncSize, uploadStartMs, onWorkerProgress
                                        )
                                        uploaded = true
                                    } catch (e: CancellationException) {
                                        segFile.delete()
                                        throw e
                                    } catch (e: Exception) {
                                        lastErr = e
                                        inFlightBytes.remove(seg.partNumber)
                                        TransferHealthMonitor.recordRetry(transferId)
                                        urlBySeg.remove(seg.partNumber)
                                        attempt++
                                        val shouldRetry = attempt < SEGMENT_MAX_RETRIES && (
                                            e is java.io.IOException ||
                                                (e is CloudApiException && (e.status == 403 || e.status == 408 || e.status == 429 || e.status >= 500))
                                            )
                                        if (!shouldRetry) {
                                            segFile.delete()
                                            throw e
                                        }
                                        delay(1_000L * attempt)
                                    }
                                }
                                segFile.delete()
                                if (!uploaded) throw (lastErr ?: java.io.IOException("Segment ${seg.partNumber} upload failed"))
                            }
                        }
                    }
                    workers.forEach { it.join() }
                    producer.join()
                }
            } finally {
                stagedQueue.cancel()
            }

            CloudTransferApi.postSigned(
                context = context,
                path = "/v1/completeCloudUpload",
                payload = mapOf("transferId" to transferId),
                responseClass = JsonObject::class.java
            )
        } else {
            // Legacy multipart mode: stage everything, then reslice to the server's part size.
            val stagedAll = mutableListOf<CloudStagedPart>()
            withContext(Dispatchers.IO) {
                CloudTransferCrypto.encryptTailSegments(
                    sourceFile = sourceFile,
                    transferId = transferId,
                    pairingSecretHex = secretHex,
                    baseOffset = acknowledgedOffset,
                    totalFileSize = totalFileSize,
                    salt = salt,
                    outputDir = partsDir,
                    chunksPerSegment = Clsc1Constants.CHUNKS_PER_SEGMENT,
                    segmented = plan.totalChunks > Clsc1Constants.CHUNKS_PER_SEGMENT,
                    onPartStaged = { stagedAll += it }
                )
            }
            val uploadParts = CloudTransferCrypto.reconcileStagedPartsForUploadMode(
                stagedParts = stagedAll,
                uploadMode = createResp.uploadMode,
                expectedEncryptedSize = createResp.expectedEncryptedSize,
                expectedTotalParts = createResp.totalParts,
                partSizeBytes = createResp.partSizeBytes.toLong(),
                outputDir = partsDir
            )

            val urlByPart = mutableMapOf<Int, String>()
            createResp.partUrls?.forEach { urlByPart[it.partNumber] = it.url }

            val completedETags = record.completedPartETags.toMutableMap()
            var uploadedPrior = uploadParts
                .filter { completedETags.containsKey(it.partNumber) }
                .sumOf { it.byteSize }

            for (part in uploadParts) {
                if (completedETags.containsKey(part.partNumber)) continue
                var partUrl = urlByPart[part.partNumber]
                if (partUrl == null) {
                    val batch = uploadParts
                        .map { it.partNumber }
                        .filter { it >= part.partNumber && !completedETags.containsKey(it) }
                        .take(25)
                    val refreshed = CloudTransferApi.postSigned(
                        context = context,
                        path = "/v1/getUploadPartUrls",
                        payload = mapOf("transferId" to transferId, "partNumbers" to batch),
                        responseClass = CloudPartUrlsResponse::class.java
                    )
                    refreshed.partUrls.forEach { urlByPart[it.partNumber] = it.url }
                    partUrl = urlByPart[part.partNumber]
                        ?: throw CloudApiException(502, "MISSING_URL", "Missing multipart part URL")
                }

                val prior = uploadedPrior
                val eTag = CloudTransferApi.uploadStagedFileToR2(
                    file = File(part.filePath),
                    presignedUrl = partUrl,
                    includeContentType = false
                ) { sent, _ ->
                    reportProgress(
                        transferId, "send", acknowledgedOffset, remainingBytes, totalFileSize,
                        prior + sent, expectedEncSize, uploadStartMs, onWorkerProgress
                    )
                }
                if (eTag.isBlank()) throw CloudApiException(502, "MISSING_ETAG", "Missing ETag from R2")
                completedETags[part.partNumber] = eTag
                uploadedPrior += part.byteSize
                record = record.copy(completedPartETags = completedETags)
                putRecord(context, record)
            }

            val sortedParts = completedETags.entries
                .sortedBy { it.key }
                .map { CloudCompletedPartDto(it.key, it.value) }

            CloudTransferApi.postSigned(
                context = context,
                path = "/v1/completeCloudUpload",
                payload = mapOf("transferId" to transferId, "parts" to sortedParts),
                responseClass = JsonObject::class.java
            )
        }

        finishedTransferIds.add(transferId)
        removeRecord(context, transferId)
        notifyQuotaMayHaveChanged()
        LocalSyncManager.finishCloudUploadDelivered(context, transferId, record.fileName)
    }

    suspend fun executeDownload(
        context: Context,
        transferId: String,
        onWorkerProgress: (Int, String) -> Unit
    ) {
        if (transferId in finishedTransferIds) return
        val secretHex = DeviceManager.getEncryptionKey(context)
            ?: throw CloudApiException(400, "MISSING_KEY", "Missing pairing encryption key.")

        var record = getRecord(context, transferId)
        var uploadMode = record?.uploadMode
        var totalSegments = record?.totalSegments ?: 1

        if (uploadMode == null) {
            runCatching {
                val snap = FirestoreManager.getDb(context)
                    .collection("cloudTransfers")
                    .document(transferId)
                    .get()
                    .await()
                val data = snap.data
                if (data != null) {
                    uploadMode = data["uploadMode"] as? String ?: "single"
                    totalSegments = (data["totalSegments"] as? Number)?.toInt() ?: 1
                    (data["state"] as? String)?.let { remoteTransferState[transferId] = it }
                }
            }
        }

        if (record != null && record.waitingForReconnect) {
            record = record.copy(waitingForReconnect = false)
            putRecord(context, record)
        }

        if (uploadMode == "segmented") {
            executeSegmentedDownload(
                context = context,
                transferId = transferId,
                secretHex = secretHex,
                initialTotalSegments = totalSegments.coerceAtLeast(1),
                onWorkerProgress = onWorkerProgress
            )
            return
        }

        val grant = CloudTransferApi.postSigned(
            context = context,
            path = "/v1/getDownloadUrl",
            payload = mapOf("transferId" to transferId),
            responseClass = CloudDownloadUrlResponse::class.java
        )

        val salt = Base64.decode(grant.encryption.saltBase64, Base64.DEFAULT)
        val metadata = CloudTransferCrypto.decryptMetadata(
            grant.encryption.encryptedMetaBlob,
            secretHex,
            salt,
            transferId
        )

        LocalSyncManager.beginCloudTransferUI(
            context = context,
            transferId = transferId,
            fileName = metadata.fileName,
            direction = "receive",
            totalBytes = grant.totalFileSize,
            statusNotice = null
        )

        val encTailFile = File(transferStagingDir(context, transferId), "download.clsc1")
        val downloadStartMs = System.currentTimeMillis()
        CloudTransferApi.downloadFromR2WithRangeResume(
            presignedUrl = grant.downloadUrl,
            destinationFile = encTailFile,
            expectedSize = grant.expectedEncryptedSize
        ) { written ->
            reportProgress(
                transferId, "receive", grant.acknowledgedOffset, grant.remainingBytes, grant.totalFileSize,
                written, grant.expectedEncryptedSize, downloadStartMs, onWorkerProgress
            )
        }

        val partFile = AndroidTcpReceiver.preparePartFileForCloudAppend(
            context = context,
            transferId = transferId,
            expectedBaseOffset = grant.acknowledgedOffset,
            isFolder = metadata.isFolderArchive
        )

        onWorkerProgress(99, "Verifying ${metadata.fileName}…")
        try {
            CloudTransferCrypto.decryptAndAppendTail(
                encryptedTailFile = encTailFile,
                destinationPartFile = partFile,
                transferId = transferId,
                pairingSecretHex = secretHex,
                salt = salt,
                baseOffset = grant.acknowledgedOffset,
                remainingBytes = grant.remainingBytes,
                totalFileSize = grant.totalFileSize,
                metadata = metadata
            )
        } catch (t: Throwable) {
            // Delete corrupt staged download so retry re-downloads instead of hitting length==expectedSize.
            encTailFile.delete()
            throw t
        }

        AndroidTcpReceiver.commitCloudReceivedFile(
            context = context,
            transferId = transferId,
            partFile = partFile,
            fileName = metadata.fileName,
            totalFileSize = grant.totalFileSize,
            isFolder = metadata.isFolderArchive
        )

        CloudTransferApi.postSigned(
            context = context,
            path = "/v1/acknowledgeCloudReceipt",
            payload = mapOf("transferId" to transferId),
            responseClass = JsonObject::class.java
        )

        finishedTransferIds.add(transferId)
        removeRecord(context, transferId)
        LocalSyncManager.finishCloudReceiveCompleted(
            context = context,
            transferId = transferId,
            fileName = metadata.fileName,
            totalBytes = grant.totalFileSize
        )
    }

    private suspend fun executeSegmentedDownload(
        context: Context,
        transferId: String,
        secretHex: String,
        initialTotalSegments: Int,
        onWorkerProgress: (Int, String) -> Unit
    ) {
        val initialRecord = getRecord(context, transferId)
        var completedSegs = initialRecord?.completedDownloadSegments ?: 0
        val firstNeeded = maxOf(1, completedSegs + 1)

        // Fetch a full batch of presigned URLs from the very first call (file is already ready_for_download).
        val initialBatchEnd = if (initialTotalSegments > 0) {
            minOf(initialTotalSegments, firstNeeded + URL_BATCH_SIZE - 1)
        } else {
            firstNeeded
        }
        val initialGrant = CloudTransferApi.postSigned(
            context = context,
            path = "/v1/getSegmentDownloadUrls",
            payload = mapOf(
                "transferId" to transferId,
                "segmentNumbers" to (firstNeeded..initialBatchEnd).toList()
            ),
            responseClass = CloudSegmentDownloadResponse::class.java
        )

        val totalSegments = maxOf(initialGrant.totalSegments, initialTotalSegments)
        val chunksPerSegment = initialGrant.chunksPerSegment.coerceAtLeast(1)
        val baseOffset = initialGrant.acknowledgedOffset
        val remainingBytes = initialGrant.remainingBytes
        val totalFileSize = initialGrant.totalFileSize

        val salt = Base64.decode(initialGrant.encryption.saltBase64, Base64.DEFAULT)
        val metadata = CloudTransferCrypto.decryptMetadata(
            initialGrant.encryption.encryptedMetaBlob,
            secretHex,
            salt,
            transferId
        )

        var record: PersistedCloudTransfer = (initialRecord ?: PersistedCloudTransfer(
            transferId = transferId,
            direction = "receive",
            fileName = metadata.fileName,
            sourceFilePath = null,
            isFolderArchive = metadata.isFolderArchive,
            totalFileSize = totalFileSize,
            acknowledgedOffset = baseOffset,
            state = initialGrant.state,
            uploadMode = "segmented",
            totalSegments = totalSegments,
            completedDownloadSegments = completedSegs
        )).copy(
            fileName = metadata.fileName,
            isFolderArchive = metadata.isFolderArchive,
            totalFileSize = totalFileSize,
            acknowledgedOffset = baseOffset,
            uploadMode = "segmented",
            totalSegments = totalSegments,
            waitingForReconnect = false
        )
        putRecord(context, record)

        LocalSyncManager.beginCloudTransferUI(
            context = context,
            transferId = transferId,
            fileName = metadata.fileName,
            direction = "receive",
            totalBytes = totalFileSize,
            statusNotice = null
        )

        TransferHealthMonitor.startSession(
            transferId = transferId,
            fileName = metadata.fileName,
            direction = "receive",
            totalBytes = totalFileSize,
            resumeOffset = minOf(
                totalFileSize,
                baseOffset + completedSegs.toLong() * chunksPerSegment * Clsc1Constants.CHUNK_SIZE_BYTES
            )
        )

        // Prepare `.part` file without truncating already-decrypted segments on reconnect resume.
        val resumedByteOffset = minOf(
            totalFileSize,
            baseOffset + completedSegs.toLong() * chunksPerSegment * Clsc1Constants.CHUNK_SIZE_BYTES
        )
        val partFile = if (completedSegs > 0) {
            runCatching {
                AndroidTcpReceiver.preparePartFileForCloudAppend(
                    context = context,
                    transferId = transferId,
                    expectedBaseOffset = resumedByteOffset,
                    isFolder = metadata.isFolderArchive
                )
            }.getOrElse {
                completedSegs = 0
                record = record.copy(completedDownloadSegments = 0)
                putRecord(context, record)
                AndroidTcpReceiver.preparePartFileForCloudAppend(
                    context = context,
                    transferId = transferId,
                    expectedBaseOffset = baseOffset,
                    isFolder = metadata.isFolderArchive
                )
            }
        } else {
            AndroidTcpReceiver.preparePartFileForCloudAppend(
                context = context,
                transferId = transferId,
                expectedBaseOffset = baseOffset,
                isFolder = metadata.isFolderArchive
            )
        }

        val urlCache = ConcurrentHashMap<Int, CloudSegmentDownloadUrlDto>()
        val urlFetchLock = Any()
        initialGrant.segmentUrls.forEach { urlCache[it.segmentNumber] = it }

        val stagingDir = transferStagingDir(context, transferId)
        val downloadStartMs = System.currentTimeMillis()
        var logicalCommittedBytes = minOf(
            totalFileSize,
            baseOffset + completedSegs.toLong() * chunksPerSegment * Clsc1Constants.CHUNK_SIZE_BYTES
        )
        val completedDlBytes = java.util.concurrent.atomic.AtomicLong(0L)
        val inFlightDlBytes = ConcurrentHashMap<Int, Long>()
        val lastProgressMs = java.util.concurrent.atomic.AtomicLong(0L)

        suspend fun getOrFetchUrl(segNum: Int, forceRefresh: Boolean): CloudSegmentDownloadUrlDto {
            if (!forceRefresh) {
                urlCache[segNum]?.let { return it }
            }
            val batchEnd = minOf(totalSegments, segNum + URL_BATCH_SIZE - 1)
            val requested = (segNum..batchEnd).toList()
            val refreshed = CloudTransferApi.postSigned(
                context = context,
                path = "/v1/getSegmentDownloadUrls",
                payload = mapOf("transferId" to transferId, "segmentNumbers" to requested),
                responseClass = CloudSegmentDownloadResponse::class.java
            )
            synchronized(urlFetchLock) {
                refreshed.segmentUrls.forEach { urlCache[it.segmentNumber] = it }
            }
            return urlCache[segNum]
                ?: throw CloudApiException(502, "MISSING_URL", "Missing download URL for segment $segNum")
        }

        // Prefetch up to DOWNLOAD_CONCURRENCY segments in parallel while decrypting sequentially in order.
        val dlSemaphore = Semaphore(DOWNLOAD_CONCURRENCY)
        val segRange = (completedSegs + 1)..totalSegments
        val expectedEncTotal = initialGrant.expectedEncryptedSize
        val baseLogicalForProgress = logicalCommittedBytes

        coroutineScope {
            val downloadTasks = segRange.associateWith { segNum ->
                async(Dispatchers.IO) {
                    dlSemaphore.withPermit {
                        val segFile = File(stagingDir, "dl_seg_$segNum.clsc1")
                        var attempt = 0
                        var lastErr: Exception? = null
                        var ok = false
                        while (attempt < SEGMENT_MAX_RETRIES && !ok) {
                            if (LocalSyncManager.isTransferCancelled(transferId) || LocalSyncManager.isTransferUserPaused(transferId)) {
                                segFile.delete()
                                throw CancellationException("download cancelled or paused")
                            }
                            try {
                                val dto = getOrFetchUrl(segNum, forceRefresh = attempt > 0)
                                val expectedSegSize = dto.expectedSize
                                CloudTransferApi.downloadFromR2WithRangeResume(
                                    presignedUrl = dto.url,
                                    destinationFile = segFile,
                                    expectedSize = expectedSegSize,
                                    includeFsync = false
                                ) { written ->
                                    inFlightDlBytes[segNum] = written
                                    val now = System.currentTimeMillis()
                                    val prev = lastProgressMs.get()
                                    if (now - prev >= 250L && lastProgressMs.compareAndSet(prev, now)) {
                                        val netDone = completedDlBytes.get() + inFlightDlBytes.values.sum()
                                        reportProgress(
                                            transferId, "receive", baseLogicalForProgress,
                                            (totalFileSize - baseLogicalForProgress).coerceAtLeast(0L),
                                            totalFileSize, netDone,
                                            (expectedEncTotal - completedSegs.toLong() * 20L).coerceAtLeast(1L),
                                            downloadStartMs, onWorkerProgress
                                        )
                                    }
                                }
                                inFlightDlBytes.remove(segNum)
                                completedDlBytes.addAndGet(expectedSegSize)
                                ok = true
                            } catch (e: CancellationException) {
                                segFile.delete()
                                throw e
                            } catch (e: Exception) {
                                lastErr = e
                                inFlightDlBytes.remove(segNum)
                                TransferHealthMonitor.recordRetry(transferId)
                                attempt++
                                val shouldRetry = attempt < SEGMENT_MAX_RETRIES && (
                                    e is java.io.IOException ||
                                        (e is CloudApiException && (e.status == 403 || e.status == 408 || e.status == 429 || e.status >= 500))
                                    )
                                if (!shouldRetry) {
                                    segFile.delete()
                                    throw e
                                }
                                delay(1_000L * attempt)
                            }
                        }
                        if (!ok) throw (lastErr ?: java.io.IOException("Segment $segNum download failed"))
                        segFile
                    }
                }
            }

            try {
                for (segNum in segRange) {
                    val segFile = downloadTasks[segNum]!!.await()
                    val syncEverySegs = maxOf(1, (32 * 1024 * 1024) / (chunksPerSegment * Clsc1Constants.CHUNK_SIZE_BYTES))
                    val syncNow = segNum == totalSegments || segNum % syncEverySegs == 0
                    val newEndOffset = try {
                        CloudTransferCrypto.decryptAndAppendSegment(
                            encryptedSegmentFile = segFile,
                            destinationPartFile = partFile,
                            transferId = transferId,
                            pairingSecretHex = secretHex,
                            salt = salt,
                            baseOffset = baseOffset,
                            remainingBytes = remainingBytes,
                            totalFileSize = totalFileSize,
                            segmentNumber = segNum,
                            chunksPerSegment = chunksPerSegment,
                            syncToDisk = syncNow
                        )
                    } catch (t: Throwable) {
                        segFile.delete()
                        throw t
                    }
                    segFile.delete()
                    logicalCommittedBytes = newEndOffset
                    completedSegs = segNum
                    if (syncNow) {
                        record = record.copy(completedDownloadSegments = completedSegs)
                        putRecord(context, record)
                    }
                }
            } catch (t: Throwable) {
                downloadTasks.values.forEach { it.cancel() }
                throw t
            }
        }

        onWorkerProgress(99, "Verifying ${metadata.fileName}…")
        CloudTransferCrypto.verifyReconstructedFileIntegrity(
            partFile = partFile,
            baseOffset = baseOffset,
            remainingBytes = remainingBytes,
            totalFileSize = totalFileSize,
            metadata = metadata
        )

        AndroidTcpReceiver.commitCloudReceivedFile(
            context = context,
            transferId = transferId,
            partFile = partFile,
            fileName = metadata.fileName,
            totalFileSize = totalFileSize,
            isFolder = metadata.isFolderArchive
        )

        CloudTransferApi.postSigned(
            context = context,
            path = "/v1/acknowledgeCloudReceipt",
            payload = mapOf("transferId" to transferId),
            responseClass = JsonObject::class.java
        )

        remoteTransferState.remove(transferId)
        finishedTransferIds.add(transferId)
        removeRecord(context, transferId)
        TransferHealthMonitor.clearSession(transferId, clearOverride = true)
        NetworkStatusMonitor.clearActiveTransfer()
        LocalSyncManager.finishCloudReceiveCompleted(
            context = context,
            transferId = transferId,
            fileName = metadata.fileName,
            totalBytes = totalFileSize
        )
    }

    private fun reportProgress(
        transferId: String,
        direction: String,
        baseOffset: Long,
        remainingBytes: Long,
        totalFileSize: Long,
        encBytesDone: Long,
        totalEncBytes: Long,
        startMs: Long,
        onWorkerProgress: (Int, String) -> Unit
    ) {
        val ratio = (encBytesDone.toDouble() / totalEncBytes.coerceAtLeast(1L)).coerceIn(0.0, 1.0)
        val logicalBytes = baseOffset + (remainingBytes * ratio).toLong()
        val overall = (logicalBytes.toFloat() / totalFileSize.coerceAtLeast(1L)).coerceIn(0f, 1f)
        TransferHealthMonitor.recordAbsoluteBytes(transferId, logicalBytes)
        NetworkStatusMonitor.recordTransferActivity(NetworkStatusMonitor.ActiveTransport.CLOUD, 1L)
        val health = TransferHealthMonitor.evaluate(transferId)
        val speed = if (health != null && health.rollingBytesPerSec > 0L) {
            TransferHealthMonitor.formatSpeedString(health.rollingBytesPerSec, "Internet")
        } else {
            val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.5)
            val bps = (encBytesDone / elapsedSec).toLong()
            TransferHealthMonitor.formatSpeedString(bps, "Internet")
        }
        LocalSyncManager.updateCloudTransferProgress(transferId, direction, overall, speed)
        onWorkerProgress((overall * 100).toInt(), speed)
    }

    private fun uniqueWorkName(transferId: String): String = "cloud_transfer_$transferId"

    internal fun onWorkerFinished(transferId: String, mode: String) {
        when (mode) {
            CloudTransferWorker.MODE_UPLOAD -> pendingUploadIds.remove(transferId)
            CloudTransferWorker.MODE_DOWNLOAD -> pendingDownloadIds.remove(transferId)
        }
    }

    private fun enqueueWorker(
        appCtx: Context,
        transferId: String,
        mode: String,
        forceReplace: Boolean = false,
        enforceAutoCloudNetwork: Boolean = getRecord(appCtx, transferId)?.isAutoTriggered == true
    ) {
        val input = Data.Builder()
            .putString(CloudTransferWorker.KEY_TRANSFER_ID, transferId)
            .putString(CloudTransferWorker.KEY_MODE, mode)
            .build()

        // Enforce Auto-Cloud Network policy (WiFi Only -> UNMETERED) ONLY for automatic cloud triggers.
        // Manual user "Continue on Mobile Data" always uses NetworkType.CONNECTED.
        val requiredNetwork = if (
            enforceAutoCloudNetwork &&
            DeviceManager.getAutoCloudNetwork(appCtx) == com.bunty.clipsync.AutoCloudNetwork.WIFI_ONLY
        ) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }
        val req = OneTimeWorkRequestBuilder<CloudTransferWorker>()
            .addTag(WORK_TAG)
            .setInputData(input)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(requiredNetwork)
                    .build()
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()

        val pendingIds = when (mode) {
            CloudTransferWorker.MODE_UPLOAD -> pendingUploadIds
            CloudTransferWorker.MODE_DOWNLOAD -> pendingDownloadIds
            else -> null
        }
        if (forceReplace || pendingIds == null) {
            pendingUploadIds.remove(transferId)
            pendingDownloadIds.remove(transferId)
        }
        if (pendingIds != null && !pendingIds.add(transferId)) return

        val policy = when {
            forceReplace -> ExistingWorkPolicy.REPLACE
            pendingIds != null -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }
        WorkManager.getInstance(appCtx).enqueueUniqueWork(uniqueWorkName(transferId), policy, req)
    }

    private fun pruneExpiredStaging(context: Context) {
        com.bunty.clipsync.TransferStorageCleaner.cleanupOrphanedStorageAsync(
            context,
            isColdStart = false
        )
    }

    private data class CloudPartUrlsResponse(
        val transferId: String,
        val partUrls: List<CloudPartUrlDto>
    )
}
