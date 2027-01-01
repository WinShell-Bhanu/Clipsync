package com.bunty.clipsync.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CloudTransferCryptoTest {

    private val secretHex = "00112233445566778899aabbccddeeff0123456789abcdef0123456789abcdef"
    private val transferId = "550e8400-e29b-41d4-a716-446655440000"
    private val salt = CloudTransferCrypto.hexToBytes("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    private val baseOffset = 62_914_560L

    @Test
    fun `matches cross-platform CLSC1 key derivation and pairing proof vectors`() {
        val (chunkKey, baseNonce) = CloudTransferCrypto.deriveStreamKeys(
            pairingSecretHex = secretHex,
            salt = salt,
            transferId = transferId,
            baseOffset = baseOffset
        )
        assertEquals(
            "2face234eb4fb2b252f6871e347a407eaba2ca4a97a11127f99e48bbc89dcf3d",
            CloudTransferCrypto.bytesToHex(chunkKey)
        )
        assertEquals(
            "00ea9ae2d03a4213cb90170c",
            CloudTransferCrypto.bytesToHex(baseNonce)
        )

        val proof = CloudTransferCrypto.derivePairingProofHex(secretHex, "pair_test_001")
        assertEquals(
            "cfb6afa1d88432ea94f3b4744f2e9f905ad236988588cbd0c9adcfb147df3d71",
            proof
        )
    }

    @Test
    fun `midway tail encryption truncates uncommitted bytes and reconstructs exact file`() {
        val tmpDir = Files.createTempDirectory("clsc1_android_test").toFile()
        try {
            val totalSize = 3_456_789
            val ackOffset = 1_311_497L // non-chunk-aligned
            val fullData = ByteArray(totalSize) { i -> ((i * 31 + 17) and 0xFF).toByte() }

            val sourceFile = File(tmpDir, "original.bin").apply { writeBytes(fullData) }
            val partFile = File(tmpDir, "receiver.part").apply {
                val prefix = fullData.copyOfRange(0, ackOffset.toInt())
                val garbage = ByteArray(512) { 0xAA.toByte() }
                writeBytes(prefix + garbage)
            }

            val prefixSha = CloudTransferCrypto.computeFileSha256(partFile, 0L, ackOffset)
            val encDir = File(tmpDir, "parts")
            val plan = CloudTransferCrypto.stageEncryptedTailForUpload(
                sourceFile = sourceFile,
                fileName = "original.bin",
                isFolderArchive = false,
                transferId = transferId,
                pairingSecretHex = secretHex,
                baseOffset = ackOffset,
                totalFileSize = totalSize.toLong(),
                expectedPrefixSha256 = prefixSha,
                salt = salt,
                outputDir = encDir
            )

            assertEquals(totalSize.toLong() - ackOffset, plan.remainingBytes)
            assertEquals(1, plan.stagedParts.size)

            val meta = CloudEncryptedMetadata(
                fileName = "original.bin",
                fullFileSha256 = plan.fullFileSha256,
                tailSha256 = plan.tailSha256,
                prefixSha256 = plan.prefixSha256,
                isFolderArchive = false
            )

            CloudTransferCrypto.decryptAndAppendTail(
                encryptedTailFile = File(plan.stagedParts[0].filePath),
                destinationPartFile = partFile,
                transferId = transferId,
                pairingSecretHex = secretHex,
                salt = salt,
                baseOffset = ackOffset,
                remainingBytes = plan.remainingBytes,
                totalFileSize = totalSize.toLong(),
                metadata = meta
            )

            assertArrayEquals(fullData, partFile.readBytes())

            // Negative tamper check
            val tampered = File(tmpDir, "tampered.clsc1").apply {
                val bytes = File(plan.stagedParts[0].filePath).readBytes()
                bytes[100] = (bytes[100].toInt() xor 0x01).toByte()
                writeBytes(bytes)
            }
            val part2 = File(tmpDir, "receiver2.part").apply {
                writeBytes(fullData.copyOfRange(0, ackOffset.toInt()))
            }
            var rejected = false
            try {
                CloudTransferCrypto.decryptAndAppendTail(
                    encryptedTailFile = tampered,
                    destinationPartFile = part2,
                    transferId = transferId,
                    pairingSecretHex = secretHex,
                    salt = salt,
                    baseOffset = ackOffset,
                    remainingBytes = plan.remainingBytes,
                    totalFileSize = totalSize.toLong(),
                    metadata = meta
                )
            } catch (_: Exception) {
                rejected = true
            }
            assertTrue("Tampered ciphertext must be rejected", rejected)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `pipelined 4MiB segmented streaming decrypts per segment and survives mid-stream resume`() {
        val tmpDir = Files.createTempDirectory("clsc1_android_seg_test").toFile()
        try {
            // 6.5 MiB total with 1.2 MiB already received -> 5.3 MiB remaining -> 6 chunks -> 2 segments (4 + 2)
            val totalSize = 6_815_744
            val ackOffset = 1_258_291L
            val fullData = ByteArray(totalSize) { i -> ((i * 73 + 41) and 0xFF).toByte() }

            val sourceFile = File(tmpDir, "big.bin").apply { writeBytes(fullData) }
            val partFile = File(tmpDir, "receiver.part").apply {
                writeBytes(fullData.copyOfRange(0, ackOffset.toInt()))
            }

            val prefixSha = CloudTransferCrypto.computeFileSha256(partFile, 0L, ackOffset)
            val encDir = File(tmpDir, "segs")
            val plan = CloudTransferCrypto.stageEncryptedTailForUpload(
                sourceFile = sourceFile,
                fileName = "big.bin",
                isFolderArchive = false,
                transferId = transferId,
                pairingSecretHex = secretHex,
                baseOffset = ackOffset,
                totalFileSize = totalSize.toLong(),
                expectedPrefixSha256 = prefixSha,
                salt = salt,
                outputDir = encDir
            )

            assertEquals(2, plan.stagedParts.size)
            assertTrue(File(plan.stagedParts[0].filePath).name == "seg_1.clsc1")
            assertTrue(File(plan.stagedParts[1].filePath).name == "seg_2.clsc1")

            // Decrypt segment 1 (first 4 MiB), then simulate disconnect & resume with segment 2
            val endAfterSeg1 = CloudTransferCrypto.decryptAndAppendSegment(
                encryptedSegmentFile = File(plan.stagedParts[0].filePath),
                destinationPartFile = partFile,
                transferId = transferId,
                pairingSecretHex = secretHex,
                salt = salt,
                baseOffset = ackOffset,
                remainingBytes = plan.remainingBytes,
                totalFileSize = totalSize.toLong(),
                segmentNumber = 1
            )
            assertEquals(ackOffset + 4L * Clsc1Constants.CHUNK_SIZE_BYTES, endAfterSeg1)
            assertEquals(endAfterSeg1, partFile.length())

            val endAfterSeg2 = CloudTransferCrypto.decryptAndAppendSegment(
                encryptedSegmentFile = File(plan.stagedParts[1].filePath),
                destinationPartFile = partFile,
                transferId = transferId,
                pairingSecretHex = secretHex,
                salt = salt,
                baseOffset = ackOffset,
                remainingBytes = plan.remainingBytes,
                totalFileSize = totalSize.toLong(),
                segmentNumber = 2
            )
            assertEquals(totalSize.toLong(), endAfterSeg2)

            val meta = CloudEncryptedMetadata(
                fileName = "big.bin",
                fullFileSha256 = plan.fullFileSha256,
                tailSha256 = plan.tailSha256,
                prefixSha256 = plan.prefixSha256,
                isFolderArchive = false
            )
            CloudTransferCrypto.verifyReconstructedFileIntegrity(
                partFile = partFile,
                baseOffset = ackOffset,
                remainingBytes = plan.remainingBytes,
                totalFileSize = totalSize.toLong(),
                metadata = meta
            )
            assertArrayEquals(fullData, partFile.readBytes())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `single-pass digests match reference hashes and 8-chunk segments with skip round-trip`() {
        val tmpDir = Files.createTempDirectory("clsc1_android_dyn_test").toFile()
        try {
            // 20.5 MiB, resume at 3.3 MiB -> 17.2 MiB remaining -> 18 chunks -> 8-chunk segments: 8 + 8 + 2
            val totalSize = 21_495_808
            val ackOffset = 3_460_300L
            val fullData = ByteArray(totalSize) { i -> ((i * 31 + 7) and 0xFF).toByte() }
            val sourceFile = File(tmpDir, "src.bin").apply { writeBytes(fullData) }
            val partFile = File(tmpDir, "receiver.part").apply {
                writeBytes(fullData.copyOfRange(0, ackOffset.toInt()))
            }
            val prefixSha = CloudTransferCrypto.computeFileSha256(partFile, 0L, ackOffset)

            val digests = CloudTransferCrypto.computeUploadDigests(sourceFile, ackOffset, totalSize.toLong(), prefixSha)
            assertEquals(prefixSha, digests.prefixSha256)
            assertEquals(CloudTransferCrypto.computeFileSha256(sourceFile, ackOffset, totalSize - ackOffset), digests.tailSha256)
            assertEquals(CloudTransferCrypto.computeFileSha256(sourceFile, 0L, totalSize.toLong()), digests.fullFileSha256)

            val fresh = CloudTransferCrypto.computeUploadDigests(sourceFile, 0L, totalSize.toLong(), null)
            assertEquals(fresh.tailSha256, fresh.fullFileSha256)

            val plan = CloudTransferCrypto.prepareUploadPlan(
                sourceFile, "src.bin", false, transferId, secretHex, ackOffset, totalSize.toLong(), prefixSha, salt
            )
            assertEquals(18, plan.totalChunks)

            val staged = mutableListOf<CloudStagedPart>()
            CloudTransferCrypto.encryptTailSegments(
                sourceFile = sourceFile, transferId = transferId, pairingSecretHex = secretHex,
                baseOffset = ackOffset, totalFileSize = totalSize.toLong(), salt = salt,
                outputDir = File(tmpDir, "segs"), chunksPerSegment = 8, segmented = true,
                skipPartNumbers = setOf(2), onPartStaged = { staged += it }
            )
            assertEquals(listOf(1, 3), staged.map { it.partNumber })
            assertEquals(
                CloudTransferCrypto.expectedSegmentEncryptedSize(plan.remainingBytes, 1, 3, 8),
                File(staged[0].filePath).length()
            )
            assertEquals(
                CloudTransferCrypto.expectedSegmentEncryptedSize(plan.remainingBytes, 3, 3, 8),
                File(staged[1].filePath).length()
            )

            // Segment 2 was "already uploaded": produce it separately without skipping to decrypt in order.
            val all = mutableListOf<CloudStagedPart>()
            CloudTransferCrypto.encryptTailSegments(
                sourceFile = sourceFile, transferId = transferId, pairingSecretHex = secretHex,
                baseOffset = ackOffset, totalFileSize = totalSize.toLong(), salt = salt,
                outputDir = File(tmpDir, "segs_all"), chunksPerSegment = 8, segmented = true,
                onPartStaged = { all += it }
            )
            assertEquals(3, all.size)
            // Byte-identical to the skipped run (encryption is deterministic for a given salt).
            assertArrayEquals(File(all[0].filePath).readBytes(), File(staged[0].filePath).readBytes())
            assertArrayEquals(File(all[2].filePath).readBytes(), File(staged[1].filePath).readBytes())

            for ((i, part) in all.withIndex()) {
                CloudTransferCrypto.decryptAndAppendSegment(
                    encryptedSegmentFile = File(part.filePath), destinationPartFile = partFile,
                    transferId = transferId, pairingSecretHex = secretHex, salt = salt,
                    baseOffset = ackOffset, remainingBytes = plan.remainingBytes,
                    totalFileSize = totalSize.toLong(), segmentNumber = i + 1,
                    chunksPerSegment = 8, syncToDisk = (i == all.lastIndex)
                )
            }
            CloudTransferCrypto.verifyReconstructedFileIntegrity(
                partFile, ackOffset, plan.remainingBytes, totalSize.toLong(),
                CloudEncryptedMetadata("src.bin", plan.fullFileSha256, plan.tailSha256, plan.prefixSha256, false)
            )
            assertArrayEquals(fullData, partFile.readBytes())
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
