package com.bunty.clipsync.cloud

import com.google.gson.Gson
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object CloudTransferCrypto {
    private val gson = Gson()
    private val secureRandom = SecureRandom()

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0 && clean.isNotEmpty()) { "Invalid hex string" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { secureRandom.nextBytes(it) }

    /** RFC 5869 HKDF-SHA256 using standard javax.crypto.Mac. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(actualSalt, ikm)
        val result = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val toCopy = minOf(t.size, length - offset)
            System.arraycopy(t, 0, result, offset, toCopy)
            offset += toCopy
            counter++
        }
        return result
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun derivePairingProofHex(pairingSecretHex: String, pairingId: String): String {
        val ikm = hexToBytes(pairingSecretHex)
        require(ikm.size == 32) { "Pairing secret must be 32 bytes" }
        val proof = hkdfSha256(
            ikm = ikm,
            salt = Clsc1Constants.PAIRING_BIND_SALT,
            info = pairingId.toByteArray(Charsets.UTF_8),
            length = 32
        )
        return bytesToHex(proof)
    }

    fun deriveStreamKeys(
        pairingSecretHex: String,
        salt: ByteArray,
        transferId: String,
        baseOffset: Long
    ): Pair<ByteArray, ByteArray> {
        val ikm = hexToBytes(pairingSecretHex)
        require(ikm.size == 32 && salt.size == Clsc1Constants.SALT_SIZE_BYTES)
        val info = "ClipSync-Cloud-v1|$transferId|$baseOffset".toByteArray(Charsets.UTF_8)
        val okm = hkdfSha256(ikm, salt, info, 44)
        return okm.copyOfRange(0, 32) to okm.copyOfRange(32, 44)
    }

    fun deriveMetadataKeys(
        pairingSecretHex: String,
        salt: ByteArray,
        transferId: String
    ): Pair<ByteArray, ByteArray> {
        val ikm = hexToBytes(pairingSecretHex)
        require(ikm.size == 32 && salt.size == Clsc1Constants.SALT_SIZE_BYTES)
        val info = "ClipSync-Cloud-Meta-v1|$transferId".toByteArray(Charsets.UTF_8)
        val okm = hkdfSha256(ikm, salt, info, 44)
        return okm.copyOfRange(0, 32) to okm.copyOfRange(32, 44)
    }

    fun deriveChunkNonce(baseNonce: ByteArray, chunkIndex: Int): ByteArray {
        val nonce = baseNonce.copyOf()
        val idxBytes = ByteBuffer.allocate(8)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(chunkIndex.toLong() and 0xFFFFFFFFL)
            .array()
        for (i in 0 until 8) {
            nonce[4 + i] = (nonce[4 + i].toInt() xor idxBytes[i].toInt()).toByte()
        }
        return nonce
    }

    fun buildChunkAad(
        transferId: String,
        baseOffset: Long,
        remainingBytes: Long,
        chunkIndex: Int,
        isFinal: Boolean
    ): ByteArray {
        val idBytes = transferId.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(5 + 4 + idBytes.size + 8 + 8 + 4 + 1)
            .order(ByteOrder.BIG_ENDIAN)
            .put(Clsc1Constants.AAD_PREFIX)
            .putInt(idBytes.size)
            .put(idBytes)
            .putLong(baseOffset)
            .putLong(remainingBytes)
            .putInt(chunkIndex)
            .put(if (isFinal) 1.toByte() else 0.toByte())
            .array()
    }

    fun encryptMetadata(
        metadata: CloudEncryptedMetadata,
        pairingSecretHex: String,
        salt: ByteArray,
        transferId: String
    ): String {
        val (metaKey, metaNonce) = deriveMetadataKeys(pairingSecretHex, salt, transferId)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(metaKey, "AES"), GCMParameterSpec(128, metaNonce))
        cipher.updateAAD("CLSC1-META|$transferId".toByteArray(Charsets.UTF_8))
        val ctAndTag = cipher.doFinal(gson.toJson(metadata).toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(ctAndTag)
    }

    fun decryptMetadata(
        blobBase64: String,
        pairingSecretHex: String,
        salt: ByteArray,
        transferId: String
    ): CloudEncryptedMetadata {
        val (metaKey, metaNonce) = deriveMetadataKeys(pairingSecretHex, salt, transferId)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(metaKey, "AES"), GCMParameterSpec(128, metaNonce))
        cipher.updateAAD("CLSC1-META|$transferId".toByteArray(Charsets.UTF_8))
        val plaintext = cipher.doFinal(Base64.getMimeDecoder().decode(blobBase64))
        return gson.fromJson(String(plaintext, Charsets.UTF_8), CloudEncryptedMetadata::class.java)
    }

    fun encryptReceiverCheckpointMeta(
        meta: CloudReceiverCheckpointMeta,
        pairingSecretHex: String,
        transferId: String
    ): String {
        val (key, _) = deriveMetadataKeys(pairingSecretHex, Clsc1Constants.RECEIVER_META_SALT, transferId)
        val nonce = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("CLSC1-RXMETA|$transferId".toByteArray(Charsets.UTF_8))
        val ctAndTag = cipher.doFinal(gson.toJson(meta).toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(nonce + ctAndTag)
    }

    fun decryptReceiverCheckpointMeta(
        blobBase64: String,
        pairingSecretHex: String,
        transferId: String
    ): CloudReceiverCheckpointMeta {
        val combined = Base64.getMimeDecoder().decode(blobBase64)
        require(combined.size > 28) { "Malformed receiver checkpoint blob" }
        val nonce = combined.copyOfRange(0, 12)
        val ctAndTag = combined.copyOfRange(12, combined.size)
        val (key, _) = deriveMetadataKeys(pairingSecretHex, Clsc1Constants.RECEIVER_META_SALT, transferId)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("CLSC1-RXMETA|$transferId".toByteArray(Charsets.UTF_8))
        val plaintext = cipher.doFinal(ctAndTag)
        return gson.fromJson(String(plaintext, Charsets.UTF_8), CloudReceiverCheckpointMeta::class.java)
    }

    fun computeFileSha256(file: File, offset: Long = 0L, length: Long = file.length() - offset): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(Clsc1Constants.CHUNK_SIZE_BYTES)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) error("Unexpected EOF while hashing ${file.name}")
                md.update(buf, 0, read)
                remaining -= read
            }
        }
        return bytesToHex(md.digest())
    }

    /** Sequential-read I/O buffer. Larger than one CLSC1 chunk to cut syscalls on big files. */
    private const val IO_BUFFER_BYTES = 2 * 1024 * 1024

    data class UploadDigests(
        val prefixSha256: String?,
        val tailSha256: String,
        val fullFileSha256: String
    )

    /**
     * Computes prefix / tail / full-file SHA-256 in ONE sequential read pass.
     * - baseOffset == 0: prefix is null and tail == full, so only one digest is maintained.
     * - baseOffset  > 0: prefix `[0, base)` is verified against [expectedPrefixSha256] as soon as the
     *   cursor crosses `base` (fail fast), tail `[base, total)` and full `[0, total)` are tracked together.
     */
    fun computeUploadDigests(
        sourceFile: File,
        baseOffset: Long,
        totalFileSize: Long,
        expectedPrefixSha256: String?,
        isCancelled: (() -> Boolean)? = null,
        onProgress: ((Long, Long) -> Unit)? = null
    ): UploadDigests {
        require(baseOffset in 0 until totalFileSize) { "Invalid baseOffset=$baseOffset for size=$totalFileSize" }
        val full = MessageDigest.getInstance("SHA-256")
        val prefix = if (baseOffset > 0L) MessageDigest.getInstance("SHA-256") else null
        val tail = if (baseOffset > 0L) MessageDigest.getInstance("SHA-256") else null
        var prefixHex: String? = null
        val buf = ByteArray(IO_BUFFER_BYTES)
        var pos = 0L
        var lastReportedPos = 0L
        val reportStride = 16L * 1024L * 1024L
        onProgress?.invoke(0L, totalFileSize)
        FileInputStream(sourceFile).use { fis ->
            while (pos < totalFileSize) {
                if (isCancelled?.invoke() == true) {
                    throw java.util.concurrent.CancellationException("Cancelled by user")
                }
                val want = minOf(buf.size.toLong(), totalFileSize - pos).toInt()
                val n = fis.read(buf, 0, want)
                if (n <= 0) error("Unexpected EOF while hashing ${sourceFile.name} at $pos")
                full.update(buf, 0, n)
                if (prefix != null && tail != null) {
                    val prefixPart = if (pos < baseOffset) minOf(n.toLong(), baseOffset - pos).toInt() else 0
                    if (prefixPart > 0) prefix.update(buf, 0, prefixPart)
                    if (prefixPart < n) tail.update(buf, prefixPart, n - prefixPart)
                    if (prefixHex == null && pos + n >= baseOffset) {
                        val computed = bytesToHex(prefix.digest())
                        if (!expectedPrefixSha256.isNullOrEmpty() && !computed.equals(expectedPrefixSha256, ignoreCase = true)) {
                            error("Prefix SHA-256 mismatch: expected=$expectedPrefixSha256 actual=$computed")
                        }
                        prefixHex = computed
                    }
                }
                pos += n
                if (pos - lastReportedPos >= reportStride || pos >= totalFileSize) {
                    lastReportedPos = pos
                    onProgress?.invoke(pos, totalFileSize)
                }
            }
        }
        val fullHex = bytesToHex(full.digest())
        return UploadDigests(prefixHex, if (tail != null) bytesToHex(tail.digest()) else fullHex, fullHex)
    }

    /**
     * Hashes the source once and builds everything `/v1/createCloudTransfer` needs (sizes, encrypted
     * metadata blob) WITHOUT encrypting or writing any payload. [CloudStagedEncryptionPlan.stagedParts]
     * is empty; use [encryptTailSegments] to stream the payload afterwards.
     */
    fun prepareUploadPlan(
        sourceFile: File,
        fileName: String,
        isFolderArchive: Boolean,
        transferId: String,
        pairingSecretHex: String,
        baseOffset: Long,
        totalFileSize: Long,
        expectedPrefixSha256: String?,
        salt: ByteArray,
        chunkSize: Int = Clsc1Constants.CHUNK_SIZE_BYTES,
        isCancelled: (() -> Boolean)? = null,
        onProgress: ((Long, Long) -> Unit)? = null
    ): CloudStagedEncryptionPlan {
        val remainingBytes = totalFileSize - baseOffset
        val cs = chunkSize.toLong()
        val totalChunks = ((remainingBytes + cs - 1) / cs).toInt()
        val expectedEncryptedSize = remainingBytes + totalChunks.toLong() * Clsc1Constants.CHUNK_OVERHEAD_BYTES
        val digests = computeUploadDigests(sourceFile, baseOffset, totalFileSize, expectedPrefixSha256, isCancelled, onProgress)
        val meta = CloudEncryptedMetadata(
            fileName, digests.fullFileSha256, digests.tailSha256, digests.prefixSha256, isFolderArchive
        )
        return CloudStagedEncryptionPlan(
            transferId = transferId,
            baseOffset = baseOffset,
            totalFileSize = totalFileSize,
            remainingBytes = remainingBytes,
            totalChunks = totalChunks,
            expectedEncryptedSize = expectedEncryptedSize,
            saltBase64 = Base64.getEncoder().encodeToString(salt),
            encryptedMetaBlob = encryptMetadata(meta, pairingSecretHex, salt, transferId),
            prefixSha256 = digests.prefixSha256,
            tailSha256 = digests.tailSha256,
            fullFileSha256 = digests.fullFileSha256,
            stagedParts = emptyList()
        )
    }

    /** Exact encrypted byte length of 1-based segment [segmentNumber] (mirrors the backend formula). */
    fun expectedSegmentEncryptedSize(
        remainingBytes: Long,
        segmentNumber: Int,
        totalSegments: Int,
        chunksPerSegment: Int,
        chunkSize: Int = Clsc1Constants.CHUNK_SIZE_BYTES
    ): Long {
        val cap = chunksPerSegment.toLong() * chunkSize
        val start = (segmentNumber - 1).toLong() * cap
        val end = if (segmentNumber == totalSegments) remainingBytes else minOf(remainingBytes, start + cap)
        val plain = (end - start).coerceAtLeast(0L)
        val chunks = (plain + chunkSize - 1) / chunkSize
        return plain + chunks * Clsc1Constants.CHUNK_OVERHEAD_BYTES
    }

    /**
     * Streams `[baseOffset, totalFileSize)` through AES-256-GCM into CLSC1 part files, calling
     * [onPartStaged] as soon as each part is complete so callers can upload while later parts are
     * still being encrypted. One [Cipher] and one frame buffer are reused for the whole run, no SHA
     * work is done here (see [computeUploadDigests]) and staged parts are NOT fsynced (they are
     * disposable; the receiver re-verifies every chunk's GCM tag and the final SHA-256).
     *
     * Parts listed in [skipPartNumbers] are skipped without being encrypted or written.
     */
    fun encryptTailSegments(
        sourceFile: File,
        transferId: String,
        pairingSecretHex: String,
        baseOffset: Long,
        totalFileSize: Long,
        salt: ByteArray,
        outputDir: File,
        chunksPerSegment: Int,
        segmented: Boolean,
        skipPartNumbers: Set<Int> = emptySet(),
        chunkSize: Int = Clsc1Constants.CHUNK_SIZE_BYTES,
        checkCancelled: () -> Unit = {},
        onPartStaged: (CloudStagedPart) -> Unit
    ) {
        require(baseOffset in 0 until totalFileSize) { "Invalid baseOffset=$baseOffset for size=$totalFileSize" }
        outputDir.mkdirs()

        val remainingBytes = totalFileSize - baseOffset
        val cs = chunkSize.toLong()
        val totalChunks = ((remainingBytes + cs - 1) / cs).toInt()
        val chunksPerPart = if (segmented) chunksPerSegment.coerceAtLeast(1) else totalChunks
        val (chunkKeyBytes, baseNonce) = deriveStreamKeys(pairingSecretHex, salt, transferId, baseOffset)
        val keySpec = SecretKeySpec(chunkKeyBytes, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        val readBuf = ByteArray(chunkSize)
        // frame = [4-byte plaintext length][ciphertext][16-byte tag] -> one write per chunk
        val frame = ByteArray(Clsc1Constants.LENGTH_PREFIX_BYTES + chunkSize + Clsc1Constants.TAG_SIZE_BYTES)
        val frameBuf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)

        FileInputStream(sourceFile).use { fis ->
            if (baseOffset > 0L) skipFully(fis, baseOffset)

            var remaining = remainingBytes
            var chunkIndex = 0
            var partNumber = 1
            var chunksInPart = 0
            var partBytes = 0L
            var partFile: File? = null
            var partOut: FileOutputStream? = null

            fun finishPart() {
                val f = partFile ?: return
                partOut?.close()
                partOut = null
                partFile = null
                onPartStaged(CloudStagedPart(partNumber, f.absolutePath, partBytes))
                partNumber++
                chunksInPart = 0
                partBytes = 0L
            }

            try {
                while (remaining > 0L) {
                    checkCancelled()
                    if (segmented && chunksInPart == 0 && partNumber in skipPartNumbers) {
                        val skipChunks = minOf(chunksPerPart, totalChunks - chunkIndex)
                        val skipBytes = minOf(skipChunks.toLong() * cs, remaining)
                        skipFully(fis, skipBytes)
                        remaining -= skipBytes
                        chunkIndex += skipChunks
                        partNumber++
                        continue
                    }

                    val target = minOf(cs, remaining).toInt()
                    var filled = 0
                    while (filled < target) {
                        val n = fis.read(readBuf, filled, target - filled)
                        if (n <= 0) error("Unexpected EOF reading tail at chunk $chunkIndex")
                        filled += n
                    }
                    remaining -= filled

                    val isFinal = (remaining == 0L)
                    val nonce = deriveChunkNonce(baseNonce, chunkIndex)
                    val aad = buildChunkAad(transferId, baseOffset, remainingBytes, chunkIndex, isFinal)
                    cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
                    cipher.updateAAD(aad)
                    frameBuf.putInt(0, filled)
                    val encLen = cipher.doFinal(readBuf, 0, filled, frame, Clsc1Constants.LENGTH_PREFIX_BYTES)

                    if (partOut == null) {
                        val f = File(outputDir, if (segmented) "seg_$partNumber.clsc1" else "payload.clsc1")
                        partFile = f
                        partOut = FileOutputStream(f)
                    }
                    val frameLen = Clsc1Constants.LENGTH_PREFIX_BYTES + encLen
                    partOut!!.write(frame, 0, frameLen)
                    partBytes += frameLen
                    chunksInPart++
                    chunkIndex++

                    if (chunksInPart >= chunksPerPart && !isFinal) finishPart()
                }
                finishPart()
            } catch (t: Throwable) {
                runCatching { partOut?.close() }
                throw t
            }
        }
    }

    private fun skipFully(input: FileInputStream, count: Long) {
        var left = count
        while (left > 0L) {
            val skipped = input.skip(left)
            if (skipped <= 0L) {
                if (input.read() < 0) error("Unexpected EOF while skipping")
                left -= 1
            } else {
                left -= skipped
            }
        }
    }

    /**
     * Convenience (non-pipelined) path: hash once, encrypt everything, return all staged parts.
     * Used by tests and by the legacy multipart upload mode.
     */
    fun stageEncryptedTailForUpload(
        sourceFile: File,
        fileName: String,
        isFolderArchive: Boolean,
        transferId: String,
        pairingSecretHex: String,
        baseOffset: Long,
        totalFileSize: Long,
        expectedPrefixSha256: String?,
        salt: ByteArray,
        outputDir: File,
        chunkSize: Int = Clsc1Constants.CHUNK_SIZE_BYTES,
        chunksPerSegment: Int = Clsc1Constants.CHUNKS_PER_SEGMENT
    ): CloudStagedEncryptionPlan {
        val plan = prepareUploadPlan(
            sourceFile, fileName, isFolderArchive, transferId, pairingSecretHex,
            baseOffset, totalFileSize, expectedPrefixSha256, salt, chunkSize
        )
        val parts = mutableListOf<CloudStagedPart>()
        encryptTailSegments(
            sourceFile = sourceFile,
            transferId = transferId,
            pairingSecretHex = pairingSecretHex,
            baseOffset = baseOffset,
            totalFileSize = totalFileSize,
            salt = salt,
            outputDir = outputDir,
            chunksPerSegment = chunksPerSegment,
            segmented = plan.totalChunks > chunksPerSegment,
            chunkSize = chunkSize,
            onPartStaged = { parts += it }
        )
        return plan.copy(stagedParts = parts)
    }

    /**
     * Reconciles client-staged CLSC1 files (4 MiB segments by default) with the upload mode
     * returned by `/v1/createCloudTransfer` (`"single"`, `"segmented"`, or legacy `"multipart"`).
     *
     * Fixes `OBJECT_SIZE_MISMATCH` when a server running an older threshold returns `uploadMode="single"`
     * or `"multipart"` for a payload the client pre-sliced into multiple 4 MiB segment files.
     */
    fun reconcileStagedPartsForUploadMode(
        stagedParts: List<CloudStagedPart>,
        uploadMode: String,
        expectedEncryptedSize: Long,
        expectedTotalParts: Int,
        partSizeBytes: Long,
        outputDir: File
    ): List<CloudStagedPart> {
        require(stagedParts.isNotEmpty()) { "No staged encrypted parts to upload." }
        val sorted = stagedParts.sortedBy { it.partNumber }
        val actualTotalBytes = sorted.sumOf { File(it.filePath).length() }
        require(actualTotalBytes == expectedEncryptedSize) {
            "Staged encrypted size mismatch: staged=$actualTotalBytes expected=$expectedEncryptedSize"
        }

        outputDir.mkdirs()

        return when (uploadMode) {
            "single" -> {
                if (sorted.size == 1 && File(sorted.first().filePath).length() == expectedEncryptedSize) {
                    sorted
                } else {
                    val outFile = File(outputDir, "payload_single.clsc1")
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(256 * 1024)
                        for (part in sorted) {
                            FileInputStream(File(part.filePath)).use { inp ->
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        out.flush()
                        out.fd.sync()
                    }
                    val written = outFile.length()
                    require(written == expectedEncryptedSize) {
                        "Coalesced single CLSC1 size mismatch: actual=$written expected=$expectedEncryptedSize"
                    }
                    listOf(CloudStagedPart(1, outFile.absolutePath, written))
                }
            }

            "segmented", "multipart" -> {
                val safeTotalParts = expectedTotalParts.coerceAtLeast(1)
                val targetChunkBytes = partSizeBytes.coerceAtLeast(1L)
                val alreadyMatches = sorted.size == safeTotalParts && sorted.allIndexedSizeMatch(
                    expectedEncryptedSize = expectedEncryptedSize,
                    targetChunkBytes = targetChunkBytes
                )
                if (alreadyMatches) {
                    sorted
                } else {
                    val resliced = mutableListOf<CloudStagedPart>()
                    val prefix = if (uploadMode == "segmented") "re_seg_" else "re_part_"
                    val buf = ByteArray(256 * 1024)
                    var partNumber = 1
                    var bytesInCurrentPart = 0L
                    var currentFile: File? = null
                    var currentOut: FileOutputStream? = null

                    fun closeCurrent() {
                        currentOut?.let { out ->
                            out.flush()
                            out.fd.sync()
                            out.close()
                        }
                        currentFile?.let { f ->
                            resliced += CloudStagedPart(partNumber, f.absolutePath, bytesInCurrentPart)
                            partNumber++
                            bytesInCurrentPart = 0L
                            currentFile = null
                            currentOut = null
                        }
                    }

                    try {
                        for (srcPart in sorted) {
                            FileInputStream(File(srcPart.filePath)).use { inp ->
                                while (true) {
                                    val remainingCap = if (partNumber < safeTotalParts) {
                                        targetChunkBytes - bytesInCurrentPart
                                    } else {
                                        Long.MAX_VALUE
                                    }
                                    val toRead = minOf(buf.size.toLong(), remainingCap).toInt()
                                    if (toRead <= 0) {
                                        closeCurrent()
                                        continue
                                    }
                                    val n = inp.read(buf, 0, toRead)
                                    if (n <= 0) break
                                    if (currentOut == null) {
                                        val f = File(outputDir, "$prefix$partNumber.clsc1")
                                        currentFile = f
                                        currentOut = FileOutputStream(f)
                                    }
                                    currentOut!!.write(buf, 0, n)
                                    bytesInCurrentPart += n
                                    if (partNumber < safeTotalParts && bytesInCurrentPart >= targetChunkBytes) {
                                        closeCurrent()
                                    }
                                }
                            }
                        }
                        closeCurrent()
                    } catch (t: Throwable) {
                        runCatching { currentOut?.close() }
                        throw t
                    }

                    val reslicedTotal = resliced.sumOf { it.byteSize }
                    require(resliced.size == safeTotalParts && reslicedTotal == expectedEncryptedSize) {
                        "Re-sliced $uploadMode mismatch: parts=${resliced.size}/$safeTotalParts bytes=$reslicedTotal/$expectedEncryptedSize"
                    }
                    resliced
                }
            }

            else -> sorted
        }
    }

    private fun List<CloudStagedPart>.allIndexedSizeMatch(
        expectedEncryptedSize: Long,
        targetChunkBytes: Long
    ): Boolean {
        if (isEmpty()) return false
        var remaining = expectedEncryptedSize
        for (i in indices) {
            val expectedHere = if (i < lastIndex) minOf(targetChunkBytes, remaining) else remaining
            val actualHere = File(this[i].filePath).length()
            if (actualHere != expectedHere) return false
            remaining -= actualHere
        }
        return remaining == 0L
    }

    fun decryptAndAppendTail(
        encryptedTailFile: File,
        destinationPartFile: File,
        transferId: String,
        pairingSecretHex: String,
        salt: ByteArray,
        baseOffset: Long,
        remainingBytes: Long,
        totalFileSize: Long,
        metadata: CloudEncryptedMetadata,
        chunkSize: Int = Clsc1Constants.CHUNK_SIZE_BYTES,
        onChunkAppended: ((Long) -> Unit)? = null
    ) {
        require(baseOffset + remainingBytes == totalFileSize)
        if (!destinationPartFile.exists()) {
            require(baseOffset == 0L) { "Missing partial file for baseOffset=$baseOffset" }
            destinationPartFile.createNewFile()
        }
        val existingLen = destinationPartFile.length()
        require(existingLen >= baseOffset) { "Partial file length $existingLen < baseOffset $baseOffset" }

        if (baseOffset > 0L && !metadata.prefixSha256.isNullOrEmpty()) {
            val actualPrefix = computeFileSha256(destinationPartFile, 0L, baseOffset)
            require(actualPrefix.equals(metadata.prefixSha256, ignoreCase = true)) {
                "Local partial prefix hash mismatch before cloud append"
            }
        }

        val cs = chunkSize.toLong()
        val expectedChunks = ((remainingBytes + cs - 1) / cs).toInt()
        val (chunkKeyBytes, baseNonce) = deriveStreamKeys(pairingSecretHex, salt, transferId, baseOffset)
        val keySpec = SecretKeySpec(chunkKeyBytes, "AES")
        val tailDigest = MessageDigest.getInstance("SHA-256")

        FileInputStream(encryptedTailFile).use { encIn ->
            RandomAccessFile(destinationPartFile, "rw").use { destRaf ->
                if (existingLen > baseOffset) {
                    destRaf.setLength(baseOffset)
                }
                destRaf.seek(baseOffset)

                val lenBuf = ByteArray(4)
                var totalDecrypted = 0L
                for (chunkIndex in 0 until expectedChunks) {
                    readExact(encIn, lenBuf, 4)
                    val ptLen = ByteBuffer.wrap(lenBuf).order(ByteOrder.BIG_ENDIAN).int
                    require(ptLen in 1..chunkSize) { "Invalid chunk length $ptLen" }

                    val bodyLen = ptLen + Clsc1Constants.TAG_SIZE_BYTES
                    val encBody = ByteArray(bodyLen)
                    readExact(encIn, encBody, bodyLen)

                    val isFinal = (chunkIndex == expectedChunks - 1)
                    val nonce = deriveChunkNonce(baseNonce, chunkIndex)
                    val aad = buildChunkAad(transferId, baseOffset, remainingBytes, chunkIndex, isFinal)

                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
                    cipher.updateAAD(aad)
                    val plaintext = cipher.doFinal(encBody)

                    destRaf.write(plaintext)
                    tailDigest.update(plaintext)
                    totalDecrypted += plaintext.size
                    onChunkAppended?.invoke(baseOffset + totalDecrypted)
                }
                destRaf.fd.sync()
                require(totalDecrypted == remainingBytes) { "Decrypted $totalDecrypted != $remainingBytes" }
            }
        }

        val actualTailSha = bytesToHex(tailDigest.digest())
        require(actualTailSha.equals(metadata.tailSha256, ignoreCase = true)) { "Tail SHA-256 mismatch" }
        // baseOffset == 0 means tail == full file, which was just verified: skip a second full read.
        val actualFullSha = if (baseOffset == 0L) actualTailSha else computeFileSha256(destinationPartFile, 0L, totalFileSize)
        require(actualFullSha.equals(metadata.fullFileSha256, ignoreCase = true)) { "Full file SHA-256 mismatch" }
    }

    /**
     * Decrypts a single 1-based pipelined CLSC1 segment file (`chunksPerSegment` chunks, default 4 MiB)
     * and writes plaintext directly into `destinationPartFile` at its exact byte offset, fsyncing to disk.
     */
    fun decryptAndAppendSegment(
        encryptedSegmentFile: File,
        destinationPartFile: File,
        transferId: String,
        pairingSecretHex: String,
        salt: ByteArray,
        baseOffset: Long,
        remainingBytes: Long,
        totalFileSize: Long,
        segmentNumber: Int,
        chunksPerSegment: Int = Clsc1Constants.CHUNKS_PER_SEGMENT,
        chunkSize: Int = Clsc1Constants.CHUNK_SIZE_BYTES,
        syncToDisk: Boolean = true,
        onChunkAppended: ((Long) -> Unit)? = null
    ): Long {
        require(baseOffset + remainingBytes == totalFileSize) { "baseOffset + remainingBytes != totalFileSize" }
        val cs = chunkSize.toLong()
        val totalChunks = ((remainingBytes + cs - 1) / cs).toInt()
        val startChunk = (segmentNumber - 1) * chunksPerSegment
        val endChunk = minOf(totalChunks, startChunk + chunksPerSegment)
        require(startChunk in 0 until endChunk) { "Invalid segmentNumber=$segmentNumber" }

        val writeOffset = baseOffset + startChunk.toLong() * cs
        if (!destinationPartFile.exists()) {
            require(writeOffset == 0L) { "Missing partial file at writeOffset=$writeOffset" }
            destinationPartFile.createNewFile()
        }

        val (chunkKeyBytes, baseNonce) = deriveStreamKeys(pairingSecretHex, salt, transferId, baseOffset)
        val keySpec = SecretKeySpec(chunkKeyBytes, "AES")

        var segPlaintextWritten = 0L
        // One Cipher + reusable buffers for the whole segment (a new IV is supplied per chunk).
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val lenBuf = ByteArray(4)
        val encBody = ByteArray(chunkSize + Clsc1Constants.TAG_SIZE_BYTES)
        val plainBuf = ByteArray(chunkSize)
        FileInputStream(encryptedSegmentFile).use { encIn ->
            RandomAccessFile(destinationPartFile, "rw").use { destRaf ->
                destRaf.seek(writeOffset)
                for (chunkIndex in startChunk until endChunk) {
                    readExact(encIn, lenBuf, 4)
                    val ptLen = ByteBuffer.wrap(lenBuf).order(ByteOrder.BIG_ENDIAN).int
                    require(ptLen in 1..chunkSize) { "Invalid chunk length $ptLen" }

                    val bodyLen = ptLen + Clsc1Constants.TAG_SIZE_BYTES
                    readExact(encIn, encBody, bodyLen)

                    val isFinal = (chunkIndex == totalChunks - 1)
                    val nonce = deriveChunkNonce(baseNonce, chunkIndex)
                    val aad = buildChunkAad(transferId, baseOffset, remainingBytes, chunkIndex, isFinal)

                    cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
                    cipher.updateAAD(aad)
                    val written = cipher.doFinal(encBody, 0, bodyLen, plainBuf, 0)

                    destRaf.write(plainBuf, 0, written)
                    segPlaintextWritten += written
                    onChunkAppended?.invoke(writeOffset + segPlaintextWritten)
                }
                // fsync is optional per segment: GCM tags + the final SHA-256 verify integrity, and the
                // caller only advances its durable resume marker after a sync.
                if (syncToDisk) destRaf.fd.sync()
            }
        }
        return writeOffset + segPlaintextWritten
    }

    /**
     * Verifies both `tailSha256` (`[baseOffset ..< totalFileSize]`) and `fullFileSha256`
     * (`[0 ..< totalFileSize]`) on a completed segmented download before committing to Downloads.
     */
    fun verifyReconstructedFileIntegrity(
        partFile: File,
        baseOffset: Long,
        remainingBytes: Long,
        totalFileSize: Long,
        metadata: CloudEncryptedMetadata
    ) {
        // Single sequential pass: full digest over all bytes, tail digest only when baseOffset > 0
        // (when baseOffset == 0 tail == full, so no second read of the file is needed).
        val full = MessageDigest.getInstance("SHA-256")
        val tail = if (baseOffset > 0L) MessageDigest.getInstance("SHA-256") else null
        val buf = ByteArray(IO_BUFFER_BYTES)
        var pos = 0L
        FileInputStream(partFile).use { fis ->
            while (pos < totalFileSize) {
                val n = fis.read(buf, 0, minOf(buf.size.toLong(), totalFileSize - pos).toInt())
                if (n <= 0) error("Unexpected EOF while verifying ${partFile.name} at $pos")
                full.update(buf, 0, n)
                if (tail != null && pos + n > baseOffset) {
                    val from = if (pos >= baseOffset) 0 else (baseOffset - pos).toInt()
                    tail.update(buf, from, n - from)
                }
                pos += n
            }
        }
        val actualFullSha = bytesToHex(full.digest())
        val actualTailSha = if (tail != null) bytesToHex(tail.digest()) else actualFullSha
        require(actualTailSha.equals(metadata.tailSha256, ignoreCase = true)) { "Tail SHA-256 mismatch" }
        require(actualFullSha.equals(metadata.fullFileSha256, ignoreCase = true)) { "Full file SHA-256 mismatch" }
    }

    private fun readExact(input: FileInputStream, dest: ByteArray, count: Int) {
        var offset = 0
        while (offset < count) {
            val n = input.read(dest, offset, count - offset)
            if (n <= 0) error("Unexpected EOF in encrypted CLSC1 stream")
            offset += n
        }
    }
}
