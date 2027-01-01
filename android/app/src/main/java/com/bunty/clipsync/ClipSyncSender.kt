package com.bunty.clipsync

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel

/**
 * Raw TCP sender for the local Wi-Fi sync path.
 *
 * Frame layout: 24-byte header (`"CLSY"` magic, version, type, reserved, totalSize,
 * chunkSize) + UTF-8 file name (length-prefixed), optional transferId/resumeOffset
 * (v2/v3), then `[4-byte length][AES-256-GCM chunk]` blocks (or raw bytes for `TYPE_FILE_FAST`).
 */
object ClipSyncSender {

    private const val TAG         = "LocalSync"
    private const val MAGIC       = 0x434C5359.toInt()   // "CLSY"
    private const val COMMIT_ACK_MAGIC = 0x434C5341      // "CLSA"
    private const val VERSION     = 0x01.toByte()
    private const val TYPE_TEXT   = 0x01.toByte()
    private const val TYPE_IMAGE  = 0x02.toByte()
    private const val TYPE_FILE   = 0x03.toByte()
    private const val TYPE_FILE_FAST = 0x04.toByte()
    private const val CHUNK_SIZE  = 1_048_576                // 1 MB
    private val socketLock = Any()
    @Volatile private var activeFileSocket: Socket? = null
    @Volatile private var activeFileChannel: SocketChannel? = null
    @Volatile private var activeFileTransferId: String? = null

    /**
     * A socket write has no useful read timeout. Closing the active file socket
     * is the deterministic way to release a writer blocked after its peer leaves
     * the hotspot, so the saved transfer can be retried on the next route.
     * When [transferId] is non-null, only closes the socket if it belongs to [transferId].
     */
    fun cancelActiveFileTransfer(transferId: String? = null) {
        val (socketToClose, channelToClose) = synchronized(socketLock) {
            if (transferId != null && activeFileTransferId != transferId) {
                return
            }
            val currentSock = activeFileSocket
            val currentChan = activeFileChannel
            activeFileSocket = null
            activeFileChannel = null
            activeFileTransferId = null
            currentSock to currentChan
        }
        socketToClose?.runCatching { close() }
        channelToClose?.runCatching { close() }
    }

    suspend fun sendText(
        ip: String,
        port:      Int,
        text:      String,
        hexKey:    String,
        connectMs: Int = 3_000
    ) = withContext(Dispatchers.IO) {
        val payload = AesGcmCipher.encrypt(text, hexKey)
        sendEncryptedPayload(ip, port, payload, TYPE_TEXT, connectMs)
    }

    suspend fun sendQueueBatch(ip: String, port: Int, json: String, hexKey: String) =
        withContext(Dispatchers.IO) {
            val payload = AesGcmCipher.encrypt(json, hexKey)
            sendEncryptedPayload(ip, port, payload, 0x07.toByte(), 3_000)
        }

    suspend fun sendImage(
        ip: String,
        port:      Int,
        imageBytes: ByteArray,
        hexKey:    String,
        connectMs: Int = 3_000
    ) = withContext(Dispatchers.IO) {
        val payload = AesGcmCipher.encrypt(imageBytes, hexKey)
        sendEncryptedPayload(ip, port, payload, TYPE_IMAGE, connectMs)
    }

    suspend fun sendFileStream(
        ip: String,
        port:       Int,
        fileName:   String,
        fileSize:   Long,
        inputStreamProvider: () -> java.io.InputStream,
        hexKey:     String,
        transferId: String? = null,
        resumeOffset: Long = 0L,
        requireCommitAck: Boolean = false,
        connectMs:  Int = 3_000,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        Socket().use { socket ->
            try {
                if (LocalSyncManager.isTransferCancelled(transferId)) {
                    throw java.util.concurrent.CancellationException("Transfer $transferId already cancelled")
                }
                synchronized(socketLock) {
                    if (LocalSyncManager.isTransferCancelled(transferId)) {
                        throw java.util.concurrent.CancellationException("Transfer $transferId already cancelled")
                    }
                    activeFileSocket = socket
                    activeFileTransferId = transferId
                }
                socket.tcpNoDelay = true // Disable Nagle's algorithm
                socket.sendBufferSize = 2 * 1024 * 1024
                socket.receiveBufferSize = 2 * 1024 * 1024
                socket.connect(InetSocketAddress(ip, port), connectMs)
                socket.soTimeout = 30_000

                val out = java.io.BufferedOutputStream(socket.getOutputStream(), 1024 * 1024)

                // ── Header ────────────────────────────────────────────────────
                writeHeader(
                    out, TYPE_FILE, fileSize, CHUNK_SIZE.toLong(), fileName,
                    transferId, resumeOffset, requireCommitAck
                )

                // ── Chunked streaming ─────────────────────────────────────────
                val buffer = ByteArray(CHUNK_SIZE)
                inputStreamProvider().use { fis ->
                    if (resumeOffset > 0) {
                        var remaining = resumeOffset
                        while (remaining > 0) {
                            val skipped = fis.skip(remaining)
                            if (skipped > 0) {
                                remaining -= skipped
                            } else {
                                val discard = fis.read(
                                    buffer,
                                    0,
                                    minOf(buffer.size.toLong(), remaining).toInt()
                                )
                                if (discard < 0) {
                                    throw java.io.EOFException("Source ended before resume offset")
                                }
                                remaining -= discard
                            }
                        }
                    }
                    var totalSent  = resumeOffset
                    var bytesRead: Int = 0
                    var lastUpdate = System.currentTimeMillis()
                    var bytesSinceUpdate = 0L

                    while (isActive && fis.read(buffer).also { bytesRead = it } != -1) {
                        if (LocalSyncManager.isTransferCancelled(transferId)) {
                            throw java.util.concurrent.CancellationException("Transfer $transferId cancelled mid-stream")
                        }
                        val plain          = if (bytesRead == CHUNK_SIZE) buffer else buffer.copyOf(bytesRead)
                        val encryptedChunk = AesGcmCipher.encrypt(plain, hexKey)

                        // 4-byte chunk length prefix so Mac knows how many bytes to read
                        val chunkLen = ByteBuffer.allocate(4).putInt(encryptedChunk.size).array()
                        out.write(chunkLen)
                        out.write(encryptedChunk)

                        totalSent += bytesRead
                        bytesSinceUpdate += bytesRead
                        
                        val now = System.currentTimeMillis()
                        val diff = now - lastUpdate
                        if (diff > 500) {
                            val speedMbps = (bytesSinceUpdate * 1000L / diff) / (1024.0 * 1024.0)
                            val speedStr = String.format("%.1f MB/s", speedMbps)
                            val progress = if (fileSize > 0L) (totalSent.toFloat() / fileSize.toFloat()).coerceIn(0f, 1f) else 1f
                            onProgress(progress, speedStr)
                            lastUpdate = now
                            bytesSinceUpdate = 0
                        }
                    }
                    if (totalSent != fileSize) {
                        throw java.io.InterruptedIOException(
                            "File stream ended at $totalSent of $fileSize bytes"
                        )
                    }
                    onProgress(1f, "0 MB/s")

                    out.flush()
                    if (requireCommitAck) {
                        val ack = java.io.DataInputStream(socket.getInputStream()).readInt()
                        if (ack != COMMIT_ACK_MAGIC) {
                            throw java.io.IOException("Receiver did not confirm the committed file")
                        }
                    }
                }
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (LocalSyncManager.isTransferCancelled(transferId)) {
                    throw java.util.concurrent.CancellationException("Transfer $transferId cancelled")
                }
                Log.e(TAG, "Error streaming file: ${e.message}")
                throw e
            } finally {
                synchronized(socketLock) {
                    if (activeFileSocket === socket) {
                        activeFileSocket = null
                        activeFileTransferId = null
                    }
                }
            }
        }

    }

    /**
     * Streams [file] directly from disk to [ip]:[port] using kernel zero-copy (FileChannel.transferTo).
     * Bypasses userspace memory and AES encryption completely for ultra-fast transfer speeds.
     */
    fun computeUltraFastHeaderHmac(
        hexKey: String,
        protocolVersion: Int,
        typeCode: Int,
        totalSize: Long,
        fileName: String,
        transferId: String?,
        resumeOffset: Long
    ): ByteArray {
        val keyBytes = hexKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(keyBytes, "HmacSHA256"))
        val canonical = "CLSY-UF-AUTH-V1\n$protocolVersion\n$typeCode\n$totalSize\n$fileName\n${transferId.orEmpty()}\n$resumeOffset"
        return mac.doFinal(canonical.toByteArray(Charsets.UTF_8))
    }

    suspend fun sendZeroCopyFileStream(
        ip: String,
        port:       Int,
        fileName:   String,
        fileSize:   Long,
        fd:         java.io.FileDescriptor,
        hexKey:     String,
        transferId: String? = null,
        resumeOffset: Long = 0L,
        requireCommitAck: Boolean = false,
        connectMs:  Int = 3_000,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        
        SocketChannel.open().use { socketChannel ->
            try {
                if (LocalSyncManager.isTransferCancelled(transferId)) {
                    throw java.util.concurrent.CancellationException("Transfer $transferId already cancelled")
                }
                synchronized(socketLock) {
                    if (LocalSyncManager.isTransferCancelled(transferId)) {
                        throw java.util.concurrent.CancellationException("Transfer $transferId already cancelled")
                    }
                    activeFileChannel = socketChannel
                    activeFileSocket = socketChannel.socket()
                    activeFileTransferId = transferId
                }
                socketChannel.socket().apply {
                    tcpNoDelay = true
                    sendBufferSize = 4 * 1024 * 1024 // 4MB send buffer
                    receiveBufferSize = 4 * 1024 * 1024
                    soTimeout = 30_000
                }
                socketChannel.socket().connect(InetSocketAddress(ip, port), connectMs)
                
                val out = java.io.BufferedOutputStream(socketChannel.socket().getOutputStream(), 8192)
                val protocolVersion = when {
                    transferId == null -> VERSION.toInt() and 0xFF
                    requireCommitAck -> 3
                    else -> 2
                }
                writeHeader(out, TYPE_FILE_FAST, fileSize, fileSize, fileName, transferId, resumeOffset, requireCommitAck)
                out.write(
                    computeUltraFastHeaderHmac(
                        hexKey = hexKey,
                        protocolVersion = protocolVersion,
                        typeCode = TYPE_FILE_FAST.toInt() and 0xFF,
                        totalSize = fileSize,
                        fileName = fileName,
                        transferId = transferId,
                        resumeOffset = resumeOffset
                    )
                )
                out.flush() // flush header + HMAC before transferTo takes over the raw socket

                FileInputStream(fd).channel.use { fileChannel ->
                    var position = resumeOffset
                    var lastUpdate = System.currentTimeMillis()
                    var bytesSinceUpdate = 0L

                    while (position < fileSize && isActive && !LocalSyncManager.isTransferCancelled(transferId)) {
                        val count = Math.min(4L * 1024 * 1024, fileSize - position) // Transfer in 4MB chunks
                        val transferred = fileChannel.transferTo(position, count, socketChannel)
                        if (transferred <= 0) {
                            break
                        }
                        position += transferred
                        bytesSinceUpdate += transferred

                        val now = System.currentTimeMillis()
                        val diff = now - lastUpdate
                        if (diff > 500) {
                            val speedMbps = (bytesSinceUpdate * 1000L / diff) / (1024.0 * 1024.0)
                            val speedStr = String.format("%.1f MB/s", speedMbps)
                            val progress = if (fileSize > 0L) (position.toFloat() / fileSize.toFloat()).coerceIn(0f, 1f) else 1f
                            onProgress(progress, speedStr)
                            lastUpdate = now
                            bytesSinceUpdate = 0
                        }
                    }
                    if (!isActive || LocalSyncManager.isTransferCancelled(transferId)) {
                        throw java.util.concurrent.CancellationException("Zero-copy transfer cancelled")
                    }
                    if (position != fileSize) {
                        throw java.io.InterruptedIOException(
                            "Zero-copy transfer ended at $position of $fileSize bytes"
                        )
                    }
                    onProgress(1f, "0 MB/s")
                    if (requireCommitAck) {
                        val ack = java.io.DataInputStream(socketChannel.socket().getInputStream()).readInt()
                        if (ack != COMMIT_ACK_MAGIC) {
                            throw java.io.IOException("Receiver did not confirm the committed file")
                        }
                    }
                }
            } finally {
                synchronized(socketLock) {
                    if (activeFileChannel === socketChannel) {
                        activeFileChannel = null
                        activeFileSocket = null
                        activeFileTransferId = null
                    }
                }
            }
        }
    }

    suspend fun sendFile(
        ip: String,
        port:       Int,
        file:       File,
        hexKey:     String,
        transferId: String? = null,
        resumeOffset: Long = 0L,
        requireCommitAck: Boolean = false,
        connectMs:  Int = 3_000,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ) {
        sendFileStream(
            ip = ip,
            port = port,
            fileName = file.name,
            fileSize = file.length(),
            inputStreamProvider = { FileInputStream(file) },
            hexKey = hexKey,
            transferId = transferId,
            resumeOffset = resumeOffset,
            requireCommitAck = requireCommitAck,
            connectMs = connectMs,
            onProgress = onProgress
        )
    }

    /**
     * Streams an image [file] from disk to [ip]:[port] using the TYPE_IMAGE header byte (0x02).
     *
     * Unlike [sendFile] which uses TYPE_FILE (0x03) and causes the Mac to save the
     * file to Downloads, this tells the Mac to write the data directly to the
     * clipboard as an NSImage — so CMD+V pastes the actual image.
     */
    suspend fun sendImageFile(
        ip: String,
        port:       Int,
        file:       File,
        hexKey:     String,
        transferId: String? = null,
        connectMs:  Int = 3_000,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        Socket().use { socket ->
            try {
                if (LocalSyncManager.isTransferCancelled(transferId)) {
                    throw java.util.concurrent.CancellationException("Transfer $transferId already cancelled")
                }
                synchronized(socketLock) {
                    activeFileSocket = socket
                    activeFileTransferId = transferId
                }
                socket.tcpNoDelay = true
                socket.sendBufferSize = 2 * 1024 * 1024
                socket.receiveBufferSize = 2 * 1024 * 1024
                socket.connect(InetSocketAddress(ip, port), connectMs)
                socket.soTimeout = 30_000

                val out = java.io.BufferedOutputStream(socket.getOutputStream(), 1024 * 1024)
                // Use TYPE_IMAGE so the Mac puts it on the clipboard, not Downloads
                writeHeader(out, TYPE_IMAGE, file.length(), CHUNK_SIZE.toLong(), file.name)

                val buffer = ByteArray(CHUNK_SIZE)
                FileInputStream(file).use { fis ->
                    var totalSent = 0L
                    var bytesRead: Int = 0
                    var lastUpdate = System.currentTimeMillis()
                    var bytesSinceUpdate = 0L
                    while (isActive && !LocalSyncManager.isTransferCancelled(transferId) && fis.read(buffer).also { bytesRead = it } != -1) {
                        val plain = if (bytesRead == CHUNK_SIZE) buffer else buffer.copyOf(bytesRead)
                        val encryptedChunk = AesGcmCipher.encrypt(plain, hexKey)
                        val chunkLen = ByteBuffer.allocate(4).putInt(encryptedChunk.size).array()
                        out.write(chunkLen)
                        out.write(encryptedChunk)
                        totalSent += bytesRead
                        bytesSinceUpdate += bytesRead
                        val now = System.currentTimeMillis()
                        val diff = now - lastUpdate
                        if (diff > 500) {
                            val speedMbps = (bytesSinceUpdate * 1000L / diff) / (1024.0 * 1024.0)
                            val totalLen = file.length()
                            val progress = if (totalLen > 0L) (totalSent.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f) else 1f
                            onProgress(progress, "%.1f MB/s".format(speedMbps))
                            lastUpdate = now
                            bytesSinceUpdate = 0
                        }
                    }
                    if (!isActive || LocalSyncManager.isTransferCancelled(transferId)) {
                        throw java.util.concurrent.CancellationException("Image transfer cancelled")
                    }
                    onProgress(1f, "0 MB/s")
                    out.flush()
                }
            } finally {
                synchronized(socketLock) {
                    if (activeFileSocket === socket) {
                        activeFileSocket = null
                        activeFileTransferId = null
                    }
                }
            }
        }
    }

    fun probeTcp(ip: String, port: Int, timeoutMs: Int = 500): Boolean {
        return try {
            Socket().use { s ->
                s.sendBufferSize = 8 * 1024 * 1024
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun sendEncryptedPayload(
        ip:   String,
        port:       Int,
        payload:    ByteArray,
        type:       Byte,
        connectMs:  Int
    ) = withContext(Dispatchers.IO) {

        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.sendBufferSize = 8 * 1024 * 1024
            socket.receiveBufferSize = 8 * 1024 * 1024
            socket.connect(InetSocketAddress(ip, port), connectMs)
            socket.soTimeout = 30_000

            val out = socket.getOutputStream()

            // Header
            writeHeader(out, type, payload.size.toLong(), payload.size.toLong(), null)

            // Single chunk: 4-byte length + data
            val chunkLen = ByteBuffer.allocate(4).putInt(payload.size).array()
            out.write(chunkLen)
            out.write(payload)
            out.flush()
        }
    }

    private fun writeHeader(
        out:       java.io.OutputStream,
        type:      Byte,
        totalSize: Long,
        chunkSize: Long,
        fileName:  String?,
        transferId: String? = null,
        resumeOffset: Long = 0L,
        requireCommitAck: Boolean = false
    ) {
        val fileNameBytes = fileName?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val transferIdBytes = transferId?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        require(transferIdBytes.size <= 128) { "Transfer ID is too long" }
        
        val header = ByteBuffer.allocate(24 + 4 + fileNameBytes.size + if (transferId == null) 0 else 2 + transferIdBytes.size + 8).apply {
            putInt(MAGIC)                   // 4 bytes
            put(
                when {
                    transferId == null -> VERSION
                    requireCommitAck -> 0x03.toByte()
                    else -> 0x02.toByte()
                }
            )
            put(type)                       // 1 byte
            putShort(0)                     // 2 bytes reserved
            putLong(totalSize)              // 8 bytes
            putLong(chunkSize)              // 8 bytes
            putInt(fileNameBytes.size)      // 4 bytes
            put(fileNameBytes)              // N bytes
            if (transferId != null) {
                putShort(transferIdBytes.size.toShort())
                put(transferIdBytes)
                putLong(resumeOffset)
            }
        }.array()
        out.write(header)
    }
}
