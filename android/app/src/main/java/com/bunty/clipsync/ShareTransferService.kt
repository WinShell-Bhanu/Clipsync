package com.bunty.clipsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * A Foreground Service responsible for keeping URI grants alive during 
 * background file transfers initiated from the Android Share Sheet.
 *
 * It starts when ShareActivity hands off a share intent, manages the 
 * ParcelFileDescriptors, passes them to LocalSyncManager, and cleanly 
 * stops itself the moment the transfer completes or fails.
 */
class ShareTransferService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO)
    private var collectorJob: Job? = null
    // We want to skip the initial "Idle" state when collecting
    private var hasStartedTransfer = false
    private val handedOffIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    private val preparingShares = java.util.concurrent.atomic.AtomicInteger(0)

    companion object {
        private const val TAG = "ShareTransferService"
        private const val NOTIFICATION_ID = 1002 // Distinct from NotificationHelper.NOTIFICATION_ID_CLIPBOARD (1001)
        private const val CHANNEL_ID = "share_transfer_channel"
        private val managedTransferIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        fun isManagingTransfer(transferId: String?): Boolean =
            transferId != null && managedTransferIds.contains(transferId)

        fun releaseTransfer(transferId: String?) {
            if (transferId != null) managedTransferIds.remove(transferId)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIFICATION_ID,
            createNotification(
                title = "Sharing files",
                text = "Queued files are being shared with Mac",
                progress = 0,
                indeterminate = true
            )
        )

        if (intent == null || intent.clipData == null) {
            Log.e(TAG, "No ClipData found in intent, stopping service.")
            stopIfNoOtherShare()
            return START_NOT_STICKY
        }

        val clipData = intent.clipData!!
        val uris = mutableListOf<Uri>()
        for (i in 0 until clipData.itemCount) {
            clipData.getItemAt(i).uri?.let { uris.add(it) }
        }

        if (uris.isEmpty()) {
            stopIfNoOtherShare()
            return START_NOT_STICKY
        }

        val single = intent.getBooleanExtra("single", true)
        
        // Start processing the files
        preparingShares.incrementAndGet()
        LocalSyncManager.beginSharePreparation()
        scope.launch {
            val sharedFiles = mutableListOf<SharedFile>()

            for (uri in uris) {
                var stagedFile: File? = null
                val transferId = UUID.randomUUID().toString()
                managedTransferIds.add(transferId)
                try {
                    val fileName = resolveFileName(uri) ?: "shared_file_${System.currentTimeMillis()}"
                    val resolvedSize = resolveFileSize(uri)
                    if (resolvedSize > 0L) {
                        // Stream directly from the content URI over Wi-Fi without copying the
                        // entire file to disk first. This Foreground Service keeps the URI read
                        // grant alive and lazily stages only unfinished URIs before stopping.
                        sharedFiles.add(
                            SharedFile(
                                fileName = fileName,
                                fileSize = resolvedSize,
                                uri = uri,
                                transferId = transferId
                            )
                        )
                    } else {
                        // Fallback only for virtual/pipe providers that don't report a byte length.
                        val sourceDir = File(filesDir, "transfer_sources").apply { mkdirs() }
                        stagedFile = File(sourceDir, "$transferId.source")
                        val input = contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Could not open shared URI: $uri")
                        var copied = 0L
                        var lastNotifyMs = 0L
                        LocalSyncManager.updateFileProcessingProgress(
                            context = applicationContext,
                            fileName = fileName,
                            bytesProcessed = 0L,
                            totalBytes = 0L,
                            indeterminate = true,
                            transferId = transferId,
                            force = true
                        )
                        input.use { source ->
                            FileOutputStream(stagedFile).use { destination ->
                                val buffer = ByteArray(1024 * 1024)
                                while (true) {
                                    if (LocalSyncManager.isProcessingCancelled()) {
                                        stagedFile.delete()
                                        sharedFiles.forEach {
                                            it.file?.delete()
                                            releaseTransfer(it.transferId)
                                        }
                                        releaseTransfer(transferId)
                                        preparingShares.decrementAndGet()
                                        stopIfNoOtherShare()
                                        return@launch
                                    }
                                    val read = source.read(buffer)
                                    if (read <= 0) break
                                    destination.write(buffer, 0, read)
                                    copied += read
                                    val now = System.currentTimeMillis()
                                    if (now - lastNotifyMs >= 150L) {
                                        lastNotifyMs = now
                                        LocalSyncManager.updateFileProcessingProgress(
                                            context = applicationContext,
                                            fileName = fileName,
                                            bytesProcessed = copied,
                                            totalBytes = 0L,
                                            indeterminate = true,
                                            transferId = transferId
                                        )
                                    }
                                }
                            }
                        }
                        val fileSize = stagedFile.length()
                        if (fileSize <= 0L) {
                            throw IllegalStateException("Shared file is empty: $uri")
                        }
                        sharedFiles.add(
                            SharedFile(
                                fileName = fileName,
                                fileSize = fileSize,
                                file = stagedFile,
                                transferId = transferId
                            )
                        )
                    }
                } catch (e: Exception) {
                    releaseTransfer(transferId)
                    stagedFile?.delete()
                    Log.e(TAG, "Failed to prepare shared URI $uri: ${e.message}")
                }
            }

            if (sharedFiles.isEmpty()) {
                Log.e(TAG, "No files could be processed, stopping service.")
                preparingShares.decrementAndGet()
                stopIfNoOtherShare()
                return@launch
            }

            handedOffIds.addAll(sharedFiles.mapNotNull { it.transferId })
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(
                NOTIFICATION_ID,
                createNotification(
                    title = "Sharing files",
                    text = if (single) "Sharing one file with Mac" else "Sharing ${sharedFiles.size} queued files with Mac"
                )
            )

            // Hand off to LocalSyncManager
            LocalSyncManager.onClipboardContentSharedFiles(applicationContext, sharedFiles)
            preparingShares.decrementAndGet()

            // Wait for completion or pause. Before stopping, persist any unfinished URI-backed
            // transfers to transfer_sources/ while this service still holds the URI read grant.
            // Cancel any previous collector before starting a new one.
            collectorJob?.cancel()
            collectorJob = scope.launch {
                LocalSyncManager.state.collect { state ->
                    when (state) {
                        is LocalSyncManager.SyncState.Found,
                        is LocalSyncManager.SyncState.Connecting,
                        is LocalSyncManager.SyncState.SendingWakeup,
                        is LocalSyncManager.SyncState.Processing,
                        is LocalSyncManager.SyncState.Streaming -> {
                            hasStartedTransfer = true
                        }
                        is LocalSyncManager.SyncState.PausedAwaitingChoice,
                        is LocalSyncManager.SyncState.UserPaused -> {
                            stageAndStop()
                        }
                        is LocalSyncManager.SyncState.Success, is LocalSyncManager.SyncState.Failed -> {
                            if (hasStartedTransfer &&
                                (state is LocalSyncManager.SyncState.Failed ||
                                    !LocalSyncManager.hasUnfinishedSharedTransfers(handedOffSnapshot()))
                            ) {
                                stageAndStop()
                            }
                        }
                        is LocalSyncManager.SyncState.Idle -> {
                            val ids = handedOffSnapshot()
                            val allCancelled = ids.isNotEmpty() &&
                                ids.all { LocalSyncManager.isTransferCancelled(it) }
                            if ((hasStartedTransfer && !LocalSyncManager.hasUnfinishedSharedTransfers(ids)) || allCancelled) {
                                stageAndStop()
                            }
                        }
                        else -> {
                            // Other intermediate states like CheckingWifi or DiscoveringMac
                        }
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun handedOffSnapshot(): List<String> = synchronized(handedOffIds) { handedOffIds.toList() }

    private fun stopIfNoOtherShare() {
        if (preparingShares.get() > 0 || LocalSyncManager.hasUnfinishedSharedTransfers(handedOffSnapshot())) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun stageAndStop() {
        val ids = handedOffSnapshot()
        LocalSyncManager.stageUnpersistedOutgoingSources(applicationContext, ids)
        if (preparingShares.get() > 0 || handedOffSnapshot().size != ids.size) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun resolveFileName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) cursor.getString(nameIndex) else null
                } else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun resolveFileSize(uri: Uri): Long {
        var size = -1L
        try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) size = afd.length
            }
        } catch (_: Exception) {}
        if (size <= 0L) {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && !cursor.isNull(idx)) size = cursor.getLong(idx)
                    }
                }
            } catch (_: Exception) {}
        }
        return size
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "File Transfers",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress of background file transfers"
        }
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }

    private fun createNotification(
        text: String,
        title: String = "ClipSync Transfer",
        progress: Int? = null,
        indeterminate: Boolean = false
    ): Notification {
        val cancelIntent = Intent(this, CancelTransferReceiver::class.java).apply {
            action = CancelTransferReceiver.ACTION_CANCEL_SEND
        }
        val cancelPi = PendingIntent.getBroadcast(
            this,
            NOTIFICATION_ID,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setColor(0xFF0A84FF.toInt())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
        if (progress != null || indeterminate) {
            builder.setProgress(100, progress ?: 0, indeterminate)
        }
        return builder.build()
    }

    override fun onDestroy() {
        super.onDestroy()
        handedOffSnapshot().forEach { releaseTransfer(it) }
        collectorJob?.cancel()
        scope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
