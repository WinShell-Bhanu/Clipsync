package com.bunty.clipsync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AndroidTcpReceiver — on-demand TCP server that accepts exactly ONE file transfer from the Mac.
 *
 * Lifecycle:
 *   [start] → opens ServerSocket → returns true once ready → waits for Mac to connect
 *   → streams bytes to disk incrementally → closes socket → shows notification
 *   Auto-closes after 60 seconds if Mac never connects.
 *
 * Wire protocol (matches ClipSyncServer.swift writeFileOverTCP):
 *   Header 24 bytes: magic(4) + version(1) + typeCode(1) + reserved(2) + totalSize(8) + chunkSize(8)
 *   Preamble: nameLen(4) + name(nameLen)
 *   Chunks: [chunkLen(4) + encrypted_chunk]*
 *   Each chunk: nonce(12) + ciphertext + GCM_tag(16)
 */
object AndroidTcpReceiver {

    private const val TAG = "AndroidTcpReceiver"
    private const val MAGIC = 0x434C5359L   // "CLSY"
    private const val TIMEOUT_MS = 60_000L
    private const val ACCEPT_POLL_MS = 2_000
    private const val NOTIF_CHANNEL = "clipsync_file_transfer"
    private const val NOTIF_ID = 7701

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()

    internal class ReceiverSession(
        val port: Int,
        @Volatile var context: Context,
        @Volatile var transferId: String?,
        @Volatile var requestKey: String,
        @Volatile var expectedSize: Long,
        @Volatile var expectedFilename: String,
        @Volatile var expectedResumeOffset: Long,
        @Volatile var onTextReceived: ((String) -> Unit)? = null,
        @Volatile var acceptDeadlineMs: Long = System.currentTimeMillis() + TIMEOUT_MS,
        @Volatile var server: ServerSocket? = null,
        @Volatile var client: Socket? = null,
        @Volatile var accepted: Boolean = false,
        @Volatile var cancelled: Boolean = false,
        @Volatile var pauseRequested: Boolean = false,
        @Volatile var userPaused: Boolean = false
    )

    @Volatile private var receiverSession: ReceiverSession? = null

    // State exposed to UI
    private val _isReceiving = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isReceiving: kotlinx.coroutines.flow.StateFlow<Boolean> = _isReceiving

    private val _receiveProgress = kotlinx.coroutines.flow.MutableStateFlow(0f)
    val receiveProgress: kotlinx.coroutines.flow.StateFlow<Float> = _receiveProgress

    private val _receiveSpeedString = kotlinx.coroutines.flow.MutableStateFlow("")
    val receiveSpeedString: kotlinx.coroutines.flow.StateFlow<String> = _receiveSpeedString

    private const val STALL_TIMEOUT_MS = 30_000
    private const val STAGED_TTL_MS = 24L * 60 * 60 * 1000
    private const val MAX_FILE_SIZE_BYTES = 50L * 1024 * 1024 * 1024 // 50 GiB
    private const val MAX_INLINE_SIZE_BYTES = 50L * 1024 * 1024 // 50 MiB
    private const val MAX_ZIP_ENTRIES = 10_000
    private const val MAX_ZIP_TOTAL_BYTES = 10L * 1024 * 1024 * 1024 // 10 GiB

    private fun getPersistentStagingDir(context: Context, name: String): File {
        val directory = File(context.filesDir, name)
        val legacyDirectory = File(context.cacheDir, name)
        if (legacyDirectory.exists()) {
            if (!directory.exists() && legacyDirectory.renameTo(directory)) {
                return directory
            }
            directory.mkdirs()
            legacyDirectory.walkTopDown().filter { it.isFile }.forEach { source ->
                val destination = File(directory, source.relativeTo(legacyDirectory).path)
                if (!destination.exists()) {
                    destination.parentFile?.mkdirs()
                    source.copyTo(destination)
                }
            }
            legacyDirectory.deleteRecursively()
        }
        return directory.apply { mkdirs() }
    }

    private fun getStagingDir(context: Context): File =
        getPersistentStagingDir(context, "staged_transfers")

    private fun getFolderStagingDir(context: Context): File =
        getPersistentStagingDir(context, "incoming_folders")

    private fun safeKey(fileName: String): String =
        fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun saveStageMeta(
        metaFile: File,
        fileName: String,
        totalSize: Long,
        receivedBytes: Long,
        prefixSha256: String? = null
    ) {
        val json = org.json.JSONObject().apply {
            put("fileName", fileName)
            put("totalSize", totalSize)
            put("receivedBytes", receivedBytes)
            put("durableBytes", receivedBytes)
            put("updatedAt", System.currentTimeMillis())
            put("completed", false)
            if (prefixSha256 != null) put("prefixSha256", prefixSha256)
        }
        val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(json.toString().toByteArray(Charsets.UTF_8))
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(metaFile)) {
            metaFile.writeText(json.toString())
            tmp.delete()
        }
    }

    private fun saveCompletedStageMeta(metaFile: File, fileName: String, totalSize: Long) {
        val json = org.json.JSONObject().apply {
            put("fileName", fileName)
            put("totalSize", totalSize)
            put("receivedBytes", totalSize)
            put("durableBytes", totalSize)
            put("updatedAt", System.currentTimeMillis())
            put("completed", true)
        }
        val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(json.toString().toByteArray(Charsets.UTF_8))
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(metaFile)) {
            metaFile.writeText(json.toString())
            tmp.delete()
        }
    }

    fun getStagedTotalSize(context: Context, transferId: String): Long {
        val key = safeKey(transferId)
        val candidates = listOf(
            File(getStagingDir(context), "$key.meta.json"),
            File(getFolderStagingDir(context), "$key.meta.json")
        )
        for (meta in candidates) {
            if (!meta.exists()) continue
            val size = runCatching { org.json.JSONObject(meta.readText()).optLong("totalSize", 0L) }.getOrDefault(0L)
            if (size > 0L) return size
        }
        return 0L
    }

    fun captureDurableReceiveCheckpoint(
        context: Context,
        transferId: String,
        expectedTotalSize: Long
    ): com.bunty.clipsync.cloud.DurableReceiveCheckpoint {
        pauseActiveTransfer(transferId)
        if (hasCompletedStage(context, transferId, expectedTotalSize)) {
            return com.bunty.clipsync.cloud.DurableReceiveCheckpoint(
                durableOffset = expectedTotalSize,
                prefixSha256 = null,
                alreadyCompleted = true
            )
        }
        val key = safeKey(transferId)
        val folderMeta = File(getFolderStagingDir(context), "$key.meta.json")
        val folderPart = File(getFolderStagingDir(context), "$key.part")
        val isFolder = folderMeta.exists() || folderPart.exists()
        val dir = if (isFolder) getFolderStagingDir(context) else getStagingDir(context)
        val partFile = File(dir, "$key.part")
        val metaFile = File(dir, "$key.meta.json")

        var diskSize = 0L
        if (partFile.exists()) {
            java.io.RandomAccessFile(partFile, "rw").use { raf ->
                raf.fd.sync()
                diskSize = raf.length()
            }
        }

        var durableOffset = diskSize.coerceIn(0L, expectedTotalSize)
        if (metaFile.exists()) {
            val metaJson = runCatching { org.json.JSONObject(metaFile.readText()) }.getOrNull()
            val recordedDurable = metaJson?.optLong("durableBytes", -1L) ?: -1L
            if (recordedDurable in 0L until durableOffset) {
                java.io.RandomAccessFile(partFile, "rw").use { raf ->
                    raf.setLength(recordedDurable)
                    raf.fd.sync()
                }
                durableOffset = recordedDurable
            }
        } else if (diskSize > expectedTotalSize) {
            java.io.RandomAccessFile(partFile, "rw").use { raf ->
                raf.setLength(expectedTotalSize)
                raf.fd.sync()
            }
            durableOffset = expectedTotalSize
        }

        val prefixSha = if (durableOffset > 0L) {
            com.bunty.clipsync.cloud.CloudTransferCrypto.computeFileSha256(partFile, 0L, durableOffset)
        } else null

        val fileName = metaFile.takeIf { it.exists() }
            ?.let { runCatching { org.json.JSONObject(it.readText()).optString("fileName") }.getOrNull() }
            .orEmpty().ifEmpty { "File" }
        saveStageMeta(metaFile, fileName, expectedTotalSize, durableOffset, prefixSha)

        return com.bunty.clipsync.cloud.DurableReceiveCheckpoint(
            durableOffset = durableOffset,
            prefixSha256 = prefixSha,
            alreadyCompleted = false
        )
    }

    fun preparePartFileForCloudAppend(
        context: Context,
        transferId: String,
        expectedBaseOffset: Long,
        isFolder: Boolean = false
    ): File {
        pauseActiveTransfer(transferId)
        val key = safeKey(transferId)
        val dir = if (isFolder) getFolderStagingDir(context) else getStagingDir(context)
        val partFile = File(dir, "$key.part")
        if (!partFile.exists()) {
            require(expectedBaseOffset == 0L) { "Missing partial file for offset $expectedBaseOffset" }
            partFile.createNewFile()
        }
        java.io.RandomAccessFile(partFile, "rw").use { raf ->
            require(raf.length() >= expectedBaseOffset) {
                "Partial file size ${raf.length()} < baseOffset $expectedBaseOffset"
            }
            if (raf.length() > expectedBaseOffset) {
                raf.setLength(expectedBaseOffset)
                raf.fd.sync()
            }
        }
        return partFile
    }

    fun commitCloudReceivedFile(
        context: Context,
        transferId: String,
        partFile: File,
        fileName: String,
        totalFileSize: Long,
        isFolder: Boolean = false
    ) {
        val key = safeKey(transferId)
        val dir = if (isFolder) getFolderStagingDir(context) else getStagingDir(context)
        val metaFile = File(dir, "$key.meta.json")
        if (isFolder) {
            val customFolderRaw = DeviceManager.getDefaultSaveDirectory(context)
            val customFolderName = DeviceManager.getDefaultSaveDirectoryName(context) ?: "Custom Folder"
            val customUri = customFolderRaw?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val (rootFolderName, extractedCount, savedLabel) = if (
                customUri != null && SafFileWriter.isTreeAccessible(context, customUri)
            ) {
                try {
                    val (root, count) = SafFileWriter.extractZipToTree(context, customUri, partFile, fileName)
                    Triple(root, count, "$customFolderName/$root")
                } catch (e: Exception) {
                    Log.w(TAG, "SAF folder extract failed (${e.message}); falling back to Downloads")
                    val (root, count) = extractFolderZipToDownloads(context, partFile, fileName)
                    Triple(root, count, "Downloads/$root")
                }
            } else {
                val (root, count) = extractFolderZipToDownloads(context, partFile, fileName)
                Triple(root, count, "Downloads/$root")
            }
            val label = if (extractedCount == 1) "1 file" else "$extractedCount files"
            showCompleteNotification(context, "$rootFolderName ($label)", savedLabel, null)
        } else {
            // [SETTINGS INTEGRATION] Respect custom SAF folder when set; fall back to Downloads safely.
            val customFolderRaw = DeviceManager.getDefaultSaveDirectory(context)
            val customFolderName = DeviceManager.getDefaultSaveDirectoryName(context) ?: "Custom Folder"
            val customUri = customFolderRaw?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val (finalUri, savedLabel) = if (customUri != null && SafFileWriter.hasPersistedWritePermission(context, customUri)) {
                try {
                    val safUri = SafFileWriter.writeFileToTree(context, customUri, partFile, fileName)
                    safUri to customFolderName
                } catch (e: Exception) {
                    Log.w(TAG, "SAF write failed (${e.message}); falling back to Downloads")
                    (commitStagedFileToDownloads(context, partFile, fileName)
                        ?: throw java.io.IOException("Could not save received file to Downloads")) to "Downloads"
                }
            } else {
                (commitStagedFileToDownloads(context, partFile, fileName)
                    ?: throw java.io.IOException("Could not save received file to Downloads")) to "Downloads"
            }
            showCompleteNotification(context, fileName, savedLabel, finalUri)
        }
        saveCompletedStageMeta(metaFile, fileName, totalFileSize)
        partFile.delete()
        LocalSyncManager.onIncomingTransferCompleted(context, transferId)
    }

    private fun hasCompletedStage(context: Context, transferId: String, totalSize: Long): Boolean {
        val key = safeKey(transferId)
        val directories = listOf(
            getStagingDir(context),
            getFolderStagingDir(context)
        )
        return directories.any { directory ->
            val meta = File(directory, "$key.meta.json")
            runCatching {
                val json = org.json.JSONObject(meta.readText())
                json.optBoolean("completed") && json.optLong("totalSize") == totalSize
            }.getOrDefault(false)
        }
    }

    private fun writeCommitAck(client: Socket) {
        java.io.DataOutputStream(client.getOutputStream()).use { output ->
            output.writeInt(0x434C5341)
            output.flush()
        }
    }

    private fun commitStagedFileToDownloads(
        context: Context,
        partFile: File,
        fileName: String
    ): Uri? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: return null

            try {
                val output = resolver.openOutputStream(uri)
                    ?: throw java.io.IOException("Could not open Downloads output stream")
                output.use { out ->
                    FileInputStream(partFile).use { inp ->
                        inp.copyTo(out, bufferSize = 256 * 1024)
                    }
                }
                val done = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                if (resolver.update(uri, done, null, null) <= 0) {
                    throw java.io.IOException("Could not finalize Downloads entry")
                }
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            ).apply { mkdirs() }
            val safeName = sanitizePathSegment(fileName, "ClipSync_${System.currentTimeMillis()}")
            val dest = File(dir, safeName).canonicalFile
            if (!dest.path.startsWith(dir.canonicalPath + File.separator)) {
                throw java.io.IOException("Invalid destination filename")
            }
            partFile.copyTo(dest, overwrite = true)
            return Uri.fromFile(dest)
        }
    }

    private fun sanitizePathSegment(raw: String, fallback: String = "_"): String {
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .replace("..", "_")
            .trim()
            .trimEnd('.')
        return cleaned.ifEmpty { fallback }
    }

    /** Deletes abandoned .part / .meta.json files older than 24h. */
    fun cleanupExpiredStagedFiles(context: Context) {
        val now = System.currentTimeMillis()
        listOf(
            getStagingDir(context),
            getFolderStagingDir(context)
        ).forEach { directory ->
            directory.listFiles()?.forEach { file ->
                if (now - file.lastModified() > STAGED_TTL_MS) {
                    file.delete()
                }
            }
        }
    }

    /** Returns a validated byte offset for a previously staged resumable file. */
    fun savedResumeOffset(context: Context, transferId: String?, totalSize: Long): Long {
        if (transferId.isNullOrBlank() || totalSize <= 0) return 0L
        val name = "${safeKey(transferId)}.part"
        val directories = listOf(
            File(getStagingDir(context), name),
            File(getFolderStagingDir(context), name)
        )
        if (hasCompletedStage(context, transferId, totalSize)) return totalSize
        val part = directories.firstOrNull { it.exists() }
        val offset = part?.length() ?: 0L
        return if (offset in 0..totalSize) offset else 0L
    }
    /**
     * Opens a ServerSocket on [port] and starts accepting in the background.
     * Returns true immediately once the port is open (so caller can send the ACK).
     * Returns false if the port could not be bound.
     */
    suspend fun start(
        context: Context,
        port: Int,
        expectedSize: Long,
        expectedFilename: String,
        expectedTransferId: String? = null,
        expectedResumeOffset: Long = 0L
    ): Boolean = withContext(Dispatchers.IO) {
        cleanupExpiredStagedFiles(context)
        val requestKey = "file:$port:$expectedTransferId:$expectedSize:$expectedFilename:$expectedResumeOffset"
        startSession(
            context = context,
            port = port,
            transferId = expectedTransferId,
            requestKey = requestKey,
            expectedSize = expectedSize,
            expectedFilename = expectedFilename,
            expectedResumeOffset = expectedResumeOffset
        )
    }

    /**
     * Like [start], but receives the stream into memory and delivers the decoded UTF-8 text
     * via [onReceived] instead of writing to Downloads.
     * Used for large clipboard text transfers (Mac `text_incoming` signal).
     */
    suspend fun startForText(
        context: Context,
        port: Int,
        expectedSize: Long,
        onReceived: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val transferId = "text:${java.util.UUID.randomUUID()}"
        startSession(
            context = context,
            port = port,
            transferId = transferId,
            requestKey = "text:$port:$expectedSize:$transferId",
            expectedSize = expectedSize,
            expectedFilename = "__clipsync_text__",
            expectedResumeOffset = 0L,
            onTextReceived = onReceived
        )
    }

    internal fun startSession(
        context: Context,
        port: Int,
        transferId: String?,
        requestKey: String,
        expectedSize: Long,
        expectedFilename: String,
        expectedResumeOffset: Long,
        onTextReceived: ((String) -> Unit)? = null,
        isCancelledCheck: (String?) -> Boolean = LocalSyncManager::isTransferCancelled,
        isAwaitingChoiceCheck: (String?) -> Boolean = LocalSyncManager::isTransferAwaitingChoice
    ): Boolean {
        val appContext = context.applicationContext ?: context
        synchronized(sessionLock) {
            if (isCancelledCheck(transferId)) {
                Log.i(TAG, "Ignoring cancelled receiver start transfer=$transferId")
                return false
            }
            if (isAwaitingChoiceCheck(transferId)) {
                Log.i(TAG, "Ignoring receiver start while transfer=$transferId awaits user choice")
                return false
            }
            val current = receiverSession
            if (current != null) {
                val serverHealthy = !current.accepted &&
                    !current.cancelled &&
                    !current.pauseRequested &&
                    current.server?.let { it.isBound && !it.isClosed } == true
                if (serverHealthy && current.port == port) {
                    current.context = appContext
                    current.transferId = transferId
                    current.requestKey = requestKey
                    current.expectedSize = expectedSize
                    current.expectedFilename = expectedFilename
                    current.expectedResumeOffset = expectedResumeOffset
                    current.onTextReceived = onTextReceived
                    current.acceptDeadlineMs = System.currentTimeMillis() + TIMEOUT_MS
                    Log.i(TAG, "Reusing healthy listening TCP receiver on $port transfer=$transferId")
                    return true
                }

                val activelyStreaming = current.accepted &&
                    !current.cancelled &&
                    !current.pauseRequested &&
                    current.client?.isClosed == false
                if (activelyStreaming) {
                    Log.w(
                        TAG,
                        "TCP receiver actively streaming transfer=${current.transferId}; rejecting start for $transferId"
                    )
                    return false
                }

                // Stale, paused, cancelled, or different-port session: close its sockets
                // synchronously inside sessionLock before rebinding so port 8766 is released first.
                current.cancelled = true
                current.server?.runCatching { close() }
                current.server = null
                current.client?.runCatching { close() }
                current.client = null
                receiverSession = null
            }

            var boundServer: ServerSocket? = null
            return try {
                val server = ServerSocket()
                boundServer = server
                server.reuseAddress = true
                server.bind(InetSocketAddress(port))
                server.soTimeout = ACCEPT_POLL_MS
                val session = ReceiverSession(
                    port = port,
                    context = appContext,
                    transferId = transferId,
                    requestKey = requestKey,
                    expectedSize = expectedSize,
                    expectedFilename = expectedFilename,
                    expectedResumeOffset = expectedResumeOffset,
                    onTextReceived = onTextReceived,
                    acceptDeadlineMs = System.currentTimeMillis() + TIMEOUT_MS,
                    server = server
                )
                receiverSession = session
                Log.i(TAG, "TCP receiver listening on $port transfer=$transferId")
                scope.launch {
                    runAcceptLoop(session, server)
                }
                true
            } catch (e: Exception) {
                boundServer?.runCatching { close() }
                Log.e(TAG, "Failed to open TCP server on port $port", e)
                runCatching { FirebaseCrashlytics.getInstance().recordException(e) }
                false
            }
        }
    }

    private suspend fun runAcceptLoop(session: ReceiverSession, server: ServerSocket) {
        try {
            var acceptedClient: Socket? = null
            while (acceptedClient == null) {
                val shouldStop = synchronized(sessionLock) {
                    receiverSession !== session ||
                        session.cancelled ||
                        session.pauseRequested ||
                        server.isClosed ||
                        System.currentTimeMillis() >= session.acceptDeadlineMs
                }
                if (shouldStop) break
                try {
                    acceptedClient = server.accept()
                } catch (_: java.net.SocketTimeoutException) {
                    // Poll deadline/cancellation flags and continue listening if still valid.
                }
            }

            val client = acceptedClient ?: return
            val activeContext: Context
            val activeTransferId: String?
            val activeFilename: String
            val activeSize: Long
            val activeResumeOffset: Long
            val textCallback: ((String) -> Unit)?

            synchronized(sessionLock) {
                if (receiverSession !== session ||
                    session.cancelled ||
                    session.pauseRequested ||
                    LocalSyncManager.isTransferCancelled(session.transferId)
                ) {
                    client.runCatching { close() }
                    server.runCatching { close() }
                    session.server = null
                    return
                }
                session.accepted = true
                session.client = client
                // Close listening socket inside sessionLock immediately once the client is accepted.
                server.runCatching { close() }
                session.server = null
                activeContext = session.context
                activeTransferId = session.transferId
                activeFilename = session.expectedFilename
                activeSize = session.expectedSize
                activeResumeOffset = session.expectedResumeOffset
                textCallback = session.onTextReceived
            }

            if (textCallback != null) {
                receiveTextStream(activeContext, client, activeSize, textCallback, session)
            } else {
                receiveFile(
                    context = activeContext,
                    client = client,
                    expectedFilename = activeFilename,
                    expectedSize = activeSize,
                    expectedTransferId = activeTransferId,
                    expectedResumeOffset = activeResumeOffset,
                    session = session
                )
            }
        } catch (e: Exception) {
            if (!session.cancelled && !session.pauseRequested) {
                Log.w(TAG, "TCP receiver accept error: ${e.message}")
            }
        } finally {
            var clearedActive = false
            synchronized(sessionLock) {
                server.runCatching { close() }
                session.server = null
                session.client?.runCatching { close() }
                session.client = null
                if (receiverSession === session) {
                    receiverSession = null
                    clearedActive = true
                }
            }
            if (clearedActive || receiverSession == null) {
                _isReceiving.value = false
            }
        }
    }

    /**
     * Receives an encrypted-chunk TCP stream (same wire protocol as file transfers) into a
     * ByteArrayOutputStream, then decodes and delivers the result as a UTF-8 String.
     */
    private suspend fun receiveTextStream(
        context: Context,
        client: Socket,
        expectedSize: Long,
        onReceived: (String) -> Unit,
        session: ReceiverSession
    ) = withContext(Dispatchers.IO) {
        try {
            val inp = client.getInputStream()

            // 1. Read 24-byte header (same format as file transfers)
            val header = inp.readFully(24) ?: run {
                Log.e(TAG, "receiveTextStream — failed to read header"); return@withContext
            }
            val magic = header.readUInt32BE(0)
            if (magic != MAGIC) { Log.e(TAG, "receiveTextStream — bad magic: $magic"); return@withContext }
            val totalSize = header.readInt64BE(8)

            // 2. Read filename preamble (sent but ignored for text streams)
            val nameLenBytes = inp.readFully(4) ?: return@withContext
            val nameLen = nameLenBytes.readUInt32BE(0).toInt()
            if (nameLen in 1..2048) inp.readFully(nameLen) // discard sentinel filename

            // 3. Open decryption key
            val hexKey = DeviceManager.getEncryptionKey(context)
            val keyBytes = hexKey?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
            if (keyBytes == null) {
                Log.e(TAG, "receiveTextStream — no encryption key"); return@withContext
            }
            val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")

            var received = 0L
            val buffer = java.io.ByteArrayOutputStream(totalSize.coerceAtMost(10 * 1024 * 1024).toInt())

            while (received < totalSize && !session.cancelled) {
                val chunkLenBytes = inp.readFully(4) ?: break
                val chunkLen = chunkLenBytes.readUInt32BE(0).toInt()
                if (chunkLen <= 0 || chunkLen > 5_000_000) {
                    Log.e(TAG, "receiveTextStream — invalid chunk length: $chunkLen"); break
                }
                val encrypted = inp.readFully(chunkLen) ?: break
                val decrypted = decryptChunk(encrypted, cipher, secretKey) ?: break
                buffer.write(decrypted)
                received += decrypted.size
            }
            client.runCatching { close() }

            if (session.cancelled || received < totalSize) {
                Log.w(TAG, "receiveTextStream — incomplete: $received / $totalSize bytes")
                return@withContext
            }

            val text = buffer.toString(Charsets.UTF_8.name())
            onReceived(text)

        } catch (e: Exception) {
            Log.e(TAG, "receiveTextStream error", e)
            FirebaseCrashlytics.getInstance().recordException(e)
        } finally {
            client.runCatching { close() }
        }
    }


    /**
     * Forcefully cancels the matching file receive transfer, closes its sockets under [sessionLock],
     * and removes any staged partial files for [transferId].
     */
    fun cancel(transferId: String? = null, context: Context? = null) {
        var cancelledActiveSession: ReceiverSession? = null
        synchronized(sessionLock) {
            val current = receiverSession
            if (current != null && (transferId == null || current.transferId == transferId)) {
                current.cancelled = true
                current.server?.runCatching { close() }
                current.server = null
                current.client?.runCatching { close() }
                current.client = null
                receiverSession = null
                cancelledActiveSession = current
            }
        }
        val effectiveContext = context ?: cancelledActiveSession?.context
        val targetId = transferId?.takeIf { it.isNotBlank() } ?: cancelledActiveSession?.transferId
        if (effectiveContext != null && !targetId.isNullOrBlank()) {
            deleteStagedFiles(effectiveContext, targetId)
        }
        if (cancelledActiveSession != null) {
            _isReceiving.value = false
            _receiveProgress.value = 0f
            _receiveSpeedString.value = ""
            NetworkStatusMonitor.clearActiveTransfer()
            effectiveContext?.let { ctx ->
                runCatching {
                    (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTIF_ID)
                }
            }
            Log.i(TAG, "TCP receiver cancelled transfer=${cancelledActiveSession?.transferId}")
        }
    }

    fun deleteStagedFiles(context: Context, transferId: String?) {
        if (transferId.isNullOrBlank()) return
        val key = safeKey(transferId)
        listOf(getStagingDir(context), getFolderStagingDir(context)).forEach { dir ->
            File(dir, "$key.part").delete()
            File(dir, "$key.meta.json").delete()
        }
    }

    internal fun getActiveTransferId(): String? =
        synchronized(sessionLock) {
            receiverSession?.takeIf { !it.cancelled }?.transferId
        }

    fun isTransferActive(transferId: String): Boolean =
        synchronized(sessionLock) {
            receiverSession?.let {
                it.transferId == transferId && !it.cancelled && !it.pauseRequested
            } == true
        }

    internal fun isListeningOnPort(port: Int): Boolean =
        synchronized(sessionLock) {
            receiverSession?.let {
                it.port == port &&
                    !it.accepted &&
                    !it.cancelled &&
                    !it.pauseRequested &&
                    it.server?.isBound == true &&
                    it.server?.isClosed == false
            } == true
        }

    /** Closes the current stream without deleting its staged partial file, scoped to [transferId]. */
    fun pauseActiveTransfer(transferId: String?, userInitiated: Boolean = false) {
        val paused = synchronized(sessionLock) {
            val current = receiverSession ?: return
            if (transferId != null && current.transferId != transferId) return
            current.pauseRequested = true
            if (userInitiated) {
                current.userPaused = true
            }
            current.server?.runCatching { close() }
            current.server = null
            current.client?.runCatching { close() }
            current.client = null
            receiverSession = null
            true
        }
        if (paused) {
            _isReceiving.value = false
            _receiveSpeedString.value = ""
        }
    }

    // ── File receive ─────────────────────────────────────────────────────────

    private suspend fun receiveFile(
        context: Context,
        client: Socket,
        expectedFilename: String,
        expectedSize: Long,
        expectedTransferId: String? = null,
        expectedResumeOffset: Long = 0L,
        session: ReceiverSession
    ) =
        withContext(Dispatchers.IO) {
            session.client = client
            _isReceiving.value = true
            val initialProgress = if (expectedSize > 0L && expectedResumeOffset > 0L) {
                (expectedResumeOffset.toFloat() / expectedSize.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            _receiveProgress.value = initialProgress
            expectedTransferId?.let {
                LocalSyncManager.onIncomingTransferProgress(it, initialProgress)
            }
            var fileName = expectedFilename

            // Track the MediaStore URI so we can delete the partial entry on failure
            var pendingUri: android.net.Uri? = null
            var stagedFolderZip: File? = null
            var stagedFilePart: File? = null
            var stagedMetaFile: File? = null
            var expectedTotalSize = 0L

            try {
                val inp = client.getInputStream()
                client.soTimeout = STALL_TIMEOUT_MS

                // ── 1. Read 24-byte header ────────────────────────────────────
                val header = inp.readFully(24) ?: run {
                    Log.e(TAG, "Failed to read header"); return@withContext
                }
                val magic = header.readUInt32BE(0)
                if (magic != MAGIC) { Log.e(TAG, "Bad magic: $magic"); return@withContext }
                val protocolVersion = header[4].toInt() and 0xFF
                val typeCode = header[5]
                val isFolderPayload = typeCode == 0x05.toByte() || typeCode == 0x06.toByte()
                val isUltraFast = typeCode == 0x04.toByte() || typeCode == 0x06.toByte()
                val totalSize = header.readInt64BE(8)
                val maxAllowedSize = if (typeCode == 0x01.toByte() || typeCode == 0x02.toByte()) {
                    MAX_INLINE_SIZE_BYTES
                } else {
                    MAX_FILE_SIZE_BYTES
                }
                if (totalSize < 0L || totalSize > maxAllowedSize) {
                    Log.e(TAG, "Rejecting transfer with invalid size: $totalSize (type=$typeCode)")
                    return@withContext
                }
                if (expectedSize > 0 && totalSize != expectedSize) {
                    throw java.io.IOException(
                        "Transfer size mismatch: BLE=$expectedSize TCP=$totalSize"
                    )
                }
                expectedTotalSize = totalSize

                // ── 2. Read filename preamble ─────────────────────────────────
                val nameLenBytes = inp.readFully(4) ?: return@withContext
                val nameLen = nameLenBytes.readUInt32BE(0).toInt()
                fileName = if (nameLen in 1..2048) {
                    inp.readFully(nameLen)?.toString(Charsets.UTF_8) ?: expectedFilename
                } else {
                    expectedFilename
                }

                // Reject v1 headers when a transferId is expected so a LAN peer cannot
                // bypass expectedTransferId / expectedResumeOffset verification.
                if (expectedTransferId != null && protocolVersion < 2) {
                    Log.e(TAG, "Rejecting protocol v$protocolVersion header for expected transfer=$expectedTransferId")
                    return@withContext
                }

                // Version 2 adds transfer identity and the receiver-confirmed
                // byte offset after the filename. Version 1 remains readable only
                // for legacy callers with no expectedTransferId.
                var transferId: String? = null
                var resumeOffset = 0L
                if (protocolVersion >= 2) {
                    val idLength = inp.readFully(2)?.readUInt16BE(0) ?: return@withContext
                    if (idLength !in 1..128) {
                        Log.e(TAG, "Invalid resume transfer id length: $idLength")
                        return@withContext
                    }
                    transferId = inp.readFully(idLength)?.toString(Charsets.UTF_8)
                    resumeOffset = inp.readFully(8)?.readInt64BE(0) ?: return@withContext
                    if (transferId.isNullOrBlank() || resumeOffset < 0 || resumeOffset > totalSize ||
                        (expectedTransferId != null && transferId != expectedTransferId) ||
                        (expectedResumeOffset != 0L && resumeOffset != expectedResumeOffset)
                    ) {
                        Log.e(TAG, "Invalid resume header for $fileName")
                        return@withContext
                    }
                }
                if (protocolVersion >= 3 &&
                    !transferId.isNullOrBlank() &&
                    hasCompletedStage(context, transferId, totalSize)
                ) {
                    writeCommitAck(client)
                    _isReceiving.value = false
                    return@withContext
                }

                // ── 3. Open decryption key & authenticate UltraFast plaintext headers ──
                val hexKey = DeviceManager.getEncryptionKey(context)
                val keyBytes = hexKey?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
                if (keyBytes == null || hexKey == null) {
                    Log.e(TAG, "No encryption key — cannot decrypt or authenticate file"); return@withContext
                }
                if (isUltraFast) {
                    if (!DeviceManager.isUltraFastModeEnabled(context)) {
                        Log.e(TAG, "Rejecting UltraFast plaintext header (type=$typeCode): mode is disabled")
                        return@withContext
                    }
                    val providedHmac = inp.readFully(32) ?: run {
                        Log.e(TAG, "Rejecting UltraFast plaintext header: missing HMAC trailer")
                        return@withContext
                    }
                    val expectedHmac = ClipSyncSender.computeUltraFastHeaderHmac(
                        hexKey = hexKey,
                        protocolVersion = protocolVersion,
                        typeCode = typeCode.toInt() and 0xFF,
                        totalSize = totalSize,
                        fileName = fileName,
                        transferId = transferId,
                        resumeOffset = resumeOffset
                    )
                    if (!java.security.MessageDigest.isEqual(providedHmac, expectedHmac)) {
                        Log.e(TAG, "Rejecting UltraFast plaintext header: HMAC verification failed")
                        return@withContext
                    }
                }
                val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")

                // ── 4. Choose destination based on payload type ───────────────────
                val isImagePayload = typeCode == 0x02.toByte()

                val outputStream: java.io.OutputStream
                val resolver = context.contentResolver
                var stagedImageFile: File? = null

                if (isImagePayload) {
                    // Images go to a private cache file — NOT MediaStore/Downloads.
                    // ClipboardGhostActivity will read this file and place it directly
                    // on the clipboard once the transfer completes.
                    val stageDir = File(context.cacheDir, "clipboard_images").apply { mkdirs() }
                    stagedImageFile = File(stageDir, "received_image_${System.currentTimeMillis()}.jpg")
                    outputStream = FileOutputStream(stagedImageFile)
                } else if (isFolderPayload) {
                    // Folder archive (type 0x05/0x06): stage ZIP in private cache, then extract
                    // the full directory hierarchy into Downloads/<folderName>/.
                    val stageDir = getFolderStagingDir(context)
                    val key = transferId?.let(::safeKey) ?: safeKey(fileName)
                    stagedFolderZip = File(stageDir, "$key.part")
                    stagedMetaFile = File(stageDir, "$key.meta.json")
                    if (resumeOffset > 0) {
                        if (!stagedFolderZip!!.exists() || stagedFolderZip!!.length() != resumeOffset) {
                            throw java.io.IOException("Folder resume offset does not match staged archive")
                        }
                        outputStream = FileOutputStream(stagedFolderZip!!, true)
                    } else {
                        outputStream = FileOutputStream(stagedFolderZip!!)
                    }
                } else {
                    val dir = getStagingDir(context)
                    val key = transferId?.let(::safeKey) ?: safeKey(fileName)
                    stagedFilePart = File(dir, "$key.part")
                    stagedMetaFile = File(dir, "$key.meta.json")
                    if (resumeOffset > 0) {
                        if (!stagedFilePart!!.exists() || stagedFilePart!!.length() != resumeOffset) {
                            Log.e(TAG, "Resume offset does not match staged file for $fileName")
                            return@withContext
                        }
                        outputStream = FileOutputStream(stagedFilePart!!, true)
                    } else {
                        outputStream = FileOutputStream(stagedFilePart!!)
                    }
                }

                showProgressNotification(context, fileName, 0, totalSize, expectedTransferId)

                // ── 5. Stream chunks directly to the destination ──────────────
                var received = resumeOffset
                var lastUpdate = System.currentTimeMillis()
                var lastNotifTime = 0L
                var lastBytes = resumeOffset
                val activeId = transferId ?: expectedTransferId
                if (activeId != null) {
                    val resumeProgress = if (totalSize > 0) (received.toFloat() / totalSize.toFloat()).coerceIn(0f, 1f) else 0f
                    _receiveProgress.value = resumeProgress
                    LocalSyncManager.onIncomingTransferProgress(activeId, resumeProgress)
                }

                outputStream.use { out ->
                    if (isUltraFast) {
                        // UltraFast mode: Mac sends raw bytes with no chunk-length prefix
                        // and no AES-GCM encryption envelope — read directly into file.
                        val buf = ByteArray(1024 * 1024)
                        while (received < totalSize && !session.cancelled && !session.pauseRequested) {
                            val toRead = minOf(buf.size.toLong(), totalSize - received).toInt()
                            val n = inp.read(buf, 0, toRead)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            received += n

                            val now = System.currentTimeMillis()
                            val dt = (now - lastUpdate) / 1000.0
                            if (dt >= 0.2) {
                                val progress = if (totalSize > 0) received.toDouble() / totalSize else 1.0
                                _receiveProgress.value = progress.toFloat()
                                LocalSyncManager.onIncomingTransferProgress(activeId, progress.toFloat())
                                val db = received - lastBytes
                                NetworkStatusMonitor.recordTransferActivity(NetworkStatusMonitor.ActiveTransport.LAN, db)
                                val speedMBs = (db / (1024.0 * 1024.0)) / dt
                                _receiveSpeedString.value = String.format(java.util.Locale.US, "%.1f MB/s", speedMBs)
                                if (now - lastNotifTime >= 1000) {
                                    showProgressNotification(context, fileName, (progress * 100).toInt(), totalSize, expectedTransferId)
                                    lastNotifTime = now
                                }
                                lastUpdate = now
                                lastBytes = received
                            }
                        }
                    } else {
                        // Standard encrypted mode: [chunkLen(4) + nonce(12) + ciphertext + GCM_tag(16)]
                        while (received < totalSize && !session.cancelled && !session.pauseRequested) {
                            val chunkLenBytes = inp.readFully(4) ?: break
                            val chunkLen = chunkLenBytes.readUInt32BE(0).toInt()
                            if (chunkLen <= 0 || chunkLen > 5_000_000) {
                                Log.e(TAG, "Invalid chunk length: $chunkLen"); break
                            }

                            val encrypted = inp.readFully(chunkLen) ?: break
                            val decrypted = decryptChunk(encrypted, cipher, secretKey) ?: break
                            if (received + decrypted.size > totalSize) {
                                throw java.io.IOException("Received more data than declared size")
                            }
                            out.write(decrypted)
                            received += decrypted.size

                            val now = System.currentTimeMillis()
                            val dt = (now - lastUpdate) / 1000.0
                            if (dt >= 0.2) {
                                val progress = if (totalSize > 0) received.toDouble() / totalSize else 1.0
                                _receiveProgress.value = progress.toFloat()
                                LocalSyncManager.onIncomingTransferProgress(activeId, progress.toFloat())
                                val db = received - lastBytes
                                NetworkStatusMonitor.recordTransferActivity(NetworkStatusMonitor.ActiveTransport.LAN, db)
                                val speedMBs = (db / (1024.0 * 1024.0)) / dt
                                _receiveSpeedString.value = String.format(java.util.Locale.US, "%.1f MB/s", speedMBs)
                                if (now - lastNotifTime >= 1000) {
                                    showProgressNotification(context, fileName, (progress * 100).toInt(), totalSize, expectedTransferId)
                                    lastNotifTime = now
                                }
                                lastUpdate = now
                                lastBytes = received
                            }
                        }
                    }
                    out.flush()
                    out.fd.sync()
                }
                
                // ── 6. Handle cancellation / incomplete transfer ──────────────
                if (session.cancelled || LocalSyncManager.isTransferCancelled(expectedTransferId)) {
                    client.runCatching { close() }
                    _isReceiving.value = false
                    Log.w(TAG, "Transfer was cancelled midway")
                    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTIF_ID)
                    deletePendingEntry(context, pendingUri)
                    stagedFilePart?.delete()
                    stagedMetaFile?.delete()
                    stagedFolderZip?.delete()
                    return@withContext
                }

                // Final guaranteed progress update once all bytes actually arrived
                if (received >= totalSize) {
                    _receiveProgress.value = 1f
                    _receiveSpeedString.value = ""
                    showProgressNotification(context, fileName, 100, totalSize, expectedTransferId)
                }

                if (received < totalSize) {
                    client.runCatching { close() }
                    _isReceiving.value = false
                    Log.w(TAG, "Paused at $received / $totalSize bytes (userPaused=${session.userPaused})")
                    val partialFile = stagedFilePart ?: stagedFolderZip
                    if (stagedMetaFile != null && partialFile != null) {
                        saveStageMeta(stagedMetaFile!!, fileName, totalSize, partialFile.length())
                    }
                    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTIF_ID)
                    if (session.userPaused || session.pauseRequested) {
                        return@withContext
                    }
                    // Brief grace window so concurrent BLE user_pause / transfer_cancel arrives before
                    // we classify an unexpected TCP EOF as a transient network drop.
                    kotlinx.coroutines.delay(350L)
                    if (session.cancelled || LocalSyncManager.isTransferCancelled(expectedTransferId)) {
                        stagedImageFile?.delete()
                        stagedFilePart?.delete()
                        stagedFolderZip?.delete()
                        stagedMetaFile?.delete()
                        return@withContext
                    }
                    if (session.userPaused || LocalSyncManager.isTransferUserPaused(expectedTransferId)) {
                        return@withContext
                    }
                    showFailedNotification(
                        context,
                        fileName,
                        "Paused (${if (totalSize > 0) (received * 100 / totalSize).toInt() else 0}%) — connection dropped"
                    )
                    LocalSyncManager.handleIncomingTransferInterrupted(
                        context = context,
                        fileName = fileName,
                        progress = if (totalSize > 0) received.toFloat() / totalSize else 0f,
                        transferId = expectedTransferId,
                        isStall = false
                    )
                    return@withContext
                }

                // ── 7. Finalize ─────────────────────────────────────────────────
                if (session.cancelled || LocalSyncManager.isTransferCancelled(expectedTransferId)) {
                    stagedImageFile?.delete()
                    stagedFilePart?.delete()
                    stagedFolderZip?.delete()
                    stagedMetaFile?.delete()
                    return@withContext
                }
                if (isImagePayload) {
                    stagedImageFile?.let { file ->
                        ClipboardGhostActivity.copyImageFileToClipboard(context, file.absolutePath)
                    }
                    // No Downloads notification for images — they're not going to Downloads at all now
                } else if (isFolderPayload) {
                    val zipFile = stagedFolderZip
                    if (zipFile != null && zipFile.exists()) {
                        try {
                            val customFolderRaw = DeviceManager.getDefaultSaveDirectory(context)
                            val customFolderName = DeviceManager.getDefaultSaveDirectoryName(context) ?: "Custom Folder"
                            val customUri = customFolderRaw?.let { runCatching { Uri.parse(it) }.getOrNull() }
                            val (rootFolderName, extractedCount, savedLabel) = if (
                                customUri != null && SafFileWriter.isTreeAccessible(context, customUri)
                            ) {
                                try {
                                    val (root, count) = SafFileWriter.extractZipToTree(context, customUri, zipFile, fileName)
                                    Triple(root, count, "$customFolderName/$root")
                                } catch (e: Exception) {
                                    Log.w(TAG, "SAF folder extract failed (${e.message}); falling back to Downloads")
                                    val (root, count) = extractFolderZipToDownloads(context, zipFile, fileName)
                                    Triple(root, count, "Downloads/$root")
                                }
                            } else {
                                val (root, count) = extractFolderZipToDownloads(context, zipFile, fileName)
                                Triple(root, count, "Downloads/$root")
                            }
                            val label = if (extractedCount == 1) "1 file" else "$extractedCount files"
                            showCompleteNotification(
                                context,
                                "$rootFolderName ($label)",
                                savedLabel,
                                null
                            )
                            if (stagedMetaFile != null) {
                                saveCompletedStageMeta(stagedMetaFile!!, fileName, totalSize)
                            }
                        } finally {
                            zipFile.delete()
                        }
                    } else {
                        throw java.io.IOException("Folder archive missing")
                    }
                } else if (stagedFilePart != null && stagedFilePart!!.exists()) {
                    // [SETTINGS INTEGRATION] Respect custom SAF folder when set; fall back to Downloads safely.
                    val customFolderRaw = DeviceManager.getDefaultSaveDirectory(context)
                    val customFolderName = DeviceManager.getDefaultSaveDirectoryName(context) ?: "Custom Folder"
                    val customUri = customFolderRaw?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    val (finalUri, savedLabel) = if (customUri != null && SafFileWriter.hasPersistedWritePermission(context, customUri)) {
                        try {
                            val safUri = SafFileWriter.writeFileToTree(context, customUri, stagedFilePart!!, fileName)
                            safUri to customFolderName
                        } catch (e: Exception) {
                            Log.w(TAG, "SAF write failed (${e.message}); falling back to Downloads")
                            (commitStagedFileToDownloads(context, stagedFilePart!!, fileName)
                                ?: throw java.io.IOException("Could not save received file to Downloads")) to "Downloads"
                        }
                    } else {
                        (commitStagedFileToDownloads(context, stagedFilePart!!, fileName)
                            ?: throw java.io.IOException("Could not save received file to Downloads")) to "Downloads"
                    }
                    if (stagedMetaFile != null) {
                        saveCompletedStageMeta(stagedMetaFile!!, fileName, totalSize)
                    }
                    stagedFilePart?.delete()
                    showCompleteNotification(context, fileName, savedLabel, finalUri)
                }

                if (protocolVersion >= 3 &&
                    (typeCode == 0x03.toByte() || typeCode == 0x04.toByte() ||
                        typeCode == 0x05.toByte() || typeCode == 0x06.toByte())
                ) {
                    writeCommitAck(client)
                }
                LocalSyncManager.onIncomingTransferCompleted(context, expectedTransferId)
                client.close()
                _isReceiving.value = false

            } catch (e: Exception) {
                val isCancelled = session.cancelled || LocalSyncManager.isTransferCancelled(expectedTransferId)
                if (!isCancelled && !session.pauseRequested) {
                    Log.e(TAG, "receiveFile error", e)
                    runCatching { FirebaseCrashlytics.getInstance().recordException(e) }
                }
                client.runCatching { close() }
                _isReceiving.value = false
                deletePendingEntry(context, pendingUri)
                val partialFile = stagedFilePart ?: stagedFolderZip
                val partialBytes = partialFile?.takeIf { it.exists() }?.length() ?: 0L
                if (isCancelled) {
                    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTIF_ID)
                    stagedFilePart?.delete()
                    stagedMetaFile?.delete()
                    stagedFolderZip?.delete()
                } else if (stagedMetaFile != null && partialFile != null && partialFile.exists()) {
                    if (partialBytes > 0) {
                        saveStageMeta(stagedMetaFile!!, fileName, expectedTotalSize, partialBytes)
                    }
                }
                val reason = if (isCancelled) "Cancelled" else "Paused — connection dropped"
                if (session.userPaused || session.pauseRequested) {
                    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTIF_ID)
                    return@withContext
                }
                if (!isCancelled) showFailedNotification(context, fileName, reason)
                if (!isCancelled) {
                    val isStall = e is java.net.SocketTimeoutException ||
                        e.message?.contains("stall", ignoreCase = true) == true ||
                        e.message?.contains("timed out", ignoreCase = true) == true
                    LocalSyncManager.handleIncomingTransferInterrupted(
                        context = context,
                        fileName = fileName,
                        progress = if (expectedTotalSize > 0) partialBytes.toFloat() / expectedTotalSize else 0f,
                        transferId = expectedTransferId,
                        isStall = isStall
                    )
                }
            } finally {
                // Resets ONCE -> OFF while preserving ALWAYS_ON and updates shared settings snapshot.
                AndroidSharedSettingsCoordinator.consumeUltraFastModeIfOnce(context)
            }
        }

    /**
     * Safely extracts a received folder ZIP archive into `Downloads/<originalFolderName>/...`
     * while preserving nested directory structure and rejecting Zip-Slip path traversal entries.
     */
    private fun extractFolderZipToDownloads(
        context: Context,
        zipFile: File,
        originalFolderName: String
    ): Pair<String, Int> {
        val safeRoot = sanitizePathSegment(
            originalFolderName.substringBeforeLast(".zip", originalFolderName),
            "ClipSync_Folder_${System.currentTimeMillis()}"
        )

        val resolver = context.contentResolver
        var extractedFiles = 0
        var totalExtractedBytes = 0L
        val buffer = ByteArray(64 * 1024)

        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val rawName = entry.name.replace("\\", "/")
                if (!entry.isDirectory && rawName.isNotBlank()) {
                    val segments = rawName.split("/").filter { it.isNotEmpty() }
                    val isMetadata = segments.any { it == "__MACOSX" || it == ".DS_Store" || it.startsWith("._") }
                    val isTraversal = rawName.startsWith("/") || segments.any { it == ".." || it == "." }

                    if (!isMetadata && !isTraversal && segments.isNotEmpty()) {
                        if (extractedFiles >= MAX_ZIP_ENTRIES) {
                            throw java.io.IOException("Folder archive exceeds maximum entry count ($MAX_ZIP_ENTRIES).")
                        }
                        // Strip leading root folder segment if NSFileCoordinator wrapped contents in <safeRoot>/
                        val relativeSegments = if (segments.size > 1 && segments.first() == safeRoot) {
                            segments.drop(1)
                        } else {
                            segments
                        }
                        val entryFileName = sanitizePathSegment(relativeSegments.last(), "file")
                        val subDirs = relativeSegments.dropLast(1).map { sanitizePathSegment(it, "dir") }

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val relPath = buildString {
                                append(Environment.DIRECTORY_DOWNLOADS)
                                append("/")
                                append(safeRoot)
                                for (dir in subDirs) {
                                    append("/")
                                    append(dir)
                                }
                            }
                            val values = ContentValues().apply {
                                put(MediaStore.Downloads.DISPLAY_NAME, entryFileName)
                                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                                put(MediaStore.Downloads.IS_PENDING, 1)
                            }
                            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            if (uri != null) {
                                try {
                                    resolver.openOutputStream(uri)?.use { out ->
                                        var read = zis.read(buffer)
                                        while (read > 0) {
                                            totalExtractedBytes += read
                                            if (totalExtractedBytes > MAX_ZIP_TOTAL_BYTES) {
                                                throw java.io.IOException("Folder archive exceeds maximum extracted size (10 GiB).")
                                            }
                                            out.write(buffer, 0, read)
                                            read = zis.read(buffer)
                                        }
                                    }
                                    val doneValues = ContentValues().apply {
                                        put(MediaStore.Downloads.IS_PENDING, 0)
                                    }
                                    resolver.update(uri, doneValues, null, null)
                                    extractedFiles++
                                } catch (e: java.io.IOException) {
                                    deletePendingEntry(context, uri)
                                    if (e.message?.contains("maximum extracted size") == true) throw e
                                    Log.w(TAG, "Failed extracting $rawName: ${e.message}")
                                } catch (e: Exception) {
                                    Log.w(TAG, "Failed extracting $rawName: ${e.message}")
                                    deletePendingEntry(context, uri)
                                }
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            val downloadsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                            val targetBase = File(downloadsRoot, safeRoot).canonicalFile
                            val safeRelativePath = (subDirs + entryFileName).joinToString("/")
                            val targetFile = File(targetBase, safeRelativePath).canonicalFile
                            if (targetFile.path.startsWith(targetBase.path + File.separator)) {
                                targetFile.parentFile?.mkdirs()
                                try {
                                    FileOutputStream(targetFile).use { out ->
                                        var read = zis.read(buffer)
                                        while (read > 0) {
                                            totalExtractedBytes += read
                                            if (totalExtractedBytes > MAX_ZIP_TOTAL_BYTES) {
                                                throw java.io.IOException("Folder archive exceeds maximum extracted size (10 GiB).")
                                            }
                                            out.write(buffer, 0, read)
                                            read = zis.read(buffer)
                                        }
                                    }
                                    extractedFiles++
                                } catch (e: java.io.IOException) {
                                    targetFile.delete()
                                    throw e
                                }
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        return Pair(safeRoot, extractedFiles)
    }

    /** Deletes a partial MediaStore entry if something went wrong mid-transfer. */
    private fun deletePendingEntry(context: Context, uri: android.net.Uri?) {
        if (uri == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.delete(uri, null, null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete pending entry: ${e.message}")
        }
    }


    // ── AES-GCM decryption ────────────────────────────────────────────────────

    private fun decryptChunk(data: ByteArray, cipher: Cipher, key: SecretKeySpec): ByteArray? {
        return try {
            if (data.size <= 12) return null
            val spec = javax.crypto.spec.GCMParameterSpec(128, data, 0, 12)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.doFinal(data, 12, data.size - 12)
        } catch (e: Exception) {
            Log.e(TAG, "Chunk decryption failed", e)
            null
        }
    }

    // ── Notifications ─────────────────────────────────────────────────────────

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(NOTIF_CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(NOTIF_CHANNEL, "File Transfers", NotificationManager.IMPORTANCE_LOW)
                        .apply { description = "ClipSync file transfer progress" }
                )
            }
        }
    }

    private fun showProgressNotification(
        context: Context,
        filename: String,
        percent: Int,
        totalBytes: Long,
        transferId: String?
    ) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val sizeMb = String.format("%.1f MB", totalBytes / 1_048_576.0)
        
        val cancelIntent = android.content.Intent(context, CancelTransferReceiver::class.java).apply {
            action = CancelTransferReceiver.ACTION_CANCEL_RECEIVE
            putExtra(LocalSyncManager.EXTRA_TRANSFER_ID, transferId)
            putExtra(LocalSyncManager.EXTRA_TRANSFER_DIRECTION, "receive")
        }
        val cancelPendingIntent = android.app.PendingIntent.getBroadcast(
            context, transferId?.hashCode() ?: 0, cancelIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Receiving from Mac")
            .setContentText("$filename — $percent% of $sizeMb")
            .setProgress(100, percent, percent == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPendingIntent)
            .build()
        nm.notify(NOTIF_ID, notif)
    }

    private fun showCompleteNotification(context: Context, filename: String, destLabel: String, uri: Uri?) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("File received")
            .setContentText("$filename saved to $destLabel")
            .setAutoCancel(true)

        if (uri != null) {
            val viewIntent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, context.contentResolver.getType(uri) ?: "*/*")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntent = android.app.PendingIntent.getActivity(
                context, 0, viewIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            builder.setContentIntent(pendingIntent)
        }

        val notif = builder.build()
        nm.cancel(NOTIF_ID)
        nm.notify(NOTIF_ID + 1, notif)
    }

    private fun showFailedNotification(context: Context, filename: String, reason: String) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Transfer Failed")
            .setContentText("$filename: $reason")
            .setAutoCancel(true)
            .build()
        nm.cancel(NOTIF_ID)
        nm.notify(NOTIF_ID + 1, notif)
    }

    /**
     * Copies [srcFile] into the system public Downloads folder.
     * Kept for legacy/pre-Q fallback paths only.
     */
    private fun saveToPublicDownloads(context: Context, srcFile: File, fileName: String): Uri? {
        return try {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            downloadsDir.mkdirs()
            val destFile = File(downloadsDir, fileName)
            srcFile.copyTo(destFile, overwrite = true)
            Uri.fromFile(destFile)
        } catch (e: Exception) {
            Log.e(TAG, "saveToPublicDownloads failed", e)
            null
        }
    }
}

// ── Stream / Data helpers ─────────────────────────────────────────────────────

private fun java.io.InputStream.readFully(length: Int): ByteArray? {
    val buf = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val read = read(buf, offset, length - offset)
        if (read < 0) return null
        offset += read
    }
    return buf
}

private fun ByteArray.readUInt32BE(offset: Int): Long {
    return ((this[offset].toLong() and 0xFF) shl 24) or
           ((this[offset + 1].toLong() and 0xFF) shl 16) or
           ((this[offset + 2].toLong() and 0xFF) shl 8) or
           (this[offset + 3].toLong() and 0xFF)
}

private fun ByteArray.readUInt16BE(offset: Int): Int {
    return ((this[offset].toInt() and 0xFF) shl 8) or (this[offset + 1].toInt() and 0xFF)
}

private fun ByteArray.readInt64BE(offset: Int): Long {
    var result = 0L
    for (i in 0..7) result = (result shl 8) or (this[offset + i].toLong() and 0xFF)
    return result
}
